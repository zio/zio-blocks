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

package zio.blocks.bytes

import zio.blocks.chunk.Chunk
import zio.test._
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import java.nio.BufferOverflowException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Arrays
import scala.util.Try

object BytesSpec extends ZIOSpecDefault {

  private final class TrackingInputStream(data: Array[Byte], maxPerRead: Int) extends InputStream {
    private var index = 0
    var closed        = false

    override def read(): Int =
      if (index >= data.length) -1
      else {
        val value = data(index) & 0xff
        index += 1
        value
      }

    override def read(dest: Array[Byte], offset: Int, length: Int): Int =
      if (length == 0) 0
      else if (index >= data.length) -1
      else {
        val count = math.min(length, math.min(maxPerRead, data.length - index))
        var i     = 0
        while (i < count) {
          dest(offset + i) = data(index + i)
          i += 1
        }
        index += count
        count
      }

    override def close(): Unit = closed = true
  }

  private final class ZeroThenNormalInputStream(data: Array[Byte]) extends InputStream {
    private var index     = 0
    private var bulkCalls = 0
    var singleReads       = 0
    var closed            = false

    override def read(): Int =
      if (index >= data.length) -1
      else {
        val value = data(index) & 0xff
        index += 1
        singleReads += 1
        value
      }

    override def read(dest: Array[Byte], offset: Int, length: Int): Int =
      if (length == 0) 0
      else {
        bulkCalls += 1
        if (bulkCalls == 1) 0
        else if (index >= data.length) -1
        else {
          val count = math.min(length, data.length - index)
          var i     = 0
          while (i < count) {
            dest(offset + i) = data(index + i)
            i += 1
          }
          index += count
          count
        }
      }

    override def close(): Unit = closed = true
  }

  private final class TrackingOutputStream extends ByteArrayOutputStream {
    var closed                 = false
    override def close(): Unit = closed = true
    def snapshot: Array[Byte]  = toByteArray
  }

  private final class ZeroThenEofInputStream extends InputStream {
    var bulkCalls = 0

    override def read(): Int = -1

    override def read(dest: Array[Byte], offset: Int, length: Int): Int = {
      bulkCalls += 1
      if (bulkCalls == 1) 0 else -1
    }
  }

  private final class RotatingSink(regionSize: Int) extends ByteSink {
    private var buf       = new Array[Byte](regionSize)
    private var pos       = 0
    private var lim       = regionSize
    private var committed = Array.emptyByteArray
    private var rotations = 0

    def array: Array[Byte] = buf
    def position: Int      = pos
    def limit: Int         = lim

    def commit(absolutePosition: Int): Unit = {
      if (absolutePosition < pos || absolutePosition > lim)
        throw new IndexOutOfBoundsException("commit " + absolutePosition)
      pos = absolutePosition
    }

    def ensureWritable(minimum: Int): Unit = {
      if (minimum < 0) throw new IllegalArgumentException("minimum " + minimum)
      if (pos.toLong + minimum.toLong > lim.toLong) {
        committed = committed ++ java.util.Arrays.copyOf(buf, pos)
        val capacity = math.max(regionSize, minimum)
        buf = new Array[Byte](capacity)
        lim = capacity
        pos = 0
        rotations += 1
      }
    }

    def rotationCount: Int  = rotations
    def result: Array[Byte] = committed ++ java.util.Arrays.copyOf(buf, pos)
  }

  private def fails(body: => Any): Boolean = Try(body).isFailure

  private def throwsBufferOverflow(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[BufferOverflowException])

  private def throwsIndexOutOfBounds(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[IndexOutOfBoundsException])

  private def throwsNullPointer(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[NullPointerException])

