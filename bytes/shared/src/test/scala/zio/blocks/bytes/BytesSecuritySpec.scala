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
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException, InputStream, OutputStream}
import java.nio.BufferOverflowException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Arrays
import scala.collection.mutable.ArrayBuffer
import scala.util.Try

object BytesSecuritySpec extends ZIOSpecDefault {

  private final class RecordingInputStream(data: Array[Byte]) extends InputStream {
    private var index = 0
    var bulkCalls     = 0
    var singleCalls   = 0
    var bytesServed   = 0
    var failuresLeft  = 0
    var closeCalls    = 0

    override def close(): Unit = closeCalls += 1

    private def maybeFail(): Unit =
      if (failuresLeft > 0) {
        failuresLeft -= 1
        throw new IOException("injected read failure")
      }

    override def read(): Int = {
      singleCalls += 1
      maybeFail()
      if (index >= data.length) -1
      else {
        val value = data(index) & 0xff
        index += 1
        bytesServed += 1
        value
      }
    }

    override def read(dest: Array[Byte], offset: Int, length: Int): Int = {
      bulkCalls += 1
      if (length == 0) return 0
      maybeFail()
      if (index >= data.length) -1
      else {
        val count = math.min(length, data.length - index)
        var i     = 0
        while (i < count) {
          dest(offset + i) = data(index + i)
          i += 1
        }
        index += count
        bytesServed += count
        count
      }
    }
  }

  private final class BulkZeroInputStream(data: Array[Byte]) extends InputStream {
    private var index = 0
    var bulkCalls     = 0
    var singleCalls   = 0

    override def read(): Int =
      if (index >= data.length) -1
      else {
        val value = data(index) & 0xff
        index += 1
        singleCalls += 1
        value
      }

    override def read(dest: Array[Byte], offset: Int, length: Int): Int =
      if (length == 0) 0
      else {
        bulkCalls += 1
        0
      }
  }

  private final class FailingOutputStream extends OutputStream {
    private val collected = new ByteArrayOutputStream()
    var failWrite         = false
    var failFlush         = false
    var writeCalls        = 0
    var flushCalls        = 0
    var closeCalls        = 0

    def snapshot: Array[Byte] = collected.toByteArray

    override def write(b: Int): Unit = {
      writeCalls += 1
      if (failWrite) throw new IOException("injected write failure")
      collected.write(b)
    }

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      writeCalls += 1
      if (failWrite) throw new IOException("injected write failure")
      collected.write(bytes, offset, length)
    }

    override def flush(): Unit = {
      flushCalls += 1
      if (failFlush) throw new IOException("injected flush failure")
    }

