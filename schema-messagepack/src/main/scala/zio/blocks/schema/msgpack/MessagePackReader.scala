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

package zio.blocks.schema.msgpack

import java.nio.charset.StandardCharsets.UTF_8

/**
 * Reads MessagePack values one at a time, moving forward through a byte array;
 * a [[MessagePackCodec]] gets one in `decodeValue`, as the constructor is
 * private to the module. Each `read...` method except `readFieldNameEquals`
 * consumes one value, or one header, and fails by throwing the module's codec
 * error, which `decode` turns into a `Left`, when the next bytes have another
 * format or the input ends. Strings must be valid UTF-8; malformed sequences,
 * overlong encodings, surrogates and code points above U+10FFFF fail with
 * `Invalid UTF-8 in string` instead of being replaced. Container decoding is
 * bounded to 512 nested containers, matching msgpack-java's default maximum
 * nesting depth.
 */
final class MessagePackReader private[msgpack] (
  private var buf: Array[Byte] = null,
  private var pos: Int = 0,
  private var limit: Int = 0
) {
  private[msgpack] def isInUse: Boolean = buf ne null

  private[msgpack] def release(): Unit = buf = null

  private var depth: Int = 0

  private[msgpack] def enterNested(): Unit = {
    if (depth >= MessagePackReader.MaxNestingDepth)
      decodeError("Maximum nesting depth " + MessagePackReader.MaxNestingDepth + " exceeded")
    depth += 1
  }

  private[msgpack] def exitNested(): Unit =
    depth -= 1

  private[msgpack] def remaining: Int = limit - pos

  import MessagePackReader._

  /**
   * Points the reader at the `length` bytes of `bytes` that start at `offset`.
   * `decode` calls it before `decodeValue`.
   */
  def reset(bytes: Array[Byte], offset: Int, length: Int): Unit = {
    buf = bytes
    pos = offset
    limit = offset + length
    depth = 0
  }

  /** Returns `true` while unread bytes remain. */
  def hasRemaining: Boolean = pos < limit

  /**
   * Returns the first byte of the next value, its format byte, without
   * consuming it; fails with `Unexpected end of input` at the end.
   */
  def peekType: Byte =
    if (pos < limit) buf(pos)
    else endOfInputError()

  /** Reads nil (`0xc0`), or fails with `Expected nil (0xc0), got: ...`. */
  def readNil(): Unit = {
    val b = readByte()
    if (b != NIL) decodeError("Expected nil (0xc0), got: " + (b & 0xff))
  }

  /**
   * Reads `true` (`0xc3`) or `false` (`0xc2`), or fails with
   * `Expected boolean, got: ...`.
   */
  def readBoolean(): Boolean = {
    val b = readByte()
    if (b == TRUE) true
    else if (b == FALSE) false
    else decodeError("Expected boolean, got: " + (b & 0xff))
  }

  /**
   * Reads a fixint, `int8` or `uint8` as a `Byte`; any other format, `int16`
   * included, fails with `Expected byte value, got: ...`. A `uint8` above 127
   * fails with `Value ... exceeds Byte range`.
   */
  def readByteValue(): Byte = {
    val b = peekByte()
    pos += 1
    if ((b & 0x80) == 0) b
    else if ((b & 0xe0) == 0xe0) b
    else if (b == INT8) readByte()
    else if (b == UINT8) {
      val v = readByte() & 0xff
      if (v > Byte.MaxValue) decodeError("Value " + v + " exceeds Byte range")
      v.toByte
    } else decodeError("Expected byte value, got: " + (b & 0xff))
  }

  /**
   * Reads a fixint, `int8`, `int16`, `uint8` or `uint16` as a `Short`. A
   * `uint16` above 32767 fails with `Value 40000 exceeds Short range` (for
   * 40000), and any other format with `Expected short value, got: ...`.
   */
  def readShortValue(): Short = {
    val b = peekByte()
    pos += 1
    if ((b & 0x80) == 0) b.toShort
    else if ((b & 0xe0) == 0xe0) b.toShort
    else if (b == INT8) readByte().toShort
    else if (b == INT16) readShortBE()
    else if (b == UINT8) (readByte() & 0xff).toShort
    else if (b == UINT16) {
      val v = readShortBE() & 0xffff
      if (v > Short.MaxValue) decodeError("Value " + v + " exceeds Short range")
      v.toShort
    } else decodeError("Expected short value, got: " + (b & 0xff))
  }

  /**
   * Reads any integer format up to 32 bits as an `Int`. A `uint32` above
   * `Int.MaxValue` fails with `Value 4294967295 exceeds Int range` (for
   * 4294967295), and any other format, `int64` and `uint64` included, with
   * `Expected int value, got: ...`.
   */
  def readIntValue(): Int = {
    val b = peekByte()
    pos += 1
    if ((b & 0x80) == 0) b.toInt
    else if ((b & 0xe0) == 0xe0) b.toInt
    else if (b == INT8) readByte().toInt
    else if (b == INT16) readShortBE().toInt
    else if (b == INT32) readIntBE()
    else if (b == UINT8) readByte() & 0xff
    else if (b == UINT16) readShortBE() & 0xffff
    else if (b == UINT32) {
      val v = readIntBE().toLong & 0xffffffffL
      if (v > Int.MaxValue) decodeError("Value " + v + " exceeds Int range")
      v.toInt
    } else decodeError("Expected int value, got: " + (b & 0xff))
  }

  /**
   * Reads any integer format as a `Long`. A `uint64` above `Long.MaxValue`
   * fails with `Value exceeds Long range (unsigned 64-bit)`, and any other
   * format with `Expected long value, got: ...`.
   */
  def readLongValue(): Long = {
    val b = peekByte()
    pos += 1
    if ((b & 0x80) == 0) b.toLong
    else if ((b & 0xe0) == 0xe0) b.toLong
    else if (b == INT8) readByte().toLong
    else if (b == INT16) readShortBE().toLong
    else if (b == INT32) readIntBE().toLong
    else if (b == INT64) readLongBE()
    else if (b == UINT8) (readByte() & 0xff).toLong
    else if (b == UINT16) (readShortBE() & 0xffff).toLong
    else if (b == UINT32) readIntBE().toLong & 0xffffffffL
    else if (b == UINT64) {
      val v = readLongBE()
      if (v < 0) decodeError("Value exceeds Long range (unsigned 64-bit)")
      v
    } else decodeError("Expected long value, got: " + (b & 0xff))
  }

  /**
   * Reads a `float32`, a `float64` rounded to the nearest `Float`, or any
   * integer format as a `Float`. Any other format fails with the message of
   * `readLongValue`, `Expected long value, got: ...`.
   */
  def readFloatValue(): Float = {
    val b = peekByte()
    if (b == FLOAT32) {
      pos += 1
      java.lang.Float.intBitsToFloat(readIntBE())
    } else if (b == FLOAT64) {
      pos += 1
      java.lang.Double.longBitsToDouble(readLongBE()).toFloat
    } else readLongValue().toFloat
  }

  /**
   * Reads a `float64`, a `float32` widened to `Double`, or any integer format
   * as a `Double`. Any other format fails with the message of `readLongValue`,
   * `Expected long value, got: ...`.
   */
  def readDoubleValue(): Double = {
    val b = peekByte()
    if (b == FLOAT64) {
      pos += 1
      java.lang.Double.longBitsToDouble(readLongBE())
    } else if (b == FLOAT32) {
      pos += 1
      java.lang.Float.intBitsToFloat(readIntBE()).toDouble
    } else readLongValue().toDouble
  }

  /**
   * Reads a string in any of the four string formats and decodes its bytes as
   * UTF-8. Any other format, `bin` included, fails with
   * `Expected string header, got: ...`, and a string longer than the rest of
   * the input with `String length 5 exceeds remaining bytes 1` (for those
   * numbers). Invalid UTF-8 (truncated sequences, overlong encodings,
   * surrogates and code points above U+10FFFF) fails with
   * `Invalid UTF-8 in string`.
   */
  def readString(): String = {
    val len = readStringHeader()
    if ((len | (limit - pos - len)) < 0)
      decodeError("String length " + len + " exceeds remaining bytes " + (limit - pos))
    validateUtf8(pos, len)
    val str = new String(buf, pos, len, UTF_8)
    pos += len
    str
  }

  private def validateUtf8(start: Int, length: Int): Unit = {
    val end = start + length
    var i   = start
    while (i < end) {
      val b1 = buf(i) & 0xff
      if (b1 < 0x80) i += 1
      else if (b1 >= 0xc2 && b1 <= 0xdf) {
        if (i + 1 >= end || (buf(i + 1) & 0xc0) != 0x80) invalidUtf8()
        i += 2
      } else if (b1 >= 0xe0 && b1 <= 0xef) {
        if (i + 2 >= end) invalidUtf8()
        val b2 = buf(i + 1) & 0xff
        val b3 = buf(i + 2) & 0xff
        if ((b2 & 0xc0) != 0x80 || (b3 & 0xc0) != 0x80) invalidUtf8()
        if ((b1 == 0xe0 && b2 < 0xa0) || (b1 == 0xed && b2 > 0x9f)) invalidUtf8()
        i += 3
      } else if (b1 >= 0xf0 && b1 <= 0xf4) {
        if (i + 3 >= end) invalidUtf8()
        val b2 = buf(i + 1) & 0xff
        val b3 = buf(i + 2) & 0xff
        val b4 = buf(i + 3) & 0xff
        if ((b2 & 0xc0) != 0x80 || (b3 & 0xc0) != 0x80 || (b4 & 0xc0) != 0x80) invalidUtf8()
        if ((b1 == 0xf0 && b2 < 0x90) || (b1 == 0xf4 && b2 > 0x8f)) invalidUtf8()
        i += 4
      } else invalidUtf8()
    }
  }

  private def invalidUtf8(): Nothing = decodeError("Invalid UTF-8 in string")

  /**
   * Returns `true` and consumes the next value when it is a string whose UTF-8
   * bytes equal `expected`; otherwise returns `false` and leaves the reader
   * where it was. `expected` holds the bytes of the name only, without a string
   * header.
   */
  def readFieldNameEquals(expected: Array[Byte]): Boolean = {
    val savedPos = pos
    try {
      val b   = readByte() & 0xff
      val len =
        if ((b & 0xe0) == 0xa0) b & 0x1f
        else if (b == 0xd9) readByte() & 0xff
        else if (b == 0xda) readShortBE() & 0xffff
        else if (b == 0xdb) readIntBE()
        else -1
      if (len != expected.length || len == -1 || len > limit - pos) {
        pos = savedPos
        false
      } else {
        var i = 0
        while (i < len) {
          if (buf(pos + i) != expected(i)) {
            pos = savedPos
            return false
          }
          i += 1
        }
        pos += len
        true
      }
    } catch {
      case _: MessagePackCodecError =>
        pos = savedPos
        false
    }
  }

  /**
   * Reads a string of one char, one to three UTF-8 bytes long, as a `Char`. An
   * empty or longer string fails with
   * `Expected single char, got string of length ... bytes`, a truncated string
   * fails with `Unexpected end of input`, and malformed UTF-8 fails with
   * `Invalid 2-byte UTF-8 sequence` or `Invalid 3-byte UTF-8 sequence`.
   */
  def readChar(): Char = {
    val len = readStringHeader()
    if (len == 1) {
      if (limit - pos < 1) endOfInputError()
      val b = buf(pos)
      if ((b & 0x80) == 0) { pos += 1; b.toChar }
      else decodeError("Multi-byte UTF-8 char in single-byte string")
    } else if (len == 2) {
      if (limit - pos < 2) endOfInputError()
      val b1 = buf(pos) & 0xff
      val b2 = buf(pos + 1) & 0xff
      if ((b1 & 0xe0) == 0xc0 && (b2 & 0xc0) == 0x80 && b1 >= 0xc2) {
        pos += 2
        (((b1 & 0x1f) << 6) | (b2 & 0x3f)).toChar
      } else decodeError("Invalid 2-byte UTF-8 sequence")
    } else if (len == 3) {
      if (limit - pos < 3) endOfInputError()
      val b1 = buf(pos) & 0xff
      val b2 = buf(pos + 1) & 0xff
      val b3 = buf(pos + 2) & 0xff
      if ((b1 & 0xf0) == 0xe0 && (b2 & 0xc0) == 0x80 && (b3 & 0xc0) == 0x80 && (b1 != 0xe0 || b2 >= 0xa0)) {
        pos += 3
        (((b1 & 0x0f) << 12) | ((b2 & 0x3f) << 6) | (b3 & 0x3f)).toChar
      } else decodeError("Invalid 3-byte UTF-8 sequence")
    } else decodeError("Expected single char, got string of length " + len + " bytes")
  }

  /**
   * Reads a string header in any of the four string formats and returns the
   * length in bytes of the string after it, or fails with
   * `Expected string header, got: ...`.
   */
  def readStringHeader(): Int = {
    val b = readByte() & 0xff
    if ((b & 0xe0) == 0xa0) b & 0x1f
    else if (b == 0xd9) readByte() & 0xff
    else if (b == 0xda) readShortBE() & 0xffff
    else if (b == 0xdb) readIntBE()
    else decodeError("Expected string header, got: " + b)
  }

  /**
   * Reads a `bin8`, `bin16` or `bin32` value into a new array. Any other
   * format, a string included, fails with `Expected binary header, got: ...`,
   * and a value longer than the rest of the input with
   * `Binary length ... exceeds remaining bytes ...`.
   */
  def readBinary(): Array[Byte] = {
    val len = readBinaryHeader()
    if ((len | (limit - pos - len)) < 0)
      decodeError("Binary length " + len + " exceeds remaining bytes " + (limit - pos))
    val bytes = new Array[Byte](len)
    System.arraycopy(buf, pos, bytes, 0, len)
    pos += len
    bytes
  }

  /**
   * Reads a `bin8`, `bin16` or `bin32` header and returns the number of bytes
   * after it, or fails with `Expected binary header, got: ...`.
   */
  def readBinaryHeader(): Int = {
    val b = readByte() & 0xff
    if (b == 0xc4) readByte() & 0xff
    else if (b == 0xc5) readShortBE() & 0xffff
    else if (b == 0xc6) readIntBE()
    else decodeError("Expected binary header, got: " + b)
  }

  /**
   * Reads a fixarray, `array16` or `array32` header and returns the number of
   * elements that follow, or fails with `Expected array header, got: ...`. An
   * `array32` count above `Int.MaxValue` fails with
   * `Array length exceeds maximum (2GB)`.
   */
  def readArrayHeader(): Int = {
    val b = readByte() & 0xff
    if ((b & 0xf0) == 0x90) b & 0x0f
    else if (b == 0xdc) readShortBE() & 0xffff
    else if (b == 0xdd) {
      val len = readIntBE()
      if (len < 0) decodeError("Array length exceeds maximum (2GB)")
      len
    } else decodeError("Expected array header, got: " + b)
  }

  /**
   * Reads a fixmap, `map16` or `map32` header and returns the number of entries
   * that follow, each a key and then its value, or fails with
   * `Expected map header, got: ...`. A `map32` count above `Int.MaxValue` fails
   * with `Map length exceeds maximum (2GB)`.
   */
  def readMapHeader(): Int = {
    val b = readByte() & 0xff
    if ((b & 0xf0) == 0x80) b & 0x0f
    else if (b == 0xde) readShortBE() & 0xffff
    else if (b == 0xdf) {
      val len = readIntBE()
      if (len < 0) decodeError("Map length exceeds maximum (2GB)")
      len
    } else decodeError("Expected map header, got: " + b)
  }

  /**
   * Reads a `bin` value as the big-endian two's-complement bytes of a `BigInt`,
   * as `MessagePackWriter#writeBigInt` writes it. An empty `bin` fails with
   * `Zero length BigInteger`.
   */
  def readBigInt(): BigInt = BigInt(readBinary())

  /**
   * Reads the map of three entries that `MessagePackWriter#writeBigDecimal`
   * writes (`unscaled`, `precision` and `scale`, in any order), rounding the
   * unscaled value to `precision` digits (0 means unlimited). A map of another
   * size fails with `Expected BigDecimal map of 3, got: ...`, and an unknown
   * key with `Unknown BigDecimal field`.
   */
  def readBigDecimal(): BigDecimal = {
    enterNested()
    try {
      val len = readMapHeader()
      if (len != 3) decodeError("Expected BigDecimal map of 3, got: " + len)
      var unscaled: BigInt = null
      var precision        = 0
      var scale            = 0
      var seenUnscaled     = false
      var seenPrecision    = false
      var seenScale        = false
      var i                = 0
      while (i < 3) {
        if (readFieldNameEquals(UnscaledName)) {
          if (seenUnscaled) decodeError("Duplicate BigDecimal field: unscaled")
          seenUnscaled = true
          unscaled = readBigInt()
        } else if (readFieldNameEquals(PrecisionName)) {
          if (seenPrecision) decodeError("Duplicate BigDecimal field: precision")
          seenPrecision = true
          precision = readIntValue()
        } else if (readFieldNameEquals(ScaleName)) {
          if (seenScale) decodeError("Duplicate BigDecimal field: scale")
          seenScale = true
          scale = readIntValue()
        } else decodeError("Unknown BigDecimal field")
        i += 1
      }
      if (unscaled eq null) decodeError("Missing 'unscaled' field in BigDecimal")
      new BigDecimal(new java.math.BigDecimal(unscaled.bigInteger, scale, new java.math.MathContext(precision)))
    } finally exitNested()
  }

  /**
   * Skips the next value, with all the elements of an array and all the entries
   * of a map. The extension formats (`fixext`, `ext8`, `ext16`, `ext32`) and
   * the unused byte `0xc1` fail with `Unknown MessagePack type: ...`. A value
   * longer than the rest of the input, such as a string, a `bin` or a cut-short
   * number, fails with `Unexpected end of input` or a length error, and nesting
   * deeper than 512 containers fails with `Maximum nesting depth ... exceeded`.
   */
  def skipValue(): Unit = {
    val b = readByte() & 0xff
    if ((b & 0x80) == 0 || (b & 0xe0) == 0xe0) return
    if ((b & 0xe0) == 0xa0) {
      skipBytes(b & 0x1f, "String")
      return
    }
    if ((b & 0xf0) == 0x90) {
      skipNestedArray(b & 0x0f)
      return
    }
    if ((b & 0xf0) == 0x80) {
      skipNestedMap(b & 0x0f)
      return
    }
    b match {
      case 0xc0 | 0xc2 | 0xc3 => // nil, false, true
      case 0xc4               => skipBytes(readByte() & 0xff, "Binary")
      case 0xc5               => skipBytes(readShortBE() & 0xffff, "Binary")
      case 0xc6               => skipBytesNonNegative(readIntBE(), "Binary")
      case 0xca               => skipBytes(4, "Number")
      case 0xcb               => skipBytes(8, "Number")
      case 0xcc               => skipBytes(1, "Number")
      case 0xcd               => skipBytes(2, "Number")
      case 0xce               => skipBytes(4, "Number")
      case 0xcf               => skipBytes(8, "Number")
      case 0xd0               => skipBytes(1, "Number")
      case 0xd1               => skipBytes(2, "Number")
      case 0xd2               => skipBytes(4, "Number")
      case 0xd3               => skipBytes(8, "Number")
      case 0xd9               => skipBytes(readByte() & 0xff, "String")
      case 0xda               => skipBytes(readShortBE() & 0xffff, "String")
      case 0xdb               => skipBytesNonNegative(readIntBE(), "String")
      case 0xdc               => skipNestedArray(readShortBE() & 0xffff)
      case 0xdd               =>
        val len = readIntBE()
        if (len < 0) decodeError("Array length exceeds maximum (2GB)")
        skipNestedArray(len)
      case 0xde => skipNestedMap(readShortBE() & 0xffff)
      case 0xdf =>
        val len = readIntBE()
        if (len < 0) decodeError("Map length exceeds maximum (2GB)")
        skipNestedMap(len)
      case _ => decodeError("Unknown MessagePack type: " + b)
    }
  }

  private def skipNestedArray(count: Int): Unit = {
    enterNested()
    try skipArrayElements(count)
    finally exitNested()
  }

  private def skipNestedMap(count: Int): Unit = {
    enterNested()
    try skipMapElements(count)
    finally exitNested()
  }

  private def skipBytes(len: Int, kind: String): Unit = {
    if ((len | (limit - pos - len)) < 0)
      decodeError(kind + " length " + len + " exceeds remaining bytes " + (limit - pos))
    pos += len
  }

  private def skipBytesNonNegative(len: Int, kind: String): Unit = {
    if (len < 0) decodeError(kind + " length exceeds maximum (2GB)")
    skipBytes(len, kind)
  }

  private def skipArrayElements(count: Int): Unit = {
    var idx = 0
    while (idx < count) {
      skipValue()
      idx += 1
    }
  }

  private def skipMapElements(count: Int): Unit = {
    var idx = 0
    while (idx < count) {
      skipValue()
      skipValue()
      idx += 1
    }
  }

  @inline
  private def peekByte(): Byte =
    if (pos < limit) buf(pos)
    else endOfInputError()

  @inline
  private def readByte(): Byte =
    if (pos < limit) {
      val b = buf(pos)
      pos += 1
      b
    } else endOfInputError()

  private def readShortBE(): Short = {
    if (pos + 2 > limit) endOfInputError()
    val result = ((buf(pos) & 0xff) << 8) | (buf(pos + 1) & 0xff)
    pos += 2
    result.toShort
  }

  private def readIntBE(): Int = {
    if (pos + 4 > limit) endOfInputError()
    val result = ((buf(pos) & 0xff) << 24) |
      ((buf(pos + 1) & 0xff) << 16) |
      ((buf(pos + 2) & 0xff) << 8) |
      (buf(pos + 3) & 0xff)
    pos += 4
    result
  }

  private def readLongBE(): Long = {
    if (pos + 8 > limit) endOfInputError()
    val result = ((buf(pos) & 0xffL) << 56) |
      ((buf(pos + 1) & 0xffL) << 48) |
      ((buf(pos + 2) & 0xffL) << 40) |
      ((buf(pos + 3) & 0xffL) << 32) |
      ((buf(pos + 4) & 0xffL) << 24) |
      ((buf(pos + 5) & 0xffL) << 16) |
      ((buf(pos + 6) & 0xffL) << 8) |
      (buf(pos + 7) & 0xffL)
    pos += 8
    result
  }

  private def endOfInputError() = decodeError("Unexpected end of input")

  private def decodeError(msg: String): Nothing = throw MessagePackCodecError(Nil, msg)
}

