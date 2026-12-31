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

import java.io.InputStream
import zio.blocks.chunk.Chunk

/**
 * A forward-only source of bytes exposed as a sequence of borrowed contiguous
 * regions. The caller reads the current region from [[unsafeArray]] between
 * [[position]] (inclusive) and [[limit]] (exclusive), reports consumed bytes
 * with [[consume]], and calls [[advance]] after the region is exhausted to move
 * to the next non-empty segment.
 *
 * ==Ownership and lifetime==
 *
 * [[unsafeArray]] is borrowed and is never copied. A consumer must not modify
 * that array, must not inspect or rely on bytes outside `[position, limit)`,
 * and must not retain the array or any reference to its contents after the call
 * returns (and for a region exposed by a source, after that region is consumed
 * or advanced past). The same backing array may be reused and overwritten for
 * later segments. [[read]] copies bytes out and [[readAll]] returns a fresh
 * caller-owned array, so neither transfers ownership of the source array.
 *
 * ==Exhaustion and advancement==
 *
 * A region is exhausted when `position == limit`. [[consume]] accepts only an
 * absolute position between the current [[position]] and [[limit]], so
 * consumption is monotonic and never moves backwards. [[advance]] must be
 * called only when the current region is exhausted; it skips empty segments and
 * returns `true` only after installing a non-empty next region, or `false` when
 * no bytes remain. [[isLast]] returns `true` only when the current region is
 * the final segment; returning a conservative `false` (more data may follow) is
 * always allowed. Calling [[advance]] while the current region is not exhausted
 * throws an `IllegalStateException`.
 */
trait ByteSource {

  /**
   * The backing array of the current region, borrowed and never copied. It must
   * not be modified or retained, and bytes outside `[position, limit)` must not
   * be inspected or relied upon. The array may be overwritten after advancing.
   */
  def unsafeArray: Array[Byte]

  /** The absolute offset in [[unsafeArray]] of the next unread byte. */
  def position: Int

  /**
   * The exclusive upper bound of the current readable region in
   * [[unsafeArray]].
   */
  def limit: Int

  /**
   * Advances the current read position to `absolutePosition`. The position must
   * be between the current [[position]] and [[limit]], so consumption is
   * monotonic: the position never moves backwards.
   *
   * @throws java.lang.IndexOutOfBoundsException
   *   if `absolutePosition` is outside `[position, limit]`.
   */
  def consume(absolutePosition: Int): Unit

  /**
   * Returns `true` when no segments follow the current region. A conservative
   * `false` is allowed when the source cannot know without pulling more data; a
   * `true` value promises there are no further bytes after the current region.
   */
  def isLast: Boolean

  /**
   * Moves to the next non-empty segment after the current region has been
   * exhausted. Empty segments are skipped safely, and `true` is returned only
   * when a non-empty region is installed. Returns `false` when no bytes remain;
   * once no bytes remain this keeps returning `false`.
   *
   * @throws java.lang.IllegalStateException
   *   if the current region is not exhausted (`position != limit`).
   */
  def advance(): Boolean

  /**
   * Copies up to `length` bytes from the remaining source into `bytes` starting
   * at `offset`, consuming each byte read. Reads may cross segment boundaries
   * and advance the source as needed. Empty segments are skipped, so a positive
   * `length` never returns `0`.
   *
   * @return
   *   the number of bytes copied (`1` to `length`), `-1` when the source is
   *   exhausted, or `0` when `length` is `0`.
   * @throws java.lang.NullPointerException
   *   if `bytes` is `null`.
   * @throws java.lang.IndexOutOfBoundsException
   *   if `offset` or `length` is negative, or `offset + length` exceeds
   *   `bytes.length` (even when `length` is `0`).
   */
  def read(bytes: Array[Byte], offset: Int, length: Int): Int = {
    if (bytes eq null) throw new NullPointerException("bytes")
    if (offset < 0 || length < 0 || offset > bytes.length - length) {
      throw new IndexOutOfBoundsException(
        "offset " + offset + " and length " + length + " out of bounds for array of length " + bytes.length
      )
    }
    if (length == 0) return 0
    var total = 0
    var more  = true
    while (more) {
      val pos = position
      val lim = limit
      if (pos < lim) {
        val n = Math.min(lim - pos, length - total)
        System.arraycopy(unsafeArray, pos, bytes, offset + total, n)
        consume(pos + n)
        total += n
        if (total == length) return total
      }
      more = !isLast && advance()
    }
    if (total > 0) total else -1
  }