    override def close(): Unit = closeCalls += 1
  }

  private final class CountingIterator[A](items: Seq[A]) extends Iterator[A] {
    private var index = 0
    var pulls         = 0

    def hasNext: Boolean = index < items.length

    def next(): A = {
      pulls += 1
      val item = items(index)
      index += 1
      item
    }
  }

  private def fails(body: => Any): Boolean = Try(body).isFailure

  private def throwsIndexOutOfBounds(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[IndexOutOfBoundsException])

  private def throwsBufferOverflow(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[BufferOverflowException])

  private def throwsNullPointer(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[NullPointerException])

  private def throwsIllegalArgument(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException])

  private def throwsIllegalState(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[IllegalStateException])

  private def throwsIOException(body: => Any): Boolean =
    Try(body).failed.toOption.exists(_.isInstanceOf[IOException])

  private def drain(stream: InputStream): Array[Byte] = {
    val out   = new ByteArrayOutputStream()
    var value = stream.read()
    while (value != -1) {
      out.write(value)
      value = stream.read()
    }
    out.toByteArray
  }

  private def trickyStrings: List[String] = {
    val symbols = List("a", "\u00e9", "\u4e16", "\uD800", "\uDC00")
    val pairs   = for (a <- symbols; b <- symbols) yield a + b
    val triples = for (a <- symbols; b <- symbols; c <- symbols) yield a + b + c
    symbols ++ pairs ++ triples
  }

  def spec = suite("BytesSecuritySpec")(
    suite("bounds and validation")(
      test("factories reject null, negative, reversed, and overflowing bounds") {
        val data = Array[Byte](1, 2, 3)
        val in   = new ByteArrayInputStream(data)
        val out  = new FailingOutputStream
        assertTrue(
          throwsIllegalArgument(ByteSource(null: Array[Byte])),
          throwsIllegalArgument(ByteSource(null: Array[Byte], 0, 0)),
          throwsIllegalArgument(ByteSource(data, -1, 1)),
          throwsIllegalArgument(ByteSource(data, 0, 4)),
          throwsIllegalArgument(ByteSource(data, 2, 1)),
          throwsIllegalArgument(ByteSource(data, Int.MinValue, 1)),
          throwsIllegalArgument(ByteSource(data, 0, Int.MaxValue)),
          throwsIllegalArgument(ByteSource(data, Int.MaxValue, Int.MaxValue)),
          throwsIllegalArgument(ByteSource.fromChunk(null: Chunk[Byte])),
          throwsIllegalArgument(ByteSource.fromChunks(null: Iterator[Chunk[Byte]])),
          throwsIllegalArgument(ByteSource.fromInputStream(null: InputStream)),
          throwsIllegalArgument(ByteSource.fromInputStream(in, 0)),
          throwsIllegalArgument(ByteSource.fromInputStream(in, -1)),
          throwsIllegalArgument(ByteSink.fixed(null: Array[Byte])),
          throwsIllegalArgument(ByteSink.fixed(null: Array[Byte], 0, 0)),
          throwsIllegalArgument(ByteSink.fixed(data, -1, 1)),
          throwsIllegalArgument(ByteSink.fixed(data, 0, 4)),
          throwsIllegalArgument(ByteSink.fixed(data, 2, 1)),
          throwsIllegalArgument(ByteSink.fixed(data, Int.MinValue, 1)),
          throwsIllegalArgument(ByteSink.fixed(data, 0, Int.MaxValue)),
          throwsIllegalArgument(ByteSink.growing(-1)),
          throwsIllegalArgument(ByteSink.chunked(0)),
          throwsIllegalArgument(ByteSink.chunked(-1)),
          throwsIllegalArgument(ByteSink.flushingTo(null: OutputStream)),
          throwsIllegalArgument(ByteSink.flushingTo(out, 0)),
          throwsIllegalArgument(ByteSink.flushingTo(out, -1))
        )
      },
      test("every sink rejects null arrays and out-of-range writes before mutating state") {
        val data                                      = Array[Byte](1, 2, 3)
        def rejectsBadWrites(sink: ByteSink): Boolean = {
          val before   = sink.position
          val rejected =
            throwsNullPointer(sink.write(null: Array[Byte], 0, 0)) &&
              throwsNullPointer(sink.write(null: Array[Byte], -1, 1)) &&
              throwsNullPointer(sink.write(null: Array[Byte], 0, Int.MaxValue)) &&
              throwsNullPointer(sink.write(null: Chunk[Byte])) &&
              throwsIndexOutOfBounds(sink.write(data, -1, 1)) &&
              throwsIndexOutOfBounds(sink.write(data, 0, -1)) &&
              throwsIndexOutOfBounds(sink.write(data, 1, 3)) &&
              throwsIndexOutOfBounds(sink.write(data, 2, Int.MaxValue)) &&
              throwsIndexOutOfBounds(sink.write(data, Int.MaxValue, 1)) &&
              throwsIndexOutOfBounds(sink.write(data, 4, 0))
          rejected && sink.position == before
        }
        val growing = ByteSink.growing(2)
        growing.writeByte(7)
        val growingOk   = rejectsBadWrites(growing) && Arrays.equals(growing.toArray, Array[Byte](7))
        val fixedBuffer = Array.fill[Byte](4)(0)
        val fixed       = ByteSink.fixed(fixedBuffer, 1, 4)
        fixed.writeByte(7)
        val fixedOk = rejectsBadWrites(fixed) &&
          fixed.position == 2 &&
          Arrays.equals(fixedBuffer, Array[Byte](0, 7, 0, 0))
        val chunked = ByteSink.chunked(2)
        chunked.writeByte(7)
        val chunkedOk = rejectsBadWrites(chunked) && Arrays.equals(chunked.result().toArray[Byte], Array[Byte](7))
        val out       = new FailingOutputStream
        val flushing  = ByteSink.flushingTo(out, 2)
        flushing.writeByte(7)
        val flushingOk = rejectsBadWrites(flushing) && flushing.position == 1
        flushing.flush()
        assertTrue(growingOk, fixedOk, chunkedOk, flushingOk, Arrays.equals(out.snapshot, Array[Byte](7)))
      },
      test("fixed sink allows exact-fit writes and rejects the next byte without mutation") {
        val buffer      = Array.fill[Byte](5)(9)
        val sink        = ByteSink.fixed(buffer, 1, 4)
        val exactEnsure = Try {
          sink.ensureWritable(3)
          true
        }.getOrElse(false)
        val overEnsure = throwsBufferOverflow(sink.ensureWritable(4))
        sink.writeUtf8("\u00e9")
        sink.writeByte(0x7f)
        val full     = sink.position == 4
        val overflow = throwsBufferOverflow(sink.writeByte(1)) &&
          throwsBufferOverflow(sink.write(Array[Byte](1), 0, 1)) &&
          throwsBufferOverflow(sink.write(Chunk.single(1.toByte))) &&
          throwsBufferOverflow(sink.ensureWritable(1))
        val commitAtLimit = Try { sink.commit(4); true }.getOrElse(false)
        val nonMonotonic  = throwsIndexOutOfBounds(sink.commit(3))
        val beyondLimit   = throwsIndexOutOfBounds(sink.commit(5))
        val emptyBuffer   = Array.fill[Byte](2)(1)
        val empty         = ByteSink.fixed(emptyBuffer, 1, 1)
        val emptyEnsure0  = Try { empty.ensureWritable(0); true }.getOrElse(false)
        val emptyOverflow = throwsBufferOverflow(empty.ensureWritable(1)) &&
          throwsBufferOverflow(empty.writeByte(1)) &&
          empty.position == 1
        assertTrue(
          exactEnsure,
          overEnsure,
          full,
          overflow,
          commitAtLimit,
          nonMonotonic,
          beyondLimit,
          Arrays.equals(buffer, Array[Byte](9, 0xc3.toByte, 0xa9.toByte, 0x7f, 9)),
          emptyEnsure0,
          emptyOverflow,
          Arrays.equals(emptyBuffer, Array.fill[Byte](2)(1))
        )
      },
      test("commits reject non-monotonic and out-of-range positions without mutation") {
        val fixedBuffer = Array.fill[Byte](4)(0)
        val fixed       = ByteSink.fixed(fixedBuffer, 0, 4)
        val chunked     = ByteSink.chunked(4)
        val out         = new FailingOutputStream
        val flushing    = ByteSink.flushingTo(out, 4)
        val growing     = ByteSink.growing(4)
        List[ByteSink](fixed, chunked, flushing, growing).foreach { sink =>
          sink.writeByte(1)
          sink.writeByte(2)
        }
        def checkBadCommits(sink: ByteSink): Boolean =
          throwsIndexOutOfBounds(sink.commit(Int.MinValue)) &&
            throwsIndexOutOfBounds(sink.commit(-1)) &&
            throwsIndexOutOfBounds(sink.commit(1)) &&
            throwsIndexOutOfBounds(sink.commit(Int.MaxValue)) &&
            throwsIndexOutOfBounds(sink.commit(sink.limit + 1)) &&
            sink.position == 2
        val checked      = List(fixed, chunked, flushing, growing).forall(checkBadCommits)
        val samePosition = Try { fixed.commit(2); true }.getOrElse(false)
        val atLimit      = Try { fixed.commit(3); fixed.position == 3 }.getOrElse(false)
        assertTrue(checked, samePosition, atLimit, Arrays.equals(fixedBuffer, Array[Byte](1, 2, 0, 0)))
      },
      test("source reads validate arguments at EOF, return zero for empty reads, and do not consume on failure") {
        val exhausted = ByteSource(Array[Byte](1, 2))
        exhausted.readAll()
        val stream = exhausted.asInputStream
        val dest   = new Array[Byte](2)
        val fresh  = ByteSource(Array[Byte](1, 2, 3))
        fresh.consume(1)
        val rejectedReads =
          throwsNullPointer(fresh.read(null: Array[Byte], 0, 0)) &&
            throwsIndexOutOfBounds(fresh.read(dest, -1, 0)) &&
            throwsIndexOutOfBounds(fresh.read(dest, 3, 0)) &&
            throwsIndexOutOfBounds(fresh.read(dest, 0, -1)) &&
            throwsIndexOutOfBounds(fresh.read(dest, 0, 3)) &&
            throwsIndexOutOfBounds(fresh.read(dest, Int.MaxValue, 1)) &&
            throwsIndexOutOfBounds(fresh.read(dest, 1, Int.MaxValue)) &&
            fresh.position == 1
        val resting = fresh.readAll()
        assertTrue(
          exhausted.read(dest, 0, 0) == 0,
          exhausted.read(dest, 2, 0) == 0,
          exhausted.read(dest, 0, 1) == -1,
          stream.read(dest, 0, 0) == 0,
          stream.read(dest, 2, 0) == 0,
          stream.read(dest, 0, 1) == -1,
          stream.read() == -1,
          throwsNullPointer(exhausted.read(null: Array[Byte], 0, 0)),
          throwsIndexOutOfBounds(exhausted.read(dest, -1, 0)),
          throwsIndexOutOfBounds(exhausted.read(dest, 3, 0)),
          throwsIndexOutOfBounds(exhausted.read(dest, 0, -1)),
          throwsIndexOutOfBounds(exhausted.read(dest, 0, 3)),
          throwsIndexOutOfBounds(exhausted.read(dest, Int.MaxValue, 1)),
          throwsIndexOutOfBounds(exhausted.read(dest, 1, Int.MaxValue)),
          throwsNullPointer(stream.read(null: Array[Byte], 0, 0)),
          throwsIndexOutOfBounds(stream.read(dest, -1, 0)),
          throwsIndexOutOfBounds(stream.read(dest, 3, 0)),
          throwsIndexOutOfBounds(stream.read(dest, 0, -1)),
          throwsIndexOutOfBounds(stream.read(dest, 0, 3)),
          throwsIndexOutOfBounds(stream.read(dest, Int.MaxValue, 1)),
          throwsIndexOutOfBounds(stream.read(dest, 1, Int.MaxValue)),
          exhausted.position == 2,
          rejectedReads,
          Arrays.equals(resting, Array[Byte](2, 3))
        )
      }
    ),
    suite("source ownership and advancement")(
      test("consume rejects non-monotonic and out-of-range positions without changing the region") {
        val data                    = Array[Byte](1, 2, 3, 4)
        def inputSource: ByteSource = {
          val source = ByteSource.fromInputStream(new ByteArrayInputStream(data), 4)
          source.advance()
          source
        }
        def checkConsume(source: ByteSource): Boolean = {
          val pos      = source.position
          val lim      = source.limit
          val rejected =
            throwsIndexOutOfBounds(source.consume(Int.MinValue)) &&
              throwsIndexOutOfBounds(source.consume(pos - 1)) &&
              throwsIndexOutOfBounds(source.consume(lim + 1)) &&
              throwsIndexOutOfBounds(source.consume(Int.MaxValue)) &&
              source.position == pos
          rejected && Try { source.consume(pos + 1); source.position == pos + 1 }.getOrElse(false)
        }
        val array      = ByteSource(data, 1, 4)
        val chunkRange = ByteSource.fromChunk(Chunk.fromArray(Array[Byte](1, 2)) ++ Chunk.fromArray(Array[Byte](3, 4)))
        val chunks     = ByteSource.fromChunks(Iterator(Chunk.fromArray(data)))
        val input      = inputSource
        assertTrue(
          checkConsume(array),
          checkConsume(chunkRange),
          checkConsume(chunks),
          checkConsume(input)
        )
      },
      test("advance rejects a non-exhausted region on every source kind without losing data") {
        val array      = ByteSource(Array[Byte](1, 2))
        val chunkRange = ByteSource.fromChunk(Chunk.fromArray(Array[Byte](1, 2)) ++ Chunk.fromArray(Array[Byte](3, 4)))
        val chunks     = ByteSource.fromChunks(
          Iterator(Chunk.fromArray(Array[Byte](1, 2)), Chunk.fromArray(Array[Byte](3)))
        )
        val input = ByteSource.fromInputStream(new ByteArrayInputStream(Array[Byte](1, 2, 3)), 2)
        input.advance()
        def rejectsAdvance(source: ByteSource, consumed: Int): Boolean = {
          source.consume(consumed)
          throwsIllegalState(source.advance()) && source.position == consumed
        }
        val arrayRejected  = rejectsAdvance(array, 1)
        val rangeRejected  = rejectsAdvance(chunkRange, 2)
        val chunksRejected = rejectsAdvance(chunks, 1)
        val inputRejected  = rejectsAdvance(input, 1)
        assertTrue(
          arrayRejected,
          rangeRejected,
          chunksRejected,
          inputRejected,
          Arrays.equals(array.readAll(), Array[Byte](2)),
          Arrays.equals(chunkRange.readAll(), Array[Byte](3, 4)),
          Arrays.equals(chunks.readAll(), Array[Byte](2, 3)),
          Arrays.equals(input.readAll(), Array[Byte](2, 3))
        )
      },
      test("fromChunks pulls chunks lazily, skips empty chunks, and stops at exhaustion") {
        val firstBytes       = Array[Byte](1, 2)
        val firstChunk       = Chunk.fromArray(firstBytes)
        val second           = Chunk.fromArray(Array[Byte](3, 4))
        val iterator         = new CountingIterator[Chunk[Byte]](List(firstChunk, Chunk.empty[Byte], second, Chunk.empty[Byte]))
        val source           = ByteSource.fromChunks(iterator)
        val pullsAtStart     = iterator.pulls
        val start            = source.position
        val limit            = source.limit
        val shared           = source.unsafeArray eq firstBytes
        val firstDest        = new Array[Byte](2)
        val firstRead        = source.read(firstDest, 0, 2)
        val pullsAfterFirst  = iterator.pulls
        val secondDest       = new Array[Byte](1)
        val secondRead       = source.read(secondDest, 0, 1)
        val pullsAfterSecond = iterator.pulls
        val remaining        = source.readAll()
        val pullsAtEnd       = iterator.pulls
        val finalAdvance     = source.advance()
        assertTrue(
          pullsAtStart == 1,
          start == 0,
          limit == 2,
          shared,
          firstRead == 2,
          Arrays.equals(firstDest, Array[Byte](1, 2)),
          pullsAfterFirst == 1,
          secondRead == 1,
          secondDest(0) == 3,
          pullsAfterSecond == 3,
          Arrays.equals(remaining, Array[Byte](4)),
          pullsAtEnd == 4,
          !finalAdvance
        )
      },
      test("fromChunks reports a null chunk after delivering earlier chunks") {
        val source = ByteSource.fromChunks(
          Iterator(Chunk.fromArray(Array[Byte](1, 2)), null.asInstanceOf[Chunk[Byte]])
        )
        val dest   = new Array[Byte](2)
        val first  = source.read(dest, 0, 2)
        val failed = throwsNullPointer(source.read(new Array[Byte](1), 0, 1))
        assertTrue(first == 2, Arrays.equals(dest, Array[Byte](1, 2)), failed, source.position == 2)
      },
      test("fromChunk exposes non-contiguous data in bounded windows") {
        val left            = Array.tabulate[Byte](5000)(i => (i % 251).toByte)
        val right           = Array.tabulate[Byte](4000)(i => ((i + 7) % 251).toByte)
        val chunk           = Chunk.fromArray(left) ++ Chunk.fromArray(right)
        val source          = ByteSource.fromChunk(chunk)
        val bufferIsBounded = source.unsafeArray.length < chunk.length
        val collected       = new ByteArrayOutputStream()
        var regions         = 0
        var maxRegion       = 0
        var more            = true
        while (more) {
          val pos = source.position
          val lim = source.limit
          if (pos < lim) {
            collected.write(source.unsafeArray, pos, lim - pos)
            source.consume(lim)
            regions += 1
            maxRegion = math.max(maxRegion, lim - pos)
          }
          more = source.advance()
        }
        val expected = left ++ right
        assertTrue(
          bufferIsBounded,
          regions >= 2,
          maxRegion > 0,
          maxRegion < chunk.length,
          Arrays.equals(collected.toByteArray, expected)
        )
      },
      test("source and sink transfers copy bytes instead of aliasing caller arrays") {
        val sourceBytes = Array[Byte](1, 2, 3)
        val growing     = ByteSink.growing(0)
        growing.write(sourceBytes, 0, 3)
        sourceBytes(0) = 99
        val fixedBuffer = new Array[Byte](3)
        val fixed       = ByteSink.fixed(fixedBuffer)
        val fixedInput  = Array[Byte](4, 5, 6)
        fixed.write(fixedInput, 0, 3)
        fixedInput(0) = 98
        val chunked      = ByteSink.chunked(2)
        val chunkedInput = Array[Byte](7, 8, 9)
        chunked.write(chunkedInput, 0, 3)
        chunkedInput(0) = 97
        val backing = Array[Byte](10, 11, 12)
        val source  = ByteSource(backing)
        val read    = source.readAll()
        read(0) = 96
        assertTrue(
          Arrays.equals(growing.toArray, Array[Byte](1, 2, 3)),
          Arrays.equals(fixedBuffer, Array[Byte](4, 5, 6)),
          Arrays.equals(chunked.result().toArray[Byte], Array[Byte](7, 8, 9)),
          Arrays.equals(backing, Array[Byte](10, 11, 12)),
          read.length == 3
        )
      }
    ),
    suite("UTF-8 conformance")(
      test(
        "writeUtf8 matches String.getBytes for malformed surrogate and multibyte combinations across slices and sinks"
      ) {
        val corpus                                                                                                   = trickyStrings :+ "z\u00a2\u6c34\uD834\uDD1E\uF8FF\uDBFF\uDFFD\uFFFE"
        val failures                                                                                                 = ArrayBuffer.empty[String]
        def check(label: String, actual: Array[Byte], expected: Array[Byte], from: Int, to: Int, text: String): Unit =
          if (!Arrays.equals(actual, expected)) failures += (label + " [" + from + "," + to + ") " + text)
        corpus.foreach { text =>
          var from = 0
          while (from <= text.length) {
            var to = from
            while (to <= text.length) {
              val expected = text.substring(from, to).getBytes(UTF_8)
              val growing  = ByteSink.growing(0)
              growing.writeUtf8(text, from, to)
              check("growing", growing.toArray, expected, from, to, text)
              List(1, 2, 3, 5).foreach { size =>
                val chunked = ByteSink.chunked(size)
                chunked.writeUtf8(text, from, to)
                check("chunked(" + size + ")", chunked.result().toArray[Byte], expected, from, to, text)
              }
              val out      = new FailingOutputStream
              val flushing = ByteSink.flushingTo(out, 2)
              flushing.writeUtf8(text, from, to)
              flushing.flush()
              check("flushing", out.snapshot, expected, from, to, text)
              to += 1
            }
            from += 1
          }
        }
        assertTrue(failures.isEmpty)
      },
      test("writeUtf8 matches the WHATWG UTF-8 sample bytes") {
        val sample   = "z\u00a2\u6c34\uD834\uDD1E\uF8FF\uDBFF\uDFFD\uFFFE"
        val expected = Array[Byte](
          0x7a,
          0xc2.toByte,
          0xa2.toByte,
          0xe6.toByte,
          0xb0.toByte,
          0xb4.toByte,
          0xf0.toByte,
          0x9d.toByte,
          0x84.toByte,
          0x9e.toByte,
          0xef.toByte,
          0xa3.toByte,
          0xbf.toByte,
          0xf4.toByte,
          0x8f.toByte,
          0xbf.toByte,
          0xbd.toByte,
          0xef.toByte,
          0xbf.toByte,
          0xbe.toByte
        )
        val growing = ByteSink.growing(0)
        growing.writeUtf8(sample)
        val chunked = ByteSink.chunked(3)
        chunked.writeUtf8(sample)
        val out      = new FailingOutputStream
        val flushing = ByteSink.flushingTo(out, 4)
        flushing.writeUtf8(sample)
        flushing.flush()
        assertTrue(
          Arrays.equals(growing.toArray, expected),
          Arrays.equals(chunked.result().toArray[Byte], expected),
          Arrays.equals(out.snapshot, expected)
        )
      },
      test("writeUtf8 encodes unpaired surrogates as a single question-mark byte on every sink") {
        val cases = List(
          ("\uD800", Array[Byte](0x3f)),
          ("\uDC00", Array[Byte](0x3f)),
          ("a\uD800b", Array[Byte]('a'.toByte, 0x3f, 'b'.toByte)),
          ("\uDC00\uD800", Array[Byte](0x3f, 0x3f)),
          ("\uD834x\uDF06", Array[Byte](0x3f, 'x'.toByte, 0x3f))
        )
        val mismatches = cases.filter { case (text, expected) =>
          val growing = ByteSink.growing(0)
          growing.writeUtf8(text)
          val chunked = ByteSink.chunked(1)
          chunked.writeUtf8(text)
          val out      = new FailingOutputStream
          val flushing = ByteSink.flushingTo(out, 1)
          flushing.writeUtf8(text)
          flushing.flush()
          !Arrays.equals(growing.toArray, expected) ||
          !Arrays.equals(chunked.result().toArray[Byte], expected) ||
          !Arrays.equals(out.snapshot, expected)
        }
        assertTrue(mismatches.isEmpty)
      },
      test("writeUtf8 exact-fit fixed buffers accept multibyte text and reject the next byte") {
        val pairBytes = Array[Byte](0xf0.toByte, 0x9d.toByte, 0x8c.toByte, 0x86.toByte)
        val pairSink  = ByteSink.fixed(new Array[Byte](4))
        pairSink.writeUtf8("\uD834\uDF06")
        val malformedSink = ByteSink.fixed(new Array[Byte](1))
        malformedSink.writeUtf8("\uD800")
        val overflow = throwsBufferOverflow(ByteSink.fixed(new Array[Byte](3)).writeUtf8("\uD834\uDF06"))
        assertTrue(
          pairSink.position == 4,
          Arrays.equals(pairSink.array, pairBytes),
          malformedSink.position == 1,
          malformedSink.array(0) == 0x3f.toByte,
          overflow
        )
      }
    ),
    suite("stream adapters and resource behavior")(
      test("output stream view flushes on close without closing the destination and remains writable") {
        val out  = new FailingOutputStream
        val sink = ByteSink.flushingTo(out, 8)
        val view = sink.asOutputStream
        view.write(0x1ff)
        view.write(Array[Byte](1, 2, 3), 1, 2)
        val beforeClose = out.snapshot
        view.close()
        val afterClose = out.snapshot
        view.write(4)
        val beforeSecondFlush = out.snapshot
        view.flush()
        val afterSecondFlush = out.snapshot
        assertTrue(
          beforeClose.isEmpty,
          Arrays.equals(afterClose, Array[Byte](0xff.toByte, 2, 3)),
          Arrays.equals(beforeSecondFlush, afterClose),
          Arrays.equals(afterSecondFlush, Array[Byte](0xff.toByte, 2, 3, 4)),
          out.closeCalls == 0
        )
      },
      test("output stream view reports fixed overflow without overwriting the region") {
        val buffer = Array.fill[Byte](2)(0)
        val view   = ByteSink.fixed(buffer).asOutputStream
        view.write(0x80)
        view.write(Array[Byte](1, 2), 0, 1)
        val overflow = throwsBufferOverflow(view.write(9))
        assertTrue(overflow, Arrays.equals(buffer, Array[Byte](0x80.toByte, 1)))
      },
      test("input stream view supports skip across segments, rejects negative skip, and has no mark or reset") {
        def chunks = List(
          Chunk.fromArray(Array[Byte](1, 2)),
          Chunk.empty[Byte],
          Chunk.fromArray(Array[Byte](3, 4, 5))
        )
        val stream        = ByteSource.fromChunks(chunks.iterator).asInputStream
        val negativeSkip  = stream.skip(-1L)
        val zeroSkip      = stream.skip(0L)
        val markSupported = stream.markSupported()
        val resetFailed   = fails(stream.reset())
        val skippedFirst  = stream.skip(2L)
        val nextByte      = stream.read()
        val skippedRest   = stream.skip(100L)
        val atEnd         = stream.read(new Array[Byte](3), 0, 3)
        val skipAtEnd     = stream.skip(1L)
        val all           = ByteSource.fromChunks(chunks.iterator).asInputStream
        val skippedAll    = all.skip(1000L)
        val readAfterAll  = all.read()
        assertTrue(
          negativeSkip == 0L,
          zeroSkip == 0L,
          !markSupported,
          resetFailed,
          skippedFirst == 2L,
          nextByte == 3,
          skippedRest == 2L,
          atEnd == -1,
          skipAtEnd == 0L,
          skippedAll == 5L,
          readAfterAll == -1
        )
      },
      test("flushing sink preserves buffered bytes across output write failures and resumes cleanly") {
        val out  = new FailingOutputStream
        val sink = ByteSink.flushingTo(out, 2)
        sink.write(Array[Byte](1, 2), 0, 2)
        out.failWrite = true
        val writeFailed         = throwsIOException(sink.writeByte(3))
        val positionAfterFailed = sink.position
        val outputAfterFailed   = out.snapshot
        out.failWrite = false
        sink.flush()
        val afterRecovery      = out.snapshot
        val positionAfterFlush = sink.position
        sink.write(Array[Byte](4, 5), 0, 2)
        out.failWrite = true
        val bulkFailed          = throwsIOException(sink.write(Array[Byte](6, 7, 8), 0, 3))
        val bufferedAtFailure   = sink.position
        val outputAtBulkFailure = out.snapshot
        out.failWrite = false
        sink.flush()
        val afterBulkRecovery = out.snapshot
        assertTrue(
          writeFailed,
          positionAfterFailed == 2,
          outputAfterFailed.isEmpty,
          Arrays.equals(afterRecovery, Array[Byte](1, 2)),
          positionAfterFlush == 0,
          bulkFailed,
          bufferedAtFailure == 2,
          Arrays.equals(outputAtBulkFailure, Array[Byte](1, 2)),
          Arrays.equals(afterBulkRecovery, Array[Byte](1, 2, 4, 5)),
          out.closeCalls == 0
        )
      },
      test("flushing sink propagates destination flush failures and view close flushes without closing") {
        val out  = new FailingOutputStream
        val sink = ByteSink.flushingTo(out, 4)
        val view = sink.asOutputStream
        view.write(Array[Byte](1, 2))
        out.failFlush = true
        val flushFailed               = throwsIOException(sink.flush())
        val drainedBeforeFlushFailure = out.snapshot
        out.failFlush = false
        view.close()
        val afterClose = out.snapshot
        view.write(3)
        view.close()
        val afterSecondClose = out.snapshot
        assertTrue(
          flushFailed,
          Arrays.equals(drainedBeforeFlushFailure, Array[Byte](1, 2)),
          Arrays.equals(afterClose, Array[Byte](1, 2)),
          Arrays.equals(afterSecondClose, Array[Byte](1, 2, 3)),
          out.closeCalls == 0
        )
      },
      test("input stream source reads lazily within bufferSize and never reads the whole stream ahead") {
        val data               = Array.tabulate[Byte](10)(i => (i + 1).toByte)
        val input              = new RecordingInputStream(data)
        val source             = ByteSource.fromInputStream(input, 4)
        val readsAtStart       = input.bulkCalls + input.singleCalls
        val startPos           = source.position
        val startLim           = source.limit
        val available0         = source.asInputStream.available()
        val readsAfterMetadata = input.bulkCalls + input.singleCalls
        val dest               = new Array[Byte](3)
        val firstRead          = source.read(dest, 0, 1)
        val callsAfterFirst    = input.bulkCalls + input.singleCalls
        val servedAfterFirst   = input.bytesServed
        val limitAfterFirst    = source.limit
        val secondRead         = source.read(dest, 0, 3)
        val callsAfterSecond   = input.bulkCalls + input.singleCalls
        val destAfterSecond    = dest.clone()
        val thirdRead          = source.read(dest, 0, 1)
        val callsAfterThird    = input.bulkCalls + input.singleCalls
        val thirdByte          = dest(0)
        val rest               = source.readAll()
        assertTrue(
          readsAtStart == 0,
          startPos == 0,
          startLim == 0,
          available0 == 0,
          readsAfterMetadata == 0,
          firstRead == 1,
          callsAfterFirst == 1,
          servedAfterFirst == 4,
          limitAfterFirst == 4,
          secondRead == 3,
          callsAfterSecond == 1,
          Arrays.equals(destAfterSecond, Array[Byte](2, 3, 4)),
          thirdRead == 1,
          callsAfterThird == 2,
          thirdByte == 5,
          Arrays.equals(rest, Array[Byte](6, 7, 8, 9, 10)),
          input.bulkCalls == 4,
          input.singleCalls == 0
        )
      },
      test("fromInputStream falls back to single-byte reads when bulk reads always return zero") {
        val data   = Array[Byte](1, 2, 3, 4, 5)
        val input  = new BulkZeroInputStream(data)
        val source = ByteSource.fromInputStream(input, 4)
        val all    = source.readAll()
        assertTrue(
          Arrays.equals(all, data),
          input.bulkCalls == data.length + 1,
          input.singleCalls == data.length,
          source.isLast
        )
      },
      test("input stream source propagates read failures without consuming bytes and resumes after recovery") {
        val data         = Array[Byte](1, 2, 3, 4, 5)
        val input1       = new RecordingInputStream(data)
        val source1      = ByteSource.fromInputStream(input1, 2)
        val readsAtStart = input1.bulkCalls + input1.singleCalls
        input1.failuresLeft = 1
        val firstFailure           = throwsIOException(source1.readAll())
        val stateAfterFirstFailure = (source1.position, source1.limit)
        val recovered1             = source1.readAll()

        val input2    = new RecordingInputStream(data)
        val source2   = ByteSource.fromInputStream(input2, 2)
        val dest      = new Array[Byte](2)
        val firstRead = source2.read(dest, 0, 2)
        input2.failuresLeft = 1
        val secondFailure           = throwsIOException(source2.read(new Array[Byte](1), 0, 1))
        val stateAfterSecondFailure = (source2.position, source2.limit)
        val recovered2              = source2.readAll()

        val input3  = new RecordingInputStream(data)
        val stream3 = ByteSource.fromInputStream(input3, 2).asInputStream
        input3.failuresLeft = 1
        val streamFailure = throwsIOException(stream3.read())
        val recovered3    = drain(stream3)

        assertTrue(
          readsAtStart == 0,
          firstFailure,
          stateAfterFirstFailure == ((0, 0)),
          Arrays.equals(recovered1, data),
          firstRead == 2,
          Arrays.equals(dest, Array[Byte](1, 2)),
          secondFailure,
          stateAfterSecondFailure == ((2, 2)),
          Arrays.equals(recovered2, Array[Byte](3, 4, 5)),
          streamFailure,
          Arrays.equals(recovered3, data),
          input1.closeCalls == 0 && input2.closeCalls == 0 && input3.closeCalls == 0
        )
      },
      test("chunked result resets an oversized segment even when nothing was written") {
        val sink = ByteSink.chunked(4)
        sink.ensureWritable(64)
        val oversizedLimit = sink.limit
        val empty          = sink.result()
        val resetLimit     = sink.limit
        val resetPosition  = sink.position
        val batch          = Array.tabulate[Byte](6)(i => i.toByte)
        sink.write(batch, 0, batch.length)
        val afterBatch      = sink.result().toArray[Byte]
        val limitAfterBatch = sink.limit
        sink.ensureWritable(32)
        val limitBeforePartial = sink.limit
        sink.writeByte(9)
        val partial = sink.result().toArray[Byte]
        assertTrue(
          oversizedLimit == 64,
          empty.isEmpty,
          resetLimit == 4,
          resetPosition == 0,
          Arrays.equals(afterBatch, batch),
          limitAfterBatch == 4,
          limitBeforePartial == 32,
          Arrays.equals(partial, Array[Byte](9)),
          sink.limit == 4
        )
      },
      test("chunked sink keeps many tiny segments ordered and isolates repeated result batches") {
        val sink          = ByteSink.chunked(1)
        val firstExpected = Array.tabulate[Byte](512)(i => (i % 113).toByte)
        var i             = 0
        while (i < firstExpected.length) {
          sink.writeByte(firstExpected(i))
          i += 1
        }
        val first          = sink.result().toArray[Byte]
        val secondCall     = sink.result()
        val secondExpected = Array.tabulate[Byte](257)(i => ((i + 3) % 251).toByte)
        sink.write(secondExpected, 0, secondExpected.length)
        val second = sink.result().toArray[Byte]
        assertTrue(
          Arrays.equals(first, firstExpected),
          secondCall.isEmpty,
          Arrays.equals(second, secondExpected),
          sink.position == 0,
          sink.limit == 1
        )
      },
      test("growing sink grows across many small writes and reset keeps its backing capacity") {
        val expected = Array.tabulate[Byte](4096)(i => ((i * 31) % 251).toByte)
        val sink     = ByteSink.growing(0)
        var offset   = 0
        while (offset < expected.length) {
          val count = math.min(17, expected.length - offset)
          sink.write(expected, offset, count)
          offset += count
        }
        val actual   = sink.toArray
        val backing  = sink.array
        val capacity = sink.limit
        sink.reset()
        val sameBacking = sink.array eq backing
        val sameLimit   = sink.limit == capacity
        assertTrue(
          Arrays.equals(actual, expected),
          capacity >= expected.length,
          sink.position == 0,
          sameBacking,
          sameLimit,
          sink.toArray.isEmpty
        )
      },
      test("growing sink rejects capacity overflow above Int.MaxValue without allocating") {
        val sink = ByteSink.growing(1)
        sink.writeByte(7)
        val overflow =
          try {
            sink.ensureWritable(Int.MaxValue)
            false
          } catch {
            case _: OutOfMemoryError => true
          }
        val fixedOverflow = throwsBufferOverflow(ByteSink.fixed(Array[Byte](1)).ensureWritable(Int.MaxValue))
        assertTrue(overflow, fixedOverflow, sink.position == 1, Arrays.equals(sink.toArray, Array[Byte](7)))
      },
      test("readAll rejects a logical total above Int.MaxValue without allocating") {
        final class OversizedSource extends ByteSource {
          private val tiny                         = Array[Byte](1)
          private var second                       = false
          def unsafeArray: Array[Byte]             = tiny
          def position: Int                        = 0
          def limit: Int                           = if (second) Int.MaxValue else 1
          def consume(absolutePosition: Int): Unit = ()
          def isLast: Boolean                      = false
          def advance(): Boolean                   =
            if (!second) { second = true; true }
            else false
        }
        val overflow =
          try {
            new OversizedSource().readAll()
            false
          } catch {
            case _: OutOfMemoryError => true
          }
        assertTrue(overflow)
      }
    )
  )
}
