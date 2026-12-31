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

package zio.blocks.benchmarks

import org.openjdk.jmh.annotations._
import zio.blocks.BaseBenchmark
import zio.blocks.bytes.{ByteSink, ByteSource}
import zio.blocks.chunk.Chunk
import zio.blocks.maybe.Maybe
import zio.blocks.schema.Schema
import zio.blocks.schema.avro.{AvroCodec, AvroFormat}
import zio.blocks.schema.json.{JsonCodec, JsonFormat}
import _root_.zio.http.{Body, ServerSentEvent}
import _root_.zio.http.schema.{BodyCodec, BodyDecodeError}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Arrays
import scala.compiletime.uninitialized

class BytesIntegrationBenchmark extends BaseBenchmark {
  import BytesIntegrationBenchmark._

  @Param(Array("1", "100", "1000"))
  var size: Int = 100

  var fixture: List[Row]                = uninitialized
  var encodedJson: Array[Byte]          = uninitialized
  var encodedAvro: Array[Byte]          = uninitialized
  var encodedBody: Body                 = uninitialized
  var sseEvent: ServerSentEvent[String] = uninitialized
  var jsonSink: ByteSink.Growing        = uninitialized
  var avroSink: ByteSink.Growing        = uninitialized
  var sseSink: ByteSink.Growing         = uninitialized

  @Setup
  def setup(): Unit = {
    jsonSink = ByteSink.growing(256)
    avroSink = ByteSink.growing(256)
    sseSink = ByteSink.growing(256)

    fixture = (1 to size).map { i =>
      Row(
        id = 10000000000L + i,
        name = s"row-$i-café",
        age = 20 + (i % 50),
        children = List(i, i + 1, i + 2)
      )
    }.toList

    val jsonBytes = jsonCodec.encode(fixture)
    val avroBytes = avroCodec.encode(fixture)
    val body      = bodyCodec.encode(fixture)
    val bodyBytes = body.toArray

    encodedJson = jsonBytes
    encodedAvro = avroBytes
    encodedBody = body

    require(
      Arrays.equals(jsonBytes, bodyBytes),
      s"HTTP BodyCodec bytes differ from JSON bytes for size=$size " +
        s"(json=${jsonBytes.length}/${Arrays.hashCode(jsonBytes)}, body=${bodyBytes.length}/${Arrays.hashCode(bodyBytes)})"
    )

    val decodedJson = jsonCodec.decode(jsonBytes) match {
      case Right(rows) => rows
      case Left(error) => throw error
    }
    val decodedAvro = avroCodec.decode(avroBytes) match {
      case Right(rows) => rows
      case Left(error) => throw error
    }
    val decodedBody = bodyCodec.decode(body, Maybe.present(body.contentType)) match {
      case error: BodyDecodeError => throw new IllegalStateException(s"Body decode failed for size=$size: $error")
      case rows                   => rows.asInstanceOf[List[Row]]
    }

    require(decodedJson == fixture, s"JSON round-trip mismatch for size=$size")
    require(decodedAvro == fixture, s"Avro round-trip mismatch for size=$size")
    require(decodedBody == fixture, s"BodyCodec round-trip mismatch for size=$size")

    val ssePayload = (1 to size).map(i => s"row $i: café 世界\n第二行 😀 — detail $i").mkString("\n")
    sseEvent = ServerSentEvent(ssePayload, "rows").id(s"id-$size").retry(5000L)
    val sseBytes = sseEvent.render.getBytes(UTF_8)

    jsonSink.reset()
    jsonCodec.encodeTo(fixture, jsonSink)
    val sinkJsonBytes = Arrays.copyOf(jsonSink.array, jsonSink.position)
    require(
      Arrays.equals(sinkJsonBytes, jsonBytes),
      s"JSON encodeTo bytes differ from JSON bytes for size=$size " +
        s"(sink=${sinkJsonBytes.length}/${Arrays.hashCode(sinkJsonBytes)}, json=${jsonBytes.length}/${Arrays.hashCode(jsonBytes)})"
    )
    jsonSink.reset()

    val chunkJsonBytes = jsonCodec.encodeToChunk(fixture)
    require(
      chunkJsonBytes == Chunk.fromArray(jsonBytes),
      s"JSON encodeToChunk bytes differ from JSON bytes for size=$size " +
        s"(chunk=${chunkJsonBytes.length}, json=${jsonBytes.length})"
    )

    avroSink.reset()
    avroCodec.encodeTo(fixture, avroSink)
    val sinkAvroBytes = Arrays.copyOf(avroSink.array, avroSink.position)
    require(
      Arrays.equals(sinkAvroBytes, avroBytes),
      s"Avro encodeTo bytes differ from Avro bytes for size=$size " +
        s"(sink=${sinkAvroBytes.length}/${Arrays.hashCode(sinkAvroBytes)}, avro=${avroBytes.length}/${Arrays.hashCode(avroBytes)})"
    )
    avroSink.reset()

    sseSink.reset()
    sseEvent.renderTo(sseSink)
    val sinkSseBytes = Arrays.copyOf(sseSink.array, sseSink.position)
    require(
      Arrays.equals(sinkSseBytes, sseBytes),
      s"SSE renderTo bytes differ from render bytes for size=$size " +
        s"(sink=${sinkSseBytes.length}/${Arrays.hashCode(sinkSseBytes)}, sse=${sseBytes.length}/${Arrays.hashCode(sseBytes)})"
    )
    sseSink.reset()

    require(
      jsonCodec.decodeFrom(ByteSource(encodedJson)) == Right(fixture),
      s"JSON decodeFrom round-trip mismatch for size=$size"
    )
    require(
      avroCodec.decodeFrom(ByteSource(encodedAvro)) == Right(fixture),
      s"Avro decodeFrom round-trip mismatch for size=$size"
    )

    println(
      s"[BytesIntegrationBenchmark] size=$size " +
        s"json=${jsonBytes.length}/${Arrays.hashCode(jsonBytes)} " +
        s"body=${bodyBytes.length}/${Arrays.hashCode(bodyBytes)} " +
        s"avro=${avroBytes.length}/${Arrays.hashCode(avroBytes)} " +
        s"sse=${sseBytes.length}/${Arrays.hashCode(sseBytes)}"
    )
  }

