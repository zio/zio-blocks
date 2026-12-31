/*
 * Copyright 2024-2026 John A. De Goes and the ZIO Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package zio.blocks.schema.json

import org.openjdk.jmh.annotations._
import zio.blocks.BaseBenchmark
import zio.blocks.schema.Schema
import zio.blocks.bytes.{ByteSink, ByteSource}
import zio.blocks.schema.codec.Codec
import java.nio.BufferOverflowException
import java.nio.ByteBuffer
import java.util.Arrays
import scala.compiletime.uninitialized

/**
 * Compares the JSON codec storage paths of the redesigned codec hierarchy.
 *
 * Owned output (a fresh `Array[Byte]` per call):
 *   - [[writingJsonSpecialized]]: `JsonCodec.encode(value)`
 *   - [[writingGenericOwned]]: `Codec.encode(value)`
 *   - [[writingReusedSinkToArray]]: `Codec.encodeTo(value, sink)` then
 *     `ByteSink.Growing.toArray`
 *   - [[writingHttpRetryOwned]]: the HTTP baseline,
 *     `JsonCodec.encode(value, ByteBuffer)` into a 256-byte buffer that doubles
 *     and retries on overflow, copied to an exact array
 *
 * Borrowed output (the caller-provided buffer is written into in place):
 *   - [[writingReusedSink]]: `Codec.encodeTo(value, ByteSink.growing(256))`
 *     with `reset`
 *
 * Decoding:
 *   - [[readingJsonArray]]: `Codec.decode(input)` on a whole array
 *   - [[readingCodecRange]]: `Codec.decode(input, from, to)` on a non-zero
 *     offset range
 *   - [[readingCodecSource]]: `Codec.decodeFrom(ByteSource(array, from, to))`
 *
 * `setup` verifies that every encoding path produces the same bytes and that
 * every decoding path produces the original value.
 */
class JsonCodecStorageBenchmark extends BaseBenchmark {
  import JsonCodecStorageBenchmark._

  @Param(Array("1", "10", "100", "1000", "10000", "100000"))
  var size: Int = 100

  private var records: List[Person]  = uninitialized
  private var encoded: Array[Byte]   = uninitialized
  private var padded: Array[Byte]    = uninitialized
  private var offset: Int            = uninitialized
  private var source: ByteSource     = uninitialized
  private var sink: ByteSink.Growing = uninitialized

  @Setup
  def setup(): Unit = {
    records = (1 to size).map(_ => Person(12345678901L, "John", 30, "123 Main St", List(5, 7, 9))).toList

    val expected = jsonCodec.encode(records)
    encoded = expected

    // Generic owned output must match the specialized JSON encoding.
    val genericOwned = codec.encode(records)
    require(Arrays.equals(expected, genericOwned), "Codec.encode differs from JsonCodec.encode")

    // Reused sink output must match, both through its backing array and its copy.
    sink = ByteSink.growing(256)
    sink.reset()
    codec.encodeTo(records, sink)
    require(sink.position == expected.length, "sink position " + sink.position + " != " + expected.length)
    require(
      Arrays.equals(expected, 0, expected.length, sink.array, 0, sink.position),
      "Codec.encodeTo bytes differ from JsonCodec.encode"
    )
    require(Arrays.equals(expected, sink.toArray), "ByteSink.toArray differs from JsonCodec.encode")

    // HTTP retry baseline output must match.
    val httpBytes = writingHttpRetryOwned()
    require(httpBytes.length == expected.length, "HTTP retry array length differs from encoded length")
    require(Arrays.equals(expected, httpBytes), "HTTP retry owned baseline differs from JsonCodec.encode")

    // Decoding a non-zero offset range and a borrowed source must both round-trip.
    offset = 4
    padded = new Array[Byte](expected.length + 8)
    System.arraycopy(expected, 0, padded, offset, expected.length)
    source = ByteSource(padded, offset, offset + expected.length)
    require(codec.decode(encoded) == Right(records), "Codec.decode(Array) mismatch")
    require(codec.decode(padded, offset, offset + expected.length) == Right(records), "Codec.decode(range) mismatch")
    require(codec.decodeFrom(source) == Right(records), "Codec.decodeFrom mismatch")
  }

  /**
   * The HTTP baseline: encode into a fresh 256-byte `ByteBuffer`, doubling and
   * retrying on every `BufferOverflowException` until the whole value fits.
   */
  private def encodeHttpRetry(value: List[Person]): ByteBuffer = {
    var buffer = ByteBuffer.allocate(256)
    var done   = false
    while (!done) {
      buffer.clear()
      try {
        jsonCodec.encode(value, buffer)
        done = true
      } catch {
        case _: BufferOverflowException =>
          buffer = ByteBuffer.allocate(buffer.capacity() << 1)
      }
    }
    buffer
  }

  // --- Owned output ---

  @Benchmark
  def writingJsonSpecialized(): Array[Byte] = jsonCodec.encode(records)

  @Benchmark
  def writingGenericOwned(): Array[Byte] = codec.encode(records)

  @Benchmark
  def writingReusedSinkToArray(): Array[Byte] = {
    sink.reset()
    codec.encodeTo(records, sink)
    sink.toArray
  }

  @Benchmark
  def writingHttpRetryOwned(): Array[Byte] = {
    val buf = encodeHttpRetry(records)
    Arrays.copyOf(buf.array(), buf.position())
  }

  // --- Borrowed output ---

  @Benchmark
  def writingReusedSink(): Array[Byte] = {
    sink.reset()
    codec.encodeTo(records, sink)
    sink.array
  }

  // --- Decoding ---

  @Benchmark
  def readingJsonArray(): List[Person] = codec.decode(encoded) match {
    case Right(value) => value
    case Left(error)  => throw error
  }

  @Benchmark
  def readingCodecRange(): List[Person] = codec.decode(padded, offset, offset + encoded.length) match {
    case Right(value) => value
    case Left(error)  => throw error
  }

  @Benchmark
  def readingCodecSource(): List[Person] = codec.decodeFrom(source) match {
    case Right(value) => value
    case Left(error)  => throw error
  }
}

object JsonCodecStorageBenchmark {
  case class Person(id: Long, name: String, age: Int, address: String, childrenAges: List[Int])

  val jsonCodec: JsonCodec[List[Person]] = Schema.derived[List[Person]].derive(JsonFormat)

  val codec: Codec[List[Person]] = jsonCodec
}
