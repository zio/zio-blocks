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

import org.apache.avro.{Schema => AvroSchema}
import org.apache.avro.io.{BinaryDecoder, BinaryEncoder, DirectBinaryEncoder}
import zio.blocks.bytes.{ByteSink, ByteSource}
import zio.blocks.chunk.Chunk
import zio.blocks.schema._
import zio.test._

import java.io.ByteArrayInputStream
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

  private def referenceEncode[A](avroCodec: AvroCodec[A], value: A): Array[Byte] = {
    val out = new java.io.ByteArrayOutputStream
    avroCodec.encode(value, out)
    out.toByteArray
  }

  private def failsWithTrailing[A](result: Either[SchemaError, A]): Boolean =
    result.isLeft && result.left.toOption.exists(_.getMessage == "Trailing bytes after the Avro value at: .")

  def spec: Spec[TestEnvironment, Any] = suite("AvroCodecByteBufferDecodingSpec")(
    suite("sliced heap ByteBuffer")(
      test("encodes into a reusable sink and decodes segmented chunks") {
        val sink = ByteSink.growing(4)
        codec.encodeTo(payload, sink)
        val bytes          = sink.toArray
        val chunks         = bytes.grouped(1).map(Chunk.fromArray).toList
        val withTrailing   = bytes ++ Array[Byte](1, 2, 3)
        val trailingChunks = withTrailing.grouped(1).map(Chunk.fromArray).toList
        assertTrue(
          Arrays.equals(bytes, encoded),
          codec.decodeFrom(ByteSource(bytes)) == Right(payload),
          codec.decodeFrom(ByteSource.fromChunks(chunks.iterator)) == Right(payload),
          failsWithTrailing(codec.decodeFrom(ByteSource(withTrailing))),
          failsWithTrailing(codec.decodeFrom(ByteSource.fromChunks(trailingChunks.iterator)))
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
    ),
    suite("exact-message decoding")(
      test("rejects trailing bytes for arrays, ranges and ByteBuffers") {
        val withTrailing = encoded ++ Array[Byte](1, 2, 3)
        val heap         = ByteBuffer.wrap(withTrailing)
        val direct       = ByteBuffer.allocateDirect(withTrailing.length)
        direct.put(withTrailing)
        direct.flip()
        val readOnly = ByteBuffer.wrap(withTrailing).asReadOnlyBuffer()
        assertTrue(
          failsWithTrailing(codec.decode(withTrailing)),
          failsWithTrailing(codec.decode(withTrailing, 0, withTrailing.length)),
          codec.decode(padded, from, to) == Right(payload),
          failsWithTrailing(codec.decode(padded, from, to + 1)),
          failsWithTrailing(codec.decode(heap)),
          failsWithTrailing(codec.decode(direct)),
          failsWithTrailing(codec.decode(readOnly)),
          heap.position() == 0,
          direct.position() == withTrailing.length,
          readOnly.position() == withTrailing.length
        )
      },
      test("rejects trailing bytes for zero-byte values without rejecting empty input") {
        val unitCodec = Schema[Unit].derive(AvroFormat)
        assertTrue(
          unitCodec.decode(Array.emptyByteArray) == Right(()),
          failsWithTrailing(unitCodec.decode(Array[Byte](0)))
        )
      },
      test("decodeFrom requires exact input for single-region and multi-region sources") {
        val singleExact              = ByteSource(encoded)
        val singleTrailing           = ByteSource(encoded ++ Array[Byte](1))
        val exactChunks              = encoded.grouped(1).map(Chunk.fromArray).toList
        val trailingChunks           = (encoded ++ Array[Byte](1)).grouped(1).map(Chunk.fromArray).toList
        val sameRegionTrailingSource = ByteSource.fromChunks(
          Iterator(
            Chunk.fromArray(encoded ++ Array[Byte](1, 2)),
            Chunk.empty,
            Chunk.fromArray(Array[Byte](3))
          )
        )
        assertTrue(
          codec.decodeFrom(singleExact) == Right(payload),
          singleExact.position == 0,
          failsWithTrailing(codec.decodeFrom(singleTrailing)),
          codec.decodeFrom(ByteSource.fromChunks(exactChunks.iterator)) == Right(payload),
          failsWithTrailing(codec.decodeFrom(ByteSource.fromChunks(trailingChunks.iterator))),
          sameRegionTrailingSource.isLast == false,
          failsWithTrailing(codec.decodeFrom(sameRegionTrailingSource))
        )
      },
      test("decode(InputStream) keeps streaming semantics and leaves trailing bytes unread") {
        val second      = Payload(67890, "second-record")
        val secondBytes = codec.encode(second)
        val trailing    = Array[Byte](9, 8, 7)
        val input       = new ByteArrayInputStream(encoded ++ secondBytes ++ trailing)
        val firstValue  = codec.decode(input)
        val afterFirst  = input.available()
        val secondValue = codec.decode(input)
        assertTrue(
          firstValue == Right(payload),
          afterFirst == secondBytes.length + trailing.length,
          secondValue == Right(second),
          input.available() == trailing.length
        )
      }
    ),
    suite("encode buffer reuse")(
      test("repeated encode returns equal independent arrays across sizes") {
        val larger        = Payload(987654321, "l" * 4096)
        val smaller       = Payload(-7, "s")
        val first         = codec.encode(payload)
        val second        = codec.encode(payload)
        val originalFirst = first.clone()
        first(0) = (first(0) ^ 0x01).toByte
        val third      = codec.encode(payload)
        val largeBytes = codec.encode(larger)
        val smallBytes = codec.encode(smaller)
        assertTrue(
          !(first eq second),
          Arrays.equals(originalFirst, encoded),
          Arrays.equals(second, encoded),
          Arrays.equals(third, encoded),
          Arrays.equals(largeBytes, referenceEncode(codec, larger)),
          Arrays.equals(smallBytes, referenceEncode(codec, smaller)),
          codec.decode(largeBytes) == Right(larger),
          codec.decode(smallBytes) == Right(smaller)
        )
      },
      test("encode throws after partial write and resets the buffer for the next encode") {
        val failingCodec = new AvroCodec[String] {
          val avroSchema: AvroSchema = AvroCodec.stringCodec.avroSchema

          def decodeValue(decoder: BinaryDecoder): String = decoder.readString()

          def encodeValue(value: String, encoder: BinaryEncoder): Unit = {
            encoder.writeString("stale-prefix-" + ("x" * 128) + value)
            encoder.flush()
            throw new IllegalStateException("encode failed")
          }
        }
        var failureMessage: String = null
        try {
          failingCodec.encode("boom")
          ()
        } catch {
          case e: IllegalStateException => failureMessage = e.getMessage
        }
        val next     = AvroCodec.stringCodec.encode("after-failure")
        val expected = referenceEncode(AvroCodec.stringCodec, "after-failure")
        assertTrue(
          failureMessage == "encode failed",
          Arrays.equals(next, expected),
          AvroCodec.stringCodec.decode(next) == Right("after-failure")
        )
      },
      test("reentrant encode uses a fresh stream and preserves both results") {
        val nestedValue              = "nested-value"
        var nestedBytes: Array[Byte] = null
        val outerCodec               = new AvroCodec[String] {
          val avroSchema: AvroSchema = AvroCodec.stringCodec.avroSchema

          def decodeValue(decoder: BinaryDecoder): String = decoder.readString()

          def encodeValue(value: String, encoder: BinaryEncoder): Unit = {
            encoder.writeInt(value.length)
            nestedBytes = AvroCodec.stringCodec.encode(nestedValue)
            encoder.writeString(value)
          }
        }
        val outerValue       = "outer-value"
        val outerBytes       = outerCodec.encode(outerValue)
        val firstNestedBytes = nestedBytes
        val expectedNested   = referenceEncode(AvroCodec.stringCodec, nestedValue)
        val expectedOut      = new java.io.ByteArrayOutputStream
        val expectedEncoder  = new DirectBinaryEncoder(expectedOut) {}
        expectedEncoder.writeInt(outerValue.length)
        expectedEncoder.writeString(outerValue)
        expectedEncoder.flush()
        val expectedOuter    = expectedOut.toByteArray
        val secondOuterBytes = outerCodec.encode(outerValue)
        assertTrue(
          Arrays.equals(firstNestedBytes, expectedNested),
          Arrays.equals(nestedBytes, expectedNested),
          AvroCodec.stringCodec.decode(firstNestedBytes) == Right(nestedValue),
          Arrays.equals(outerBytes, expectedOuter),
          Arrays.equals(secondOuterBytes, expectedOuter),
          !(outerBytes eq firstNestedBytes)
        )
      },
      test("encode drops oversized pooled buffers and keeps exact small encodings") {
        val large      = "a" * (128 * 1024 + 64)
        val largeBytes = AvroCodec.stringCodec.encode(large)
        val small      = "small"
        val smallBytes = AvroCodec.stringCodec.encode(small)
        assertTrue(
          largeBytes.length > 128 * 1024,
          Arrays.equals(largeBytes, referenceEncode(AvroCodec.stringCodec, large)),
          Arrays.equals(smallBytes, referenceEncode(AvroCodec.stringCodec, small)),
          AvroCodec.stringCodec.decode(largeBytes) == Right(large),
          AvroCodec.stringCodec.decode(smallBytes) == Right(small)
        )
      }
    )
  )
}
