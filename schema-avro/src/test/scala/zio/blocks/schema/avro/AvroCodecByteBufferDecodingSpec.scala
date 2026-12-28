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

package zio.blocks.schema.avro

import zio.blocks.bytes.{ByteSink, ByteSource}
import zio.blocks.chunk.Chunk
import zio.blocks.schema._
import zio.test._

import java.nio.ByteBuffer
import java.util.Arrays

object AvroCodecByteBufferDecodingSpec extends SchemaBaseSpec {
  final case class Payload(id: Int, text: String)

  object Payload {
    implicit val schema: Schema[Payload] = Schema.derived
  }

  private val codec: AvroCodec[Payload] = Schema[Payload].derive(AvroFormat)

  private val payload: Payload = Payload(12345, "avro-sliced-heap-payload")

  private val encoded: Array[Byte] = codec.encode(payload)

  private val prefix: Array[Byte]       = Array[Byte](0x7f.toByte, 0x55.toByte, 0x13.toByte)
  private val suffix: Array[Byte]       = Array[Byte](0x2a.toByte, 0x5a.toByte, 0x66.toByte)
  private val padded: Array[Byte]       = prefix ++ encoded ++ suffix
  private val from: Int                 = prefix.length
  private val to: Int                   = from + encoded.length
  private val slicePadding: Array[Byte] = Array[Byte](0x19.toByte, 0x71.toByte, 0x3d.toByte)

  def spec: Spec[TestEnvironment, Any] = suite("AvroCodecByteBufferDecodingSpec")(
    suite("sliced heap ByteBuffer")(
      test("encodes into a reusable sink and decodes segmented chunks") {
        val sink = ByteSink.growing(4)
        codec.encodeTo(payload, sink)
        val bytes          = sink.toArray
        val chunks         = bytes.grouped(1).map(Chunk.fromArray).toList
        val trailingChunks = (bytes ++ Array[Byte](1, 2, 3)).grouped(1).map(Chunk.fromArray).toList
        assertTrue(
          Arrays.equals(bytes, encoded),
          codec.decodeFrom(ByteSource(bytes)) == Right(payload),
          codec.decodeFrom(ByteSource.fromChunks(chunks.iterator)) == Right(payload),
          codec.decodeFrom(ByteSource.fromChunks(trailingChunks.iterator)) == Right(payload)
        )
      },
      test("encodeTo writes through fixed, chunked, and flushing sinks") {
        val fixedBuffer = new Array[Byte](encoded.length)
        val fixed       = ByteSink.fixed(fixedBuffer)
        codec.encodeTo(payload, fixed)
        val chunked = ByteSink.chunked(3)
        codec.encodeTo(payload, chunked)
        val out      = new java.io.ByteArrayOutputStream
        val flushing = ByteSink.flushingTo(out, 3)
        codec.encodeTo(payload, flushing)
        flushing.flush()
        assertTrue(
          Arrays.equals(fixedBuffer, encoded),
          fixed.position == encoded.length,
          Arrays.equals(chunked.result().toArray[Byte], encoded),
          Arrays.equals(out.toByteArray, encoded)
        )
      },
      test("encodeTo leaves committed bytes on a fixed sink after overflow") {
        val fixed    = ByteSink.fixed(new Array[Byte](1))
        var overflow = false
        try {
          codec.encodeTo(payload, fixed)
          ()
        } catch {
          case _: java.nio.BufferOverflowException => overflow = true
        }
        assertTrue(
          overflow,
          fixed.position > 0,
          fixed.position < encoded.length,
          Arrays.equals(
            java.util.Arrays.copyOf(fixed.array, fixed.position),
            java.util.Arrays.copyOf(encoded, fixed.position)
          )
        )
      },
      test("decodes a heap buffer with a non-zero position and limit") {
        val buffer = ByteBuffer.wrap(padded)
        buffer.position(from)
        buffer.limit(to)
        assertTrue(
          buffer.position() == from,
          buffer.limit() == to,
          codec.decode(buffer) == Right(payload),
          codec.decode(padded, from, to) == Right(payload)
        )
      },
      test("decodes a heap slice whose backing array offset is non-zero") {
        val base = ByteBuffer.wrap(padded)
        base.position(from)
        base.limit(to)
        val slice = base.slice()
        assertTrue(
          slice.arrayOffset() == from,
          codec.decode(slice) == Right(payload),
          codec.decode(padded, from, to) == Right(payload)
        )
      },
      test("decodes a slice with a non-zero position and a sentinel prefix and limit") {
        val paddedWithSlicePrefix = prefix ++ slicePadding ++ encoded ++ suffix
        val sliceStart            = prefix.length
        val sliceEnd              = sliceStart + slicePadding.length + encoded.length
        val fromInSlice           = slicePadding.length
        val toInSlice             = fromInSlice + encoded.length
        val base                  = ByteBuffer.wrap(paddedWithSlicePrefix)
        base.position(sliceStart)
        base.limit(sliceEnd)
        val slice = base.slice()
        slice.position(fromInSlice)
        slice.limit(toInSlice)
        assertTrue(
          slice.arrayOffset() == sliceStart,
          slice.position() == fromInSlice,
          slice.limit() == toInSlice,
          codec.decode(slice) == Right(payload),
          codec.decode(paddedWithSlicePrefix, sliceStart + fromInSlice, sliceStart + toInSlice) == Right(payload)
        )
      },
      test("decodes direct and read-only buffers") {
        val direct = ByteBuffer.allocateDirect(padded.length)
        direct.put(padded)
        direct.position(from)
        direct.limit(to)
        val readOnly = ByteBuffer.wrap(padded).asReadOnlyBuffer()
        readOnly.position(from)
        readOnly.limit(to)
        val base = ByteBuffer.wrap(padded)
        base.position(from)
        base.limit(to)
        val readOnlySlice = base.slice().asReadOnlyBuffer()
        assertTrue(
          codec.decode(direct) == Right(payload),
          codec.decode(readOnly) == Right(payload),
          codec.decode(readOnlySlice) == Right(payload),
          codec.decode(padded, from, to) == Right(payload)
        )
      }
    )
  )
}