  /**
   * Consumes all remaining bytes and returns them in a fresh, caller-owned
   * array. The returned array is never the source's backing array and may be
   * modified freely. Returns an empty array when the source is already
   * exhausted.
   *
   * @throws java.lang.OutOfMemoryError
   *   if the remaining bytes across all segments exceed `Int.MaxValue`
   */
  def readAll(): Array[Byte] = {
    var result = new Array[Byte](0)
    var size   = 0
    var more   = true
    while (more) {
      val pos = position
      val lim = limit
      if (pos < lim) {
        val n        = lim - pos
        val required = size.toLong + n.toLong
        if (required > Int.MaxValue) throw new OutOfMemoryError("byte source exceeds Int.MaxValue bytes")
        val req = required.toInt
        if (req > result.length) {
          var capacity = if (result.length == 0) req else result.length
          while (capacity < req) {
            capacity = if (capacity > (Int.MaxValue >> 1)) req else capacity << 1
          }
          result = java.util.Arrays.copyOf(result, capacity)
        }
        System.arraycopy(unsafeArray, pos, result, size, n)
        consume(lim)
        size = req
      }
      more = !isLast && advance()
    }
    if (size == result.length) result else java.util.Arrays.copyOf(result, size)
  }

  /**
   * Returns a non-closing `InputStream` view of the remaining bytes. Each call
   * creates a new view sharing this source's forward-only position. Closing the
   * view is a no-op: it neither closes this source nor any underlying input
   * stream, and reads may continue. `read` follows the same validation and EOF
   * contract as [[ByteSource.read]], but copies only from the current region
   * and returns promptly with the bytes available there; it pulls the next
   * region only when the current region is exhausted. `available` reports the
   * unread bytes in the current region only (which may be `0` while later
   * segments remain).
   */
  def asInputStream: InputStream = new ByteSourceInputStream(this)
}

/** Factories for [[ByteSource]]. */
object ByteSource {

  private val EmptyArray: Array[Byte] = new Array[Byte](0)
  private val DefaultBufferSize: Int  = 8192

  /**
   * Returns a source over the whole `array` without copying it. The array is
   * borrowed and must not be modified while the source is in use.
   */
  def apply(array: Array[Byte]): ByteSource = {
    require(array ne null, "array must not be null")
    new ArrayByteSource(array, 0, array.length)
  }

  /**
   * Returns a source over the range `[from, to)` of `array` without copying it.
   * The array is borrowed and must not be modified while the source is in use.
   *
   * @throws java.lang.IllegalArgumentException
   *   if `array` is `null`, `from` is negative, `to` exceeds `array.length`, or
   *   `from` exceeds `to`.
   */
  def apply(array: Array[Byte], from: Int, to: Int): ByteSource = {
    require(array ne null, "array must not be null")
    require(from >= 0, "from " + from + " must be non-negative")
    require(to <= array.length, "to " + to + " exceeds array length " + array.length)
    require(from <= to, "from " + from + " must not exceed to " + to)
    new ArrayByteSource(array, from, to)
  }

  /**
   * Returns a source over `chunk`. A contiguous byte-array-backed chunk
   * (including a slice of one) is exposed without copying via its offset and
   * length. A non-contiguous chunk is read in bounded windows into a reusable
   * scratch array on each advance, avoiding a whole-chunk copy.
   */
  def fromChunk(chunk: Chunk[Byte]): ByteSource = {
    require(chunk ne null, "chunk must not be null")
    if (chunk.isEmpty) new ArrayByteSource(EmptyArray, 0, 0)
    else
      chunk.chunkIterator match {
        case bytes: Chunk.ByteArray =>
          new ArrayByteSource(bytes.array, bytes.offset, bytes.offset + bytes.length)
        case _ =>
          new ChunkRangeByteSource(chunk)
      }
  }

