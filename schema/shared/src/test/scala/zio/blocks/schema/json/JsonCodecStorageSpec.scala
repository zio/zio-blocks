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

import zio.blocks.bytes.{ByteSink, ByteSource}
import zio.blocks.chunk.Chunk
import zio.blocks.schema._
import zio.test._
import zio.test.Assertion._
import java.nio.charset.StandardCharsets.UTF_8

object JsonCodecStorageSpec extends SchemaBaseSpec {
  final case class Payload(id: Long, name: String, values: List[Int], flag: Boolean)

  object Payload {
    implicit val schema: Schema[Payload] = Schema.derived
  }

  private val codec: JsonCodec[Payload] = Schema[Payload].derive(JsonFormat)

  private val longText: String = (1 to 300).map(_ => "0123456789abcdef").mkString

  private val sample: Payload =
    Payload(1234567890123L, longText + "\"quoted\" \\ \n\t", List(1, 2, 3, 100000), flag = true)

  private val smallSample: Payload =
    Payload(42L, "short", List(5, 7, 9), flag = false)

  private val smallExpected: Array[Byte] =
    "{\"id\":42,\"name\":\"short\",\"values\":[5,7,9],\"flag\":false}".getBytes(UTF_8)

  private val partialFailureCodec: JsonCodec[Unit] = new JsonCodec[Unit] {
    def decodeValue(in: JsonReader): Unit = error("decoding is not supported")

    def encodeValue(x: Unit, out: JsonWriter): Unit = {
      out.writeArrayStart()
      out.writeVal("0123456789abcdef")
      out.writeVal(Double.NaN)
      out.writeArrayEnd()
    }
  }

  private val partialFailurePrefix: Array[Byte] =
    "[\"0123456789abcdef\",".getBytes(UTF_8)

  private val smallJson: String = new String(smallExpected, UTF_8)

  private val hugeText: String          = "a" * 300000
  private val hugeSample: Payload       = Payload(7L, hugeText, List(1, 2), flag = true)
  private val hugeJson: String          = s"""{"id":7,"name":"$hugeText","values":[1,2],"flag":true}"""
  private val hugeExpected: Array[Byte] = hugeJson.getBytes(UTF_8)

  private val mediumText: String          = "b" * 80000
  private val mediumSample: Payload       = Payload(8L, mediumText, List(3, 4), flag = false)
  private val mediumJson: String          = s"""{"id":8,"name":"$mediumText","values":[3,4],"flag":false}"""
  private val mediumExpected: Array[Byte] = mediumJson.getBytes(UTF_8)

  private val largeFailureText: String = "a" * 270000

  private val largeFailureCodec: JsonCodec[Unit] = new JsonCodec[Unit] {
    def decodeValue(in: JsonReader): Unit = error("decoding is not supported")

    def encodeValue(x: Unit, out: JsonWriter): Unit = {
      out.writeArrayStart()
      out.writeVal(largeFailureText)
      out.writeVal(Double.NaN)
      out.writeArrayEnd()
    }
  }

  private final class RotatingSink(regionSize: Int) extends ByteSink {
    private var buf       = new Array[Byte](regionSize)
    private var pos       = 0
    private var lim       = regionSize
    private var committed = Array.emptyByteArray
    private var rotations = 0

    def array: Array[Byte] = buf

    def position: Int = pos

    def limit: Int = lim

    def commit(absolutePosition: Int): Unit = {
      if (absolutePosition < pos || absolutePosition > lim) {
        throw new IndexOutOfBoundsException(
          "commit position " + absolutePosition + " out of bounds [" + pos + ", " + lim + "]"
        )
      }
      pos = absolutePosition
    }

    def ensureWritable(minimum: Int): Unit = {
      if (minimum < 0) throw new IllegalArgumentException("minimum must be non-negative, got " + minimum)
      val required = pos.toLong + minimum.toLong
      if (required > lim) {
        committed = committed ++ java.util.Arrays.copyOf(buf, pos)
        val capacity = math.max(regionSize, minimum)
        buf = new Array[Byte](capacity)
        lim = capacity
        pos = 0
        rotations += 1
      }
    }

    def rotationCount: Int = rotations

    def result: Array[Byte] = committed ++ java.util.Arrays.copyOf(buf, pos)
  }

