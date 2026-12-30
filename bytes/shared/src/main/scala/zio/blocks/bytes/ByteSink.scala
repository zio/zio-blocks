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

import java.io.OutputStream
import java.nio.BufferOverflowException
import scala.collection.mutable.ArrayBuffer
import zio.blocks.chunk.Chunk

/**
 * A mutable output sink that exposes a contiguous writable region `[position,
 * limit)` of its current backing `array`. An encoder may write directly into
 * that region and then call [[commit]] with the new absolute position, or it
 * may call `write`, `write` for a `Chunk`, [[writeByte]] or `writeUtf8` and let
 * the sink copy and commit for it.
 *
 * ==Region contract==
 *
 * `array`, `position` and `limit` describe the current region only. A call to
 * [[ensureWritable]] may grow the backing array or rotate to a new one (for
 * example a chunked sink starts a new segment), so a cached `array` reference
 * or region bounds are never valid across it: read `array`, `position` and
 * `limit` again after every [[ensureWritable]]. [[commit]] accepts an absolute
 * index in the current `array` between the current `position` and `limit`
 * (inclusive), so commits are monotonic within a region; a position below the
 * current one or above `limit` throws `IndexOutOfBoundsException` and leaves
 * the sink unchanged. A position from before a rotation is not valid after it.
 *
 * ==Writes and errors==
 *
 * The bulk `write` methods validate their range first and throw
 * `IndexOutOfBoundsException` for a negative offset or length or a range past
 * the source array. They then write bytes in order and commit the new position;
 * they never move the position backwards or restart the buffer. A sink that
 * cannot obtain room throws `java.nio.BufferOverflowException` from
 * [[ensureWritable]] (the fixed sink does this before copying any byte of the
 * operation, leaving position and array unchanged; a growing sink grows, and
 * the chunked and flushing sinks rotate or drain as needed). Passing a negative
 * `minimum` to [[ensureWritable]] throws `IllegalArgumentException`.
 *
 * ==UTF-8==
 *
 * `writeUtf8` encodes directly into the sink without an intermediate byte array
 * on valid input. Its bytes match `String#getBytes(StandardCharsets.UTF_8)` on
 * the JVM for every input, including malformed UTF-16: an unpaired high or low
 * surrogate, or a high surrogate not followed by a low surrogate, is encoded as
 * a single `?` (`0x3f`) byte, while a valid surrogate pair is encoded as one
 * four-byte sequence. `writeUtf8(value, from, to)` encodes the substring
 * `[from, to)` with the same rules, using single-region writes by default and
 * streaming across regions on the chunked and flushing sinks. If a
 * single-region encode would need more than `Int.MaxValue` bytes, it throws
 * `OutOfMemoryError` before writing.
 *
 * ==Flush and stream view==
 *
 * [[flush]] is a no-op by default; a buffered sink overrides it to push pending
 * bytes to its destination without closing that destination. [[asOutputStream]]
 * returns a `java.io.OutputStream` view whose writes go to this sink, whose
 * `flush()` calls [[flush]], and whose `close()` calls [[flush]] only: it never
 * closes the sink or an underlying destination, so a destination stream stays
 * open after the view is closed.
 */
trait ByteSink {

  /**
   * The current backing array, never copied. It may change on
   * [[ensureWritable]].
   */
  def array: Array[Byte]

  /** The current absolute write position in [[array]]. */
  def position: Int

  /** The exclusive upper bound of the writable region in [[array]]. */
  def limit: Int

  /**
   * Advances the current write position to `absolutePosition`, an absolute
   * index in the current [[array]].
   *
   * @throws java.lang.IndexOutOfBoundsException
   *   if `absolutePosition` is less than the current [[position]] or greater
   *   than [[limit]]; the position is left unchanged
   */
  def commit(absolutePosition: Int): Unit