/** The format bytes that the reader compares against. */
object MessagePackReader {

  /**
   * The maximum number of nested containers that a decode accepts, matching
   * msgpack-java's default.
   */
  private[msgpack] final val MaxNestingDepth: Int = 512

  /** The nil format byte, `0xc0`. */
  final val NIL: Byte = 0xc0.toByte

  /** The `false` format byte, `0xc2`. */
  final val FALSE: Byte = 0xc2.toByte

  /** The `true` format byte, `0xc3`. */
  final val TRUE: Byte = 0xc3.toByte

  /** The `float32` format byte, `0xca`, followed by 4 bytes. */
  final val FLOAT32: Byte = 0xca.toByte

  /** The `float64` format byte, `0xcb`, followed by 8 bytes. */
  final val FLOAT64: Byte = 0xcb.toByte

  /** The `uint8` format byte, `0xcc`, followed by 1 byte. */
  final val UINT8: Byte = 0xcc.toByte

  /** The `uint16` format byte, `0xcd`, followed by 2 bytes. */
  final val UINT16: Byte = 0xcd.toByte

  /** The `uint32` format byte, `0xce`, followed by 4 bytes. */
  final val UINT32: Byte = 0xce.toByte

  /** The `uint64` format byte, `0xcf`, followed by 8 bytes. */
  final val UINT64: Byte = 0xcf.toByte