  @Benchmark
  def jsonEncode: Array[Byte] = jsonCodec.encode(fixture)

  @Benchmark
  def jsonEncodeSink: Array[Byte] = {
    jsonSink.reset()
    jsonCodec.encodeTo(fixture, jsonSink)
    jsonSink.array
  }

  @Benchmark
  def jsonEncodeChunk: Chunk[Byte] = jsonCodec.encodeToChunk(fixture)

  @Benchmark
  def jsonDecode: List[Row] = jsonCodec.decode(encodedJson) match {
    case Right(rows) => rows
    case Left(error) => throw error
  }

  @Benchmark
  def jsonDecodeSource: List[Row] = jsonCodec.decodeFrom(ByteSource(encodedJson)) match {
    case Right(rows) => rows
    case Left(error) => throw error
  }

  @Benchmark
  def avroEncode: Array[Byte] = avroCodec.encode(fixture)

  @Benchmark
  def avroEncodeSink: Array[Byte] = {
    avroSink.reset()
    avroCodec.encodeTo(fixture, avroSink)
    avroSink.array
  }

  @Benchmark
  def avroDecode: List[Row] = avroCodec.decode(encodedAvro) match {
    case Right(rows) => rows
    case Left(error) => throw error
  }

  @Benchmark
  def avroDecodeSource: List[Row] = avroCodec.decodeFrom(ByteSource(encodedAvro)) match {
    case Right(rows) => rows
    case Left(error) => throw error
  }

  @Benchmark
  def bodyEncode: Body = bodyCodec.encode(fixture)

  @Benchmark
  def bodyDecode: List[Row] = bodyCodec.decode(encodedBody, Maybe.present(encodedBody.contentType)) match {
    case error: BodyDecodeError => throw new IllegalStateException(s"Body decode failed: $error")
    case rows                   => rows.asInstanceOf[List[Row]]
  }

  @Benchmark
  def sseEncode: Array[Byte] = sseEvent.render.getBytes(UTF_8)

  @Benchmark
  def sseEncodeSink: Array[Byte] = {
    sseSink.reset()
    sseEvent.renderTo(sseSink)
    sseSink.array
  }
}

object BytesIntegrationBenchmark {
  final case class Row(id: Long, name: String, age: Int, children: List[Int])

  val schema: Schema[List[Row]]       = Schema.derived[List[Row]]
  val jsonCodec: JsonCodec[List[Row]] = schema.derive(JsonFormat)
  val avroCodec: AvroCodec[List[Row]] = schema.deriving(AvroFormat.deriver).derive
  val bodyCodec: BodyCodec[List[Row]] = BodyCodec.json[List[Row]](using schema)
}