  /**
   * Ensures that at least `minimum` bytes can be written starting at the
   * current [[position]], that is `limit - position >= minimum` on return.
   *
   * The call may grow the backing array or rotate to a new array and region;
   * callers must re-read [[array]], [[position]] and [[limit]] afterwards.
   *
   * @throws java.lang.IllegalArgumentException
   *   if `minimum` is negative
   * @throws java.nio.BufferOverflowException
   *   if the sink has a fixed capacity that cannot hold `minimum` more bytes
   */
  def ensureWritable(minimum: Int): Unit

  /**
   * Copies `length` bytes from `bytes` starting at `offset` and commits the new
   * position. A zero length writes nothing.
   *
   * The default implementation validates the source range, asks
   * [[ensureWritable]] for the whole `length`, copies once and commits. A fixed
   * sink therefore throws `BufferOverflowException` before copying when the
   * bytes do not all fit. The chunked and flushing sinks override this to split
   * a large write across consecutive regions without restarting it.
   *
   * @throws java.lang.NullPointerException
   *   if `bytes` is null
   * @throws java.lang.IndexOutOfBoundsException
   *   if `offset` or `length` is negative, or the range is out of bounds for
   *   `bytes`
   */
  def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
    ByteSink.checkRange(bytes, offset, length)
    if (length > 0) {
      ensureWritable(length)
      val arr = array
      val p   = position
      System.arraycopy(bytes, offset, arr, p, length)
      commit(p + length)
    }
  }

  /**
   * Copies all bytes of `chunk` in order and commits the new position. This is
   * equivalent to a bulk `write` of `chunk.length` bytes.
   *
   * @throws java.lang.NullPointerException
   *   if `chunk` is null
   */
  def write(chunk: Chunk[Byte]): Unit = {
    if (chunk eq null) throw new NullPointerException("chunk")
    val len = chunk.length
    if (len > 0) {
      ensureWritable(len)
      val arr = array
      val p   = position
      var i   = 0
      while (i < len) {
        arr(p + i) = chunk(i)
        i += 1
      }
      commit(p + len)
    }
  }

  /** Writes one byte at the current position and commits it. */
  def writeByte(value: Byte): Unit = {
    ensureWritable(1)
    val arr = array
    val p   = position
    arr(p) = value
    commit(p + 1)
  }

  /**
   * Encodes `value` as UTF-8 directly into the sink and commits the encoded
   * bytes. Malformed surrogate handling matches `String#getBytes(UTF_8)`; see
   * the class documentation. The default implementation computes the encoded
   * length, asks [[ensureWritable]] for all of it, encodes into that one region
   * without allocating an intermediate array, and commits.
   *
   * The chunked and flushing sinks override this to encode across successive
   * regions, so a long string does not force one oversized buffer.
   */
  def writeUtf8(value: String): Unit =
    if (value eq null) throw new NullPointerException("value")
    else writeUtf8(value, 0, value.length)

  /**
   * Encodes the substring `value.substring(from, to)` as UTF-8 directly into
   * the sink and commits the encoded bytes. The bytes match
   * `value.substring(from, to).getBytes(UTF_8)`, including malformed UTF-16
   * surrogates at the slice boundaries; see the class documentation.
   *
   * The range `[from, to)` is validated before any byte is written. The default
   * implementation computes the encoded length of the range, asks
   * [[ensureWritable]] for all of it, encodes into that one region without
   * allocating an intermediate substring or byte array, and commits. The
   * chunked and flushing sinks override this to encode across successive
   * regions.
   *
   * @throws java.lang.NullPointerException
   *   if `value` is null
   * @throws java.lang.IndexOutOfBoundsException
   *   if `from < 0`, `to < from`, or `to > value.length`; the sink is left
   *   unchanged
   */
  def writeUtf8(value: String, from: Int, to: Int): Unit = {
    Utf8.checkRange(value, from, to)
    val total = Utf8.length(value, from, to)
    if (total > 0) {
      ensureWritable(total)
      val arr = array
      val p   = position
      Utf8.encode(value, from, to, arr, p)
      commit(p + total)
    }
  }

  /**
   * Pushes any bytes buffered by the sink to its destination. The default
   * implementation does nothing; a buffered sink overrides it. It never closes
   * the destination.
   */
  def flush(): Unit = ()

  /**
   * Returns a `java.io.OutputStream` view over this sink. Its `flush()` calls
   * [[flush]] and its `close()` calls [[flush]] only, so it never closes the
   * sink or an underlying destination. The view has no separate closed state.
   */
  def asOutputStream: OutputStream = new OutputStream {
    override def write(b: Int): Unit                             = ByteSink.this.writeByte(b.toByte)
    override def write(b: Array[Byte], off: Int, len: Int): Unit = ByteSink.this.write(b, off, len)
    override def flush(): Unit                                   = ByteSink.this.flush()
    override def close(): Unit                                   = ByteSink.this.flush()
  }

  /**
   * Encodes the substring `[from, to)` of `value` across whatever regions
   * [[ensureWritable]] provides, using each region until the next character
   * does not fit and then rotating. No intermediate byte array is allocated.
   */
  protected final def writeUtf8Streaming(value: String, from: Int, to: Int): Unit = {
    Utf8.checkRange(value, from, to)
    if (from < to) {
      var arr = array
      var p   = position
      var lim = limit
      var i   = from
      while (i < to) {
        val c    = value.charAt(i).toInt
        var cp   = 0
        val need =
          if (c < 0x80) 1
          else if (c < 0x800) 2
          else if (c >= 0xd800 && c <= 0xdbff) {
            if (i + 1 < to) {
              val d = value.charAt(i + 1).toInt
              if (d >= 0xdc00 && d <= 0xdfff) {
                cp = 0x10000 + ((c - 0xd800) << 10) + (d - 0xdc00)
                4
              } else 1
            } else 1
          } else if (c >= 0xdc00 && c <= 0xdfff) 1
          else 3
        if (lim - p < need) {
          commit(p)
          ensureWritable(need)
          arr = array
          p = position
          lim = limit
        }
        if (c < 0x80) {
          arr(p) = c.toByte
          p += 1
          i += 1
        } else if (c < 0x800) {
          arr(p) = (0xc0 | (c >> 6)).toByte
          arr(p + 1) = (0x80 | (c & 0x3f)).toByte
          p += 2
          i += 1
        } else if (cp != 0) {
          arr(p) = (0xf0 | (cp >> 18)).toByte
          arr(p + 1) = (0x80 | ((cp >> 12) & 0x3f)).toByte
          arr(p + 2) = (0x80 | ((cp >> 6) & 0x3f)).toByte
          arr(p + 3) = (0x80 | (cp & 0x3f)).toByte
          p += 4
          i += 2
        } else if (c >= 0xd800 && c <= 0xdfff) {
          arr(p) = Utf8.Replacement
          p += 1
          i += 1
        } else {
          arr(p) = (0xe0 | (c >> 12)).toByte
          arr(p + 1) = (0x80 | ((c >> 6) & 0x3f)).toByte
          arr(p + 2) = (0x80 | (c & 0x3f)).toByte
          p += 3
          i += 1
        }
      }
      commit(p)
    }
  }
}