  /**
   * Returns a source that lazily pulls non-empty chunks from `chunks`. Empty
   * chunks are skipped on construction and on each advance; a contiguous
   * byte-array-backed chunk is exposed without copying, while non-contiguous
   * chunks are copied in bounded windows. Chunks are borrowed and must not be
   * modified while the source reads them.
   */
  def fromChunks(chunks: Iterator[Chunk[Byte]]): ByteSource = {
    require(chunks ne null, "chunks must not be null")
    new ChunksByteSource(chunks)
  }

  /**
   * Returns a source that lazily reads from `input` in buffers of at most
   * `bufferSize` bytes. The underlying stream is never closed by this source or
   * by `asInputStream`; the caller owns it. No bytes are read at construction;
   * reads occur only when the first region is pulled and when the current
   * buffer is exhausted and the source advances. The buffer of `bufferSize`
   * bytes is allocated eagerly on construction; there is no arbitrary upper cap
   * beyond the platform array limit, so a huge caller-supplied value may throw
   * `OutOfMemoryError`. Bound `bufferSize` when it comes from untrusted input.
   *
   * @throws java.lang.IllegalArgumentException
   *   if `input` is `null` or `bufferSize` is not positive.
   */
  def fromInputStream(input: InputStream, bufferSize: Int = 8192): ByteSource = {
    require(input ne null, "input must not be null")
    require(bufferSize > 0, "bufferSize must be positive, got " + bufferSize)
    new InputStreamByteSource(input, bufferSize)
  }

  private abstract class SegmentedByteSource extends ByteSource {
    protected var currentArray: Array[Byte] = EmptyArray
    protected var currentPosition: Int      = 0
    protected var currentLimit: Int         = 0

    final def unsafeArray: Array[Byte] = currentArray
    final def position: Int            = currentPosition
    final def limit: Int               = currentLimit

    final def consume(absolutePosition: Int): Unit = {
      val pos = currentPosition
      val lim = currentLimit
      if (absolutePosition < pos || absolutePosition > lim) {
        throw new IndexOutOfBoundsException(
          "consume position " + absolutePosition + " out of bounds [" + pos + ", " + lim + "]"
        )
      }
      currentPosition = absolutePosition
    }

    protected final def requireExhausted(): Unit = {
      val pos = currentPosition
      val lim = currentLimit
      if (pos != lim) {
        throw new IllegalStateException(
          "advance requires an exhausted region [" + pos + ", " + lim + "]"
        )
      }
    }
  }

  private final class ArrayByteSource(array: Array[Byte], from: Int, to: Int) extends SegmentedByteSource {
    currentArray = array
    currentPosition = from
    currentLimit = to

    def isLast: Boolean = true

    def advance(): Boolean = {
      requireExhausted()
      false
    }

    override def readAll(): Array[Byte] = {
      val pos = currentPosition
      val lim = currentLimit
      val len = lim - pos
      val out = new Array[Byte](len)
      if (len > 0) System.arraycopy(currentArray, pos, out, 0, len)
      currentPosition = lim
      out
    }
  }

  private final class ChunkRangeByteSource(chunk: Chunk[Byte]) extends SegmentedByteSource {
    private val total       = chunk.length
    private val buffer      = new Array[Byte](Math.min(DefaultBufferSize, total))
    private var offset      = 0
    private var lastSegment = false

    load()

    private def load(): Unit = {
      val n = Math.min(buffer.length, total - offset)
      val _ = chunk.slice(offset, offset + n).copyToArray(buffer, 0, n)
      currentArray = buffer
      currentPosition = 0
      currentLimit = n
      offset += n
      lastSegment = offset >= total
    }

    def isLast: Boolean = lastSegment

    def advance(): Boolean = {
      requireExhausted()
      if (lastSegment) false
      else {
        load()
        true
      }
    }
  }