  def spec: Spec[TestEnvironment, Any] = suite("JsonCodecStorageSpec")(
    suite("ByteSink fast path")(
      test("encodeTo writes the same bytes as encode while growing a tiny sink") {
        val expected = codec.encode(sample)
        val sink     = ByteSink.growing(1)
        codec.encodeTo(sample, sink)
        assertTrue(
          sink.position == expected.length,
          java.util.Arrays.equals(sink.toArray, expected)
        )
      },
      test("encodeTo writes at the sink's current position and preserves the prefix when growing") {
        val expected = codec.encode(sample)
        val prefix   = "prefix:".getBytes(UTF_8)
        val sink     = ByteSink.growing(8)
        sink.write(prefix, 0, prefix.length)
        codec.encodeTo(sample, sink)
        val all = sink.toArray
        assertTrue(
          sink.position == prefix.length + expected.length,
          all.length == prefix.length + expected.length,
          java.util.Arrays.equals(java.util.Arrays.copyOf(all, prefix.length), prefix),
          java.util.Arrays.equals(java.util.Arrays.copyOfRange(all, prefix.length, all.length), expected)
        )
      },
      test("encodeTo writes the exact compact JSON into a sink") {
        val sink = ByteSink.growing(0)
        codec.encodeTo(smallSample, sink)
        assertTrue(java.util.Arrays.equals(sink.toArray, smallExpected))
      },
      test("encodeTo reuses a reset sink across values") {
        val sink = ByteSink.growing(2)
        codec.encodeTo(sample, sink)
        val first = sink.toArray
        sink.reset()
        codec.encodeTo(smallSample, sink)
        val second = sink.toArray
        sink.reset()
        codec.encodeTo(sample, sink)
        val third = sink.toArray
        assertTrue(
          java.util.Arrays.equals(first, codec.encode(sample)),
          java.util.Arrays.equals(second, smallExpected),
          java.util.Arrays.equals(third, first)
        )
      },
      test("encodeTo writes through a sink whose array rotates on ensureWritable") {
        val expected = codec.encode(sample)
        val sink     = new RotatingSink(8)
        codec.encodeTo(sample, sink)
        val actual = sink.result
        assertTrue(
          sink.rotationCount > 0,
          actual.length == expected.length,
          java.util.Arrays.equals(actual, expected)
        )
      },
      test("encodeTo leaves the sink unchanged when encoding fails before writing") {
        val prefix = "keep".getBytes(UTF_8)
        val sink   = ByteSink.growing(8)
        sink.write(prefix, 0, prefix.length)
        var failed = false
        try {
          JsonCodec.doubleCodec.encodeTo(Double.NaN, sink)
          ()
        } catch {
          case _: JsonCodecError => failed = true
        }
        assertTrue(
          failed,
          sink.position == prefix.length,
          java.util.Arrays.equals(sink.toArray, prefix)
        )
      },
      test("encodeTo keeps committed bytes and a monotonic position on partial failure") {
        val prefix = "keep".getBytes(UTF_8)
        val sink   = ByteSink.growing(8)
        sink.write(prefix, 0, prefix.length)
        var failed = false
        try {
          partialFailureCodec.encodeTo((), sink)
          ()
        } catch {
          case _: JsonCodecError => failed = true
        }
        val committed = sink.toArray
        val payload   = java.util.Arrays.copyOfRange(committed, prefix.length, committed.length)
        assertTrue(
          failed,
          sink.position > prefix.length,
          committed.length == sink.position,
          java.util.Arrays.equals(java.util.Arrays.copyOf(committed, prefix.length), prefix),
          payload.length <= partialFailurePrefix.length,
          java.util.Arrays.equals(payload, java.util.Arrays.copyOf(partialFailurePrefix, payload.length))
        )
      },
      test("encodeTo keeps commits monotonic on a rotating sink on partial failure") {
        val sink   = new RotatingSink(8)
        var failed = false
        try {
          partialFailureCodec.encodeTo((), sink)
          ()
        } catch {
          case _: JsonCodecError => failed = true
        }
        val partial = sink.result
        assertTrue(
          failed,
          sink.rotationCount > 0,
          partial.nonEmpty,
          partial.length <= partialFailurePrefix.length,
          java.util.Arrays.equals(partial, java.util.Arrays.copyOf(partialFailurePrefix, partial.length))
        )
      },
      test("encodeTo resets the writer and leaves it usable after a failed encode") {
        val badSink = ByteSink.growing(8)
        var failed  = false
        try {
          partialFailureCodec.encodeTo((), badSink)
          ()
        } catch {
          case _: JsonCodecError => failed = true
        }
        val sink = ByteSink.growing(1)
        codec.encodeTo(smallSample, sink)
        assertTrue(
          failed,
          sink.position == smallExpected.length,
          java.util.Arrays.equals(sink.toArray, smallExpected)
        )
      },
      test("encodeToChunk matches encode") {
        val chunk               = codec.encodeToChunk(sample)
        val bytes               = codec.encode(sample)
        val actual: Array[Byte] = chunk.toArray[Byte]
        assertTrue(chunk.length == bytes.length, java.util.Arrays.equals(actual, bytes))
      }
    ),
    suite("Writer buffer retention")(
      test("encode reuses a buffer up to the cap and shrinks after output larger than 256 KiB") {
        val arrayFirst   = codec.encode(hugeSample)
        val arraySmall   = codec.encode(smallSample)
        val arraySecond  = codec.encode(hugeSample)
        val stringFirst  = codec.encodeToString(hugeSample)
        val stringSmall  = codec.encodeToString(smallSample)
        val stringSecond = codec.encodeToString(hugeSample)
        assertTrue(
          java.util.Arrays.equals(arrayFirst, hugeExpected),
          codec.decode(arrayFirst) == Right(hugeSample),
          java.util.Arrays.equals(arraySmall, smallExpected),
          java.util.Arrays.equals(arraySecond, hugeExpected),
          stringFirst == hugeJson,
          stringSmall == smallJson,
          stringSecond == hugeJson
        )
      },
      test("encode reuses a buffer grown past the default preferred size and stays within the cap") {
        val arrayFirst   = codec.encode(mediumSample)
        val arraySmall   = codec.encode(smallSample)
        val arraySecond  = codec.encode(mediumSample)
        val stringFirst  = codec.encodeToString(mediumSample)
        val stringSmall  = codec.encodeToString(smallSample)
        val stringSecond = codec.encodeToString(mediumSample)
        assertTrue(
          java.util.Arrays.equals(arrayFirst, mediumExpected),
          codec.decode(arrayFirst) == Right(mediumSample),
          java.util.Arrays.equals(arraySmall, smallExpected),
          java.util.Arrays.equals(arraySecond, mediumExpected),
          stringFirst == mediumJson,
          stringSmall == smallJson,
          stringSecond == mediumJson
        )
      },
      test("encode recovers exact output after failures at each output target") {
        def fails(f: => Any): Boolean =
          try {
            val _ = f
            false
          } catch {
            case _: JsonCodecError => true
          }

        val arrayFailed  = fails(largeFailureCodec.encode(()))
        val stringFailed = fails(largeFailureCodec.encodeToString(()))
        val streamFailed = fails(largeFailureCodec.encode((), new java.io.ByteArrayOutputStream()))
        val directFailed = fails(largeFailureCodec.encode((), java.nio.ByteBuffer.allocateDirect(512 * 1024)))

        val arrayBytes  = codec.encode(smallSample)
        val stringValue = codec.encodeToString(smallSample)
        val stream      = new java.io.ByteArrayOutputStream()
        codec.encode(smallSample, stream)
        val direct = java.nio.ByteBuffer.allocateDirect(smallExpected.length)
        codec.encode(smallSample, direct)
        val directBytes = new Array[Byte](direct.position())
        direct.position(0).get(directBytes)

        assertTrue(
          arrayFailed,
          stringFailed,
          streamFailed,
          directFailed,
          java.util.Arrays.equals(arrayBytes, smallExpected),
          stringValue == smallJson,
          java.util.Arrays.equals(stream.toByteArray, smallExpected),
          java.util.Arrays.equals(directBytes, smallExpected)
        )
      },
      test("alternating WriterConfig preferred sizes produces exact output") {
        val smallConfig = WriterConfig.withPreferredBufSize(1024)
        val largeConfig = WriterConfig.withPreferredBufSize(512 * 1024)

        val defaultFirst = codec.encode(mediumSample)
        val smallArray   = codec.encode(smallSample, smallConfig)
        val largeString  = codec.encodeToString(mediumSample, largeConfig)
        val largeDirect  = java.nio.ByteBuffer.allocateDirect(smallExpected.length)
        codec.encode(smallSample, largeDirect, largeConfig)
        val largeDirectBytes = new Array[Byte](largeDirect.position())
        largeDirect.position(0).get(largeDirectBytes)
        val defaultString = codec.encodeToString(mediumSample)
        val smallStream   = new java.io.ByteArrayOutputStream()
        codec.encode(smallSample, smallStream, smallConfig)
        val defaultAfterLarge = codec.encode(smallSample)

        assertTrue(
          java.util.Arrays.equals(defaultFirst, mediumExpected),
          java.util.Arrays.equals(smallArray, smallExpected),
          largeString == mediumJson,
          java.util.Arrays.equals(largeDirectBytes, smallExpected),
          defaultString == mediumJson,
          java.util.Arrays.equals(smallStream.toByteArray, smallExpected),
          java.util.Arrays.equals(defaultAfterLarge, smallExpected)
        )
      }
    ),
    suite("Array range and ByteSource decoding")(
      test("decode uses only the requested byte range") {
        val json   = codec.encode(sample)
        val prefix = "junk-prefix".getBytes(UTF_8)
        val suffix = "junk-suffix".getBytes(UTF_8)
        val all    = prefix ++ json ++ suffix
        val from   = prefix.length
        val to     = from + json.length
        assertTrue(
          codec.decode(all, from, to) == Right(sample)
        )
      },
      test("decodeFrom decodes the ByteSource range and ignores surrounding bytes") {
        val json   = codec.encode(sample)
        val prefix = "junk-prefix".getBytes(UTF_8)
        val suffix = "junk-suffix".getBytes(UTF_8)
        val all    = prefix ++ json ++ suffix
        val from   = prefix.length
        val to     = from + json.length
        val source = ByteSource(all, from, to)
        assertTrue(
          source.unsafeArray eq all,
          source.position == from,
          source.limit == to,
          codec.decodeFrom(source) == Right(sample)
        )
      },
      test("decode range reports truncated and extended inputs") {
        val json = codec.encode(smallSample)
        assertTrue(
          codec.decode(json, 0, json.length - 1).isLeft,
          codec.decode(json ++ Array[Byte](' '.toByte), 0, json.length + 1).isRight,
          codec.decode(json ++ Array[Byte]('x'.toByte), 0, json.length + 1).isLeft
        )
      },
      test("decodeFrom decodes JSON split across bounded chunk regions") {
        val json   = codec.encode(sample)
        val chunks = json.grouped(1).map(Chunk.fromArray).toList
        val source = ByteSource.fromChunks(chunks.iterator)
        assertTrue(
          source.isLast == false,
          codec.decodeFrom(source) == Right(sample)
        )
      },
      test("decodeFrom on multiple regions accepts trailing whitespace and rejects trailing data") {
        val json             = codec.encode(sample)
        val whitespaceChunks = (json ++ " \n\t".getBytes(UTF_8)).grouped(1).map(Chunk.fromArray).toList
        val garbageChunks    = (json ++ "trailing".getBytes(UTF_8)).grouped(1).map(Chunk.fromArray).toList
        val whitespaceSource = ByteSource.fromChunks(whitespaceChunks.iterator)
        val garbageSource    = ByteSource.fromChunks(garbageChunks.iterator)
        assertTrue(
          whitespaceSource.isLast == false,
          garbageSource.isLast == false,
          codec.decodeFrom(whitespaceSource) == Right(sample),
          codec.decodeFrom(garbageSource).isLeft
        )
      },
      test("decode range rejects invalid ranges for default and explicit configs") {
        val json = codec.encode(smallSample)
        assertTrue(
          codec.decode(json, -1, json.length).isLeft,
          codec.decode(json, 0, json.length + 1).isLeft,
          codec.decode(json, json.length, 0).isLeft,
          codec.decode(json, -1, json.length, ReaderConfig).isLeft
        )
      }
    ),
    suite("JsonFormat through Schema")(
      test("Schema.encode and Schema.decode use the same JSON bytes") {
        val expected = codec.encode(smallSample)
        val encoded  = Payload.schema.encode(JsonFormat)(smallSample)
        assertTrue(
          java.util.Arrays.equals(encoded, expected),
          Payload.schema.decode(JsonFormat)(encoded) == Right(smallSample)
        )
      }
    )
  )
}