/** Factories for [[ByteSink]]. */
object ByteSink {

  /**
   * A reusable, resettable sink backed by a growable array. Call [[reset]]
   * before each value and [[toArray]] to obtain a fresh copy of the bytes
   * written since the last reset. Growing preserves already committed bytes and
   * never rotates; [[array]] exposes the backing array without copying. The
   * initial backing array is allocated eagerly by the factory, and
   * `ensureWritable` throws `OutOfMemoryError` when `position + minimum` would
   * exceed `Int.MaxValue`.
   */
  final class Growing private[bytes] (
    private var buf: Array[Byte],
    private var pos: Int,
    private var lim: Int
  ) extends ByteSink {

    /**
     * The current backing array, never copied; it may be replaced when it
     * grows.
     */
    def array: Array[Byte] = buf

    /** The current absolute write position in [[array]]. */
    def position: Int = pos

    /** The exclusive upper bound of the writable region in [[array]]. */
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
      if (required > lim.toLong) {
        if (required > Int.MaxValue) throw new OutOfMemoryError("byte sink capacity exceeds Int.MaxValue")
        grow(required.toInt)
      }
    }

    /**
     * Resets the write position to `0`, keeping the current capacity and
     * contents ignored.
     */
    def reset(): Unit =
      pos = 0