  def spec = suite("BytesSpec")(
    suite("ByteSource")(
      test("reads a bounded array slice and rejects invalid bounds") {
        val data   = Array[Byte](99, 1, 2, 3, 98)
        val source = ByteSource(data, 1, 4)
        val shared = source.unsafeArray eq data
        val start  = source.position
        val end    = source.limit
        val last   = source.isLast
        val all    = source.readAll()
        assertTrue(
          shared,
          start == 1,
          end == 4,
          last,
          Arrays.equals(all, Array[Byte](1, 2, 3)),
          fails(ByteSource(data, -1, 2)),
          fails(ByteSource(data, 0, data.length + 1)),
          fails(ByteSource(data, 3, 2))
        )
      },
      test("reads across multiple regions and stops at end of input") {
        val source = ByteSource.fromChunks(
          Iterator(
            Chunk.fromArray(Array[Byte](1, 2)),
            Chunk.empty,
            Chunk.fromArray(Array[Byte](3, 4, 5))
          )
        )
        val dest   = new Array[Byte](4)
        val first  = source.read(dest, 0, 4)
        val second = source.read(dest, 0, 4)
        val end    = source.read(dest, 0, 1)
        assertTrue(
          first == 4,
          second == 1,
          end == -1,
          source.isLast,
          source.position == source.limit,
          Arrays.equals(dest, Array[Byte](5, 2, 3, 4))
        )
      },
      test("reports short reads and end of input") {
        val source      = ByteSource(Array[Byte](1, 2, 3))
        val emptyBuffer = new Array[Byte](2)
        val single      = new Array[Byte](1)
        val destination = new Array[Byte](4)
        val zero        = source.read(emptyBuffer, 0, 0)
        val first       = source.read(single, 0, 1)
        val second      = source.read(destination, 1, 3)
        val end         = source.read(destination, 0, 4)
        assertTrue(
          zero == 0,
          first == 1,
          single(0) == 1,
          second == 2,
          destination(1) == 2,
          destination(2) == 3,
          end == -1,
          fails(source.read(destination, -1, 1)),
          fails(source.read(destination, 0, destination.length + 1)),
          fails(source.read(destination, 0, -1))
        )
      },
      test("returns no bytes for empty sources") {
        val emptyArray  = ByteSource(Array.emptyByteArray)
        val emptyChunk  = ByteSource.fromChunk(Chunk.empty)
        val emptyChunks = ByteSource.fromChunks(Iterator.empty[Chunk[Byte]])
        assertTrue(
          emptyArray.readAll().isEmpty,
          emptyArray.read(new Array[Byte](1), 0, 1) == -1,
          emptyChunk.readAll().isEmpty,
          emptyChunk.read(new Array[Byte](1), 0, 1) == -1,
          emptyChunks.readAll().isEmpty,
          emptyChunks.read(new Array[Byte](1), 0, 1) == -1
        )
      },
      test("exposes a contiguous chunk and its slice without copying") {
        val bytes       = Array[Byte](10, 20, 30, 40)
        val chunk       = Chunk.fromArray(bytes)
        val source      = ByteSource.fromChunk(chunk)
        val slice       = ByteSource.fromChunk(chunk.slice(1, 3))
        val shared      = source.unsafeArray eq bytes
        val start       = source.position
        val end         = source.limit
        val all         = source.readAll()
        val sliceShared = slice.unsafeArray eq bytes
        val sliceStart  = slice.position
        val sliceEnd    = slice.limit
        val sliceAll    = slice.readAll()
        assertTrue(
          shared,
          start == 0,
          end == 4,
          Arrays.equals(all, bytes),
          sliceShared,
          sliceStart == 1,
          sliceEnd == 3,
          Arrays.equals(sliceAll, Array[Byte](20, 30))
        )
      },
      test("consumes bytes within the current region") {
        val data   = Array[Byte](9, 1, 2, 3)
        val source = ByteSource(data, 1, 4)
        source.consume(3)
        val position  = source.position
        val rest      = source.readAll()
        val exhausted = {
          val next = ByteSource(data, 1, 4)
          next.consume(4)
          next.advance()
        }
        assertTrue(
          position == 3,
          Arrays.equals(rest, Array[Byte](3)),
          fails(ByteSource(data, 1, 4).consume(0)),
          fails(ByteSource(data, 1, 4).consume(5)),
          fails(ByteSource(data, 1, 4).advance()),
          !exhausted
        )
      },
      test("iterates segmented chunks and advances regions") {
        val firstBytes  = Array[Byte](1, 2)
        val secondBytes = Array[Byte](3, 4, 5)
        val source      = ByteSource.fromChunks(
          Iterator(Chunk.fromArray(firstBytes), Chunk.fromArray(secondBytes))
        )
        val firstArray = source.unsafeArray
        val firstStart = source.position
        val firstEnd   = source.limit
        val firstLast  = source.isLast
        source.consume(firstEnd)
        val advanced    = source.advance()
        val secondArray = source.unsafeArray
        val secondStart = source.position
        val secondEnd   = source.limit
        val rest        = source.readAll()
        val exhausted   = source.advance()
        val finalLast   = source.isLast
        val endRead     = source.read(new Array[Byte](1), 0, 1)
        assertTrue(
          firstArray eq firstBytes,
          firstStart == 0,
          firstEnd == 2,
          !firstLast,
          advanced,
          secondArray eq secondBytes,
          secondStart == 0,
          secondEnd == 3,
          Arrays.equals(rest, secondBytes),
          !exhausted,
          finalLast,
          endRead == -1
        )
      },
      test("reads from a stream without closing the borrowed input") {
        val data   = Array[Byte](5, 6, 7, 8, 9)
        val input  = new TrackingInputStream(data, 2)
        val source = ByteSource.fromInputStream(input, 3)
        val stream = source.asInputStream
        val output = new ByteArrayOutputStream()
        var value  = stream.read()
        while (value != -1) {
          output.write(value)
          value = stream.read()
        }
        stream.close()
        val all = ByteSource.fromInputStream(new TrackingInputStream(data, 1), 4).readAll()
        assertTrue(
          Arrays.equals(output.toByteArray, data),
          Arrays.equals(all, data),
          !input.closed,
          fails(ByteSource.fromInputStream(new ByteArrayInputStream(data), 0)),
          fails(ByteSource.fromInputStream(new ByteArrayInputStream(data), -1))
        )
      },
      test("reads an input stream view promptly from the current region") {
        val first        = Chunk.fromArray(Array[Byte](1, 2, 3))
        val second       = Chunk.fromArray(Array[Byte](4, 5, 6))
        var secondPulled = false
        val chunks       = new Iterator[Chunk[Byte]] {
          private var index       = 0
          def hasNext: Boolean    = index < 2
          def next(): Chunk[Byte] = {
            val chunk =
              if (index == 0) first
              else {
                secondPulled = true
                second
              }
            index += 1
            chunk
          }
        }
        val source            = ByteSource.fromChunks(chunks)
        val stream            = source.asInputStream
        val dest              = new Array[Byte](10)
        val firstRead         = stream.read(dest, 0, 10)
        val pulledAfterFirst  = secondPulled
        val secondRead        = stream.read(dest, 3, 7)
        val pulledAfterSecond = secondPulled
        val endRead           = stream.read(dest, 6, 4)
        assertTrue(
          firstRead == 3,
          !pulledAfterFirst,
          secondRead == 3,
          pulledAfterSecond,
          endRead == -1,
          Arrays.equals(dest, Array[Byte](1, 2, 3, 4, 5, 6, 0, 0, 0, 0))
        )
      },
      test("stream view reads unsigned bytes and validates arguments") {
        val source  = ByteSource(Array[Byte](-1, 0x80.toByte, 0))
        val stream  = source.asInputStream
        val dest    = new Array[Byte](4)
        val zero    = stream.read(dest, 0, 0)
        val first   = stream.read()
        val second  = stream.read()
        val third   = stream.read()
        val end     = stream.read(dest, 0, 4)
        val endZero = stream.read(dest, 0, 0)
        assertTrue(
          zero == 0,
          first == 255,
          second == 128,
          third == 0,
          end == -1,
          endZero == 0,
          fails(stream.read(dest, -1, 1)),
          fails(stream.read(dest, 0, dest.length + 1)),
          fails(stream.read(dest, 0, -1)),
          fails(stream.read(null, 0, 1))
        )
      },
      test("stream views share the source position and closing is a no-op") {
        val source = ByteSource(Array[Byte](1, 2, 3))
        val first  = source.asInputStream
        val second = source.asInputStream
        val a      = first.read()
        val b      = second.read()
        first.close()
        val c = first.read()
        val d = second.read()
        assertTrue(a == 1, b == 2, c == 3, d == -1)
      },
      test("fromInputStream uses a single-byte read after a zero-length bulk read") {
        val data   = Array[Byte](1, 2, 3, 4, 5)
        val input  = new ZeroThenNormalInputStream(data)
        val source = ByteSource.fromInputStream(input, 4)
        val all    = source.readAll()
        assertTrue(
          Arrays.equals(all, data),
          input.singleReads > 0,
          !input.closed
        )
      },
      test("handles exhausted windows, empty streams, invalid arguments, and null chunks") {
        val left       = Array.tabulate[Byte](5000)(i => (i % 251).toByte)
        val right      = Array.tabulate[Byte](4000)(i => ((i + 7) % 251).toByte)
        val concat     = Chunk.fromArray(left) ++ Chunk.fromArray(right)
        val source     = ByteSource.fromChunk(concat)
        val all        = source.readAll()
        val afterEnd   = source.advance()
        val empty      = ByteSource(Array.emptyByteArray).asInputStream
        val emptyRead  = empty.read()
        val available0 = empty.available()
        val eofInput   = new ZeroThenEofInputStream
        val eofSource  = ByteSource.fromInputStream(eofInput, 4)
        val eofBytes   = eofSource.readAll()
        val chunks     = List(5, 5, 1, 5).map(n => Chunk.fromArray(Array.fill[Byte](n)(n.toByte)))
        val chunkBytes = ByteSource.fromChunks(chunks.iterator).readAll()
        assertTrue(
          Arrays.equals(all, left ++ right),
          !afterEnd,
          emptyRead == -1,
          available0 == 0,
          eofBytes.isEmpty,
          !eofSource.advance(),
          eofInput.bulkCalls == 1,
          fails(ByteSource.fromChunks(Iterator(null.asInstanceOf[Chunk[Byte]])).readAll()),
          Arrays.equals(chunkBytes, chunks.flatMap(_.toSeq).toArray),
          fails(ByteSource(null: Array[Byte])),
          fails(ByteSource(null: Array[Byte], 0, 0)),
          fails(ByteSource.fromChunk(null)),
          fails(ByteSource.fromChunks(null)),
          fails(ByteSource.fromInputStream(null)),
          fails(ByteSource(Array[Byte](1)).read(null, 0, 1))
        )
      },
      test("reads concatenated chunks across windows and singleton chunks") {
        val left      = Array.tabulate[Byte](5000)(i => (i % 251).toByte)
        val right     = Array.tabulate[Byte](4000)(i => ((i + 7) % 251).toByte)
        val concat    = Chunk.fromArray(left) ++ Chunk.fromArray(right)
        val expected  = left ++ right
        val whole     = ByteSource.fromChunk(concat).readAll()
        val segmented = ByteSource
          .fromChunks(Iterator(Chunk.empty[Byte], concat, Chunk.empty[Byte]))
          .readAll()
        val bounded = ByteSource
          .fromChunks(
            Iterator(Chunk.empty[Byte], Chunk.single(7.toByte), Chunk.empty[Byte], Chunk.fromArray(Array[Byte](8, 9)))
          )
          .readAll()
        val singleChunk = ByteSource.fromChunk(Chunk.single(7.toByte)).readAll()
        assertTrue(
          Arrays.equals(whole, expected),
          Arrays.equals(segmented, expected),
          Arrays.equals(bounded, Array[Byte](7, 8, 9)),
          Arrays.equals(singleChunk, Array[Byte](7))
        )
      }
    ),
    suite("ByteSink")(
      test("grows a reusable sink and keeps snapshots independent") {
        val sink = ByteSink.growing(2)
        sink.writeByte(1)
        sink.writeByte(2)
        val first = sink.toArray
        sink.writeByte(3)
        val second = sink.toArray
        sink.reset()
        val empty = sink.toArray
        sink.writeUtf8("ok")
        val afterReset = sink.toArray
        assertTrue(
          Arrays.equals(first, Array[Byte](1, 2)),
          Arrays.equals(second, Array[Byte](1, 2, 3)),
          empty.isEmpty,
          Arrays.equals(afterReset, "ok".getBytes(UTF_8))
        )
      },
      test("writes through the backing array and commits absolute positions") {
        val sink = ByteSink.growing(0)
        sink.ensureWritable(3)
        val buffer   = sink.array
        val start    = sink.position
        val capacity = sink.limit
        buffer(start) = 7
        buffer(start + 1) = 8
        sink.commit(start + 2)
        val committed = sink.toArray
        sink.write(Array[Byte](9, 10, 11), 1, 2)
        val afterWrite  = sink.toArray
        val endPosition = sink.position
        assertTrue(
          start == 0,
          capacity >= 3,
          endPosition == 4,
          Arrays.equals(committed, Array[Byte](7, 8)),
          Arrays.equals(afterWrite, Array[Byte](7, 8, 10, 11))
        )
      },
      test("fixed sink writes only inside its region and rejects overflow") {
        val buffer = Array.fill[Byte](8)(127)
        val sink   = ByteSink.fixed(buffer, 2, 5)
        val shared = sink.array eq buffer
        val start  = sink.position
        val end    = sink.limit
        sink.writeByte(1)
        sink.write(Array[Byte](2, 3), 0, 2)
        val written    = buffer.clone()
        val position   = sink.position
        val overflow   = throwsBufferOverflow(sink.writeByte(4))
        val afterInput = buffer.clone()
        assertTrue(
          shared,
          start == 2,
          end == 5,
          position == 5,
          Arrays.equals(written, Array[Byte](127, 127, 1, 2, 3, 127, 127, 127)),
          overflow,
          Arrays.equals(afterInput, written),
          fails(ByteSink.fixed(buffer, -1, 2)),
          fails(ByteSink.fixed(buffer, 0, buffer.length + 1)),
          fails(ByteSink.fixed(buffer, 4, 2))
        )
      },
      test("fixed sink rejects overflowing bulk writes without changing its region") {
        val buffer = Array.fill[Byte](4)(9)
        val sink   = ByteSink.fixed(buffer, 0, 3)
        assertTrue(
          throwsBufferOverflow(sink.write(Array[Byte](1, 2, 3, 4), 0, 4)),
          throwsBufferOverflow(sink.write(Chunk.fromArray(Array[Byte](1, 2, 3, 4)))),
          throwsBufferOverflow(sink.writeUtf8("1234")),
          sink.position == 0,
          Arrays.equals(buffer, Array.fill[Byte](4)(9))
        )
      },
      test("chunked sink splits a large write without gaps and keeps snapshots stable") {
        val sink = ByteSink.chunked(7)
        val bulk = Array.tabulate[Byte](300)(i => (i % 127).toByte)
        sink.write(bulk, 0, bulk.length)
        val first = sink.result()
        sink.writeByte(99)
        val second = sink.result()
        assertTrue(
          first.length == bulk.length,
          Arrays.equals(first.toArray[Byte], bulk),
          second.length == 1,
          Arrays.equals(second.toArray[Byte], Array[Byte](99))
        )
      },
      test("chunked sink writes chunks and UTF-8 across segment boundaries") {
        val sink  = ByteSink.chunked(3)
        val text  = "café 世界 😀"
        val chunk = Chunk.fromArray(Array[Byte](1, 2, 3, 4, 5))
        sink.write(chunk)
        sink.writeUtf8(text)
        val actual   = sink.result().toArray[Byte]
        val expected = Array[Byte](1, 2, 3, 4, 5) ++ text.getBytes(UTF_8)
        assertTrue(
          actual.length == expected.length,
          Arrays.equals(actual, expected)
        )
      },
      test("writeUtf8 matches UTF-8 for valid and malformed strings") {
        val cases = List(
          "",
          "plain ascii",
          "café 世界 😀",
          "unpaired \uD800 high",
          "unpaired \uDC00 low",
          "\uD800",
          "\uDC00"
        )
        val mismatches = cases.filter { value =>
          val sink = ByteSink.growing(1)
          sink.writeUtf8(value)
          !Arrays.equals(sink.toArray, value.getBytes(UTF_8))
        }
        assertTrue(mismatches.isEmpty)
      },
      test("writeUtf8 slice encodes ASCII and multibyte substrings on a growing sink") {
        val text       = "prefix café 世界 😀 suffix"
        val cafe       = text.indexOf("café")
        val cjk        = text.indexOf("世界")
        val emoji      = text.indexOf("😀")
        val slices     = List((0, 6), (cafe, cafe + 4), (cjk, cjk + 2), (emoji, emoji + 2), (cafe, cjk + 2))
        val mismatches = slices.filter { case (from, to) =>
          val sink = ByteSink.growing(1)
          sink.writeUtf8(text, from, to)
          !Arrays.equals(sink.toArray, text.substring(from, to).getBytes(UTF_8))
        }
        assertTrue(mismatches.isEmpty)
      },
      test("writeUtf8 slices stream across chunked and flushing sinks") {
        val text     = "αβγ😀世界xyz"
        val from     = 1
        val to       = 9
        val expected = Array[Byte](7) ++ text.substring(from, to).getBytes(UTF_8)
        val chunked  = ByteSink.chunked(2)
        chunked.writeByte(7)
        chunked.writeUtf8(text, from, to)
        val chunkedBytes = chunked.result().toArray[Byte]
        val out          = new TrackingOutputStream
        val flushing     = ByteSink.flushingTo(out, 2)
        flushing.writeByte(7)
        flushing.writeUtf8(text, from, to)
        val beforeFlush = out.snapshot
        flushing.flush()
        val flushed = out.snapshot
        assertTrue(
          Arrays.equals(chunkedBytes, expected),
          beforeFlush.length < expected.length,
          Arrays.equals(flushed, expected),
          !out.closed
        )
      },
      test("writeUtf8 slices reject invalid ranges and null values before writing") {
        val text    = "abc"
        val cases   = List((-1, 1), (2, 1), (0, 4), (4, 4), (4, 2))
        val growing = ByteSink.growing(2)
        growing.writeByte(9)
        val growingRanges = cases.forall { case (from, to) =>
          throwsIndexOutOfBounds(growing.writeUtf8(text, from, to)) && growing.position == 1
        }
        val growingNull =
          throwsNullPointer(growing.writeUtf8(null: String, 0, 1)) &&
            throwsNullPointer(growing.writeUtf8(null: String)) &&
            growing.position == 1
        val chunked = ByteSink.chunked(2)
        chunked.writeByte(9)
        val chunkedRanges = cases.forall { case (from, to) =>
          throwsIndexOutOfBounds(chunked.writeUtf8(text, from, to)) && chunked.position == 1
        }
        val chunkedNull =
          throwsNullPointer(chunked.writeUtf8(null: String, 0, 0)) &&
            throwsNullPointer(chunked.writeUtf8(null: String)) &&
            chunked.position == 1
        val chunkedBytes = chunked.result().toArray[Byte]
        val out          = new TrackingOutputStream
        val flushing     = ByteSink.flushingTo(out, 2)
        flushing.writeByte(9)
        val flushingRanges = cases.forall { case (from, to) =>
          throwsIndexOutOfBounds(flushing.writeUtf8(text, from, to)) && flushing.position == 1
        }
        val flushingNull =
          throwsNullPointer(flushing.writeUtf8(null: String, 0, 0)) &&
            throwsNullPointer(flushing.writeUtf8(null: String)) &&
            flushing.position == 1
        val flushingBeforeFlush = out.snapshot
        flushing.flush()
        val flushingBytes = out.snapshot
        val buffer        = Array.fill[Byte](3)(7)
        val fixed         = ByteSink.fixed(buffer)
        val fixedRanges   = cases.forall { case (from, to) =>
          throwsIndexOutOfBounds(fixed.writeUtf8(text, from, to)) && fixed.position == 0
        }
        val fixedNull =
          throwsNullPointer(fixed.writeUtf8(null: String, 0, 0)) &&
            throwsNullPointer(fixed.writeUtf8(null: String)) &&
            fixed.position == 0
        assertTrue(
          growingRanges,
          growingNull,
          Arrays.equals(growing.toArray, Array[Byte](9)),
          chunkedRanges,
          chunkedNull,
          Arrays.equals(chunkedBytes, Array[Byte](9)),
          flushingRanges,
          flushingNull,
          flushingBeforeFlush.isEmpty,
          Arrays.equals(flushingBytes, Array[Byte](9)),
          fixedRanges,
          fixedNull,
          Arrays.equals(buffer, Array.fill[Byte](3)(7))
        )
      },
      test("writeUtf8 slices handle malformed surrogates at slice boundaries") {
        val pair      = "a\uD83D\uDE00b"
        val malformed = "\uD83Dx\uDC00"
        val cases     = List(
          (pair, 0, 1),
          (pair, 1, 3),
          (pair, 1, 4),
          (pair, 0, 2),
          (pair, 2, 4),
          (pair, 1, 2),
          (pair, 2, 3),
          (pair, 0, 4),
          (malformed, 0, 2),
          (malformed, 1, 3),
          (malformed, 0, 3)
        )
        val growingMismatches = cases.filter { case (text, from, to) =>
          val sink = ByteSink.growing(1)
          sink.writeUtf8(text, from, to)
          !Arrays.equals(sink.toArray, text.substring(from, to).getBytes(UTF_8))
        }
        val chunkedMismatches = cases.filter { case (text, from, to) =>
          val sink = ByteSink.chunked(1)
          sink.writeUtf8(text, from, to)
          !Arrays.equals(sink.result().toArray[Byte], text.substring(from, to).getBytes(UTF_8))
        }
        val flushingMismatches = cases.filter { case (text, from, to) =>
          val out  = new TrackingOutputStream
          val sink = ByteSink.flushingTo(out, 1)
          sink.writeUtf8(text, from, to)
          sink.flush()
          !Arrays.equals(out.snapshot, text.substring(from, to).getBytes(UTF_8))
        }
        assertTrue(growingMismatches.isEmpty, chunkedMismatches.isEmpty, flushingMismatches.isEmpty)
      },
      test("zero-length writeUtf8 slices are no-ops") {
        val growing = ByteSink.growing(1)
        growing.writeByte(1)
        growing.writeUtf8("abc", 2, 2)
        growing.writeUtf8("abc", 3, 3)
        val chunked = ByteSink.chunked(2)
        chunked.writeUtf8("abc", 1, 1)
        chunked.writeUtf8("abc", 3, 3)
        val chunkedEmpty = chunked.result().isEmpty && chunked.position == 0
        val out          = new TrackingOutputStream
        val flushing     = ByteSink.flushingTo(out, 2)
        flushing.writeUtf8("abc", 0, 0)
        flushing.writeUtf8("abc", 3, 3)
        val flushingEmpty = out.snapshot.isEmpty && flushing.position == 0
        val fixed         = ByteSink.fixed(new Array[Byte](0))
        fixed.writeUtf8("abc", 1, 1)
        fixed.writeUtf8("abc", 3, 3)
        assertTrue(
          growing.position == 1,
          Arrays.equals(growing.toArray, Array[Byte](1)),
          chunkedEmpty,
          flushingEmpty,
          fixed.position == 0
        )
      },
      test("fixed sink rejects overflowing writeUtf8 slices without changing its region") {
        val buffer            = Array.fill[Byte](4)(9)
        val sink              = ByteSink.fixed(buffer, 0, 3)
        val overflowAll       = throwsBufferOverflow(sink.writeUtf8("éé", 0, 2))
        val unchangedAfterAll = sink.position == 0 && Arrays.equals(buffer, Array.fill[Byte](4)(9))
        sink.writeByte(1)
        val overflowAfterPartial = throwsBufferOverflow(sink.writeUtf8("😀", 0, 2))
        val overflowMore         = throwsBufferOverflow(sink.writeUtf8("abcd", 1, 4))
        assertTrue(
          overflowAll,
          unchangedAfterAll,
          overflowAfterPartial,
          overflowMore,
          sink.position == 1,
          Arrays.equals(buffer, Array[Byte](1, 9, 9, 9))
        )
      },
      test("empty writes and stream adapters have no effect on the sink") {
        val sink = ByteSink.growing(1)
        sink.write(Array.emptyByteArray, 0, 0)
        sink.write(Chunk.empty)
        sink.writeUtf8("")
        sink.writeByte(7)
        val out = sink.asOutputStream
        out.flush()
        out.close()
        assertTrue(
          sink.position == 1,
          Arrays.equals(sink.toArray, Array[Byte](7))
        )
      },
      test("chunked and flushing sinks handle empty, malformed, and oversized UTF-8") {
        val cases             = List("", "\uD800", "x\uD800", "x\uD800y", "x\uDC00y", "café 世界 😀")
        val chunkedMismatches = cases.filter { value =>
          val sink = ByteSink.chunked(2)
          sink.writeUtf8(value)
          !Arrays.equals(sink.result().toArray[Byte], value.getBytes(UTF_8))
        }
        val out      = new TrackingOutputStream
        val flushing = ByteSink.flushingTo(out, 2)
        flushing.writeUtf8("")
        cases.foreach(flushing.writeUtf8)
        flushing.flush()
        val chunked = ByteSink.chunked(3)
        chunked.ensureWritable(10)
        chunked.writeByte(7)
        chunked.write(Chunk.empty)
        chunked.write(Array.emptyByteArray, 0, 0)
        val partial = chunked.result().toArray[Byte]
        chunked.ensureWritable(5)
        chunked.write(Chunk.fromArray(Array[Byte](1, 2, 3, 4, 5)))
        val full = chunked.result().toArray[Byte]
        assertTrue(
          chunkedMismatches.isEmpty,
          Arrays.equals(out.snapshot, cases.mkString.getBytes(UTF_8)),
          Arrays.equals(partial, Array[Byte](7)),
          Arrays.equals(full, Array[Byte](1, 2, 3, 4, 5))
        )
      },
      test("fixed, chunked, and flushing sinks validate bounds and grow their buffer") {
        val fixed    = ByteSink.fixed(new Array[Byte](4), 1, 3)
        val chunked  = ByteSink.chunked(2)
        val out      = new TrackingOutputStream
        val flushing = ByteSink.flushingTo(out, 3)
        val growing  = ByteSink.growing(1)
        growing.writeByte(1)
        var overflow = false
        try {
          growing.ensureWritable(Int.MaxValue)
          ()
        } catch {
          case _: OutOfMemoryError => overflow = true
        }
        chunked.writeByte(1)
        chunked.writeByte(2)
        val chunkOverflow = fails(chunked.commit(3))
        val chunkNonMono  = fails(chunked.commit(1))
        flushing.writeByte(1)
        flushing.ensureWritable(2)
        val beforeDrain = out.snapshot
        flushing.ensureWritable(3)
        val afterDrain = out.snapshot
        flushing.write(Array[Byte](2, 3), 0, 2)
        flushing.ensureWritable(4)
        val grew = flushing.limit == 4
        flushing.writeUtf8("é")
        flushing.write(Chunk.fromArray(Array[Byte](5, 6, 7, 8, 9)))
        flushing.flush()
        val expected = Array[Byte](1, 2, 3, 0xc3.toByte, 0xa9.toByte, 5, 6, 7, 8, 9)
        assertTrue(
          overflow,
          chunkOverflow,
          chunkNonMono,
          beforeDrain.isEmpty,
          Arrays.equals(afterDrain, Array[Byte](1)),
          grew,
          Arrays.equals(out.snapshot, expected),
          fails(fixed.commit(4)),
          fails(fixed.commit(0)),
          fails(fixed.ensureWritable(-1)),
          fails(chunked.commit(4)),
          fails(chunked.commit(-1)),
          fails(chunked.ensureWritable(-1)),
          fails(flushing.commit(5)),
          fails(flushing.commit(-1)),
          fails(flushing.ensureWritable(-1))
        )
      },
      test("flushingTo flushes across buffer rotations without closing the output") {
        val out  = new TrackingOutputStream
        val sink = ByteSink.flushingTo(out, 4)
        sink.write(Array[Byte](1, 2, 3), 0, 3)
        val beforeFlush = out.snapshot
        sink.flush()
        val afterFirst = out.snapshot
        sink.write(Array[Byte](4, 5, 6, 7, 8, 9), 0, 6)
        val beforeSecondFlush = out.snapshot
        sink.flush()
        val afterSecond = out.snapshot
        assertTrue(
          beforeFlush.isEmpty,
          Arrays.equals(afterFirst, Array[Byte](1, 2, 3)),
          beforeSecondFlush.length >= 4,
          Arrays.equals(afterSecond, Array[Byte](1, 2, 3, 4, 5, 6, 7, 8, 9)),
          !out.closed
        )
      },
      test("asOutputStream writes bytes into the sink") {
        val sink = ByteSink.growing(1)
        val out  = sink.asOutputStream
        out.write(0x7f)
        out.write(Array[Byte](2, 3, 4), 1, 2)
        out.flush()
        val written = sink.toArray
        assertTrue(Arrays.equals(written, Array[Byte](127, 3, 4)))
      },
      test("default write methods handle a rotating backing region") {
        val sink = new RotatingSink(4)
        sink.write(Array[Byte](1, 2, 3, 4, 5, 6), 0, 6)
        sink.writeByte(7)
        sink.write(Chunk.fromArray(Array[Byte](8, 9)))
        sink.writeUtf8("ab")
        val expected = Array[Byte](1, 2, 3, 4, 5, 6, 7, 8, 9, 'a'.toByte, 'b'.toByte)
        assertTrue(
          sink.rotationCount > 0,
          Arrays.equals(sink.result, expected)
        )
      },
      test("rejects invalid write ranges and non-monotonic commits") {
        val sink = ByteSink.growing(2)
        sink.write(Array[Byte](1, 2), 0, 2)
        val before = sink.toArray
        assertTrue(
          fails(ByteSink.growing(-1)),
          fails(sink.ensureWritable(-1)),
          fails(sink.write(Array[Byte](3), -1, 1)),
          fails(sink.write(Array[Byte](3), 0, 2)),
          fails(sink.commit(-1)),
          fails(sink.commit(1)),
          fails(sink.commit(3)),
          Arrays.equals(before, Array[Byte](1, 2)),
          sink.position == 2,
          fails(ByteSink.chunked(0)),
          fails(ByteSink.flushingTo(new TrackingOutputStream, 0))
        )
      }
    )
  )
}