  private final class ChunksByteSource(chunks: Iterator[Chunk[Byte]]) extends SegmentedByteSource {
    private var window: Array[Byte]       = null
    private var pendingChunk: Chunk[Byte] = null
    private var pendingOffset: Int        = 0
    private var lastSegment: Boolean      = false

    loadNextChunk()

    private def ensureWindow(): Array[Byte] = {
      if (window eq null) window = new Array[Byte](DefaultBufferSize)
      window
    }

    private def loadNextChunk(): Boolean = {
      var chunk: Chunk[Byte] = null
      while ((chunk eq null) && chunks.hasNext) {
        val next = chunks.next()
        if (next eq null) throw new NullPointerException("chunk")
        if (!next.isEmpty) chunk = next
      }
      if (chunk eq null) {
        lastSegment = true
        false
      } else
        chunk.chunkIterator match {
          case bytes: Chunk.ByteArray =>
            currentArray = bytes.array
            currentPosition = bytes.offset
            currentLimit = bytes.offset + bytes.length
            pendingChunk = null
            pendingOffset = 0
            true
          case _ =>
            pendingChunk = chunk
            pendingOffset = 0
            loadWindow()
            true
        }
    }

    private def loadWindow(): Unit = {
      val chunk  = pendingChunk
      val offset = pendingOffset
      val total  = chunk.length
      val buffer = ensureWindow()
      val n      = Math.min(buffer.length, total - offset)
      val _      = chunk.slice(offset, offset + n).copyToArray(buffer, 0, n)
      currentArray = buffer
      currentPosition = 0
      currentLimit = n
      pendingOffset = offset + n
    }

    def isLast: Boolean = lastSegment

    def advance(): Boolean = {
      requireExhausted()
      if (lastSegment) false
      else if (pendingChunk ne null) {
        if (pendingOffset < pendingChunk.length) {
          loadWindow()
          true
        } else {
          pendingChunk = null
          pendingOffset = 0
          loadNextChunk()
        }
      } else loadNextChunk()
    }
  }

  private final class InputStreamByteSource(input: InputStream, bufferSize: Int) extends SegmentedByteSource {
    private val buffer      = new Array[Byte](bufferSize)
    private var lastSegment = false

    private def fill(): Boolean = {
      val bulk = input.read(buffer, 0, buffer.length)
      val n    =
        if (bulk != 0) bulk
        else {
          val single = input.read()
          if (single < 0) -1
          else {
            buffer(0) = single.toByte
            1
          }
        }
      if (n > 0) {
        currentArray = buffer
        currentPosition = 0
        currentLimit = n
        true
      } else {
        lastSegment = true
        false
      }
    }

    def isLast: Boolean = lastSegment

    def advance(): Boolean = {
      requireExhausted()
      if (lastSegment) false
      else fill()
    }
  }

}

private[bytes] final class ByteSourceInputStream(source: ByteSource) extends InputStream {

  override def read(): Int = {
    var pos = source.position
    var lim = source.limit
    if (pos >= lim) {
      if (source.isLast || !source.advance()) return -1
      pos = source.position
      lim = source.limit
      if (pos >= lim) return -1
    }
    val b = source.unsafeArray(pos) & 0xff
    source.consume(pos + 1)
    b
  }

  override def read(bytes: Array[Byte], offset: Int, length: Int): Int = {
    if (bytes eq null) throw new NullPointerException("bytes")
    if (offset < 0 || length < 0 || offset > bytes.length - length) {
      throw new IndexOutOfBoundsException(
        "offset " + offset + " and length " + length + " out of bounds for array of length " + bytes.length
      )
    }
    if (length == 0) return 0
    var pos = source.position
    var lim = source.limit
    if (pos >= lim) {
      if (source.isLast || !source.advance()) return -1
      pos = source.position
      lim = source.limit
      if (pos >= lim) return -1
    }
    val n = Math.min(lim - pos, length)
    System.arraycopy(source.unsafeArray, pos, bytes, offset, n)
    source.consume(pos + n)
    n
  }

  override def available(): Int = {
    val remaining = source.limit - source.position
    if (remaining > 0) remaining else 0
  }

  override def close(): Unit = ()
}