    /** Returns a fresh copy of the bytes written since the last reset. */
    def toArray: Array[Byte] = java.util.Arrays.copyOf(buf, pos)

    private def grow(required: Int): Unit = {
      var newCapacity = if (buf.length == 0) 16 else buf.length
      while (newCapacity < required) {
        val doubled = newCapacity << 1
        newCapacity = if (doubled > newCapacity) math.min(doubled, Int.MaxValue) else Int.MaxValue
      }
      buf = java.util.Arrays.copyOf(buf, newCapacity)
      lim = newCapacity
    }
  }

  /**
   * A sink over a caller-owned array that never grows. The writable region is
   * `[from, to)` of `array`; `position` starts at `from` and `limit` is `to`.
   * Bytes outside `[from, to)` are never written by the sink. Every operation
   * that would advance past `to` throws `java.nio.BufferOverflowException`
   * before copying or committing, so a failed bulk write leaves position and
   * array unchanged.
   *
   * The array is not copied or owned by the sink; the caller controls it and
   * must not resize it. Direct writes through [[array]] followed by [[commit]]
   * are the caller's responsibility.
   */
  final class Fixed private[bytes] (
    private val buf: Array[Byte],
    from: Int,
    private val to: Int
  ) extends ByteSink {

    private var pos: Int = from

    /** The caller-owned backing array, never copied. */
    def array: Array[Byte] = buf

    /** The current absolute write position in `[from, to)`. */
    def position: Int = pos

    /** The exclusive upper bound `to` of the writable region. */
    def limit: Int = to

    def commit(absolutePosition: Int): Unit = {
      if (absolutePosition < pos || absolutePosition > to) {
        throw new IndexOutOfBoundsException(
          "commit position " + absolutePosition + " out of bounds [" + pos + ", " + to + "]"
        )
      }
      pos = absolutePosition
    }

    def ensureWritable(minimum: Int): Unit = {
      if (minimum < 0) throw new IllegalArgumentException("minimum must be non-negative, got " + minimum)
      if (minimum > to - pos) throw new BufferOverflowException
    }
  }

  /**
   * A sink that accumulates bytes into segments of `segmentSize` bytes.
   *
   * A segment that fills is sealed into an immutable `Chunk[Byte]` snapshot: a
   * full segment is wrapped without copying and then abandoned so it is never
   * mutated again, while a partially used segment is copied into a fresh
   * exact-length array so no mutable backing is exposed. [[ensureWritable]] may
   * rotate to a new segment; if `minimum` exceeds `segmentSize`, the new
   * segment is allocated with at least `minimum` bytes so the requested
   * contiguous region exists.
   *
   * [[result]] transfers all bytes accumulated since creation or the previous
   * `result` call into a single `Chunk[Byte]` (linking the sealed segment
   * chunks without copying them), consumes the current segment, and resets the
   * sink to accumulate a new result. The returned chunk is an immutable
   * snapshot and is not affected by later writes. If no bytes are pending,
   * `result` returns `Chunk.empty`. The first segment of `segmentSize` bytes is
   * allocated eagerly on construction; `segmentSize` has no additional upper
   * cap beyond the platform array limit, so a huge caller-supplied value may
   * throw `OutOfMemoryError`.
   */
  final class Chunked private[bytes] (private val segmentSize: Int) extends ByteSink {
    private val completed        = new ArrayBuffer[Chunk[Byte]]()
    private var buf: Array[Byte] = new Array[Byte](segmentSize)
    private var pos: Int         = 0
    private var lim: Int         = segmentSize

    /**
     * The current segment's backing array; it changes when the sink rotates.
     */
    def array: Array[Byte] = buf

    /** The current absolute write position in the current segment. */
    def position: Int = pos

    /** The exclusive upper bound of the current segment. */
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
      if (minimum > lim - pos) {
        sealCurrent()
        val capacity = if (minimum > segmentSize) minimum else segmentSize
        buf = new Array[Byte](capacity)
        pos = 0
        lim = capacity
      }
    }

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      ByteSink.checkRange(bytes, offset, length)
      var src       = offset
      var remaining = length
      while (remaining > 0) {
        if (pos == lim) ensureWritable(1)
        val room = lim - pos
        val n    = if (remaining < room) remaining else room
        System.arraycopy(bytes, src, buf, pos, n)
        pos += n
        src += n
        remaining -= n
      }
    }

    override def write(chunk: Chunk[Byte]): Unit = {
      if (chunk eq null) throw new NullPointerException("chunk")
      val len = chunk.length
      var i   = 0
      while (i < len) {
        if (pos == lim) ensureWritable(1)
        val room = lim - pos
        val n    = if (len - i < room) len - i else room
        var j    = 0
        while (j < n) {
          buf(pos + j) = chunk(i + j)
          j += 1
        }
        pos += n
        i += n
      }
    }

    override def writeUtf8(value: String, from: Int, to: Int): Unit = writeUtf8Streaming(value, from, to)

    /**
     * Returns all bytes accumulated since creation or the previous `result`
     * call as one `Chunk[Byte]`, seals and consumes the current segment, and
     * resets the sink for the next batch, including returning an oversized
     * current segment to `segmentSize`. The returned chunk is independent of
     * later writes.
     */
    def result(): Chunk[Byte] = {
      var acc: Chunk[Byte] = Chunk.empty[Byte]
      var i                = 0
      while (i < completed.length) {
        acc = acc ++ completed(i)
        i += 1
      }
      if (pos > 0) {
        if (pos == buf.length) {
          acc = acc ++ Chunk.fromArray(buf)
          buf = new Array[Byte](segmentSize)
        } else {
          acc = acc ++ Chunk.fromArray(java.util.Arrays.copyOf(buf, pos))
          if (buf.length != segmentSize) buf = new Array[Byte](segmentSize)
        }
        lim = buf.length
        pos = 0
      } else if (buf.length != segmentSize) {
        buf = new Array[Byte](segmentSize)
        lim = segmentSize
      }
      completed.clear()
      acc
    }

    private def sealCurrent(): Unit =
      if (pos > 0) {
        val chunk =
          if (pos == buf.length) Chunk.fromArray(buf)
          else Chunk.fromArray(java.util.Arrays.copyOf(buf, pos))
        completed.addOne(chunk)
      }
  }

  /**
   * A buffered sink that writes to an `OutputStream`. Bytes are buffered in a
   * buffer of `bufferSize` bytes; when the buffer is full (or
   * [[ensureWritable]] needs more room than remains), the buffered bytes are
   * written to the output with `OutputStream#write`. Writing buffered bytes
   * does not call `OutputStream#flush`; the explicit [[flush]] drains the
   * buffer and then calls `output.flush()`.
   *
   * This sink never closes `output`. Closing the stream returned by
   * [[asOutputStream]] only calls [[flush]], so `output` remains open. If
   * [[ensureWritable]] asks for more than the current buffer capacity, the
   * buffer grows to at least that size for the current region. The initial
   * buffer of `bufferSize` bytes is allocated eagerly on construction;
   * `bufferSize` (and an oversized `ensureWritable` request) has no additional
   * upper cap beyond the platform array limit, so a huge caller-supplied size
   * may throw `OutOfMemoryError`.
   */
  final class FlushingTo private[bytes] (private val out: OutputStream, bufferSize: Int) extends ByteSink {
    private var buf: Array[Byte] = new Array[Byte](bufferSize)
    private var pos: Int         = 0
    private var lim: Int         = bufferSize

    /**
     * The current buffer array; it changes only if [[ensureWritable]] grows it.
     */
    def array: Array[Byte] = buf

    /** The current absolute write position in the buffer. */
    def position: Int = pos

    /** The exclusive upper bound of the current buffer region. */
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
      if (minimum > lim - pos) {
        drain()
        if (minimum > lim) {
          buf = new Array[Byte](minimum)
          lim = minimum
        }
      }
    }

    /**
     * Drains buffered bytes to `out`, then calls `out.flush()`; never closes
     * `out`.
     */
    override def flush(): Unit = {
      drain()
      out.flush()
    }

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      ByteSink.checkRange(bytes, offset, length)
      var src       = offset
      var remaining = length
      while (remaining > 0) {
        if (pos == lim) drain()
        val room = lim - pos
        val n    = if (remaining < room) remaining else room
        System.arraycopy(bytes, src, buf, pos, n)
        pos += n
        src += n
        remaining -= n
      }
    }

    override def write(chunk: Chunk[Byte]): Unit = {
      if (chunk eq null) throw new NullPointerException("chunk")
      val len = chunk.length
      var i   = 0
      while (i < len) {
        if (pos == lim) drain()
        val room = lim - pos
        val n    = if (len - i < room) len - i else room
        var j    = 0
        while (j < n) {
          buf(pos + j) = chunk(i + j)
          j += 1
        }
        pos += n
        i += n
      }
    }

    override def writeUtf8(value: String, from: Int, to: Int): Unit = writeUtf8Streaming(value, from, to)

    private def drain(): Unit =
      if (pos > 0) {
        out.write(buf, 0, pos)
        pos = 0
      }
  }

  /**
   * Returns a growable, resettable sink whose backing array starts with
   * `initialCapacity` bytes, allocated eagerly. `initialCapacity` must be
   * non-negative. There is no arbitrary upper cap beyond the platform array
   * limit, so a huge caller-supplied value may throw `OutOfMemoryError`; bound
   * it when it comes from untrusted input.
   */
  def growing(initialCapacity: Int = 256): Growing = {
    if (initialCapacity < 0) {
      throw new IllegalArgumentException("initialCapacity must be non-negative, got " + initialCapacity)
    }
    val buffer = new Array[Byte](initialCapacity)
    new Growing(buffer, 0, initialCapacity)
  }

  /**
   * Returns a fixed sink that writes into the whole of `array` starting at
   * position `0`, without growing or copying it. `array` must not be null.
   */
  def fixed(array: Array[Byte]): Fixed = {
    require(array ne null, "array must not be null")
    new Fixed(array, 0, array.length)
  }

  /**
   * Returns a fixed sink over the caller-owned `array` whose writable region is
   * `[from, to)`: position starts at `from`, limit is `to`, and the sink never
   * grows beyond `to`. `array` must not be null,
   * `0 <= from <= to <= array.length` must hold, or `IllegalArgumentException`
   * is thrown.
   */
  def fixed(array: Array[Byte], from: Int, to: Int): Fixed = {
    require(array ne null, "array must not be null")
    require(from >= 0, "from " + from + " must be non-negative")
    require(to <= array.length, "to " + to + " exceeds array length " + array.length)
    require(from <= to, "from " + from + " must not exceed to " + to)
    new Fixed(array, from, to)
  }

  /**
   * Returns a segmented sink that seals completed segments into immutable
   * chunks. `segmentSize` must be positive, or `IllegalArgumentException` is
   * thrown. The first segment is allocated eagerly and there is no arbitrary
   * upper cap on `segmentSize` beyond the platform array limit, so a huge
   * caller-supplied value may throw `OutOfMemoryError`; bound it when it comes
   * from untrusted input.
   */
  def chunked(segmentSize: Int = 8192): Chunked = {
    require(segmentSize > 0, "segmentSize must be positive, got " + segmentSize)
    new Chunked(segmentSize)
  }

  /**
   * Returns a buffered sink that writes to `output` without ever closing it.
   * `output` must not be null and `bufferSize` must be positive, or
   * `IllegalArgumentException` is thrown. The buffer is allocated eagerly and
   * there is no arbitrary upper cap on `bufferSize` beyond the platform array
   * limit, so a huge caller-supplied value may throw `OutOfMemoryError`; bound
   * it when it comes from untrusted input.
   */
  def flushingTo(output: OutputStream, bufferSize: Int = 8192): FlushingTo = {
    require(output ne null, "output must not be null")
    require(bufferSize > 0, "bufferSize must be positive, got " + bufferSize)
    new FlushingTo(output, bufferSize)
  }

  private[bytes] def checkRange(bytes: Array[Byte], offset: Int, length: Int): Unit = {
    if (bytes eq null) throw new NullPointerException("bytes")
    if (offset < 0 || length < 0 || offset.toLong + length.toLong > bytes.length.toLong) {
      throw new IndexOutOfBoundsException(
        "offset " + offset + " and length " + length + " out of bounds for array of length " + bytes.length
      )
    }
  }
}

