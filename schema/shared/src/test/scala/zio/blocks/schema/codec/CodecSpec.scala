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

package zio.blocks.schema.codec

import zio.blocks.bytes.{ByteSink, ByteSource}
import zio.blocks.chunk.Chunk
import zio.blocks.schema._
import zio.blocks.schema.json.JsonFormat
import zio.test._
import scala.util.Try

import java.nio.charset.StandardCharsets.UTF_8

object CodecSpec extends SchemaBaseSpec {

  def spec: Spec[TestEnvironment, Any] = suite("CodecSpec")(
    suite("ByteSink")(
      test("starts with the requested capacity and grows by doubling") {
        val sink: ByteSink.Growing = ByteSink.growing(4)
        val buf                    = sink.array
        sink.write(Array[Byte](1, 2, 3), 0, 3)
        sink.ensureWritable(1)
        val pos1       = sink.position
        val limit1     = sink.limit
        val sameArray1 = sink.array eq buf
        val bytes1     = sink.toArray.toSeq
        val first      = assertTrue(
          pos1 == 3,
          limit1 == 4,
          sameArray1,
          bytes1 == Seq[Byte](1, 2, 3)
        )
        sink.ensureWritable(2)
        val limit2 = sink.limit
        val len2   = sink.array.length
        val bytes2 = sink.toArray.toSeq
        first && assertTrue(limit2 == 8, len2 == 8, bytes2 == Seq[Byte](1, 2, 3))
      },
      test("writes ranges and commits absolute positions") {
        val sink = ByteSink.growing(0)
        sink.write(Array[Byte](9, 1, 2, 3, 9), 1, 3)
        val end = sink.position
        sink.commit(end)
        sink.write(Array[Byte](4), 0, 1)
        val limitAtLeast4 = sink.limit >= 4
        val posAfter      = sink.position
        val bytesAfter    = sink.toArray.toSeq
        val written       = assertTrue(
          limitAtLeast4,
          posAfter == 4,
          bytesAfter == Seq[Byte](1, 2, 3, 4)
        )
        written && {
          sink.reset()
          val posReset   = sink.position
          val emptyReset = sink.toArray.isEmpty
          sink.write(Array[Byte](7), 0, 0)
          val posZero = sink.position
          assertTrue(posReset == 0, emptyReset, posZero == 0)
        }
      },
      test("rejects invalid ranges and non-monotonic commits") {
        val sink = ByteSink.growing(2)
        sink.write(Array[Byte](1, 2), 0, 2)
        assertTrue(
          Try(ByteSink.growing(-1)).isFailure,
          Try(sink.ensureWritable(-1)).isFailure,
          Try(sink.write(Array[Byte](1), -1, 1)).isFailure,
          Try(sink.write(Array[Byte](1), 0, 2)).isFailure,
          Try(sink.commit(-1)).isFailure,
          Try(sink.commit(1)).isFailure,
          Try(sink.commit(3)).isFailure
        )
      },
      test("is extensible and the default write commits through the trait") {
        final class FixedSink(capacity: Int) extends ByteSink {
          private val buf                         = new Array[Byte](capacity)
          private var pos                         = 0
          def array: Array[Byte]                  = buf
          def position: Int                       = pos
          def limit: Int                          = capacity
          def commit(absolutePosition: Int): Unit = {
            if (absolutePosition < pos || absolutePosition > capacity) {
              throw new IndexOutOfBoundsException("commit " + absolutePosition)
            }
            pos = absolutePosition
          }
          def ensureWritable(minimum: Int): Unit =
            if (pos.toLong + minimum.toLong > capacity) {
              throw new IndexOutOfBoundsException("capacity " + capacity)
            }
        }
        val sink = new FixedSink(4)
        sink.write(Array[Byte](1, 2, 3), 0, 3)
        val pos = sink.position
        assertTrue(pos == 3, sink.array.take(3).toSeq == Seq[Byte](1, 2, 3))
      }
    ),
    suite("ByteSource")(
      test("validates its range") {
        val bytes  = Array[Byte](1, 2, 3)
        val source = ByteSource(bytes, 1, 3)
        assertTrue(
          Try(ByteSource(bytes, -1, 2)).isFailure,
          Try(ByteSource(bytes, 0, 4)).isFailure,
          Try(ByteSource(bytes, 2, 1)).isFailure,
          source.unsafeArray eq bytes,
          source.position == 1,
          source.limit == 3
        )
      }
    ),
    suite("Encoder and Decoder defaults")(
      test("encoder writes to sink and chunk through encode") {
        val encoder: Encoder[String] = new Encoder[String] {
          def encode(value: String): Array[Byte] = value.getBytes(UTF_8)
        }
        val sink = ByteSink.growing(2)
        sink.write(Array[Byte]('x'.toByte), 0, 1)
        encoder.encodeTo("abc", sink)
        val sinkBytes = sink.toArray
        assertTrue(
          new String(sinkBytes, UTF_8) == "xabc",
          encoder.encodeToChunk("abc") == Chunk.fromArray("abc".getBytes(UTF_8))
        )
      },
      test("decoder copies a range by default and reads a source") {
        val decoder: Decoder[Array[Byte]] = new Decoder[Array[Byte]] {
          def decode(input: Array[Byte]): Either[SchemaError, Array[Byte]] = Right(input)
        }
        val input      = Array[Byte](1, 2, 3, 4)
        val range      = decoder.decode(input, 1, 3)
        val rangeBytes = range.toOption.get
        val from       = decoder.decodeFrom(ByteSource(input, 1, 3))
        val fromBytes  = from.toOption.get
        assertTrue(
          rangeBytes.toSeq == Seq[Byte](2, 3),
          rangeBytes ne input,
          fromBytes.toSeq == Seq[Byte](2, 3),
          input.toSeq == Seq[Byte](1, 2, 3, 4)
        )
      },
      test("decoder rejects invalid ranges without padding") {
        val decoder: Decoder[Array[Byte]] = new Decoder[Array[Byte]] {
          def decode(input: Array[Byte]): Either[SchemaError, Array[Byte]] = Right(input)
        }
        val input = Array[Byte](1, 2, 3)
        assertTrue(
          decoder.decode(input, -1, 2).isLeft,
          decoder.decode(input, 0, 4).isLeft,
          decoder.decode(input, 2, 1).isLeft,
          decoder.decode(input, 0, 3).toOption.exists(_.toSeq == Seq[Byte](1, 2, 3))
        )
      },
      test("decoder materializes a multi-region source and consumes it by default") {
        val decoder: Decoder[Array[Byte]] = new Decoder[Array[Byte]] {
          def decode(input: Array[Byte]): Either[SchemaError, Array[Byte]] =
            Right(java.util.Arrays.copyOf(input, input.length))
        }
        val source = ByteSource.fromChunks(
          Iterator(Chunk.fromArray(Array[Byte](1, 2)), Chunk.empty, Chunk.fromArray(Array[Byte](3)))
        )
        val result = decoder.decodeFrom(source)
        assertTrue(
          result.exists(_.toSeq == Seq[Byte](1, 2, 3)),
          source.position == source.limit,
          source.isLast
        )
      },
      test("decoder rejects invalid ranges before calling an overridden decodeSlice") {
        var called                 = false
        val decoder: Decoder[Unit] = new Decoder[Unit] {
          def decode(input: Array[Byte]): Either[SchemaError, Unit] = Left(SchemaError.expectationMismatch(Nil, "no"))

          protected override def decodeSlice(input: Array[Byte], from: Int, to: Int): Either[SchemaError, Unit] = {
            called = true
            Right(())
          }
        }
        val input = Array[Byte](1, 2, 3)
        assertTrue(
          decoder.decode(input, -1, 2).isLeft,
          decoder.decode(input, 0, 4).isLeft,
          decoder.decode(input, 2, 1).isLeft,
          decoder.decode(null, 0, 0).isLeft,
          !called
        )
      },
      test("decoder source delegates to an overridden range decoder without copying") {
        var seen: Array[Byte]      = null
        var seenFrom               = -1
        var seenTo                 = -1
        val decoder: Decoder[Unit] = new Decoder[Unit] {
          def decode(input: Array[Byte]): Either[SchemaError, Unit] = Left(SchemaError.expectationMismatch(Nil, "no"))

          protected override def decodeSlice(input: Array[Byte], from: Int, to: Int): Either[SchemaError, Unit] = {
            seen = input
            seenFrom = from
            seenTo = to
            Right(())
          }
        }
        val input  = Array[Byte](1, 2, 3)
        val result = decoder.decodeFrom(ByteSource(input, 0, 2))
        val same   = seen eq input
        assertTrue(
          result == Right(()),
          same,
          seenFrom == 0,
          seenTo == 2
        )
      }
    ),
    suite("Format and Schema codec methods")(
      test("encodes and decodes through JsonFormat with a cached instance") {
        val bytes  = Schema[Int].encode(JsonFormat)(42)
        val first  = Schema[Int].getInstance(JsonFormat)
        val second = Schema[Int].getInstance(JsonFormat)
        assertTrue(
          JsonFormat.mimeType == "application/json",
          new String(bytes, UTF_8) == "42",
          Schema[Int].decode(JsonFormat)(bytes) == Right(42),
          first eq second
        )
      },
      test("Schema decodeRange and decodeFrom use the format codec") {
        val bytes  = Schema[Int].encode(JsonFormat)(42)
        val framed = Array[Byte](' '.toByte, ' '.toByte) ++ bytes ++ Array[Byte](' '.toByte)
        val from   = 2
        val to     = from + bytes.length
        assertTrue(
          Schema[Int].decodeRange(JsonFormat)(framed, from, to) == Right(42),
          Schema[Int].decodeFrom(JsonFormat)(ByteSource(framed, from, to)) == Right(42)
        )
      }
    )
  )
}