  /** The `int8` format byte, `0xd0`, followed by 1 byte. */
  final val INT8: Byte = 0xd0.toByte

  /** The `int16` format byte, `0xd1`, followed by 2 bytes. */
  final val INT16: Byte = 0xd1.toByte

  /** The `int32` format byte, `0xd2`, followed by 4 bytes. */
  final val INT32: Byte = 0xd2.toByte

  /** The `int64` format byte, `0xd3`, followed by 8 bytes. */
  final val INT64: Byte = 0xd3.toByte

  private[msgpack] val SecondsName: Array[Byte]   = Array('s', 'e', 'c', 'o', 'n', 'd', 's')
  private[msgpack] val NanosName: Array[Byte]     = Array('n', 'a', 'n', 'o', 's')
  private[msgpack] val MonthName: Array[Byte]     = Array('m', 'o', 'n', 't', 'h')
  private[msgpack] val DayName: Array[Byte]       = Array('d', 'a', 'y')
  private[msgpack] val YearName: Array[Byte]      = Array('y', 'e', 'a', 'r')
  private[msgpack] val YearsName: Array[Byte]     = Array('y', 'e', 'a', 'r', 's')
  private[msgpack] val MonthsName: Array[Byte]    = Array('m', 'o', 'n', 't', 'h', 's')
  private[msgpack] val DaysName: Array[Byte]      = Array('d', 'a', 'y', 's')
  private[msgpack] val UnscaledName: Array[Byte]  = Array('u', 'n', 's', 'c', 'a', 'l', 'e', 'd')
  private[msgpack] val PrecisionName: Array[Byte] = Array('p', 'r', 'e', 'c', 'i', 's', 'i', 'o', 'n')
  private[msgpack] val ScaleName: Array[Byte]     = Array('s', 'c', 'a', 'l', 'e')
}