private[bytes] object Utf8 {
  val Replacement: Byte = 63.toByte

  def checkRange(value: String, from: Int, to: Int): Unit = {
    if (value eq null) throw new NullPointerException("value")
    val n = value.length
    if (from < 0 || to < from || to > n) {
      throw new IndexOutOfBoundsException(
        "slice [" + from + ", " + to + ") out of bounds for string of length " + n
      )
    }
  }

  def length(value: String, from: Int, to: Int): Int = {
    var i   = from
    var len = 0L
    while (i < to) {
      val c = value.charAt(i).toInt
      if (c < 0x80) {
        len += 1
        i += 1
      } else if (c < 0x800) {
        len += 2
        i += 1
      } else if (c >= 0xd800 && c <= 0xdbff) {
        if (i + 1 < to) {
          val d = value.charAt(i + 1).toInt
          if (d >= 0xdc00 && d <= 0xdfff) {
            len += 4
            i += 2
          } else {
            len += 1
            i += 1
          }
        } else {
          len += 1
          i += 1
        }
      } else if (c >= 0xdc00 && c <= 0xdfff) {
        len += 1
        i += 1
      } else {
        len += 3
        i += 1
      }
    }
    if (len > Int.MaxValue) throw new OutOfMemoryError("UTF-8 encoded length exceeds Int.MaxValue")
    len.toInt
  }

  def encode(value: String, from: Int, to: Int, dest: Array[Byte], start: Int): Unit = {
    var i = from
    var p = start
    while (i < to) {
      val c = value.charAt(i).toInt
      if (c < 0x80) {
        dest(p) = c.toByte
        p += 1
        i += 1
      } else if (c < 0x800) {
        dest(p) = (0xc0 | (c >> 6)).toByte
        dest(p + 1) = (0x80 | (c & 0x3f)).toByte
        p += 2
        i += 1
      } else if (c >= 0xd800 && c <= 0xdbff) {
        if (i + 1 < to) {
          val d = value.charAt(i + 1).toInt
          if (d >= 0xdc00 && d <= 0xdfff) {
            val cp = 0x10000 + ((c - 0xd800) << 10) + (d - 0xdc00)
            dest(p) = (0xf0 | (cp >> 18)).toByte
            dest(p + 1) = (0x80 | ((cp >> 12) & 0x3f)).toByte
            dest(p + 2) = (0x80 | ((cp >> 6) & 0x3f)).toByte
            dest(p + 3) = (0x80 | (cp & 0x3f)).toByte
            p += 4
            i += 2
          } else {
            dest(p) = Replacement
            p += 1
            i += 1
          }
        } else {
          dest(p) = Replacement
          p += 1
          i += 1
        }
      } else if (c >= 0xdc00 && c <= 0xdfff) {
        dest(p) = Replacement
        p += 1
        i += 1
      } else {
        dest(p) = (0xe0 | (c >> 12)).toByte
        dest(p + 1) = (0x80 | ((c >> 6) & 0x3f)).toByte
        dest(p + 2) = (0x80 | (c & 0x3f)).toByte
        p += 3
        i += 1
      }
    }
  }
}
