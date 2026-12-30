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

import java.io.InputStream
import java.math.MathContext
import java.nio.ByteBuffer
import java.time._
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import zio.blocks.schema.ByteArrayAccess
import zio.blocks.schema.binding.{RegisterOffset, Registers}
import zio.blocks.schema.binding.RegisterOffset.RegisterOffset
import zio.blocks.schema.json.JsonReader._
import scala.annotation.{nowarn, switch, tailrec}

/**
 * Reads JSON input, a byte array, a `String`, a `java.io.InputStream` or a
 * `java.nio.ByteBuffer`, one token at a time. A [[JsonCodec]] gets a reader in
 * `JsonCodec#decodeValue` and calls its methods to read the value: `readX` for
 * a JSON value, `readKeyAsX` for an object key and the `:` after it, and
 * `readStringAsX` for a number or boolean written as a JSON string, such as
 * `"2021"`.
 *
 * Each read starts at the current read position, skips the whitespace before
 * its token (space, tab, line feed and carriage return) and moves the position
 * past what it read. A read that meets input it does not accept throws a
 * [[JsonCodecError]] whose message says what was expected, such as
 * `illegal number` or `expected '"'`; the exception also carries the byte
 * offset and, for a `String`, `CharSequence`, byte array, `Chunk[Byte]` or
 * array-backed `ByteBuffer`, the line and column. `JsonCodec#decode` turns it
 * into a `Left` holding a [[zio.blocks.schema.SchemaError]] with the path of
 * the value, and `Json.parse` also appends the position to the message. Misused
 * marks and token rollbacks throw `IllegalStateException`.
 *
 * Number reads follow the JSON grammar: they reject a leading zero (`007`), a
 * leading `+`, `.5` and `1.`, and the integer reads reject a fraction or an
 * exponent, except after a lone leading `0`, which they read as `0` (see
 * [[readInt]]). Inside a key or a JSON string, such as `"007"`, leading zeros
 * are accepted. [[ReaderConfig]] sets the buffer sizes and their limits. A
 * reader serves one codec call: do not keep it or share it with another thread.
 *
 * {{{
 * import zio.blocks.schema.json._
 *
 * case class Book(title: String, year: Int)
 *
 * val bookCodec: JsonCodec[Book] = new JsonCodec[Book] {
 *   def decodeValue(in: JsonReader): Book = {
 *     in.nextTokenOrError('{')
 *     var title: String = null
 *     var year          = 0
 *     if (!in.isNextToken('}')) {
 *       in.rollbackToken()
 *       while ({
 *         in.readKeyAsString() match {
 *           case "title" => title = in.readString()
 *           case "year"  => year = in.readInt()
 *           case _       => in.skip()
 *         }
 *         in.isNextToken(',')
 *       }) ()
 *       if (!in.isCurrentToken('}')) in.objectEndOrCommaError()
 *     }
 *     if (title == null) in.requiredFieldError("title")
 *     Book(title, year)
 *   }
 *
 *   def encodeValue(x: Book, out: JsonWriter): Unit = {
 *     out.writeObjectStart()
 *     out.writeKey("title")
 *     out.writeVal(x.title)
 *     out.writeKey("year")
 *     out.writeVal(x.year)
 *     out.writeObjectEnd()
 *   }
 * }
 *
 * val decoded: Either[SchemaError, Book] = bookCodec.decode("""{"title": "Zionomicon", "year": 2021}""")
 * // Right(Book(Zionomicon,2021))
 * bookCodec.decode("""{"year": 2021}""")
 * // Left(zio.blocks.schema.SchemaError: missing required field "title" at: .)
 * bookCodec.encodeToString(Book("Programming in Scala", 2008))
 * // {"title":"Programming in Scala","year":2008}
 * }}}
 */
final class JsonReader private[json] (
  private[this] var buf: Array[Byte] = new Array[Byte](32768),
  private[this] var head: Int = 0,
  private[this] var tail: Int = 0,
  private[this] var charBuf: Array[Char] = new Array[Char](4096),
  private[this] val stack: Registers = Registers(RegisterOffset(objects = 64, ints = 64)),
  private[this] var top: RegisterOffset = -1L,
  private[this] var maxTop: RegisterOffset = 0L,
  private[this] var config: ReaderConfig = null,
  private[this] var markNum: Int = 0,
  private[this] var marks: Array[Int] = Array.empty,
  private[this] var bbuf: ByteBuffer = null,
  private[this] var in: InputStream = null,
  private[this] var totalRead: Long = 0
) {
  private[this] var magnitude: Array[Byte] = null
  private[this] var zoneIdKey: Key         = null
  private[this] var nestingDepth: Int      = 0
  private[this] var arrayStart: Int        = 0

  private[json] def nested[A](f: => A): A = {
    val depth = nestingDepth
    if (depth >= config.maxDepth) decodeError("nesting depth exceeded 'maxDepth'")
    nestingDepth = depth + 1
    try f
    finally nestingDepth = depth
  }

  /**
   * Throws a [[JsonCodecError]] with the message
   * `missing required field "<reqField>"`. Call it when an object ends without
   * a field that the type requires.
   *
   * @throws JsonCodecError
   *   always
   */
  @noinline
  def requiredFieldError(reqField: String): Nothing = {
    var idx = appendString("missing required field \"", 0)
    idx = appendString(reqField, idx)
    idx = appendChar('"', idx)
    decodeError(idx)
  }

  /**
   * Throws a [[JsonCodecError]] with the message `duplicated field "<key>"`,
   * where the key is the first `len` chars of the internal char buffer, as
   * [[readKeyAsCharBuf]] leaves them.
   *
   * @throws JsonCodecError
   *   always
   */
  @noinline
  def duplicatedKeyError(len: Int): Nothing = {
    var idx = prependString("duplicated field \"", len)
    idx = appendChar('"', idx)
    decodeError(idx)
  }

  /**
   * Throws a [[JsonCodecError]] with the message `unexpected field "<key>"`,
   * where the key is the first `len` chars of the internal char buffer, as
   * [[readKeyAsCharBuf]] leaves them.
   *
   * @throws JsonCodecError
   *   always
   */
  @noinline
  def unexpectedKeyError(len: Int): Nothing = {
    var idx = prependString("unexpected field \"", len)
    idx = appendChar('"', idx)
    decodeError(idx)
  }

  /**
   * Throws a [[JsonCodecError]] with the message `illegal discriminator`.
   *
   * @throws JsonCodecError
   *   always
   */
  @noinline
  def discriminatorError(): Nothing = decodeError("illegal discriminator")

  /**
   * Throws a [[JsonCodecError]] with the message
   * `illegal value of discriminator field "<discriminatorFieldName>"`.
   *
   * @throws JsonCodecError
   *   always
   */
  @noinline
  def discriminatorValueError(discriminatorFieldName: String): Nothing = {
    var idx = appendString("illegal value of discriminator field \"", 0)
    idx = appendString(discriminatorFieldName, idx)
    idx = appendChar('"', idx)
    decodeError(idx)
  }

  /**
   * Throws a [[JsonCodecError]] with the message
   * `illegal enum value "<value>"`, where the value is the first `len` chars of
   * the internal char buffer, as [[readStringAsCharBuf]] leaves them.
   *
   * @throws JsonCodecError
   *   always
   */
  @noinline
  def enumValueError(len: Int): Nothing = {
    var idx = prependString("illegal enum value \"", len)
    idx = appendChar('"', idx)
    decodeError(idx)
  }

  /**
   * Pushes the current read position onto a stack of marks, so that
   * [[rollbackToMark]] can return to it. Pair every call with one call of
   * [[rollbackToMark]] or [[resetMark]]; pairs can nest. While a mark is set, a
   * reader of an `InputStream`, or of a `ByteBuffer` without an accessible
   * array (a direct or read-only buffer), keeps all input from the mark on in
   * its buffer, so a long look-ahead can exceed `ReaderConfig#maxBufSize` (`too
   * long part of input exceeded 'maxBufSize'`). A byte array, a `String` or a
   * heap `ByteBuffer` is read in place and never hits that limit.
   */
  def setMark(): Unit = setMark(head)

  /**
   * Reads the keys of the current object, skipping the value of each one, until
   * it reads `key`, and returns `true` with the read position at that key's
   * value. Returns `false`, with the position after the closing `}`, when the
   * object ends first. Call it after the `{` of a non-empty object or after a
   * `,` between fields. It does not check that the object ends with `}`: any
   * token other than `,` ends the search.
   *
   * @throws JsonCodecError
   *   when a key is malformed or not followed by `:`, a skipped value starts
   *   with a byte that no JSON value starts with, or the input ends
   *   (`unexpected end of input`)
   */
  def skipToKey(key: String): Boolean = {
    while (!isCharBufEqualsTo(readKeyAsCharBuf(), key)) {
      skip()
      if (!isNextToken(',', head)) return false
    }
    true
  }

  /**
   * Moves the read position back to the mark that the last [[setMark]] call
   * pushed, and pops that mark.
   *
   * @throws java.lang.IllegalStateException
   *   with the message `expected preceding call of 'setMark()'` when no mark is
   *   set
   */
  def rollbackToMark(): Unit = {
    var idx = markNum
    if (idx == 0) missingSetMarkOperation()
    idx -= 1
    head = marks(idx)
    markNum = idx
  }

  /**
   * Pops the mark that the last [[setMark]] call pushed, without moving the
   * read position.
   *
   * @throws java.lang.IllegalStateException
   *   with the message `expected preceding call of 'setMark()'` when no mark is
   *   set
   */
  def resetMark(): Unit = {
    val i = markNum
    if (i == 0) missingSetMarkOperation()
    markNum = i - 1
  }

  /**
   * Reads an object key into the internal char buffer and returns its length,
   * then reads the `:` after it. It allocates no `String`: compare the key with
   * [[isCharBufEqualsTo]] or [[charBufToHashCode]], or report it with
   * [[duplicatedKeyError]] or [[unexpectedKeyError]], before the next string
   * read overwrites it.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string, no `:` follows
   *   (`expected ':'`), or when the string has an unescaped control character,
   *   an illegal escape sequence, a lone surrogate or malformed UTF-8, it does
   *   not fit in `ReaderConfig#maxCharBufSize` chars, or the input ends
   */
  def readKeyAsCharBuf(): Int = {
    nextTokenOrError('"', head)
    val pos = head
    val len = parseString(0, Math.min(tail - pos, charBuf.length), charBuf, pos)
    nextTokenOrError(':', head)
    len
  }

  /**
   * Reads an object key into a `String`, decoding escape sequences and UTF-8,
   * then reads the `:` after it.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string, no `:` follows
   *   (`expected ':'`), or when the string has an unescaped control character,
   *   an illegal escape sequence, a lone surrogate or malformed UTF-8, it does
   *   not fit in `ReaderConfig#maxCharBufSize` chars, or the input ends
   */
  def readKeyAsString(): String = {
    nextTokenOrError('"', head)
    val pos = head
    val len = parseString(0, Math.min(tail - pos, charBuf.length), charBuf, pos)
    nextTokenOrError(':', head)
    new String(charBuf, 0, len)
  }

  /**
   * Reads an object key holding a [[java.time.Duration]] in the form that
   * [[readDuration]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsDuration(): Duration = {
    nextTokenOrError('"', head)
    val x = parseDuration(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.Instant]] in the form that
   * [[readInstant]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsInstant(): Instant = {
    nextTokenOrError('"', head)
    val x = parseInstant(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.LocalDate]] in the form that
   * [[readLocalDate]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsLocalDate(): LocalDate = {
    nextTokenOrError('"', head)
    val x = parseLocalDate(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.LocalDateTime]] in the form that
   * [[readLocalDateTime]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsLocalDateTime(): LocalDateTime = {
    nextTokenOrError('"', head)
    val x = parseLocalDateTime(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.LocalTime]] in the form that
   * [[readLocalTime]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsLocalTime(): LocalTime = {
    nextTokenOrError('"', head)
    val x = parseLocalTime(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.MonthDay]] in the form that
   * [[readMonthDay]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsMonthDay(): MonthDay = {
    nextTokenOrError('"', head)
    val x = parseMonthDay(head, false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.OffsetDateTime]] in the form that
   * [[readOffsetDateTime]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsOffsetDateTime(): OffsetDateTime = {
    nextTokenOrError('"', head)
    val x = parseOffsetDateTime(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.OffsetTime]] in the form that
   * [[readOffsetTime]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsOffsetTime(): OffsetTime = {
    nextTokenOrError('"', head)
    val x = parseOffsetTime(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.Period]] in the form that
   * [[readPeriod]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsPeriod(): Period = {
    nextTokenOrError('"', head)
    val x = parsePeriod(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.Year]] in the form that
   * [[readYear]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsYear(): Year = {
    val x = readYear()
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.YearMonth]] in the form that
   * [[readYearMonth]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsYearMonth(): YearMonth = {
    nextTokenOrError('"', head)
    val x = parseYearMonth(head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.ZonedDateTime]] in the form that
   * [[readZonedDateTime]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsZonedDateTime(): ZonedDateTime = {
    nextTokenOrError('"', head)
    val x = parseZonedDateTime(false)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.ZoneId]] in the form that
   * [[readZoneId]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsZoneId(): ZoneId = {
    nextTokenOrError('"', head)
    val x = parseZoneId()
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.time.ZoneOffset]] in the form that
   * [[readZoneOffset]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsZoneOffset(): ZoneOffset = {
    nextTokenOrError('"', head)
    val x = parseZoneOffset()
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a boolean, `"true"` or `"false"`, then the `:`
   * after it.
   *
   * @throws JsonCodecError
   *   `illegal boolean` when the key holds anything else, `expected '"'` when
   *   other chars follow the boolean, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsBoolean(): Boolean = {
    nextTokenOrError('"', head)
    val x = parseBoolean(isToken = false, head)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a `Byte`, such as `"42"`, then the `:` after
   * it. Leading zeros are accepted (`"007"` reads as 7); whitespace, a fraction
   * or an exponent inside the quotes is not.
   *
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold an integer,
   *   `value is too large for byte` when it is outside the `Byte` range,
   *   `expected '"'` when other chars follow the digits, no `:` follows
   *   (`expected ':'`), or the input ends (`unexpected end of input`)
   */
  def readKeyAsByte(): Byte = {
    nextTokenOrError('"', head)
    val x = readByte(isToken = false)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key that holds exactly one char, with the rules of
   * [[readChar]], then the `:` after it.
   *
   * @throws JsonCodecError
   *   in the cases where [[readChar]] throws, and when no `:` follows
   *   (`expected ':'`)
   */
  def readKeyAsChar(): Char = {
    nextTokenOrError('"', head)
    val x = parseChar(head)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a `Short`, such as `"42"`, then the `:` after
   * it. Leading zeros are accepted (`"007"` reads as 7); whitespace, a fraction
   * or an exponent inside the quotes is not.
   *
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold an integer,
   *   `value is too large for short` when it is outside the `Short` range,
   *   `expected '"'` when other chars follow the digits, no `:` follows
   *   (`expected ':'`), or the input ends (`unexpected end of input`)
   */
  def readKeyAsShort(): Short = {
    nextTokenOrError('"', head)
    val x = readShort(isToken = false)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding an `Int`, such as `"42"`, then the `:` after
   * it. Leading zeros are accepted (`"007"` reads as 7); whitespace, a fraction
   * or an exponent inside the quotes is not.
   *
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold an integer,
   *   `value is too large for int` when it is outside the `Int` range,
   *   `expected '"'` when other chars follow the digits, no `:` follows
   *   (`expected ':'`), or the input ends (`unexpected end of input`)
   */
  def readKeyAsInt(): Int = {
    nextTokenOrError('"', head)
    val x = readInt(isToken = false)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a `Long`, such as `"42"`, then the `:` after
   * it. Leading zeros are accepted (`"007"` reads as 7); whitespace, a fraction
   * or an exponent inside the quotes is not.
   *
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold an integer,
   *   `value is too large for long` when it is outside the `Long` range,
   *   `expected '"'` when other chars follow the digits, no `:` follows
   *   (`expected ':'`), or the input ends (`unexpected end of input`)
   */
  def readKeyAsLong(): Long = {
    nextTokenOrError('"', head)
    val x = readLong(isToken = false)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a number, such as `"1.5"`, into a `Float` with
   * the rules of [[readFloat]], except that leading zeros are accepted, then
   * the `:` after it.
   *
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold a JSON number, `expected '"'`
   *   when other chars follow it, no `:` follows (`expected ':'`), or the input
   *   ends (`unexpected end of input`)
   */
  def readKeyAsFloat(): Float = {
    nextTokenOrError('"', head)
    val x = readFloat(isToken = false)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a number, such as `"1.5"`, into a `Double` with
   * the rules of [[readDouble]], except that leading zeros are accepted, then
   * the `:` after it.
   *
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold a JSON number, `expected '"'`
   *   when other chars follow it, no `:` follows (`expected ':'`), or the input
   *   ends (`unexpected end of input`)
   */
  def readKeyAsDouble(): Double = {
    nextTokenOrError('"', head)
    val x = readDouble(isToken = false)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding an integer, such as `"12345678901234567890"`,
   * into a `BigInt`, then the `:` after it. Rejects a key with
   * [[JsonReader.bigIntDigitsLimit]] (308) or more digits.
   *
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold an integer,
   *   `value exceeds limit for number of digits`, `expected '"'` when other
   *   chars follow the digits, no `:` follows (`expected ':'`), or the input
   *   ends (`unexpected end of input`)
   */
  def readKeyAsBigInt(): BigInt = readKeyAsBigInt(bigIntDigitsLimit)

  /**
   * Reads an object key holding an integer into a `BigInt`, then the `:` after
   * it, rejecting a key with `digitsLimit` or more digits.
   *
   * @param digitsLimit
   *   one more than the largest number of digits accepted
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold an integer,
   *   `value exceeds limit for number of digits`, `expected '"'` when other
   *   chars follow the digits, no `:` follows (`expected ':'`), or the input
   *   ends (`unexpected end of input`)
   */
  def readKeyAsBigInt(digitsLimit: Int): BigInt = {
    nextTokenOrError('"', head)
    val x = readBigInt(isToken = false, digitsLimit)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a number, such as `"49.99"`, into a
   * `BigDecimal` with the rounding and limits of `readBigDecimal()`, except
   * that leading zeros are accepted, then the `:` after it.
   *
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold a JSON number,
   *   `value exceeds limit for number of digits`,
   *   `value exceeds limit for scale`, `expected '"'` when other chars follow
   *   the number, no `:` follows (`expected ':'`), or the input ends
   *   (`unexpected end of input`)
   */
  def readKeyAsBigDecimal(): BigDecimal =
    readKeyAsBigDecimal(bigDecimalMathContext, bigDecimalScaleLimit, bigDecimalDigitsLimit)

  /**
   * Reads an object key holding a number into a `BigDecimal` with the given
   * rounding and limits, as `readBigDecimal(mc, scaleLimit, digitsLimit)` does,
   * except that leading zeros are accepted, then the `:` after it.
   *
   * @param mc
   *   the math context to round with, also attached to the result
   * @param scaleLimit
   *   the smallest absolute scale that is rejected
   * @param digitsLimit
   *   the smallest number of digits that is rejected
   * @throws JsonCodecError
   *   `illegal number` when the key does not hold a JSON number,
   *   `value exceeds limit for number of digits`,
   *   `value exceeds limit for scale`, `expected '"'` when other chars follow
   *   the number, no `:` follows (`expected ':'`), or the input ends
   *   (`unexpected end of input`)
   */
  def readKeyAsBigDecimal(mc: MathContext, scaleLimit: Int, digitsLimit: Int): BigDecimal = {
    nextTokenOrError('"', head)
    val x = readBigDecimal(isToken = false, mc, scaleLimit, digitsLimit)
    nextByteOrError('"', head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads an object key holding a [[java.util.UUID]] in the form that
   * [[readUUID]] accepts, then the `:` after it.
   *
   * @throws JsonCodecError
   *   when the key is not in that form, no `:` follows (`expected ':'`), or the
   *   input ends (`unexpected end of input`)
   */
  def readKeyAsUUID(): UUID = {
    nextTokenOrError('"', head)
    val x = parseUUID(head)
    nextTokenOrError(':', head)
    x
  }

  /**
   * Reads a JSON number into a `Byte`. The number must be an integer in the
   * `Byte` range, without a leading zero, a fraction or an exponent.
   *
   * A number that starts with `0` is not checked past the `0`: `0.5` or `0e2`
   * reads as `0` and leaves the rest unread, so the error, if any, comes from
   * the next read (a known bug in 0.0.56).
   *
   * @throws JsonCodecError
   *   `illegal number` when the next token is not a number or has a fraction or
   *   exponent, `illegal number with leading zero` for a number such as `007`,
   *   `value is too large for byte` when it is outside the `Byte` range in
   *   either direction, or the input ends (`unexpected end of input`)
   */
  def readByte(): Byte = readByte(isToken = true)

  /**
   * Reads a JSON string that holds exactly one char, such as `"a"` or
   * `"\u00e9"`, into a `Char`. A char that needs a surrogate pair, such as an
   * emoji, does not fit in a `Char` and is rejected.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or the string holds
   *   two or more chars, `illegal character` for an empty string,
   *   `illegal surrogate character` for a surrogate or a char that needs a
   *   pair, `illegal escape sequence`, `expected hex digit` for a malformed
   *   `\u` escape, `unescaped control character` or `malformed byte(s)` for a
   *   malformed char, or the input ends (`unexpected end of input`)
   */
  def readChar(): Char = {
    nextTokenOrError('"', head)
    val x = parseChar(head)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON number into a `Short`. The number must be an integer in the
   * `Short` range, without a leading zero, a fraction or an exponent.
   *
   * A number that starts with `0` is not checked past the `0`: `0.5` or `0e2`
   * reads as `0` and leaves the rest unread, so the error, if any, comes from
   * the next read (a known bug in 0.0.56).
   *
   * @throws JsonCodecError
   *   `illegal number` when the next token is not a number or has a fraction or
   *   exponent, `illegal number with leading zero` for a number such as `007`,
   *   `value is too large for short` when it is outside the `Short` range in
   *   either direction, or the input ends (`unexpected end of input`)
   */
  def readShort(): Short = readShort(isToken = true)

  /**
   * Reads a JSON number into an `Int`. The number must be an integer in the
   * `Int` range, without a leading zero, a fraction or an exponent.
   *
   * A number that starts with `0` is not checked past the `0`: `0.5` or `0e2`
   * reads as `0` and leaves the rest unread, so the error, if any, comes from
   * the next read (a known bug in 0.0.56).
   *
   * @throws JsonCodecError
   *   `illegal number` when the next token is not a number or has a fraction or
   *   exponent, `illegal number with leading zero` for a number such as `007`,
   *   `value is too large for int` when it is outside the `Int` range in either
   *   direction, or the input ends (`unexpected end of input`)
   */
  def readInt(): Int = readInt(isToken = true)

  /**
   * Reads a JSON number into a `Long`. The number must be an integer in the
   * `Long` range, without a leading zero, a fraction or an exponent.
   *
   * A number that starts with `0` is not checked past the `0`: `0.5` or `0e2`
   * reads as `0` and leaves the rest unread, so the error, if any, comes from
   * the next read (a known bug in 0.0.56).
   *
   * @throws JsonCodecError
   *   `illegal number` when the next token is not a number or has a fraction or
   *   exponent, `illegal number with leading zero` for a number such as `007`,
   *   `value is too large for long` when it is outside the `Long` range in
   *   either direction, or the input ends (`unexpected end of input`)
   */
  def readLong(): Long = readLong(isToken = true)

  /**
   * Reads a JSON number into the nearest `Double`. A number beyond the `Double`
   * range reads as `Double.PositiveInfinity` or `Double.NegativeInfinity`, and
   * one too close to zero reads as `0.0` (or `-0.0` when negative), without an
   * error, although [[JsonWriter]] then rejects the infinity (a known bug in
   * 0.0.56). `NaN` and `Infinity` are not JSON numbers and are rejected.
   *
   * @throws JsonCodecError
   *   `illegal number` when the next token is not a JSON number (for example
   *   `.5`, `1.`, `+1` or `NaN`), `illegal number with leading zero` for a
   *   number such as `01.5`, or the input ends (`unexpected end of input`)
   */
  def readDouble(): Double = readDouble(isToken = true)

  /**
   * Reads a JSON number into the nearest `Float`. A number beyond the `Float`
   * range reads as `Float.PositiveInfinity` or `Float.NegativeInfinity`, and
   * one too close to zero reads as `0.0f` (or `-0.0f` when negative), without
   * an error, although [[JsonWriter]] then rejects the infinity. `NaN` and
   * `Infinity` are not JSON numbers and are rejected.
   *
   * @throws JsonCodecError
   *   `illegal number` when the next token is not a JSON number (for example
   *   `.5`, `1.`, `+1` or `NaN`), `illegal number with leading zero` for a
   *   number such as `01.5`, or the input ends (`unexpected end of input`)
   */
  def readFloat(): Float = readFloat(isToken = true)

  /**
   * Reads a JSON integer number into a `BigInt`. Rejects a number with
   * [[JsonReader.bigIntDigitsLimit]] (308) or more digits, so at most 307
   * digits are read; `readBigInt(digitsLimit)` takes another limit.
   *
   * A number that starts with `0` is not checked past the `0`: `0.5` or `0e2`
   * reads as `0` and leaves the rest unread, so the error, if any, comes from
   * the next read (a known bug in 0.0.56).
   *
   * @throws JsonCodecError
   *   `illegal number` when the next token is not an integer or has a fraction
   *   or exponent, `illegal number with leading zero`,
   *   `value exceeds limit for number of digits`, or the input ends
   *   (`unexpected end of input`)
   */
  def readBigInt(): BigInt = readBigInt(isToken = true, bigIntDigitsLimit)

  /**
   * Reads a JSON integer number into a `BigInt`, rejecting a number with
   * `digitsLimit` or more digits. A low limit protects a service from very long
   * numbers in untrusted input.
   *
   * A number that starts with `0` is not checked past the `0`: `0.5` or `0e2`
   * reads as `0` and leaves the rest unread, so the error, if any, comes from
   * the next read (a known bug in 0.0.56).
   *
   * @param digitsLimit
   *   one more than the largest number of digits accepted
   * @throws JsonCodecError
   *   `illegal number` when the next token is not an integer or has a fraction
   *   or exponent, `illegal number with leading zero`,
   *   `value exceeds limit for number of digits`, or the input ends
   *   (`unexpected end of input`)
   */
  def readBigInt(digitsLimit: Int): BigInt = readBigInt(isToken = true, digitsLimit)

  /**
   * Reads a JSON number into a `BigDecimal` with
   * [[JsonReader.bigDecimalMathContext]], `MathContext.DECIMAL128`: a number
   * with more than 34 significant digits is rounded to 34 (`HALF_EVEN`), and
   * the result carries that math context. The scale of the input is kept, so
   * `1.50` reads with scale 2.
   *
   * Rejects a number with [[JsonReader.bigDecimalDigitsLimit]] (308) or more
   * digits, counting the integer and fraction digits as written, and a result
   * whose scale is [[JsonReader.bigDecimalScaleLimit]] (6178) or more in
   * absolute value, such as `1e6178`.
   * `readBigDecimal(mc, scaleLimit, digitsLimit)` takes other settings.
   *
   * @throws JsonCodecError
   *   `illegal number` when the next token is not a JSON number or its exponent
   *   does not fit in an `Int`, `illegal number with leading zero`,
   *   `value exceeds limit for number of digits`,
   *   `value exceeds limit for scale`, or the input ends (`unexpected end of
   *   input`)
   */
  def readBigDecimal(): BigDecimal =
    readBigDecimal(isToken = true, bigDecimalMathContext, bigDecimalScaleLimit, bigDecimalDigitsLimit)

  /**
   * Reads a JSON number into a `BigDecimal` like `readBigDecimal()`, but rounds
   * with `mc` and applies the given limits. With `MathContext.UNLIMITED`, every
   * digit is kept.
   *
   * @param mc
   *   the math context to round with, also attached to the result
   * @param scaleLimit
   *   the smallest absolute scale that is rejected
   * @param digitsLimit
   *   the smallest number of digits that is rejected
   * @throws JsonCodecError
   *   `illegal number` when the next token is not a JSON number or its exponent
   *   does not fit in an `Int`, `illegal number with leading zero`,
   *   `value exceeds limit for number of digits`,
   *   `value exceeds limit for scale`, or the input ends (`unexpected end of
   *   input`)
   */
  def readBigDecimal(mc: MathContext, scaleLimit: Int, digitsLimit: Int): BigDecimal =
    readBigDecimal(isToken = true, mc, scaleLimit, digitsLimit)

  /**
   * Reads a JSON string into a `String`, decoding escape sequences and UTF-8.
   * `null` is not accepted.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string, or when the string
   *   has an unescaped control character, an illegal escape sequence, a lone
   *   surrogate or malformed UTF-8, it does not fit in
   *   `ReaderConfig#maxCharBufSize` chars, or the input ends
   */
  def readString(): String = {
    nextTokenOrError('"', head)
    val pos = head
    val len = parseString(0, Math.min(tail - pos, charBuf.length), charBuf, pos)
    new String(charBuf, 0, len)
  }

  /**
   * Reads a JSON string holding a [[java.time.Duration]] in ISO-8601 form, such
   * as `"PT1H30M"`, `"PT-0.5S"` or `"P2DT3H"`: the form `Duration.toString`
   * writes, plus a day part and a sign on the whole value or on each part.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal duration` when the value
   *   overflows a `Duration` or `expected digit`, or the input ends
   *   (`unexpected end of input`)
   */
  def readDuration(): Duration = {
    nextTokenOrError('"', head)
    parseDuration(false)
  }

  /**
   * Reads a JSON string holding a [[java.time.Instant]] in ISO-8601 form, such
   * as `"2024-03-15T10:15:30Z"` or `"2024-03-15T10:15:30.5Z"`. The seconds are
   * required. An offset such as `"+01:00"` in place of `Z` is accepted and
   * applied.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal day` for a date such as
   *   February 30 or `expected digit`, or the input ends (`unexpected end of
   *   input`)
   */
  def readInstant(): Instant = {
    nextTokenOrError('"', head)
    parseInstant(false)
  }

  /**
   * Reads a JSON string holding a [[java.time.LocalDate]] in ISO-8601 form,
   * such as `"2024-03-15"`. A year outside 0000 to 9999 needs a sign, as in
   * `"+10000-01-01"`.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal day` for a date such as
   *   `2023-02-29` or `expected digit`, or the input ends (`unexpected end of
   *   input`)
   */
  def readLocalDate(): LocalDate = {
    nextTokenOrError('"', head)
    parseLocalDate(false)
  }

  /**
   * Reads a JSON string holding a [[java.time.LocalDateTime]] in ISO-8601 form,
   * such as `"2024-03-15T10:15"` or `"2024-03-15T10:15:30.123"`. The seconds
   * are optional.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal hour` for an hour such as
   *   24 or `expected digit`, or the input ends (`unexpected end of input`)
   */
  def readLocalDateTime(): LocalDateTime = {
    nextTokenOrError('"', head)
    parseLocalDateTime(false)
  }

  /**
   * Reads a JSON string holding a [[java.time.LocalTime]] in ISO-8601 form,
   * such as `"10:15"`, `"10:15:30"` or `"10:15:30.123456789"`. The seconds are
   * optional.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal hour` for an hour such as
   *   24 or `expected digit`, or the input ends (`unexpected end of input`)
   */
  def readLocalTime(): LocalTime = {
    nextTokenOrError('"', head)
    parseLocalTime(false)
  }

  /**
   * Reads a JSON string holding a [[java.time.MonthDay]] in ISO-8601 form, such
   * as `"--02-29"`.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal day` for a day such as
   *   `--02-30` or `expected digit`, or the input ends (`unexpected end of
   *   input`)
   */
  def readMonthDay(): MonthDay = {
    nextTokenOrError('"', head)
    parseMonthDay(head, false)
  }

  /**
   * Reads a JSON string holding a [[java.time.OffsetDateTime]] in ISO-8601
   * form, such as `"2024-03-15T10:15+01:00"` or `"2024-03-15T10:15:30Z"`. The
   * seconds are optional.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal timezone offset hour` for
   *   an hour above 18 or `expected digit`, or the input ends (`unexpected end
   *   of input`)
   */
  def readOffsetDateTime(): OffsetDateTime = {
    nextTokenOrError('"', head)
    parseOffsetDateTime(false)
  }

  /**
   * Reads a JSON string holding a [[java.time.OffsetTime]] in ISO-8601 form,
   * such as `"10:15+01:00"` or `"10:15:30Z"`. The seconds are optional.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal timezone offset hour` for
   *   an hour above 18 or `expected digit`, or the input ends (`unexpected end
   *   of input`)
   */
  def readOffsetTime(): OffsetTime = {
    nextTokenOrError('"', head)
    parseOffsetTime(false)
  }

  /**
   * Reads a JSON string holding a [[java.time.Period]] in ISO-8601 form, such
   * as `"P1Y2M3D"` or `"P0D"`. Weeks are accepted and added to the days:
   * `"P1W2D"` reads as 9 days.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal period` when a part
   *   overflows an `Int` or `expected digit`, or the input ends (`unexpected
   *   end of input`)
   */
  def readPeriod(): Period = {
    nextTokenOrError('"', head)
    parsePeriod(false)
  }

  /**
   * Reads a JSON string holding a year, such as `"2024"` or `"-44"`, into a
   * [[java.time.Year]]: an optional sign and one to nine digits. A JSON number
   * such as `2024` is not accepted.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or has more than nine
   *   digits, a message such as `expected digit` for other chars,
   *   `illegal year` for `"-0"`, or the input ends (`unexpected end of input`)
   */
  def readYear(): Year = {
    nextTokenOrError('"', head)
    Year.of {
      var year = 0
      var pos  = head
      if (
        pos + 4 < tail && {
          val buf =
            this.buf // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          year = ByteArrayAccess.getInt(buf, pos) - 0x30303030
          ((year + 0x76767676 | year) & 0x80808080) == 0 && buf(pos + 4) == '"'
        }
      ) {
        year = (year * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
        head = pos + 5
        year
      } else {
        val b1  = nextByte(head)
        var buf = this.buf
        pos = head
        year = 0
        var yearDigits = 0
        var b          = b1
        if (b >= '0' && b <= '9') {
          year = b - '0'
          yearDigits = 1
        } else if (b != '-' && b != '+') decodeError("expected '-' or '+' or digit")
        while ({
          if (pos >= tail) {
            pos = loadMoreOrError(pos)
            buf = this.buf
          }
          b = buf(pos)
          (b >= '0' && b <= '9') && yearDigits < 9
        }) {
          year = year * 10 + (b - '0')
          yearDigits += 1
          pos += 1
        }
        head = pos + 1
        if (b != '"') {
          if (yearDigits == 0) digitError()
          if (yearDigits == 9) tokenError('"')
          tokenOrDigitError('"')
        }
        if (b1 == '-') {
          if (year == 0) yearError()
          year = -year
        }
        year
      }
    }
  }

  /**
   * Reads a JSON string holding a [[java.time.YearMonth]] in ISO-8601 form,
   * such as `"2024-03"`.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal month` for a month such as
   *   13 or `expected digit`, or the input ends (`unexpected end of input`)
   */
  def readYearMonth(): YearMonth = {
    nextTokenOrError('"', head)
    parseYearMonth(head)
  }

  /**
   * Reads a JSON string holding a [[java.time.ZonedDateTime]] in ISO-8601 form,
   * such as `"2024-03-15T10:15+01:00[Europe/Paris]"`. The zone in brackets is
   * optional; without it the offset is the zone. With it, the offset fixes the
   * instant and the zone its rules.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal timezone` for an unknown
   *   zone or `expected digit`, or the input ends (`unexpected end of input`)
   */
  def readZonedDateTime(): ZonedDateTime = {
    nextTokenOrError('"', head)
    parseZonedDateTime(false)
  }

  /**
   * Reads a JSON string holding a zone ID, such as `"Europe/Paris"` or
   * `"UTC+01:00"`, into a [[java.time.ZoneId]], as `ZoneId.of` accepts it.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string, `illegal timezone`
   *   for an unknown or malformed zone ID, or the input ends (`unexpected end
   *   of input`)
   */
  def readZoneId(): ZoneId = {
    nextTokenOrError('"', head)
    parseZoneId()
  }

  /**
   * Reads a JSON string holding a [[java.time.ZoneOffset]] in ISO-8601 form,
   * such as `"+01:00"`, `"-05:30:15"` or `"Z"`, of at most 18 hours.
   *
   * @throws JsonCodecError
   *   when the next token is not a string in this form, with a message that
   *   names the part that is wrong, such as `illegal timezone offset hour` for
   *   an hour above 18 or `expected digit`, or the input ends (`unexpected end
   *   of input`)
   */
  def readZoneOffset(): ZoneOffset = {
    nextTokenOrError('"', head)
    parseZoneOffset()
  }

  /**
   * Reads a JSON string holding a [[java.util.UUID]] in the 8-4-4-4-12 hex
   * form, such as `"123e4567-e89b-12d3-a456-426614174000"`. Upper- and
   * lower-case hex digits are accepted.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or the UUID is longer,
   *   `expected hex digit` or `expected '-'` for a malformed UUID, or the input
   *   ends (`unexpected end of input`)
   */
  def readUUID(): UUID = {
    nextTokenOrError('"', head)
    parseUUID(head)
  }

  /**
   * Reads the JSON literal `true` or `false`.
   *
   * @throws JsonCodecError
   *   `illegal boolean` for any other token, or the input ends (`unexpected end
   *   of input`)
   */
  def readBoolean(): Boolean = parseBoolean(isToken = true, head)

  /**
   * Reads a JSON string into the internal char buffer and returns its length.
   * It allocates no `String`: compare the string with [[isCharBufEqualsTo]] or
   * [[charBufToHashCode]], or report it with [[enumValueError]], before the
   * next string read overwrites it.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string, or when the string
   *   has an unescaped control character, an illegal escape sequence, a lone
   *   surrogate or malformed UTF-8, it does not fit in
   *   `ReaderConfig#maxCharBufSize` chars, or the input ends
   */
  def readStringAsCharBuf(): Int = {
    nextTokenOrError('"', head)
    val pos = head
    parseString(0, Math.min(tail - pos, charBuf.length), charBuf, pos)
  }

  /**
   * Reads a JSON string holding a `Byte`, such as `"42"`, as
   * `JsonWriter#writeValAsString` writes it. Leading zeros are accepted
   * (`"007"` reads as 7); whitespace, a fraction or an exponent inside the
   * quotes is not.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the digits, `illegal number` when the string does not hold an integer,
   *   `value is too large for byte` when it is outside the `Byte` range, or the
   *   input ends (`unexpected end of input`)
   */
  def readStringAsByte(): Byte = {
    nextTokenOrError('"', head)
    val x = readByte(isToken = false)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON string holding a `Short`, such as `"2021"`, as
   * `JsonWriter#writeValAsString` writes it. Leading zeros are accepted
   * (`"007"` reads as 7); whitespace, a fraction or an exponent inside the
   * quotes is not.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the digits, `illegal number` when the string does not hold an integer,
   *   `value is too large for short` when it is outside the `Short` range, or
   *   the input ends (`unexpected end of input`)
   */
  def readStringAsShort(): Short = {
    nextTokenOrError('"', head)
    val x = readShort(isToken = false)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON string holding an `Int`, such as `"2021"`, as
   * `JsonWriter#writeValAsString` writes it. Leading zeros are accepted
   * (`"007"` reads as 7); whitespace, a fraction or an exponent inside the
   * quotes is not.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the digits, `illegal number` when the string does not hold an integer,
   *   `value is too large for int` when it is outside the `Int` range, or the
   *   input ends (`unexpected end of input`)
   */
  def readStringAsInt(): Int = {
    nextTokenOrError('"', head)
    val x = readInt(isToken = false)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON string holding a `Long`, such as `"2021"`, as
   * `JsonWriter#writeValAsString` writes it. Leading zeros are accepted
   * (`"007"` reads as 7); whitespace, a fraction or an exponent inside the
   * quotes is not.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the digits, `illegal number` when the string does not hold an integer,
   *   `value is too large for long` when it is outside the `Long` range, or the
   *   input ends (`unexpected end of input`)
   */
  def readStringAsLong(): Long = {
    nextTokenOrError('"', head)
    val x = readLong(isToken = false)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON string holding a number, such as `"49.99"`, into a `Double`
   * with the rules of [[readDouble]], except that leading zeros are accepted.
   * `"NaN"` and `"Infinity"` are rejected.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the number, `illegal number` when the string does not hold a JSON number,
   *   or the input ends (`unexpected end of input`)
   */
  def readStringAsDouble(): Double = {
    nextTokenOrError('"', head)
    val x = readDouble(isToken = false)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON string holding a number, such as `"49.99"`, into a `Float`
   * with the rules of [[readFloat]], except that leading zeros are accepted.
   * `"NaN"` and `"Infinity"` are rejected.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the number, `illegal number` when the string does not hold a JSON number,
   *   or the input ends (`unexpected end of input`)
   */
  def readStringAsFloat(): Float = {
    nextTokenOrError('"', head)
    val x = readFloat(isToken = false)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON string holding an integer, such as `"12345678901234567890"`,
   * into a `BigInt`. Leading zeros are accepted. Rejects a number with
   * [[JsonReader.bigIntDigitsLimit]] (308) or more digits.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the digits, `illegal number` when the string does not hold an integer,
   *   `value exceeds limit for number of digits`, or the input ends
   *   (`unexpected end of input`)
   */
  def readStringAsBigInt(): BigInt = readStringAsBigInt(bigIntDigitsLimit)

  /**
   * Reads a JSON string holding an integer into a `BigInt`, rejecting a number
   * with `digitsLimit` or more digits. Leading zeros are accepted.
   *
   * @param digitsLimit
   *   one more than the largest number of digits accepted
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the digits, `illegal number` when the string does not hold an integer,
   *   `value exceeds limit for number of digits`, or the input ends
   *   (`unexpected end of input`)
   */
  def readStringAsBigInt(digitsLimit: Int): BigInt = {
    nextTokenOrError('"', head)
    val x = readBigInt(isToken = false, digitsLimit)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON string holding a number, such as `"49.99"`, into a
   * `BigDecimal` with the rounding and limits of `readBigDecimal()`, except
   * that leading zeros are accepted.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the number, `illegal number` when the string does not hold a JSON number,
   *   `value exceeds limit for number of digits`,
   *   `value exceeds limit for scale`, or the input ends (`unexpected end of
   *   input`)
   */
  def readStringAsBigDecimal(): BigDecimal =
    readStringAsBigDecimal(bigDecimalMathContext, bigDecimalScaleLimit, bigDecimalDigitsLimit)

  /**
   * Reads a JSON string holding a number into a `BigDecimal` with the given
   * rounding and limits, as `readBigDecimal(mc, scaleLimit, digitsLimit)` does,
   * except that leading zeros are accepted.
   *
   * @param mc
   *   the math context to round with, also attached to the result
   * @param scaleLimit
   *   the smallest absolute scale that is rejected
   * @param digitsLimit
   *   the smallest number of digits that is rejected
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the number, `illegal number` when the string does not hold a JSON number,
   *   `value exceeds limit for number of digits`,
   *   `value exceeds limit for scale`, or the input ends (`unexpected end of
   *   input`)
   */
  def readStringAsBigDecimal(mc: MathContext, scaleLimit: Int, digitsLimit: Int): BigDecimal = {
    nextTokenOrError('"', head)
    val x = readBigDecimal(isToken = false, mc, scaleLimit, digitsLimit)
    nextByteOrError('"', head)
    x
  }

  /**
   * Reads a JSON string holding a boolean, `"true"` or `"false"`.
   *
   * @throws JsonCodecError
   *   `expected '"'` when the next token is not a string or other chars follow
   *   the boolean, `illegal boolean` when the string holds anything else, or
   *   the input ends (`unexpected end of input`)
   */
  def readStringAsBoolean(): Boolean = {
    nextTokenOrError('"', head)
    val x = parseBoolean(isToken = false, head)
    nextByteOrError('"', head)
    x
  }

  /**
   * Returns the bytes of the next JSON value as they are in the input, without
   * decoding them, and moves the read position past the value. The bytes
   * include the whitespace before the value. The value is found the way
   * [[skip]] finds it, so it is not validated: `[1,}]` comes back as it is.
   *
   * @throws JsonCodecError
   *   `expected value` when the next token does not start a JSON value, or the
   *   input ends (`unexpected end of input`)
   */
  def readRawValAsBytes(): Array[Byte] = try {
    setMark(head)
    skip()
    val from = marks(markNum - 1)
    val len  = head - from
    val x    = new Array[Byte](len)
    System.arraycopy(buf, from, x, 0, len)
    x
  } finally markNum -= 1

  /**
   * Reads a raw JSON value into an [[java.time.Duration]] instance.
   *
   * @return
   *   an [[java.time.Duration]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsDuration(): Duration = parseDuration(true)

  /**
   * Reads a raw JSON value into an [[java.time.Instant]] instance.
   *
   * @return
   *   an [[java.time.Instant]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsInstant(): Instant = parseInstant(true)

  /**
   * Reads a raw JSON value into an [[java.time.LocalDate]] instance.
   *
   * @return
   *   an [[java.time.LocalDate]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsLocalDate(): LocalDate = parseLocalDate(true)

  /**
   * Reads a raw JSON value into an [[java.time.LocalDateTime]] instance.
   *
   * @return
   *   an [[java.time.LocalDateTime]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsLocalDateTime(): LocalDateTime = parseLocalDateTime(true)

  /**
   * Reads a raw JSON value into an [[java.time.LocalTime]] instance.
   *
   * @return
   *   an [[java.time.LocalTime]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsLocalTime(): LocalTime = parseLocalTime(true)

  /**
   * Reads a raw JSON value into an [[java.time.MonthDay]] instance.
   *
   * @return
   *   an [[java.time.MonthDay]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsMonthDay(): MonthDay = parseMonthDay(head, true)

  /**
   * Reads a raw JSON value into an [[java.time.OffsetDateTime]] instance.
   *
   * @return
   *   an [[java.time.OffsetDateTime]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsOffsetDateTime(): OffsetDateTime = parseOffsetDateTime(true)

  /**
   * Reads a raw JSON value into an [[java.time.OffsetTime]] instance.
   *
   * @return
   *   an [[java.time.OffsetTime]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsOffsetTime(): OffsetTime = parseOffsetTime(true)

  /**
   * Reads a raw JSON value into an [[java.time.Period]] instance.
   *
   * @return
   *   an [[java.time.Period]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsPeriod(): Period = parsePeriod(true)

  /**
   * Reads a raw JSON value into an [[java.time.ZonedDateTime]] instance.
   *
   * @return
   *   an [[java.time.ZonedDateTime]] instance of the raw JSON value.
   * @throws JsonCodecError
   *   in cases of reaching the end of input or invalid type of JSON value
   */
  private[json] def readRawValAsZonedDateTime(): ZonedDateTime = parseZonedDateTime(true)

  /**
   * Reads the literal `null` and returns `default`. It does not skip
   * whitespace: the read position must be at the first byte of the token, as it
   * is after `isNextToken('n')` or [[nextToken]], followed by
   * [[rollbackToken]]. Only the four bytes are checked, so `nullx` reads as
   * `null` and leaves `x` unread.
   *
   * @param default
   *   the value to return for `null`; when it is `null` itself, the method
   *   always throws
   * @param msg
   *   the message of the error thrown when the token is not `null`
   * @throws JsonCodecError
   *   with the message `msg` when the bytes are not `null` or `default` is
   *   `null`, or `unexpected end of input`
   */
  @tailrec
  def readNullOrError[A](default: A, msg: String): A =
    if (default != null) {
      val pos = head
      if (pos + 3 < tail) {
        if (ByteArrayAccess.getInt(buf, pos) == 0x6c6c756e) {
          head = pos + 4
          default
        } else decodeError(msg)
      } else if (buf(pos) == 'n') {
        head = loadMoreOrError(pos)
        readNullOrError(default, msg)
      } else decodeError(msg)
    } else decodeError(msg)

  /**
   * Reads the literal `null` like [[readNullOrError]] and returns `default`,
   * but fails with a message that also names `t`, the token that starts the
   * other value the codec accepts, such as `[` for an array.
   *
   * @param default
   *   the value to return for `null`; when it is `null` itself, the method
   *   always throws
   * @param t
   *   the token named in the error message
   * @throws JsonCodecError
   *   `expected '<t>' or null` when the bytes are not `null`, `expected '<t>'`
   *   when `default` is `null`, or `unexpected end of input`
   */
  @tailrec
  def readNullOrTokenError[A](default: A, t: Byte): A =
    if (default != null) {
      val pos = head
      if (pos + 3 < tail) {
        if (ByteArrayAccess.getInt(buf, pos) == 0x6c6c756e) {
          head = pos + 4
          default
        } else tokenOrNullError(t)
      } else if (buf(pos) == 'n') {
        head = loadMoreOrError(pos)
        readNullOrTokenError(default, t)
      } else tokenOrNullError(t)
    } else tokenError(t)

  /**
   * Reads and returns the next byte, without skipping whitespace.
   *
   * @throws JsonCodecError
   *   when the input ends (`unexpected end of input`)
   */
  def nextByte(): Byte = nextByte(head)

  /**
   * Skips whitespace (space, tab, line feed and carriage return), then reads
   * and returns the next byte.
   *
   * @throws JsonCodecError
   *   when the input ends (`unexpected end of input`)
   */
  def nextToken(): Byte = nextToken(head)

  /**
   * Skips whitespace, reads the next byte and returns whether it is `t`. The
   * byte is read either way: call [[rollbackToken]] to read it again.
   *
   * @throws JsonCodecError
   *   when the input ends (`unexpected end of input`)
   */
  def isNextToken(t: Byte): Boolean = isNextToken(t, head)

  /**
   * Skips whitespace and reads the next byte, which must be `t`.
   *
   * @throws JsonCodecError
   *   `expected '<t>'` when the byte is another one, or the input ends
   *   (`unexpected end of input`)
   */
  def nextTokenOrError(t: Byte): Unit = nextTokenOrError(t, head)

  /**
   * Returns whether the last byte read is `t`, such as the token that the last
   * [[nextToken]] or [[isNextToken]] call read.
   *
   * @throws java.lang.IllegalStateException
   *   with the message
   *   `expected preceding call of 'nextToken()' or 'isNextToken()'` when
   *   nothing has been read from the internal buffer yet
   */
  def isCurrentToken(t: Byte): Boolean = {
    val pos = head
    if (pos == 0) illegalTokenOperation()
    buf(pos - 1) == t
  }

  /**
   * Returns whether any input is left after the read position, reading more
   * from an `InputStream` or a `ByteBuffer` without an accessible array (a
   * direct or read-only buffer) when the internal buffer is used up. Whitespace
   * counts as input.
   */
  def hasRemaining(): Boolean = head < tail || loadMore(head) < tail

  /**
   * Moves the read position back by one byte, so that the next read reads the
   * last token again. Call it once, right after the token was read.
   *
   * @throws java.lang.IllegalStateException
   *   with the message
   *   `expected preceding call of 'nextToken()' or 'isNextToken()'` when
   *   nothing has been read from the internal buffer yet
   */
  def rollbackToken(): Unit = {
    val pos = head
    if (pos == 0) illegalTokenOperation()
    head = pos - 1
  }

  /**
   * Returns the hash of the first `len` chars of the internal char buffer, as
   * [[readKeyAsCharBuf]] or [[readStringAsCharBuf]] leaves them. It is the
   * value that `String#hashCode` returns for the same chars, so a codec can
   * match a key against precomputed hashes without allocating a `String`.
   */
  def charBufToHashCode(len: Int): Int = {
    val cs   = charBuf
    var h, i = 0
    while (i < len) {
      h = (h << 5) + (cs(i) - h)
      i += 1
    }
    h
  }

  /**
   * Returns whether the first `len` chars of the internal char buffer, as
   * [[readKeyAsCharBuf]] or [[readStringAsCharBuf]] leaves them, are equal to
   * `s`.
   */
  def isCharBufEqualsTo(len: Int, s: String): Boolean = {
    if (s.length != len) return false
    val charBuf = this.charBuf
    var idx     = 0
    while (idx < len) {
      if (s.charAt(idx) != charBuf(idx)) return false
      idx += 1
    }
    true
  }

  /**
   * Skips the next JSON value and the whitespace before it. It reads only
   * enough to find where the value ends: it rejects a first byte that no JSON
   * value starts with, but does not validate the rest, so `nope`, `[1,}]` and
   * `1-2+e` are skipped without an error (a known bug in 0.0.56).
   *
   * @throws JsonCodecError
   *   `expected value` when the next token does not start a JSON value, or the
   *   input ends (`unexpected end of input`)
   */
  @noinline
  def skip(): Unit = {
    val b   = nextToken(head)
    var pos = head
    if (b == '"') pos = skipString(pos)
    else if ((b >= '0' && b <= '9') || b == '-') pos = skipNumber(pos)
    else if (b == 'n' || b == 't') pos = skipFixedBytes(3, pos)
    else if (b == 'f') pos = skipFixedBytes(4, pos)
    else if (b == '[') pos = skipArray(0, pos)
    else if (b == '{') pos = skipObject(0, pos)
    else decodeError("expected value")
    head = pos
  }

  /**
   * Reserves `offset` slots, a `RegisterOffset` that counts object and
   * primitive slots, on top of the reader's register stack, and returns the
   * previous top, where the reserved slots start. Derived record codecs keep
   * field values there until they construct the record. Pair every call with
   * [[pop]] with the same `offset`, normally in a `finally` block.
   */
  def push(offset: RegisterOffset): RegisterOffset = {
    val top = this.top
    this.top = top + offset
    maxTop = Math.max(maxTop, this.top)
    top
  }

  /** Releases the slots that [[push]] reserved. Pass the same `offset`. */
  def pop(offset: RegisterOffset): Unit = top -= offset

  /**
   * Returns the register stack that [[push]] reserves slots in. The reader
   * reuses it for every top-level read and clears its object slots when the
   * read ends.
   */
  def registers: Registers = this.stack

  /**
   * Throws a [[JsonCodecError]] with the message `expected ']' or ','`. Call it
   * when the token after an array element is neither.
   *
   * @throws JsonCodecError
   *   always
   */
  @noinline
  def arrayEndOrCommaError(): Nothing = decodeError("expected ']' or ','")

  /**
   * Throws a [[JsonCodecError]] with the message `expected '}' or ','`. Call it
   * when the token after an object field is neither.
   *
   * @throws JsonCodecError
   *   always
   */
  @noinline
  def objectEndOrCommaError(): Nothing = decodeError("expected '}' or ','")

  @noinline
  private[this] def decodeError(msg: String): Nothing = throwDecodeError(msg)

  private[this] def throwDecodeError(msg: String): Nothing =
    if ((in eq null) && (bbuf eq null)) {
      val offset = (head - arrayStart).toLong
      var line   = 1
      var column = 1
      var idx    = arrayStart
      val limit  = if (head < arrayStart) arrayStart else if (head > tail) tail else head
      val arr    = this.buf
      while (idx < limit) {
        val b = arr(idx)
        if (b == '\n') {
          line += 1
          column = 1
        } else if ((b & 0xc0) != 0x80) column += 1
        idx += 1
      }
      throw new JsonCodecError(Nil, msg, if (offset < 0L) 0L else offset, line, column)
    } else {
      val offset = totalRead - (tail - head)
      throw new JsonCodecError(Nil, msg, if (offset < 0L) 0L else offset)
    }

  /**
   * Indicates whether the reader is currently in use.
   *
   * @return
   *   true if the reader is in use, false otherwise
   */
  private[json] def isInUse: Boolean = top >= 0

  /**
   * Reads a JSON value from the given byte array slice into an instance of type
   * `A` using the given [[JsonCodec]].
   *
   * @param codec
   *   the JSON value codec
   * @param buf
   *   the byte array with JSON input
   * @param from
   *   the start index of the slice (inclusive)
   * @param to
   *   the end index of the slice (exclusive)
   * @param config
   *   the reader configuration
   * @tparam A
   *   the type of the value to read
   * @return
   *   an instance of type `A` containing the decoded JSON value
   * @throws JsonCodecError
   *   in cases of reaching the end of input during parsing of JSON value or
   *   unexpected format of JSON value or when configured checking of reaching
   *   the end of input doesn't pass after reading of the whole JSON value
   */
  private[json] def read[A](
    codec: JsonCodec[A],
    buf: Array[Byte],
    from: Int,
    to: Int,
    config: ReaderConfig
  ): A = {
    top = 0
    maxTop = 0
    nestingDepth = 0
    totalRead = 0
    markNum = 0
    val currBuf = this.buf
    try {
      this.buf = buf
      this.config = config
      arrayStart = from
      head = from
      tail = to
      val x = codec.decodeValue(this)
      if (head != to && config.checkForEndOfInput) endOfInputOrError()
      x
    } finally {
      this.buf = currBuf
      if (charBuf.length > config.preferredCharBufSize) reallocateCharBufToPreferredSize()
      stack.clearObjects(maxTop)
      top = -1
    }
  }

  /**
   * Reads a JSON value from the given input stream into an instance of type `A`
   * using the given [[JsonCodec]].
   *
   * @param codec
   *   the JSON value codec
   * @param in
   *   the input stream with the JSON input
   * @param config
   *   the reader configuration
   * @tparam A
   *   the type of the value to read
   * @return
   *   an instance of type `A` containing the decoded JSON value
   * @throws JsonCodecError
   *   in cases of reaching the end of input during parsing of JSON value or
   *   unexpected format of JSON value or when configured checking of reaching
   *   the end of input doesn't pass after reading of the whole JSON value
   */
  private[json] def read[A](codec: JsonCodec[A], in: InputStream, config: ReaderConfig): A =
    try {
      top = 0
      maxTop = 0
      nestingDepth = 0
      arrayStart = 0
      head = 0
      tail = 0
      totalRead = 0
      markNum = 0
      this.config = config
      this.in = in
      if (buf.length < config.preferredBufSize) reallocateBufToPreferredSize()
      val x = codec.decodeValue(this)
      if (config.checkForEndOfInput) endOfInputOrError()
      x
    } finally {
      this.in = null
      if (buf.length > config.preferredBufSize) reallocateBufToPreferredSize()
      if (charBuf.length > config.preferredCharBufSize) reallocateCharBufToPreferredSize()
      stack.clearObjects(maxTop)
      top = -1
    }

  /**
   * Reads a JSON value from the given byte buffer into an instance of type `A`
   * using the given [[JsonCodec]].
   *
   * @param codec
   *   the JSON value codec
   * @param bbuf
   *   the byte buffer with the JSON input
   * @param config
   *   the reader configuration
   * @tparam A
   *   the type of the value to read
   * @return
   *   an instance of type `A` containing the decoded JSON value
   * @throws JsonCodecError
   *   in cases of reaching the end of input during parsing of JSON value or
   *   unexpected format of JSON value or when configured checking of reaching
   *   the end of input doesn't pass after reading of the whole JSON value
   */
  private[json] def read[A](codec: JsonCodec[A], bbuf: ByteBuffer, config: ReaderConfig): A = {
    top = 0
    maxTop = 0
    nestingDepth = 0
    markNum = 0
    totalRead = 0
    if (bbuf.hasArray) {
      val offset  = bbuf.arrayOffset
      val to      = offset + bbuf.limit()
      val currBuf = this.buf
      try {
        this.buf = bbuf.array
        this.config = config
        arrayStart = offset + bbuf.position()
        head = arrayStart
        tail = to
        val x = codec.decodeValue(this)
        if (head != to && config.checkForEndOfInput) endOfInputOrError()
        x
      } finally {
        this.buf = currBuf
        if (charBuf.length > config.preferredCharBufSize) reallocateCharBufToPreferredSize()
        bbuf.position(head - offset)
        stack.clearObjects(maxTop)
        top = -1
      }
    } else {
      val position = bbuf.position()
      try {
        this.config = config
        this.bbuf = bbuf
        arrayStart = 0
        head = 0
        tail = 0
        if (buf.length < config.preferredBufSize) reallocateBufToPreferredSize()
        val x = codec.decodeValue(this)
        if (config.checkForEndOfInput) endOfInputOrError()
        x
      } finally {
        this.bbuf = null
        if (buf.length > config.preferredBufSize) reallocateBufToPreferredSize()
        if (charBuf.length > config.preferredCharBufSize) reallocateCharBufToPreferredSize()
        bbuf.position(totalRead.toInt - tail + head + position)
        stack.clearObjects(maxTop)
        top = -1
      }
    }
  }

  /**
   * Skips whitespace characters and checks if there are non-whitespace
   * characters left in the input.
   *
   * @throws JsonCodecError
   *   when there is at least one non-whitespace character left in the input
   */
  private[json] def endOfInputOrError(): Unit = if (skipWhitespaces()) decodeError("expected end of input")

  /**
   * Skips whitespace characters in the input.
   *
   * @return
   *   `true` if and only if there are non-whitespace characters left in the
   *   input after skipping the whitespace
   */
  private[json] def skipWhitespaces(): Boolean = {
    var pos = head
    var buf = this.buf
    while (
      (pos < tail || {
        pos = loadMore(pos)
        buf = this.buf
        pos < tail
      }) && {
        val b = buf(pos)
        b == ' ' || b == '\n' || (b | 0x4) == '\r'
      }
    ) pos += 1
    head = pos
    pos != tail
  }

  @noinline
  private[this] def tokenOrDigitError(t: Byte): Nothing = {
    var idx = appendString("expected '", 0)
    idx = appendChar(t.toChar, idx)
    idx = appendString("' or digit", idx)
    decodeError(idx)
  }

  @noinline
  private[this] def tokensError(t1: Byte, t2: Byte): Nothing = {
    var idx = appendString("expected '", 0)
    idx = appendChar(t1.toChar, idx)
    idx = appendString("' or '", idx)
    idx = appendChar(t2.toChar, idx)
    idx = appendChar('\'', idx)
    decodeError(idx)
  }

  @noinline
  private[this] def tokenOrNullError(t: Byte): Nothing = {
    var idx = appendString("expected '", 0)
    idx = appendChar(t.toChar, idx)
    idx = appendString("' or null", idx)
    decodeError(idx)
  }

  @noinline
  private[this] def tokenError(t: Byte): Nothing = {
    var idx = appendString("expected '", 0)
    idx = appendChar(t.toChar, idx)
    idx = appendChar('\'', idx)
    decodeError(idx)
  }

  @noinline
  private[this] def decodeError(from: Int): Nothing = throwDecodeError(new String(charBuf, 0, from))

  @inline
  private[this] def setMark(pos: Int): Unit = {
    val idx = markNum
    if (idx == marks.length) growMarks()
    marks(idx) = pos
    markNum = idx + 1
  }

  private[this] def growMarks(): Unit = marks = java.util.Arrays.copyOf(marks, (marks.length | 1) << 1)

  @inline
  @tailrec
  private[this] def nextByte(pos: Int): Byte =
    if (pos < tail) {
      head = pos + 1
      buf(pos)
    } else nextByte(loadMoreOrError(pos))

  @inline
  @tailrec
  private[this] def nextByteOrError(t: Byte, pos: Int): Unit =
    if (pos < tail) {
      if (buf(pos) != t) tokenError(t)
      head = pos + 1
    } else nextByteOrError(t, loadMoreOrError(pos))

  @tailrec
  private[this] def nextToken(pos: Int): Byte =
    if (pos < tail) {
      val b = buf(pos)
      if (b == ' ' || b == '\n' || (b | 0x4) == '\r') nextToken(pos + 1)
      else {
        head = pos + 1
        b
      }
    } else nextToken(loadMoreOrError(pos))

  @tailrec
  private[this] def nextTokenOrError(t: Byte, pos: Int): Unit =
    if (pos < tail) {
      val b = buf(pos)
      head = pos + 1
      if (b != t && ((b != ' ' && b != '\n' && (b | 0x4) != '\r') || nextToken(pos + 1) != t)) tokenError(t)
    } else nextTokenOrError(t, loadMoreOrError(pos))

  @tailrec
  private[this] def isNextToken(t: Byte, pos: Int): Boolean =
    if (pos < tail) {
      val b = buf(pos)
      head = pos + 1
      b == t || ((b == ' ' || b == '\n' || (b | 0x4) == '\r') && nextToken(pos + 1) == t)
    } else isNextToken(t, loadMoreOrError(pos))

  @noinline
  private[this] def illegalTokenOperation(): Nothing =
    throw new IllegalStateException("expected preceding call of 'nextToken()' or 'isNextToken()'")

  @noinline
  private[this] def missingSetMarkOperation(): Nothing =
    throw new IllegalStateException("expected preceding call of 'setMark()'")

  @tailrec
  private[this] def parseInstantYearWithDash(pos: Int): Int =
    if (pos + 4 < tail) {
      val buf  = this.buf
      var year = ByteArrayAccess.getInt(buf, pos) - 0x30303030
      if (((year + 0x76767676 | year) & 0x80808080) == 0 && buf(pos + 4) == '-') { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
        year = (year * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
        head = pos + 5
        year
      } else parseNon4DigitYearWithByte('-', 10, year, pos)
    } else parseInstantYearWithDash(loadMoreOrError(pos))

  @tailrec
  private[this] def parseYearWithByte(t: Byte, pos: Int): Int =
    if (pos + 4 < tail) {
      val buf  = this.buf
      var year = ByteArrayAccess.getInt(buf, pos) - 0x30303030
      if (((year + 0x76767676 | year) & 0x80808080) == 0 && buf(pos + 4) == t) { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
        year = (year * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
        head = pos + 5
        year
      } else parseNon4DigitYearWithByte(t, 9, year, pos)
    } else parseYearWithByte(t, loadMoreOrError(pos))

  @noinline
  private[this] def parseNon4DigitYearWithByte(t: Byte, maxDigits: Int, y: Int, p: Int): Int = {
    val b1 = (y + 0x30).toByte
    if (b1 != '-' && b1 != '+') fourDigitYearWithByteError(t, p, y)
    var pos  = p + 1
    var buf  = this.buf
    var year = ByteArrayAccess.getInt(buf, pos) - 0x30303030
    val m    =
      (year + 0x76767676 | year) & 0x80808080 // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
    if (m != 0) digitError()
    year = (year * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
    pos += 4
    var yearDigits = 4
    var b: Byte    = 0
    while ({
      if (pos >= tail) {
        pos = loadMoreOrError(pos)
        buf = this.buf
      }
      b = buf(pos)
      (b >= '0' && b <= '9') && yearDigits < maxDigits
    }) {
      year =
        if (year > 100000000) 2147483647
        else year * 10 + (b - '0')
      yearDigits += 1
      pos += 1
    }
    head = pos + 1
    if (b1 == '-' && year == 0 || yearDigits == 10 && year > 1000000000) yearError()
    if (b != t) yearError(t, maxDigits, b1, yearDigits)
    if (b1 == '-') year = -year
    if (year >= 0 && year < 10000) digitError()
    year
  }

  @tailrec
  private[this] def parseMonthWithByte(t: Byte, pos: Int): Int =
    if (pos + 2 < tail) {
      val buf   = this.buf
      val b1    = buf(pos)
      val b2    = buf(pos + 1)
      val b3    = buf(pos + 2)
      val month = b1 * 10 + b2 - 528 // 528 == '0' * 11
      head = pos + 3
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (month < 1 || month > 12) monthError()
      if (b3 != t) tokenError(t)
      month
    } else parseMonthWithByte(t, loadMoreOrError(pos))

  @tailrec
  private[this] def parseDayWithByte(year: Int, month: Int, t: Byte, pos: Int): Int =
    if (pos + 2 < tail) {
      val buf = this.buf
      val b1  = buf(pos)
      val b2  = buf(pos + 1)
      val b3  = buf(pos + 2)
      val day = b1 * 10 + b2 - 528 // 528 == '0' * 11
      head = pos + 3
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (day == 0 || (day > 28 && day > maxDayForYearMonth(year, month))) dayError()
      if (b3 != t) tokenError(t)
      day
    } else parseDayWithByte(year, month, t, loadMoreOrError(pos))

  @tailrec
  private[this] def parseDay(year: Int, month: Int, pos: Int): Int =
    if (pos + 1 < tail) {
      val buf = this.buf
      val b1  = buf(pos)
      val b2  = buf(pos + 1)
      val day = b1 * 10 + b2 - 528 // 528 == '0' * 11
      head = pos + 2
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (day == 0 || (day > 28 && day > maxDayForYearMonth(year, month))) dayError()
      day
    } else parseDay(year, month, loadMoreOrError(pos))

  @tailrec
  private[this] def parseHourWithColon(pos: Int): Int =
    if (pos + 2 < tail) {
      val buf  = this.buf
      val b1   = buf(pos)
      val b2   = buf(pos + 1)
      val b3   = buf(pos + 2)
      val hour = b1 * 10 + b2 - 528 // 528 == '0' * 11
      head = pos + 3
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (hour > 23) hourError()
      if (b3 != ':') tokenError(':')
      hour
    } else parseHourWithColon(loadMoreOrError(pos))

  @tailrec
  private[this] def parseMinuteWithColon(pos: Int): Int =
    if (pos + 2 < tail) {
      val buf = this.buf
      val b1  = buf(pos)
      val b2  = buf(pos + 1)
      val b3  = buf(pos + 2)
      head = pos + 3
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (b1 > '5') minuteError()
      if (b3 != ':') tokenError(':')
      b1 * 10 + b2 - 528 // 528 == '0' * 11
    } else parseMinuteWithColon(loadMoreOrError(pos))

  @tailrec
  private[this] def parseMinute(pos: Int): Int =
    if (pos + 1 < tail) {
      val buf = this.buf
      val b1  = buf(pos)
      val b2  = buf(pos + 1)
      head = pos + 2
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (b1 > '5') minuteError()
      b1 * 10 + b2 - 528 // 528 == '0' * 11
    } else parseMinute(loadMoreOrError(pos))

  @tailrec
  private[this] def parseSecond(pos: Int): Int =
    if (pos + 1 < tail) {
      val buf = this.buf
      val b1  = buf(pos)
      val b2  = buf(pos + 1)
      head = pos + 2
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (b1 > '5') secondError()
      b1 * 10 + b2 - 528 // 528 == '0' * 11
    } else parseSecond(loadMoreOrError(pos))

  @tailrec
  private[this] def parseOffsetHour(pos: Int): Int =
    if (pos + 1 < tail) {
      val buf        = this.buf
      val b1         = buf(pos)
      val b2         = buf(pos + 1)
      val offsetHour = b1 * 10 + b2 - 528 // 528 == '0' * 11
      head = pos + 2
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (offsetHour > 18) timezoneOffsetHourError()
      offsetHour
    } else parseOffsetHour(loadMoreOrError(pos))

  @tailrec
  private[this] def parseOffsetMinute(pos: Int): Int =
    if (pos + 1 < tail) {
      val buf = this.buf
      val b1  = buf(pos)
      val b2  = buf(pos + 1)
      head = pos + 2
      if (b1 == '0' && b2 == '0') 0
      else {
        if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
        if (b1 > '5') timezoneOffsetMinuteError()
        b1 * 10 + b2 - 528 // 528 == '0' * 11
      }
    } else parseOffsetMinute(loadMoreOrError(pos))

  @tailrec
  private[this] def parseOffsetSecond(pos: Int): Int =
    if (pos + 1 < tail) {
      val buf = this.buf
      val b1  = buf(pos)
      val b2  = buf(pos + 1)
      head = pos + 2
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (b1 > '5') timezoneOffsetSecondError()
      b1 * 10 + b2 - 528 // 528 == '0' * 11
    } else parseOffsetSecond(loadMoreOrError(pos))

  @tailrec
  private[this] def parseOffsetSecondWithDoubleQuotes(pos: Int): Int =
    if (pos + 2 < tail) {
      val buf = this.buf
      val b1  = buf(pos)
      val b2  = buf(pos + 1)
      val b3  = buf(pos + 2)
      head = pos + 3
      if (b1 < '0' || b1 > '9' || b2 < '0' || b2 > '9') digitError()
      if (b1 > '5') timezoneOffsetSecondError()
      if (b3 != '"') tokenError('"')
      b1 * 10 + b2 - 528 // 528 == '0' * 11
    } else parseOffsetSecondWithDoubleQuotes(loadMoreOrError(pos))

  private[this] def parseZoneId(): ZoneId = {
    var pos = head
    var buf = this.buf
    setMark(pos)
    try {
      var hash, bs = 0L
      while (
        (pos + 7 < tail || {
          bs = 0L
          var b = 0: Byte
          while ({
            if (pos >= tail) {
              pos = loadMoreOrError(pos)
              buf = this.buf
            }
            b = buf(pos)
            pos += 1
            b != '"'
          }) {
            bs >>>= 8
            bs |= b.toLong << 56
            if (bs.toByte != 0) {
              hash = (hash << 5) - hash + bs
              bs = 0
            }
          }
          if (bs != 0) hash = (hash << 5) - hash + bs
          false
        }) && {
          bs = ByteArrayAccess.getLong(buf, pos)
          val m = ((bs ^ 0x2222222222222222L) - 0x0101010101010101L) & ~bs & 0x8080808080808080L
          m == 0 || {
            val offset = java.lang.Long.numberOfTrailingZeros(m) >> 3
            pos += offset + 1
            if (offset > 0) {
              bs <<= -offset << 3
              hash = (hash << 5) - hash + bs
            }
            false
          }
        }
      ) {
        hash = (hash << 5) - hash + bs
        pos += 8
      }
      var k = zoneIdKey
      if (k eq null) {
        k = new Key
        zoneIdKey = k
      }
      k.set(((hash >> 32) ^ hash).toInt, buf, marks(markNum - 1), pos - 1)
      var zoneId = zoneIds.get(k)
      if (zoneId eq null) zoneId = toZoneId(k)
      head = pos
      zoneId
    } finally markNum -= 1
  }

  private[this] def appendChar(ch: Char, i: Int): Int = {
    ensureCharBufCapacity(i + 1)
    charBuf(i) = ch
    i + 1
  }

  private[this] def appendString(s: String, i: Int): Int = {
    val len      = s.length
    val required = i + len
    ensureCharBufCapacity(required)
    s.getChars(0, len, charBuf, i)
    required
  }

  private[this] def prependString(s: String, i: Int): Int = {
    val len      = s.length
    val required = i + len
    ensureCharBufCapacity(required)
    var i1 = required - 1
    var i2 = i1 - len
    while (i2 >= 0) {
      charBuf(i1) = charBuf(i2)
      i1 -= 1
      i2 -= 1
    }
    s.getChars(0, len, charBuf, 0)
    required
  }

  @tailrec
  private[this] def parseBoolean(isToken: Boolean, pos: Int): Boolean =
    if (pos + 3 < tail) {
      val bs = ByteArrayAccess.getInt(buf, pos)
      if (bs == 0x65757274) {
        head = pos + 4
        true
      } else if (bs == 0x736c6166) {
        if (nextByte(pos + 4) != 'e') booleanError()
        false
      } else if (
        isToken && {
          val b1 = bs.toByte
          b1 == ' ' || b1 == '\n' || (b1 | 0x4) == '\r'
        }
      ) parseBoolean(isToken, pos + 1)
      else booleanError()
    } else parseBoolean(isToken, loadMoreOrError(pos))

  @noinline
  private[this] def booleanError(): Nothing = decodeError("illegal boolean")

  private[this] def readByte(isToken: Boolean): Byte = {
    var b =
      if (isToken) nextToken(head)
      else nextByte(head)
    var s = 0
    if (b == '-') {
      b = nextByte(head)
      s = -1
    }
    if (b < '0' || b > '9') numberError()
    var x = b - '0'
    if (isToken && x == 0) {
      ensureNotLeadingZero()
      ensureIntegerZeroSuffix()
    } else {
      var pos = head
      var buf = this.buf
      while (
        (pos < tail || {
          pos = loadMore(pos)
          buf = this.buf
          pos < tail
        }) && {
          b = buf(pos)
          b >= '0' && b <= '9'
        }
      ) {
        x = x * 10 + (b - '0')
        if (x > 128) byteOverflowError()
        pos += 1
      }
      head = pos
      x ^= s
      x -= s
      if (x == 128) byteOverflowError()
      if ((b | 0x20) == 'e' || b == '.') numberError()
    }
    x.toByte
  }

  private[this] def readShort(isToken: Boolean): Short = {
    var b =
      if (isToken) nextToken(head)
      else nextByte(head)
    var s = 0
    if (b == '-') {
      b = nextByte(head)
      s = -1
    }
    if (b < '0' || b > '9') numberError()
    var x = b - '0'
    if (isToken && x == 0) {
      ensureNotLeadingZero()
      ensureIntegerZeroSuffix()
    } else {
      var pos = head
      var buf = this.buf
      while (
        (pos < tail || {
          pos = loadMore(pos)
          buf = this.buf
          pos < tail
        }) && {
          b = buf(pos)
          b >= '0' && b <= '9'
        }
      ) {
        x = x * 10 + (b - '0')
        if (x > 32768) shortOverflowError()
        pos += 1
      }
      head = pos
      x ^= s
      x -= s
      if (x == 32768) shortOverflowError()
      if ((b | 0x20) == 'e' || b == '.') numberError()
    }
    x.toShort
  }

  private[this] def readInt(isToken: Boolean): Int = {
    var b =
      if (isToken) nextToken(head)
      else nextByte(head)
    var s = -1
    if (b == '-') {
      b = nextByte(head)
      s = 0
    }
    if (b < '0' || b > '9') numberError()
    var x = '0' - b
    if (isToken && x == 0) {
      ensureNotLeadingZero()
      ensureIntegerZeroSuffix()
    } else {
      var pos = head
      var buf = this.buf
      var dec = 0
      while (
        (x > -214748 && (pos + 3 < tail || {
          pos = loadMore(pos)
          buf = this.buf
          pos + 3 < tail
        }) || {
          while (
            (pos < tail || {
              pos = loadMore(pos)
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              b >= '0' && b <= '9'
            }
          ) {
            if (
              x < -214748364 || {
                x = x * 10 + ('0' - b)
                x > 0
              }
            ) intOverflowError()
            pos += 1
          }
          false
        }) && {
          // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          dec = ByteArrayAccess.getInt(buf, pos) - 0x30303030
          ((dec + 0x76767676 | dec) & 0x80808080) == 0 || {
            var d = 0
            while ({
              d = dec & 0xff
              d <= 9
            }) {
              x *= 10
              x -= d
              dec >>= 8
              pos += 1
            }
            b = (d + 0x30).toByte
            false
          }
        }
      ) {
        dec = (dec * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
        x *= 10000
        x -= dec
        pos += 4
      }
      head = pos
      x ^= s
      x -= s
      if ((s & x) == -2147483648) intOverflowError()
      if ((b | 0x20) == 'e' || b == '.') numberError()
    }
    x
  }

  private[this] def readLong(isToken: Boolean): Long = {
    var b =
      if (isToken) nextToken(head)
      else nextByte(head)
    var s = -1L
    if (b == '-') {
      b = nextByte(head)
      s = 0L
    }
    if (b < '0' || b > '9') numberError()
    var x = ('0' - b).toLong
    if (isToken && x == 0) {
      ensureNotLeadingZero()
      ensureIntegerZeroSuffix()
    } else {
      var pos = head
      var buf = this.buf
      var dec = 0
      while (
        (x > -922337203685477L && (pos + 3 < tail || {
          pos = loadMore(pos)
          buf = this.buf
          pos + 3 < tail
        }) || {
          while (
            (pos < tail || {
              pos = loadMore(pos)
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              b >= '0' && b <= '9'
            }
          ) {
            if (
              x < -922337203685477580L || {
                x = x * 10 + ('0' - b)
                x > 0
              }
            ) longOverflowError()
            pos += 1
          }
          false
        }) && {
          // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          dec = ByteArrayAccess.getInt(buf, pos) - 0x30303030
          ((dec + 0x76767676 | dec) & 0x80808080) == 0 || {
            var d = 0
            while ({
              d = dec & 0xff
              d <= 9
            }) {
              x *= 10
              x -= d
              dec >>= 8
              pos += 1
            }
            b = (d + 0x30).toByte
            false
          }
        }
      ) {
        dec = (dec * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
        x *= 10000
        x -= dec
        pos += 4
      }
      head = pos
      x ^= s
      x -= s
      if ((s & x) == -9223372036854775808L) longOverflowError()
      if ((b | 0x20) == 'e' || b == '.') numberError()
    }
    x
  }

  @noinline
  private[this] def ensureNotLeadingZero(): Unit = {
    var pos = head
    if (
      (pos < tail || {
        pos = loadMore(pos)
        pos < tail
      }) && {
        val b = buf(pos)
        b >= '0' && b <= '9'
      }
    ) leadingZeroError()
  }

  private[this] def ensureIntegerZeroSuffix(): Unit = {
    var pos = head
    if (
      (pos < tail || {
        pos = loadMore(pos)
        pos < tail
      }) && {
        val b = buf(pos)
        (b | 0x20) == 'e' || b == '.'
      }
    ) numberError()
  }

  private[this] def readDouble(isToken: Boolean): Double = {
    var b =
      if (isToken) nextToken(head)
      else nextByte(head)
    var isNeg = false
    if (b == '-') {
      b = nextByte(head)
      isNeg = true
    }
    if (b < '0' || b > '9') numberError()
    var pos = head
    var buf = this.buf
    setMark(pos - 1)
    try {
      var m10    = (b - '0').toLong
      var e10    = 0
      var digits = 1
      if (isToken && m10 == 0) {
        if (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) leadingZeroError()
      } else {
        while (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) {
          if (m10 < 922337203685477580L) {
            m10 = m10 * 10 + (b - '0')
            digits += 1
          } else e10 += 1
          pos += 1
        }
      }
      if (b == '.') {
        pos += 1
        e10 += digits
        var noFracDigits = true
        var dec          = 0
        while (
          (m10 < 922337203685477L && (pos + 3 < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos + 3 < tail
          }) || {
            while (
              (pos < tail || {
                pos = loadMore(pos)
                buf = this.buf
                pos < tail
              }) && {
                b = buf(pos)
                b >= '0' && b <= '9'
              }
            ) {
              if (m10 < 922337203685477580L) {
                m10 = m10 * 10 + (b - '0')
                digits += 1
              }
              noFracDigits = false
              pos += 1
            }
            false
          }) && {
            // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
            dec = ByteArrayAccess.getInt(buf, pos) - 0x30303030
            ((dec + 0x76767676 | dec) & 0x80808080) == 0 || {
              var d = 0
              while ({
                d = dec & 0xff
                d <= 9
              }) {
                m10 *= 10
                m10 += d
                noFracDigits = false
                digits += 1
                dec >>= 8
                pos += 1
              }
              b = (d + 0x30).toByte
              false
            }
          }
        ) {
          dec = (dec * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
          m10 *= 10000
          m10 += dec
          noFracDigits = false
          digits += 4
          pos += 4
        }
        e10 -= digits
        if (noFracDigits) numberError()
      }
      if ((b | 0x20) == 'e') {
        b = nextByte(pos + 1)
        var s = 0
        if (b == '-' || b == '+') {
          s = '+' - b >> 31
          b = nextByte(head)
        }
        if (b < '0' || b > '9') numberError()
        var exp = b - '0'
        pos = head
        buf = this.buf
        while (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) {
          if (exp < 214748364) exp = exp * 10 + (b - '0')
          pos += 1
        }
        exp ^= s
        exp -= s
        e10 += exp
      }
      head = pos
      var x: Double =
        if (e10 == 0 && m10 < 922337203685477580L) m10.toDouble
        else if (m10 < 4503599627370496L && e10 >= -22 && e10 <= 38 - digits) {
          val pow10 = pow10Doubles
          if (e10 < 0) m10 / pow10(-e10)
          else if (e10 <= 22) m10 * pow10(e10)
          else {
            val slop = 16 - digits
            (m10 * pow10(slop)) * pow10(e10 - slop)
          }
        } else toDouble(m10, e10, pos)
      if (isNeg) x = -x
      x
    } finally markNum -= 1
  }

  // Based on the 'Moderate Path' algorithm from the awesome library of Alexander Huszagh: https://github.com/Alexhuszagh/rust-lexical
  // Here is his inspiring post: https://www.reddit.com/r/rust/comments/a6j5j1/making_rust_float_parsing_fast_and_correct
  @inline
  private[this] def toDouble(m10: Long, e10: Int, pos: Int): Double =
    if (m10 == 0 || e10 < -343) 0.0
    else if (e10 >= 310) Double.PositiveInfinity
    else {
      var shift = java.lang.Long.numberOfLeadingZeros(m10)
      var m2    = unsignedMultiplyHigh(
        pow10Mantissas(e10 + 343),
        m10 << shift
      ) // FIXME: Use Math.unsignedMultiplyHigh after dropping of JDK 17 support
      var e2 = (e10 * 108853 >> 15) - shift + 1 // (e10 * Math.log(10) / Math.log(2)).toInt - shift + 1
      shift = java.lang.Long.numberOfLeadingZeros(m2)
      m2 <<= shift
      e2 -= shift
      val roundingError =
        (if (m10 < 922337203685477580L) 1
         else 19) << shift
      val truncatedBitNum = Math.max(-1074 - e2, 11)
      val savedBitNum     = 64 - truncatedBitNum
      val mask            = -1L >>> Math.max(savedBitNum, 0)
      val halfwayDiff     = (m2 & mask) - (mask >>> 1)
      if (Math.abs(halfwayDiff) > roundingError || savedBitNum <= 0) java.lang.Double.longBitsToDouble {
        if (savedBitNum <= 0) m2 = 0
        m2 >>>= truncatedBitNum
        e2 += truncatedBitNum
        if (savedBitNum >= 0 && halfwayDiff > 0) {
          if (m2 == 0x1fffffffffffffL) {
            m2 = 0x10000000000000L
            e2 += 1
          } else m2 += 1
        }
        if (e2 == -1074) m2
        else if (e2 >= 972) 0x7ff0000000000000L
        else (e2 + 1075).toLong << 52 | m2 & 0xfffffffffffffL
      }
      else toDouble(pos)
    }

  @noinline
  private[this] def toDouble(pos: Int): Double = {
    val from = marks(markNum - 1)
    java.lang.Double.parseDouble(new String(buf, 0, from, pos - from)): @nowarn
  }

  private[this] def readFloat(isToken: Boolean): Float = {
    var b =
      if (isToken) nextToken(head)
      else nextByte(head)
    var isNeg = false
    if (b == '-') {
      b = nextByte(head)
      isNeg = true
    }
    if (b < '0' || b > '9') numberError()
    var pos = head
    var buf = this.buf
    setMark(pos - 1)
    try {
      var m10    = (b - '0').toLong
      var e10    = 0
      var digits = 1
      if (isToken && m10 == 0) {
        if (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) leadingZeroError()
      } else {
        while (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) {
          if (m10 < 922337203685477580L) {
            m10 = m10 * 10 + (b - '0')
            digits += 1
          } else e10 += 1
          pos += 1
        }
      }
      if (b == '.') {
        pos += 1
        e10 += digits
        var noFracDigits = true
        while (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) {
          if (m10 < 922337203685477580L) {
            m10 = m10 * 10 + (b - '0')
            digits += 1
          }
          noFracDigits = false
          pos += 1
        }
        e10 -= digits
        if (noFracDigits) numberError()
      }
      if ((b | 0x20) == 'e') {
        b = nextByte(pos + 1)
        var s = 0
        if (b == '-' || b == '+') {
          s = '+' - b >> 31
          b = nextByte(head)
        }
        if (b < '0' || b > '9') numberError()
        var exp = b - '0'
        pos = head
        buf = this.buf
        while (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) {
          if (exp < 214748364) exp = exp * 10 + (b - '0')
          pos += 1
        }
        exp ^= s
        exp -= s
        e10 += exp
      }
      head = pos
      var x: Float =
        if (e10 == 0 && m10 < 922337203685477580L) m10.toFloat
        else if (m10 < 4294967296L && e10 >= digits - 23 && e10 <= 19 - digits) {
          val pow10 = pow10Doubles
          (if (e10 < 0) m10 / pow10(-e10)
           else m10 * pow10(e10)).toFloat
        } else toFloat(m10, e10, pos)
      if (isNeg) x = -x
      x
    } finally markNum -= 1
  }

  // Based on the 'Moderate Path' algorithm from the awesome library of Alexander Huszagh: https://github.com/Alexhuszagh/rust-lexical
  // Here is his inspiring post: https://www.reddit.com/r/rust/comments/a6j5j1/making_rust_float_parsing_fast_and_correct
  @inline
  private[this] def toFloat(m10: Long, e10: Int, pos: Int): Float =
    if (m10 == 0 || e10 < -64) 0.0f
    else if (e10 >= 39) Float.PositiveInfinity
    else {
      var shift = java.lang.Long.numberOfLeadingZeros(m10)
      var m2    = unsignedMultiplyHigh(
        pow10Mantissas(e10 + 343),
        m10 << shift
      ) // FIXME: Use Math.unsignedMultiplyHigh after dropping of JDK 17 support
      var e2 = (e10 * 108853 >> 15) - shift + 1 // (e10 * Math.log(10) / Math.log(2)).toInt - shift + 1
      shift = java.lang.Long.numberOfLeadingZeros(m2)
      m2 <<= shift
      e2 -= shift
      val roundingError =
        (if (m10 < 922337203685477580L) 1
         else 19) << shift
      val truncatedBitNum = Math.max(-149 - e2, 40)
      val savedBitNum     = 64 - truncatedBitNum
      val mask            = -1L >>> Math.max(savedBitNum, 0)
      val halfwayDiff     = (m2 & mask) - (mask >>> 1)
      if (Math.abs(halfwayDiff) > roundingError || savedBitNum <= 0) java.lang.Float.intBitsToFloat {
        var mf = 0
        if (savedBitNum > 0) mf = (m2 >>> truncatedBitNum).toInt
        e2 += truncatedBitNum
        if (savedBitNum >= 0 && halfwayDiff > 0) {
          if (mf == 0xffffff) {
            mf = 0x800000
            e2 += 1
          } else mf += 1
        }
        if (e2 == -149) mf
        else if (e2 >= 105) 0x7f800000
        else e2 + 150 << 23 | mf & 0x7fffff
      }
      else toFloat(pos)
    }

  @noinline
  private[this] def toFloat(pos: Int): Float = {
    val from = marks(markNum - 1)
    java.lang.Float.parseFloat(new String(buf, 0, from, pos - from)): @nowarn
  }

  @inline
  private[this] def unsignedMultiplyHigh(x: Long, y: Long): Long =
    Math.multiplyHigh(x, y) + x + y // Use implementation that works only when both params are negative

  private[this] def readBigInt(isToken: Boolean, digitsLimit: Int): BigInt = {
    var b =
      if (isToken) nextToken(head)
      else nextByte(head)
    var s = 0
    if (b == '-') {
      b = nextByte(head)
      s = -1
    }
    if (b < '0' || b > '9') numberError()
    if (isToken && b == '0') {
      ensureNotLeadingZero()
      ensureIntegerZeroSuffix()
      BigInt(0)
    } else {
      var pos = head
      var buf = this.buf
      setMark(pos - 1)
      try {
        var m, bs = 0L
        while (
          (pos + 7 < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos + 7 < tail
          }) && {
            bs = ByteArrayAccess.getLong(
              buf,
              pos
            ) // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
            m = (bs + 0x4646464646464646L | bs - 0x3030303030303030L) & 0x8080808080808080L
            m == 0
          }
        ) pos += 8
        if (m == 0) {
          while (
            (pos < tail || {
              pos = loadMore(pos)
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              b >= '0' && b <= '9'
            }
          ) pos += 1
        } else {
          val offset = java.lang.Long.numberOfTrailingZeros(m) >> 3
          pos += offset
          b = (bs >> (offset << 3)).toByte
        }
        head = pos
        var from = marks(markNum - 1)
        val len  = pos - from
        if (len >= digitsLimit) digitsLimitError()
        if ((b | 0x20) == 'e' || b == '.') numberError()
        if (len < 19) {
          var x = (buf(from) - '0').toLong
          from += 1
          while (from + 3 < pos) {
            x *= 10000
            x += ((ByteArrayAccess.getInt(buf, from) - 0x30303030) * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
            from += 4
          }
          while (from < pos) {
            x = x * 10 + (buf(from) - '0')
            from += 1
          }
          BigInt((x ^ s) - s)
        } else if (len <= 36) toBigInt36(buf, from, pos, s)
        else
          new BigInt({
            if (len <= 308) toBigInteger308(buf, from, pos, s)
            else {
              // Based on the great idea of Eric Obermühlner to use a tree of smaller BigDecimals for parsing huge numbers
              // with O(n^1.5) complexity instead of O(n^2) when using the constructor for the decimal representation from JDK:
              // https://github.com/eobermuhlner/big-math/commit/7a5419aac8b2adba2aa700ccf00197f97b2ad89f
              val mid    = len >> 1
              val midPos = pos - mid
              toBigDecimal(buf, from, midPos, s, -mid).add(toBigDecimal(buf, midPos, pos, s, 0)).unscaledValue
            }
          })
      } finally markNum -= 1
    }
  }

  private[this] def readBigDecimal(isToken: Boolean, mc: MathContext, scaleLimit: Int, digitsLimit: Int): BigDecimal = {
    var b =
      if (isToken) nextToken(head)
      else nextByte(head)
    var s = 0
    if (b == '-') {
      b = nextByte(head)
      s = -1
    }
    if (b < '0' || b > '9') numberError()
    var pos = head
    var buf = this.buf
    setMark(pos - 1)
    try {
      var digits = 1
      if (isToken && b == '0') {
        if (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) leadingZeroError()
      } else {
        digits -= pos
        var m, bs = 0L
        while (
          (pos + 7 < tail || {
            digits += pos
            pos = loadMore(pos)
            digits -= pos
            buf = this.buf
            pos + 7 < tail
          }) && {
            bs = ByteArrayAccess.getLong(
              buf,
              pos
            ) // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
            m = (bs + 0x4646464646464646L | bs - 0x3030303030303030L) & 0x8080808080808080L
            m == 0
          }
        ) pos += 8
        if (m == 0) {
          while (
            (pos < tail || {
              digits += pos
              pos = loadMore(pos)
              digits -= pos
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              b >= '0' && b <= '9'
            }
          ) pos += 1
        } else {
          val offset = java.lang.Long.numberOfTrailingZeros(m) >> 3
          pos += offset
          b = (bs >> (offset << 3)).toByte
        }
        digits += pos
      }
      var fracLen, scale = 0
      if (digits >= digitsLimit) digitsLimitError()
      if (b == '.') {
        pos += 1
        fracLen -= pos
        var m, bs = 0L
        while (
          (pos + 7 < tail || {
            fracLen += pos
            pos = loadMore(pos)
            fracLen -= pos
            buf = this.buf
            pos + 7 < tail
          }) && {
            bs = ByteArrayAccess.getLong(
              buf,
              pos
            ) // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
            m = (bs + 0x4646464646464646L | bs - 0x3030303030303030L) & 0x8080808080808080L
            m == 0
          }
        ) pos += 8
        if (m == 0) {
          while (
            (pos < tail || {
              fracLen += pos
              pos = loadMore(pos)
              fracLen -= pos
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              b >= '0' && b <= '9'
            }
          ) pos += 1
        } else {
          val offset = java.lang.Long.numberOfTrailingZeros(m) >> 3
          pos += offset
          b = (bs >> (offset << 3)).toByte
        }
        fracLen += pos
        digits += fracLen
        if (fracLen == 0) numberError()
        if (digits >= digitsLimit) digitsLimitError()
      }
      if ((b | 0x20) == 'e') {
        b = nextByte(pos + 1)
        var ss = 0
        if (b == '-' || b == '+') {
          ss = '+' - b >> 31
          b = nextByte(head)
        }
        if (b < '0' || b > '9') numberError()
        scale = '0' - b
        pos = head
        buf = this.buf
        while (
          (pos < tail || {
            pos = loadMore(pos)
            buf = this.buf
            pos < tail
          }) && {
            b = buf(pos)
            b >= '0' && b <= '9'
          }
        ) {
          if (
            scale < -214748364 || {
              scale = scale * 10 + ('0' - b)
              scale > 0
            }
          ) numberError()
          pos += 1
        }
        scale ^= ss
        scale -= ss
        if (scale == -2147483648) numberError()
      }
      head = pos
      var from = marks(markNum - 1)
      var d    =
        if (fracLen != 0) {
          val limit     = from + digits + 1
          val fracPos   = limit - fracLen
          val fracLimit = fracPos - 1
          if (digits < 19) {
            var x = (buf(from) - '0').toLong
            from += 1
            while (from < fracLimit) {
              x = x * 10 + (buf(from) - '0')
              from += 1
            }
            from += 1
            while (from + 3 < limit) {
              x *= 10000
              x += ((ByteArrayAccess.getInt(buf, from) - 0x30303030) * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
              from += 4
            }
            while (from < limit) {
              x = x * 10 + (buf(from) - '0')
              from += 1
            }
            java.math.BigDecimal.valueOf((x ^ s) - s, scale + fracLen)
          } else
            toBigDecimal(buf, from, fracLimit, s, scale).add(toBigDecimal(buf, fracPos, limit, s, scale + fracLen))
        } else toBigDecimal(buf, from, from + digits, s, scale)
      if (mc.getPrecision < digits) d = d.plus(mc)
      if (Math.abs(d.scale) >= scaleLimit) scaleLimitError()
      new BigDecimal(d, mc)
    } finally markNum -= 1
  }

  private[this] def toBigDecimal(buf: Array[Byte], p: Int, limit: Int, s: Int, scale: Int): java.math.BigDecimal = {
    val len = limit - p
    if (len < 19) {
      var pos = p
      var x   = (buf(pos) - '0').toLong
      pos += 1
      while (pos + 3 < limit) {
        x *= 10000
        x += ((ByteArrayAccess.getInt(buf, pos) - 0x30303030) * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
        pos += 4
      }
      while (pos < limit) {
        x = x * 10 + (buf(pos) - '0')
        pos += 1
      }
      java.math.BigDecimal.valueOf((x ^ s) - s, scale)
    } else if (len <= 36) toBigDecimal36(buf, p, limit, s, scale)
    else if (len <= 308) new java.math.BigDecimal(toBigInteger308(buf, p, limit, s), scale)
    else {
      // Based on the great idea of Eric Obermühlner to use a tree of smaller BigDecimals for parsing really big numbers
      // with O(n^1.5) complexity instead of O(n^2) when using the constructor for the decimal representation from JDK:
      // https://github.com/eobermuhlner/big-math/commit/7a5419aac8b2adba2aa700ccf00197f97b2ad89f
      val mid    = len >> 1
      val midPos = limit - mid
      toBigDecimal(buf, p, midPos, s, scale - mid).add(toBigDecimal(buf, midPos, limit, s, scale))
    }
  }

  private[this] def toBigInt36(buf: Array[Byte], p: Int, limit: Int, s: Int): BigInt = {
    val firstBlockLimit = limit - 18
    var pos             = p
    var x1              = (buf(pos) - '0').toLong
    pos += 1
    while (pos + 3 < firstBlockLimit) {
      x1 *= 10000
      x1 += ((ByteArrayAccess.getInt(buf, pos) - 0x30303030) * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
      pos += 4
    }
    while (pos < firstBlockLimit) {
      x1 = x1 * 10 + (buf(pos) - '0')
      pos += 1
    }
    val x2 =
      ({ // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
        val dec = (ByteArrayAccess.getLong(buf, pos) - 0x3030303030303030L) * 2561
        (dec >> 8 & 0xff000000ffL) * 42949672960001000L + (dec >> 24 & 0xff000000ffL) * 429496729600010L >> 32
      } + buf(pos + 8)) * 1000000000 + {
        val dec = (ByteArrayAccess.getLong(buf, pos + 9) - 0x3030303030303030L) * 2561
        (dec >> 8 & 0xff000000ffL) * 42949672960001000L + (dec >> 24 & 0xff000000ffL) * 429496729600010L >> 32
      } + buf(pos + 17) - 48000000048L
    val q = x1 * 1000000000000000000L
    val l = q + x2
    val h = Math.multiplyHigh(x1, 1000000000000000000L) + ((~l & q) >>> 63)
    if (l >= 0 && h == 0) BigInt((l ^ s) - s)
    else {
      var magnitude = this.magnitude
      if (magnitude eq null) {
        magnitude = new Array[Byte](128)
        this.magnitude = magnitude
      }
      ByteArrayAccess.setLongReversed(magnitude, 0, h)
      ByteArrayAccess.setLongReversed(magnitude, 8, l)
      new BigInt(new java.math.BigInteger(s | 1, magnitude, 0, 16))
    }
  }

  private[this] def toBigDecimal36(buf: Array[Byte], p: Int, limit: Int, s: Int, scale: Int): java.math.BigDecimal = {
    val firstBlockLimit = limit - 18
    var pos             = p
    var x1              = (buf(pos) - '0').toLong
    pos += 1
    while (pos + 3 < firstBlockLimit) {
      x1 *= 10000
      x1 += ((ByteArrayAccess.getInt(buf, pos) - 0x30303030) * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
      pos += 4
    }
    while (pos < firstBlockLimit) {
      x1 = x1 * 10 + (buf(pos) - '0')
      pos += 1
    }
    val x2 =
      ({ // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
        val dec = (ByteArrayAccess.getLong(buf, pos) - 0x3030303030303030L) * 2561
        (dec >> 8 & 0xff000000ffL) * 42949672960001000L + (dec >> 24 & 0xff000000ffL) * 429496729600010L >> 32
      } + buf(pos + 8)) * 1000000000 + {
        val dec = (ByteArrayAccess.getLong(buf, pos + 9) - 0x3030303030303030L) * 2561
        (dec >> 8 & 0xff000000ffL) * 42949672960001000L + (dec >> 24 & 0xff000000ffL) * 429496729600010L >> 32
      } + buf(pos + 17) - 48000000048L
    val q = x1 * 1000000000000000000L
    val l = q + x2
    val h = Math.multiplyHigh(x1, 1000000000000000000L) + ((~l & q) >>> 63)
    if (l >= 0 && h == 0) java.math.BigDecimal.valueOf((l ^ s) - s, scale)
    else {
      var magnitude = this.magnitude
      if (magnitude eq null) {
        magnitude = new Array[Byte](128)
        this.magnitude = magnitude
      }
      ByteArrayAccess.setLongReversed(magnitude, 0, h)
      ByteArrayAccess.setLongReversed(magnitude, 8, l)
      new java.math.BigDecimal(new java.math.BigInteger(s | 1, magnitude, 0, 16), scale)
    }
  }

  private[this] def toBigInteger308(buf: Array[Byte], p: Int, limit: Int, s: Int): java.math.BigInteger = {
    val len       = limit - p
    val last      = (len * 222930821L >> 32).toInt << 3 // (len * Math.log(10) / Math.log(1L << 64)).toInt * 8
    var magnitude = this.magnitude
    if (magnitude eq null) {
      magnitude = new Array[Byte](128)
      this.magnitude = magnitude
    } else {
      var idx = 0
      while (idx < last) {
        ByteArrayAccess.setLong(magnitude, idx, 0L)
        idx += 8
      }
    }
    var x               = 0L
    val firstBlockLimit = len % 18 + p
    var pos             = p
    while (pos + 3 < firstBlockLimit) {
      x *= 10000
      x += ((ByteArrayAccess.getInt(buf, pos) - 0x30303030) * 2561 >> 8 & 0xff00ff) * 6553601 >> 16
      pos += 4
    }
    while (pos < firstBlockLimit) {
      x = x * 10 + (buf(pos) - '0')
      pos += 1
    }
    ByteArrayAccess.setLong(magnitude, last, x)
    var first = last
    while (pos < limit) {
      x =
        ({ // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          val dec = (ByteArrayAccess.getLong(buf, pos) - 0x3030303030303030L) * 2561
          (dec >> 8 & 0xff000000ffL) * 42949672960001000L + (dec >> 24 & 0xff000000ffL) * 429496729600010L >> 32
        } + buf(pos + 8)) * 1000000000 + {
          val dec = (ByteArrayAccess.getLong(buf, pos + 9) - 0x3030303030303030L) * 2561
          (dec >> 8 & 0xff000000ffL) * 42949672960001000L + (dec >> 24 & 0xff000000ffL) * 429496729600010L >> 32
        } + buf(pos + 17) - 48000000048L
      pos += 18
      first = Math.max(first - 8, 0)
      var idx   = last
      val q     = 1000000000000000000L
      var m, mq = 0L
      while ({
        m = ByteArrayAccess.getLong(magnitude, idx)
        mq = m * q
        x += mq
        ByteArrayAccess.setLong(magnitude, idx, x)
        idx -= 8
        idx >= first
      }) {
        x = Math.multiplyHigh(
          m,
          q
        ) + (m >> 63 & q) + ((~x & mq) >>> 63) // TODO: when dropping JDK 17 support replace by Math.unsignedMultiplyHigh(m, q) + ((~x & mq) >>> 63)
      }
    }
    var idx = 0
    while (idx <= last) {
      ByteArrayAccess.setLongReversed(magnitude, idx, ByteArrayAccess.getLong(magnitude, idx))
      idx += 8
    }
    new java.math.BigInteger(s | 1, magnitude, 0, last + 8)
  }

  @noinline
  private[this] def numberError(): Nothing = decodeError("illegal number")

  @noinline
  private[this] def digitsLimitError(): Nothing = decodeError("value exceeds limit for number of digits")

  @noinline
  private[this] def scaleLimitError(): Nothing = decodeError("value exceeds limit for scale")

  @noinline
  private[this] def leadingZeroError(): Nothing = decodeError("illegal number with leading zero")

  @noinline
  private[this] def byteOverflowError(): Nothing = decodeError("value is too large for byte")

  @noinline
  private[this] def shortOverflowError(): Nothing = decodeError("value is too large for short")

  @noinline
  private[this] def intOverflowError(): Nothing = decodeError("value is too large for int")

  @noinline
  private[this] def longOverflowError(): Nothing = decodeError("value is too large for long")

  private[this] def parseDuration(isRaw: Boolean): Duration = {
    var b = nextByte(head)
    var s = 0L
    if (b == '-') {
      b = nextByte(head)
      s = ~s
    }
    if (b != 'P') durationOrPeriodStartError(s.toInt)
    b = nextByte(head)
    var state = -1
    if (b == 'T') {
      b = nextByte(head)
      state = 0
    }
    var seconds = 0L
    var nano    = 0
    while ({
      var sx = s
      if (b == '-') {
        b = nextByte(head)
        sx = ~sx
      }
      if (b < '0' || b > '9') durationOrPeriodDigitError(s.toInt, sx.toInt, state)
      var x   = ('0' - b).toLong
      var pos = head
      var buf = this.buf
      while (
        (pos < tail || {
          pos = loadMore(pos)
          buf = this.buf
          pos < tail
        }) && {
          b = buf(pos)
          b >= '0' && b <= '9'
        }
      ) {
        if (
          x < -922337203685477580L || {
            x = x * 10 + ('0' - b)
            x > 0
          }
        ) durationError()
        pos += 1
      }
      if (b == 'D' && state < 0) {
        if (x < -106751991167300L) durationError() // -106751991167300L == Long.MinValue / 86400
        seconds = (sx - (x ^ sx)) * 86400
        state = 0
      } else if (b == 'H' && state <= 0) {
        if (x < -2562047788015215L) durationError() // -2562047788015215L == Long.MinValue / 3600
        seconds = sumSeconds((sx - (x ^ sx)) * 3600, seconds)
        state = 1
      } else if (b == 'M' && state <= 1) {
        if (x < -153722867280912930L) durationError() // -153722867280912930L == Long.MinValue / 60
        seconds = sumSeconds((sx - (x ^ sx)) * 60, seconds)
        state = 2
      } else if (b == 'S' || b == '.') {
        if ((x | sx) == -9223372036854775808L) durationError()
        seconds = sumSeconds(sx - (x ^ sx), seconds)
        state = 3
        if (b == '.') {
          pos += 1
          var nanoDigitWeight = 100000000
          var bs              = 0
          if (
            pos + 9 < tail && {
              bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
              ((bs + 0x767676 | bs) & 0x808080) == 0
            } && {
              nano = ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000000
              pos += 3
              bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
              nanoDigitWeight = 100000
              ((bs + 0x767676 | bs) & 0x808080) == 0
            } && {
              nano += ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000
              pos += 3
              bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
              nanoDigitWeight = 100
              ((bs + 0x767676 | bs) & 0x808080) == 0
            }
          ) {
            nano += (bs * 2561 & 0xff00ff) * 6553601 >> 16
            pos += 3
            b = (bs >> 24).toByte
            nanoDigitWeight = 0
          } else {
            while ({
              if (pos >= tail) {
                pos = loadMoreOrError(pos)
                buf = this.buf
              }
              b = buf(pos)
              (b >= '0' && b <= '9') && nanoDigitWeight != 0
            }) {
              nano += (b - '0') * nanoDigitWeight
              nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
              pos += 1
            }
          }
          if (b != 'S') nanoError(nanoDigitWeight, 'S')
          nano = ((nano ^ sx) - sx).toInt
        }
      } else durationError(state)
      if (isRaw) {
        head = pos + 1
        if (hasRemaining()) {
          b = nextByte(head)
          isValueByte(b) || {
            head -= 1
            false
          }
        } else false
      } else {
        b = nextByte(pos + 1)
        b != '"'
      }
    }) {
      if (state == 0) {
        if (b != 'T') tokensError('T', '"')
        b = nextByte(head)
      } else if (state == 3) tokenError('"')
    }
    if (nano == 0) Duration.ofSeconds(seconds)
    else Duration.ofSeconds(seconds, nano.toLong)
  }

  @inline
  private[this] def sumSeconds(s1: Long, s2: Long): Long = {
    val s = s1 + s2
    if (((s1 ^ s) & (s2 ^ s)) < 0) durationError()
    s
  }

  private[this] def parseInstant(isRaw: Boolean): Instant = {
    val year        = parseInstantYearWithDash(head)
    val monthDay    = parseMonthDayWithT(year, head)
    var epochSecond = epochDay(year, monthDay.toByte.toInt, monthDay >> 24) * 86400 // 86400 == seconds per day
    var pos         = head
    var buf         = this.buf
    var secondOfDay = 0L
    var b: Byte     = 0
    if (
      pos + 8 < tail && {
        secondOfDay = ByteArrayAccess.getLong(buf, pos) - 0x30303a30303a3030L
        ((secondOfDay + 0x767a00767a00767dL | secondOfDay) & 0x8080ff8080ff8080L) == 0 && { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          secondOfDay *= 2561                                                               // Based on the fast time string to seconds conversion: https://johnnylee-sde.github.io/Fast-time-string-to-seconds/
          secondOfDay = ((secondOfDay & 0x3f00001f00L) * 1979120931962880L >>> 47) + (secondOfDay >> 56)
          secondOfDay < 86400
        }
      }
    ) {
      b = buf(pos + 8)
      pos += 9
    } else {
      secondOfDay = parseSecondOfDay(pos)
      b = nextByte(head)
      pos = head
      buf = this.buf
    }
    epochSecond += secondOfDay
    var nano            = 0
    var nanoDigitWeight = -2
    if (b == '.') {
      nanoDigitWeight = 100000000
      var bs = 0
      if (
        pos + 9 < tail && {
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano = ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100000
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano += ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100
          ((bs + 0x767676 | bs) & 0x808080) == 0
        }
      ) {
        nano += (bs * 2561 & 0xff00ff) * 6553601 >> 16
        pos += 4
        b = (bs >> 24).toByte
        nanoDigitWeight = 0
      } else {
        while ({
          if (pos >= tail) {
            pos = loadMoreOrError(pos)
            buf = this.buf
          }
          b = buf(pos)
          pos += 1
          (b >= '0' && b <= '9') && nanoDigitWeight != 0
        }) {
          nano += (b - '0') * nanoDigitWeight
          nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
        }
      }
    }
    if (b == 'Z') {
      if (isRaw) head = pos
      else nextByteOrError('"', pos)
    } else if (b == '-' || b == '+') {
      var offsetTotal = 0
      if (
        pos + 7 < tail && {
          val bs = ByteArrayAccess.getLong(buf, pos)
          offsetTotal =
            (((bs & 0xf07000f01L) * 2561 & 0x3f00001f00L) * 1979120931962880L >>> 47).toInt // Based on the fast time string to seconds conversion: https://johnnylee-sde.github.io/Fast-time-string-to-seconds/
          (bs + 0x60a00060eL & 0xfff0f0fff0f0L) == 0x2230303a3030L &&                       // Based on the fast checking of string for digits by 8-byte words: https://github.com/simdjson/simdjson/blob/7e1893db428936e13457ba0e9a5aac0cdfb7bc15/include/simdjson/generic/numberparsing.h#L344
          (bs & 0xfff0f0fff0f0L) == 0x2230303a3030L && offsetTotal <= 64800                 // 64800 == 18 * 60 * 60
        }
      ) head = pos + 6
      else
        offsetTotal =
          if (isRaw) parseOffsetTotal(pos)
          else parseOffsetTotalWithDoubleQuotes(pos)
      if (b == '-') epochSecond += offsetTotal
      else epochSecond -= offsetTotal
    } else timeError(nanoDigitWeight)
    if (nano == 0) Instant.ofEpochSecond(epochSecond)
    else Instant.ofEpochSecond(epochSecond, nano.toLong)
  }

  @noinline
  private[this] def parseSecondOfDay(pos: Int): Int =
    parseHourWithColon(pos) * 3600 + parseMinuteWithColon(head) * 60 + parseSecond(head)

  private[this] def parseLocalDate(isRaw: Boolean): LocalDate = {
    val year       = parseYearWithByte('-', head)
    var month, day = 0
    val pos        = head
    if (
      pos + 7 < tail && {
        val bs = ByteArrayAccess.getLong(buf, pos)
        (bs + 0x60c00060eL & 0xfff0f0fff0f0L) == 0x2230302d3030L && (bs & 0xfff0f0fff0f0L) == 0x2230302d3030L && { // Based on the fast checking of string for digits by 8-byte words: https://github.com/simdjson/simdjson/blob/7e1893db428936e13457ba0e9a5aac0cdfb7bc15/include/simdjson/generic/numberparsing.h#L344
          val monthDay = ((bs & 0xf03000f01L) * 2561 >> 8).toInt
          month = monthDay.toByte.toInt
          day = monthDay >> 24
          (month >= 1 && month <= 12) && day != 0 && (day <= 28 || day <= maxDayForYearMonth(year, month))
        }
      }
    ) head = pos + 6
    else {
      month = parseMonthWithByte('-', pos)
      if (isRaw) day = parseDay(year, month, head)
      else day = parseDayWithByte(year, month, '"', head)
    }
    LocalDate.of(year, month, day)
  }

  private[this] def parseLocalDateTime(isRaw: Boolean): LocalDateTime = {
    val year                 = parseYearWithByte('-', head)
    val monthDay             = parseMonthDayWithT(year, head)
    var pos                  = head
    var buf                  = this.buf
    var hour, minute, second = 0
    var b: Byte              = 0
    if (
      pos + 8 < tail && {
        var dec = ByteArrayAccess.getLong(buf, pos) - 0x30303a30303a3030L
        val m   = (dec + 0x767a00767a00767dL | dec) & 0x8080ff8080ff8080L
        dec *= 2561
        hour = (dec >> 8).toByte.toInt
        minute = (dec >> 32).toByte.toInt
        m == 0 && { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          pos += 8
          second = (dec >> 56).toInt
          hour < 24
        } || m << 16 == 0xe800000000000000L && {
          pos += 5
          hour < 24
        }
      }
    ) {
      b = buf(pos)
      pos += 1
    } else {
      hour = parseHourWithColon(head)
      minute = parseMinute(head)
      if (!isRaw || hasRemaining()) {
        b = nextByte(head)
        if (b == ':') {
          second = parseSecond(head)
          if (!isRaw || hasRemaining()) b = nextByte(head)
        } else if (!isRaw && b != '"') tokensError(':', '"')
      }
      pos = head
      buf = this.buf
    }
    var nano = 0
    if (b == '.') {
      var nanoDigitWeight = 100000000
      var bs              = 0
      if (
        pos + 9 < tail && {
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano = ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100000
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano += ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100
          ((bs + 0x767676 | bs) & 0x808080) == 0
        }
      ) {
        nano += (bs * 2561 & 0xff00ff) * 6553601 >> 16
        pos += 4
        b = (bs >> 24).toByte
        nanoDigitWeight = 0
      } else {
        if (isRaw) {
          while (
            (pos < tail || {
              pos = loadMore(pos)
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              pos += 1
              (b >= '0' && b <= '9') && nanoDigitWeight != 0
            }
          ) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        } else {
          while ({
            if (pos >= tail) {
              pos = loadMoreOrError(pos)
              buf = this.buf
            }
            b = buf(pos)
            pos += 1
            (b >= '0' && b <= '9') && nanoDigitWeight != 0
          }) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        }
      }
      if (!isRaw && b != '"') nanoError(nanoDigitWeight, '"')
    } else if (!isRaw && b != '"') tokensError('.', '"')
    head = pos
    LocalDateTime.of(year, monthDay.toByte.toInt, monthDay >> 24, hour, minute, second, nano)
  }

  private[this] def parseLocalTime(isRaw: Boolean): LocalTime = {
    var pos                  = head
    var buf                  = this.buf
    var hour, minute, second = 0
    var b: Byte              = 0
    if (
      pos + 8 < tail && {
        var dec = ByteArrayAccess.getLong(buf, pos) - 0x30303a30303a3030L
        val m   = (dec + 0x767a00767a00767dL | dec) & 0x8080ff8080ff8080L
        dec *= 2561
        hour = (dec >> 8).toByte.toInt
        minute = (dec >> 32).toByte.toInt
        m == 0 && { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          pos += 8
          second = (dec >> 56).toInt
          hour < 24
        } || m << 16 == 0xe800000000000000L && {
          pos += 5
          hour < 24
        }
      }
    ) {
      b = buf(pos)
      pos += 1
    } else {
      hour = parseHourWithColon(head)
      minute = parseMinute(head)
      if (!isRaw || hasRemaining()) {
        b = nextByte(head)
        if (b == ':') {
          second = parseSecond(head)
          if (!isRaw || hasRemaining()) b = nextByte(head)
        } else if (!isRaw && b != '"') tokensError(':', '"')
      }
      pos = head
      buf = this.buf
    }
    var nano = 0
    if (b == '.') {
      var nanoDigitWeight = 100000000
      var bs              = 0
      if (
        pos + 9 < tail && {
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano = ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100000
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano += ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100
          ((bs + 0x767676 | bs) & 0x808080) == 0
        }
      ) {
        nano += (bs * 2561 & 0xff00ff) * 6553601 >> 16
        pos += 4
        b = (bs >> 24).toByte
        nanoDigitWeight = 0
      } else {
        if (isRaw) {
          while (
            (pos < tail || {
              pos = loadMore(pos)
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              pos += 1
              (b >= '0' && b <= '9') && nanoDigitWeight != 0
            }
          ) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        } else {
          while ({
            if (pos >= tail) {
              pos = loadMoreOrError(pos)
              buf = this.buf
            }
            b = buf(pos)
            pos += 1
            (b >= '0' && b <= '9') && nanoDigitWeight != 0
          }) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        }
      }
      if (!isRaw && b != '"') nanoError(nanoDigitWeight, '"')
    } else if (!isRaw && b != '"') tokensError('.', '"')
    head = pos
    LocalTime.of(hour, minute, second, nano)
  }

  @tailrec
  private[this] def parseMonthDay(pos: Int, isRaw: Boolean): MonthDay =
    if (isRaw) {
      if (pos + 6 < tail) {
        val buf = this.buf
        if (buf(pos) != '-' || buf(pos + 1) != '-') tokenError('-')
        val b3    = buf(pos + 2)
        val b4    = buf(pos + 3)
        val month = b3 * 10 + b4 - 528 // 528 == '0' * 11
        if (b3 < '0' || b3 > '9' || b4 < '0' || b4 > '9') digitError()
        if (month < 1 || month > 12) monthError()
        if (buf(pos + 4) != '-') tokenError('-')
        val b6  = buf(pos + 5)
        val b7  = buf(pos + 6)
        val day = b6 * 10 + b7 - 528 // 528 == '0' * 11
        head = pos + 7
        if (b6 < '0' || b6 > '9' || b7 < '0' || b7 > '9') digitError()
        if (day == 0 || (day > 28 && day > maxDayForMonth(month))) dayError()
        MonthDay.of(month, day)
      } else parseMonthDay(loadMoreOrError(pos), isRaw)
    } else {
      if (pos + 7 < tail) {
        val bs       = ByteArrayAccess.getLong(buf, pos) - 0x2230302d30302d2dL
        val monthDay = (bs * 2561 >> 24).toInt
        val month    = monthDay.toByte.toInt
        val day      = monthDay >> 24
        head = pos + 8
        // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
        if (((bs + 0x767c00767e0000L | bs) & 0xff8080ff8080ffffL) != 0) monthDayError(pos)
        if (month < 1 || month > 12) monthError()
        if (day == 0 || (day > 28 && day > maxDayForMonth(month))) dayError()
        MonthDay.of(month, day)
      } else parseMonthDay(loadMoreOrError(pos), isRaw)
    }

  private[this] def parseMonthDayWithT(year: Int, pos: Int): Int = {
    var monthDay = 0
    if (
      pos + 7 < tail && {
        val bs = ByteArrayAccess.getLong(buf, pos)
        (bs + 0x60c00060eL & 0xfff0f0fff0f0L) == 0x5430302d3030L && (bs & 0xfff0f0fff0f0L) == 0x5430302d3030L && { // Based on the fast checking of string for digits by 8-byte words: https://github.com/simdjson/simdjson/blob/7e1893db428936e13457ba0e9a5aac0cdfb7bc15/include/simdjson/generic/numberparsing.h#L344
          monthDay = ((bs & 0xf03000f01L) * 2561 >> 8).toInt
          val month = monthDay.toByte.toInt
          val day   = monthDay >> 24
          (month >= 1 && month <= 12) && day != 0 && (day <= 28 || day <= maxDayForYearMonth(year, month))
        }
      }
    ) {
      head = pos + 6
      monthDay
    } else {
      val month = parseMonthWithByte('-', pos)
      parseDayWithByte(year, month, 'T', head) << 24 | month
    }
  }

  private[this] def parseOffsetDateTime(isRaw: Boolean): OffsetDateTime = {
    val year                 = parseYearWithByte('-', head)
    val monthDay             = parseMonthDayWithT(year, head)
    var pos                  = head
    var buf                  = this.buf
    var hour, minute, second = 0
    var b: Byte              = 0
    var nanoDigitWeight      = -1
    if (
      pos + 8 < tail && {
        var dec = ByteArrayAccess.getLong(buf, pos) - 0x30303a30303a3030L
        val m   = (dec + 0x767a00767a00767dL | dec) & 0x8080ff8080ff8080L
        dec *= 2561
        hour = (dec >> 8).toByte.toInt
        minute = (dec >> 32).toByte.toInt
        m == 0 && { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          pos += 8
          second = (dec >> 56).toInt
          nanoDigitWeight = -2
          hour < 24
        } || m << 24 == 0 && m << 16 != 0 && {
          pos += 5
          hour < 24
        }
      }
    ) {
      b = buf(pos)
      pos += 1
    } else {
      hour = parseHourWithColon(head)
      minute = parseMinute(head)
      if (!isRaw || hasRemaining()) {
        b = nextByte(head)
        if (b == ':') {
          nanoDigitWeight = -2
          second = parseSecond(head)
          if (!isRaw || hasRemaining()) b = nextByte(head)
        }
      }
      pos = head
      buf = this.buf
    }
    var nano = 0
    if (nanoDigitWeight == -2 && b == '.') {
      nanoDigitWeight = 100000000
      var bs = 0
      if (
        pos + 9 < tail && {
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano = ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100000
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano += ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100
          ((bs + 0x767676 | bs) & 0x808080) == 0
        }
      ) {
        nano += (bs * 2561 & 0xff00ff) * 6553601 >> 16
        pos += 4
        b = (bs >> 24).toByte
        nanoDigitWeight = 0
      } else {
        if (isRaw) {
          while (
            (pos < tail || {
              pos = loadMore(pos)
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              pos += 1
              (b >= '0' && b <= '9') && nanoDigitWeight != 0
            }
          ) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        } else {
          while ({
            if (pos >= tail) {
              pos = loadMoreOrError(pos)
              buf = this.buf
            }
            b = buf(pos)
            pos += 1
            (b >= '0' && b <= '9') && nanoDigitWeight != 0
          }) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        }
      }
    }
    val zoneOffset =
      if (b == 'Z') {
        if (isRaw) head = pos
        else nextByteOrError('"', pos)
        ZoneOffset.UTC
      } else if (b == '-' || b == '+') {
        var offsetTotal = 0
        if (
          pos + 7 < tail && {
            val bs = ByteArrayAccess.getLong(buf, pos)
            offsetTotal =
              (((bs & 0xf07000f01L) * 2561 & 0x3f00001f00L) * 1979120931962880L >>> 47).toInt // Based on the fast time string to seconds conversion: https://johnnylee-sde.github.io/Fast-time-string-to-seconds/
            (bs + 0x60a00060eL & 0xfff0f0fff0f0L) == 0x2230303a3030L &&                       // Based on the fast checking of string for digits by 8-byte words: https://github.com/simdjson/simdjson/blob/7e1893db428936e13457ba0e9a5aac0cdfb7bc15/include/simdjson/generic/numberparsing.h#L344
            (bs & 0xfff0f0fff0f0L) == 0x2230303a3030L && offsetTotal <= 64800                 // 64800 == 18 * 60 * 60
          }
        ) head = pos + 6
        else {
          offsetTotal =
            if (isRaw) parseOffsetTotal(pos)
            else parseOffsetTotalWithDoubleQuotes(pos)
        }
        toZoneOffset(b, offsetTotal)
      } else timeError(nanoDigitWeight)
    OffsetDateTime.of(year, monthDay.toByte.toInt, monthDay >> 24, hour, minute, second, nano, zoneOffset)
  }

  private[this] def parseOffsetTime(isRaw: Boolean): OffsetTime = {
    var pos                  = head
    var buf                  = this.buf
    var hour, minute, second = 0
    var b: Byte              = 0
    var nanoDigitWeight      = -1
    if (
      pos + 8 < tail && {
        var dec = ByteArrayAccess.getLong(buf, pos) - 0x30303a30303a3030L
        val m   = (dec + 0x767a00767a00767dL | dec) & 0x8080ff8080ff8080L
        dec *= 2561
        hour = (dec >> 8).toByte.toInt
        minute = (dec >> 32).toByte.toInt
        m == 0 && { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          pos += 8
          second = (dec >> 56).toInt
          nanoDigitWeight = -2
          hour < 24
        } || m << 24 == 0 && m << 16 != 0 && {
          pos += 5
          hour < 24
        }
      }
    ) {
      b = buf(pos)
      pos += 1
    } else {
      hour = parseHourWithColon(head)
      minute = parseMinute(head)
      if (!isRaw || hasRemaining()) {
        b = nextByte(head)
        if (b == ':') {
          nanoDigitWeight = -2
          second = parseSecond(head)
          if (!isRaw || hasRemaining()) b = nextByte(head)
        }
      }
      pos = head
      buf = this.buf
    }
    var nano = 0
    if (nanoDigitWeight == -2 && b == '.') {
      nanoDigitWeight = 100000000
      var bs = 0
      if (
        pos + 9 < tail && {
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano = ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100000
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano += ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100
          ((bs + 0x767676 | bs) & 0x808080) == 0
        }
      ) {
        nano += (bs * 2561 & 0xff00ff) * 6553601 >> 16
        pos += 4
        b = (bs >> 24).toByte
        nanoDigitWeight = 0
      } else {
        if (isRaw) {
          while (
            (pos < tail || {
              pos = loadMore(pos)
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              pos += 1
              (b >= '0' && b <= '9') && nanoDigitWeight != 0
            }
          ) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        } else {
          while ({
            if (pos >= tail) {
              pos = loadMoreOrError(pos)
              buf = this.buf
            }
            b = buf(pos)
            pos += 1
            (b >= '0' && b <= '9') && nanoDigitWeight != 0
          }) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        }
      }
    }
    val zoneOffset =
      if (b == 'Z') {
        if (isRaw) head = pos
        else nextByteOrError('"', pos)
        ZoneOffset.UTC
      } else if (b == '-' || b == '+') {
        var offsetTotal = 0
        if (
          pos + 7 < tail && {
            val bs = ByteArrayAccess.getLong(buf, pos)
            offsetTotal =
              (((bs & 0xf07000f01L) * 2561 & 0x3f00001f00L) * 1979120931962880L >>> 47).toInt // Based on the fast time string to seconds conversion: https://johnnylee-sde.github.io/Fast-time-string-to-seconds/
            (bs + 0x60a00060eL & 0xfff0f0fff0f0L) == 0x2230303a3030L &&                       // Based on the fast checking of string for digits by 8-byte words: https://github.com/simdjson/simdjson/blob/7e1893db428936e13457ba0e9a5aac0cdfb7bc15/include/simdjson/generic/numberparsing.h#L344
            (bs & 0xfff0f0fff0f0L) == 0x2230303a3030L && offsetTotal <= 64800                 // 64800 == 18 * 60 * 60
          }
        ) head = pos + 6
        else {
          offsetTotal =
            if (isRaw) parseOffsetTotal(pos)
            else parseOffsetTotalWithDoubleQuotes(pos)
        }
        toZoneOffset(b, offsetTotal)
      } else timeError(nanoDigitWeight)
    OffsetTime.of(hour, minute, second, nano, zoneOffset)
  }

  private[this] def parsePeriod(isRaw: Boolean): Period = {
    var b = nextByte(head)
    var s = 0
    if (b == '-') {
      b = nextByte(head)
      s = -1
    }
    if (b != 'P') durationOrPeriodStartError(s)
    b = nextByte(head)
    var years, months, days, state = 0
    while ({
      var sx = s
      if (b == '-') {
        b = nextByte(head)
        sx = ~sx
      }
      if (b < '0' || b > '9') durationOrPeriodDigitError(s, sx, state)
      var x   = '0' - b
      var pos = head
      var buf = this.buf
      while (
        (pos < tail || {
          pos = loadMore(pos)
          buf = this.buf
          pos < tail
        }) && {
          b = buf(pos)
          b >= '0' && b <= '9'
        }
      ) {
        if (
          x < -214748364 || {
            x = x * 10 + ('0' - b)
            x > 0
          }
        ) periodError()
        pos += 1
      }
      x = sx - (x ^ sx)
      if ((sx | x) == -2147483648) periodError()
      if (b == 'Y' && state <= 0) {
        years = x
        state = 1
      } else if (b == 'M' && state <= 1) {
        months = x
        state = 2
      } else if (b == 'W' && state <= 2) {
        if (x < -306783378 || x > 306783378) periodError()
        days = x * 7
        state = 3
      } else if (b == 'D') {
        val ds = x.toLong + days
        days = ds.toInt
        state = 4
        if (ds != days) periodError()
      } else periodError(state)
      if (isRaw) {
        head = pos + 1
        if (hasRemaining()) {
          b = nextByte(head)
          isValueByte(b) || {
            head -= 1
            false
          }
        } else false
      } else {
        b = nextByte(pos + 1)
        b != '"'
      }
    }) {
      if (state == 4) tokenError('"')
    }
    Period.of(years, months, days)
  }

  @inline
  private[this] def isValueByte(b: Byte) =
    b != ' ' && b != '\n' && b != '\t' && b != '\r' && b != ',' && b != ']' && b != '}'

  private[this] def parseYearMonth(pos: Int): YearMonth = {
    var year, month = 0
    if (
      pos + 7 < tail && {
        var yearMonth = ByteArrayAccess.getLong(buf, pos) - 0x2230302d30303030L
        ((yearMonth + 0x767e0076767676L | yearMonth) & 0xff8080ff80808080L) == 0 && { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          yearMonth *= 2561
          year = (yearMonth.toInt >> 8 & 0xff00ff) * 6553601 >> 16
          month = (yearMonth >> 48).toByte.toInt
          month >= 1 && month <= 12
        }
      }
    ) head = pos + 8
    else {
      year = parseYearWithByte('-', pos)
      month = parseMonthWithByte('"', head)
    }
    YearMonth.of(year, month)
  }

  private[this] def parseZonedDateTime(isRaw: Boolean): ZonedDateTime = {
    val year                 = parseYearWithByte('-', head)
    val monthDay             = parseMonthDayWithT(year, head)
    var pos                  = head
    var buf                  = this.buf
    var hour, minute, second = 0
    var b: Byte              = 0
    var nanoDigitWeight      = -1
    if (
      pos + 8 < tail && {
        var dec = ByteArrayAccess.getLong(buf, pos) - 0x30303a30303a3030L
        val m   = (dec + 0x767a00767a00767dL | dec) & 0x8080ff8080ff8080L
        dec *= 2561
        hour = (dec >> 8).toByte.toInt
        minute = (dec >> 32).toByte.toInt
        m == 0 && { // Based on the fast parsing of numbers by 8-byte words: https://github.com/wrandelshofer/FastDoubleParser/blob/0903817a765b25e654f02a5a9d4f1476c98a80c9/src/main/java/ch.randelshofer.fastdoubleparser/ch/randelshofer/fastdoubleparser/FastDoubleSimd.java#L114-L130
          pos += 8
          second = (dec >> 56).toInt
          nanoDigitWeight = -2
          hour < 24
        } || m << 24 == 0 && m << 16 != 0 && {
          pos += 5
          hour < 24
        }
      }
    ) {
      b = buf(pos)
      pos += 1
    } else {
      hour = parseHourWithColon(head)
      minute = parseMinute(head)
      if (!isRaw || hasRemaining()) {
        b = nextByte(head)
        if (b == ':') {
          nanoDigitWeight = -2
          second = parseSecond(head)
          if (!isRaw || hasRemaining()) b = nextByte(head)
        }
      }
      pos = head
      buf = this.buf
    }
    var nano = 0
    if (nanoDigitWeight == -2 && b == '.') {
      nanoDigitWeight = 100000000
      var bs = 0
      if (
        pos + 9 < tail && {
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano = ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100000
          ((bs + 0x767676 | bs) & 0x808080) == 0
        } && {
          nano += ((bs * 2561 & 0xff00ff) * 6553601 >> 16) * 1000
          pos += 3
          bs = ByteArrayAccess.getInt(buf, pos) - 0x303030
          nanoDigitWeight = 100
          ((bs + 0x767676 | bs) & 0x808080) == 0
        }
      ) {
        nano += (bs * 2561 & 0xff00ff) * 6553601 >> 16
        pos += 4
        b = (bs >> 24).toByte
        nanoDigitWeight = 0
      } else {
        if (isRaw) {
          while (
            (pos < tail || {
              pos = loadMore(pos)
              buf = this.buf
              pos < tail
            }) && {
              b = buf(pos)
              pos += 1
              (b >= '0' && b <= '9') && nanoDigitWeight != 0
            }
          ) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        } else {
          while ({
            if (pos >= tail) {
              pos = loadMoreOrError(pos)
              buf = this.buf
            }
            b = buf(pos)
            pos += 1
            (b >= '0' && b <= '9') && nanoDigitWeight != 0
          }) {
            nano += (b - '0') * nanoDigitWeight
            nanoDigitWeight = (nanoDigitWeight * 429496730L >> 32).toInt // divide a small positive int by 10
          }
        }
      }
    }
    val localDateTime = LocalDateTime.of(year, monthDay.toByte.toInt, monthDay >> 24, hour, minute, second, nano)
    val zoneOffset    =
      if (b == 'Z') {
        head = pos
        if (!isRaw || hasRemaining()) b = nextByte(head)
        ZoneOffset.UTC
      } else if (b == '-' || b == '+') {
        val sb = b
        nanoDigitWeight = -3
        var offsetTotal = 0
        if (
          pos + 7 < tail && {
            val bs = ByteArrayAccess.getLong(buf, pos)
            offsetTotal =
              (((bs & 0xf07000f01L) * 2561 & 0x3f00001f00L) * 1979120931962880L >>> 47).toInt // Based on the fast time string to seconds conversion: https://johnnylee-sde.github.io/Fast-time-string-to-seconds/
            b = (bs >> 40).toByte
            (bs + 0x60a00060eL & 0xf0f0fff0f0L) == 0x30303a3030L &&                   // Based on the fast checking of string for digits by 8-byte words: https://github.com/simdjson/simdjson/blob/7e1893db428936e13457ba0e9a5aac0cdfb7bc15/include/simdjson/generic/numberparsing.h#L344
            (bs & 0xf0f0fff0f0L) == 0x30303a3030L && b != ':' && offsetTotal <= 64800 // 64800 == 18 * 60 * 60
          }
        ) head = pos + 6
        else {
          offsetTotal = parseOffsetHour(pos) * 3600
          if (!isRaw || hasRemaining()) {
            b = nextByte(head)
            if (b == ':') {
              offsetTotal += parseOffsetMinute(head) * 60
              if (!isRaw || hasRemaining()) {
                b = nextByte(head)
                if (b == ':') {
                  nanoDigitWeight = -4
                  offsetTotal += parseOffsetSecond(head)
                  if (!isRaw || hasRemaining()) b = nextByte(head)
                }
              }
            }
          }
          if (offsetTotal > 64800) timezoneOffsetError() // 64800 == 18 * 60 * 60
        }
        toZoneOffset(sb, offsetTotal)
      } else timeError(nanoDigitWeight)
    if (b == '[') {
      pos = head
      buf = this.buf
      setMark(pos)
      try {
        var hash, bs = 0L
        while (
          (pos + 7 < tail || {
            bs = 0L
            while ({
              if (pos >= tail) {
                pos = loadMoreOrError(pos)
                buf = this.buf
              }
              b = buf(pos)
              pos += 1
              b != ']'
            }) {
              bs >>>= 8
              bs |= b.toLong << 56
              if (bs.toByte != 0) {
                hash = (hash << 5) - hash + bs
                bs = 0
              }
            }
            if (bs != 0) hash = (hash << 5) - hash + bs
            false
          }) && {
            bs = ByteArrayAccess.getLong(buf, pos)
            val m = ((bs ^ 0x5d5d5d5d5d5d5d5dL) - 0x0101010101010101L) & ~bs & 0x8080808080808080L
            m == 0 || {
              val offset = java.lang.Long.numberOfTrailingZeros(m) >> 3
              pos += offset + 1
              if (offset > 0) {
                bs <<= -offset << 3
                hash = (hash << 5) - hash + bs
              }
              false
            }
          }
        ) {
          hash = (hash << 5) - hash + bs
          pos += 8
        }
        var k = zoneIdKey
        if (k eq null) {
          k = new Key
          zoneIdKey = k
        }
        k.set(((hash >> 32) ^ hash).toInt, buf, marks(markNum - 1), pos - 1)
        var zoneId = zoneIds.get(k)
        if (zoneId eq null) zoneId = toZoneId(k)
        if (isRaw) head = pos
        else {
          if (pos >= tail) {
            pos = loadMoreOrError(pos)
            buf = this.buf
          }
          if (buf(pos) != '"') tokenError('"')
          head = pos + 1
        }
        ZonedDateTime.ofInstant(localDateTime, zoneOffset, zoneId)
      } finally markNum -= 1
    } else if (isRaw || b == '"') ZonedDateTime.ofLocal(localDateTime, zoneOffset, null)
    else zonedDateTimeError(nanoDigitWeight)
  }

  private[this] def toZoneId(k: Key): ZoneId =
    try {
      val zoneId           = ZoneId.of(k.toString)
      val normalizedZoneId = zoneId.normalized
      if (
        !normalizedZoneId.isInstanceOf[ZoneOffset] || // check if totalSeconds is divisible by 900
        (normalizedZoneId.asInstanceOf[ZoneOffset].getTotalSeconds * 37283 & 0x1ff8000) == 0
      ) zoneIds.put(k.copy, zoneId)
      return zoneId
    } catch {
      case _: DateTimeException => timezoneError()
    }

  private[this] def parseZoneOffset(): ZoneOffset = {
    val b   = nextByte(head)
    val pos = head
    if (b == 'Z') {
      nextByteOrError('"', pos)
      ZoneOffset.UTC
    } else if (b == '-' || b == '+') {
      var offsetTotal = 0
      if (
        pos + 7 < tail && {
          val bs = ByteArrayAccess.getLong(buf, pos)
          offsetTotal =
            (((bs & 0xf07000f01L) * 2561 & 0x3f00001f00L) * 1979120931962880L >>> 47).toInt // Based on the fast time string to seconds conversion: https://johnnylee-sde.github.io/Fast-time-string-to-seconds/
          (bs + 0x60a00060eL & 0xfff0f0fff0f0L) == 0x2230303a3030L &&                       // Based on the fast checking of string for digits by 8-byte words: https://github.com/simdjson/simdjson/blob/7e1893db428936e13457ba0e9a5aac0cdfb7bc15/include/simdjson/generic/numberparsing.h#L344
          (bs & 0xfff0f0fff0f0L) == 0x2230303a3030L && offsetTotal <= 64800                 // 64800 == 18 * 60 * 60
        }
      ) head = pos + 6
      else offsetTotal = parseOffsetTotalWithDoubleQuotes(pos)
      toZoneOffset(b, offsetTotal)
    } else decodeError("expected '+' or '-' or 'Z'")
  }

  private[this] def parseOffsetTotalWithDoubleQuotes(pos: Int): Int = {
    var offsetTotal = parseOffsetHour(pos) * 3600
    var b           = nextByte(head)
    if (
      b == ':' && {
        offsetTotal += parseOffsetMinute(head) * 60
        b = nextByte(head)
        b == ':'
      }
    ) offsetTotal += parseOffsetSecondWithDoubleQuotes(head)
    else if (b != '"') tokensError(':', '"')
    if (offsetTotal > 64800) timezoneOffsetError() // 64800 == 18 * 60 * 60
    offsetTotal
  }

  private[this] def parseOffsetTotal(pos: Int): Int = {
    var offsetTotal = parseOffsetHour(pos) * 3600
    if (hasRemaining()) {
      var b = nextByte(head)
      if (b != ':') rollbackToken()
      else {
        offsetTotal += parseOffsetMinute(head) * 60
        if (hasRemaining()) {
          b = nextByte(head)
          if (b != ':') rollbackToken()
          else offsetTotal += parseOffsetSecond(head)
        }
      }
    }
    if (offsetTotal > 64800) timezoneOffsetError() // 64800 == 18 * 60 * 60
    offsetTotal
  }

  private[this] def toZoneOffset(sb: Byte, offsetTotal: Int): ZoneOffset = {
    var qp = offsetTotal * 37283
    val s  = '+' - sb >> 31
    if ((qp & 0x1ff8000) == 0) {      // check if offsetTotal is divisible by 900
      qp = ((qp >>> 25) ^ s) - s + 72 // divide offsetTotal by 900
      var zoneOffset = zoneOffsets(qp)
      if (zoneOffset eq null) {
        zoneOffset = ZoneOffset.ofTotalSeconds((offsetTotal ^ s) - s)
        zoneOffsets(qp) = zoneOffset
      }
      zoneOffset
    } else ZoneOffset.ofTotalSeconds((offsetTotal ^ s) - s)
  }

  @inline
  private[this] def epochDay(year: Int, month: Int, day: Int): Long =
    year * 365L + ((year + 3 >> 2) - {
      val cp = year * 1374389535L
      if (year < 0) (cp >> 37) - (cp >> 39)                        // year / 100 - year / 400
      else (cp + 136064563965L >> 37) - (cp + 548381424465L >> 39) // (year + 99) / 100 - (year + 399) / 400
    }.toInt + (month * 1002277 - 988622 >> 15) +                   // (month * 367 - 362) / 12
      (if (month <= 2) -719529
       else if (isLeap(year)) -719530
       else -719531) + day) // 719528 == days 0000 to 1970)

  @noinline
  private[this] def maxDayForYearMonth(year: Int, month: Int): Int =
    if (month != 2) month >> 3 ^ (month | 0x1e)
    else if (isLeap(year)) 29
    else 28

  @noinline
  private[this] def maxDayForMonth(month: Int): Int =
    if (month != 2) month >> 3 ^ (month | 0x1e)
    else 29

  @noinline
  private[this] def isLeap(year: Int): Boolean =
    (year & 0x3) == 0 && (year * -1030792151 - 2061584303 > -1975684958 || (year & 0xf) == 0) // year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

  @noinline
  private[this] def fourDigitYearWithByteError(t: Byte, pos: Int, y: Int): Nothing = {
    val m = (y + 0x76767676 | y) & 0x80808080
    if (m == 0) tokenError(t)
    else if (m.toByte != 0) decodeError("expected '-' or '+' or digit")
    else digitError()
  }

  @noinline
  private[this] def digitError(): Nothing = decodeError("expected digit")

  @noinline
  private[this] def periodError(): Nothing = decodeError("illegal period")

  @noinline
  private[this] def periodError(state: Int): Nothing = decodeError(
    state match {
      case 0 => "expected 'Y' or 'M' or 'W' or 'D' or digit"
      case 1 => "expected 'M' or 'W' or 'D' or digit"
      case 2 => "expected 'W' or 'D' or digit"
      case _ => "expected 'D' or digit"
    }
  )

  @noinline
  private[this] def durationOrPeriodStartError(s: Int): Nothing = decodeError {
    if (s < 0) "expected 'P'"
    else "expected 'P' or '-'"
  }

  @noinline
  private[this] def durationOrPeriodDigitError(s: Int, sx: Int, state: Int): Nothing = decodeError {
    if ((s ^ sx) < 0) "expected digit"
    else if (state <= 0) "expected '-' or digit"
    else "expected '\"' or '-' or digit"
  }

  @noinline
  private[this] def durationError(): Nothing = decodeError("illegal duration")

  @noinline
  private[this] def durationError(state: Int): Nothing = decodeError(
    state match {
      case -1 => "expected 'D' or digit"
      case 0  => "expected 'H' or 'M' or 'S' or '.' or digit"
      case 1  => "expected 'M' or 'S' or '.' or digit"
      case _  => "expected 'S' or '.' or digit"
    }
  )

  @noinline
  private[this] def yearError(t: Byte, maxDigits: Int, b: Byte, yearDigits: Int): Nothing = {
    if (b != '-' && yearDigits == 4) digitError()
    if (yearDigits == maxDigits) tokenError(t)
    tokenOrDigitError(t)
  }

  @noinline
  private[this] def yearError(): Nothing = decodeError("illegal year")

  @noinline
  private[this] def monthDayError(pos: Int): Nothing = {
    val buf = this.buf
    if (buf(pos) != '-' || buf(pos + 1) != '-') tokenError('-')
    val b3 = buf(pos + 2)
    val b4 = buf(pos + 3)
    if (b3 < '0' || b3 > '9' || b4 < '0' || b4 > '9') digitError()
    if (buf(pos + 4) != '-') tokenError('-')
    val b6 = buf(pos + 5)
    val b7 = buf(pos + 6)
    if (b6 < '0' || b6 > '9' || b7 < '0' || b7 > '9') digitError()
    tokenError('"')
  }

  @noinline
  private[this] def monthError(): Nothing = decodeError("illegal month")

  @noinline
  private[this] def dayError(): Nothing = decodeError("illegal day")

  @noinline
  private[this] def hourError(): Nothing = decodeError("illegal hour")

  @noinline
  private[this] def minuteError(): Nothing = decodeError("illegal minute")

  @noinline
  private[this] def secondError(): Nothing = decodeError("illegal second")

  @noinline
  private[this] def nanoError(nanoDigitWeight: Int, t: Byte): Nothing =
    if (nanoDigitWeight == 0) tokenError(t)
    else tokenOrDigitError(t)

  @noinline
  private[this] def timeError(nanoDigitWeight: Int): Nothing = decodeError {
    if (nanoDigitWeight == -2) "expected '.' or '+' or '-' or 'Z'"
    else if (nanoDigitWeight == -1) "expected ':' or '+' or '-' or 'Z'"
    else if (nanoDigitWeight == 0) "expected '+' or '-' or 'Z'"
    else "expected '+' or '-' or 'Z' or digit"
  }

  @noinline
  private[this] def timezoneError(): Nothing = decodeError("illegal timezone")

  @noinline
  private[this] def timezoneOffsetError(): Nothing = decodeError("illegal timezone offset")

  @noinline
  private[this] def timezoneOffsetHourError(): Nothing = decodeError("illegal timezone offset hour")

  @noinline
  private[this] def timezoneOffsetMinuteError(): Nothing = decodeError("illegal timezone offset minute")

  @noinline
  private[this] def timezoneOffsetSecondError(): Nothing = decodeError("illegal timezone offset second")

  @noinline
  private[this] def zonedDateTimeError(nanoDigitWeight: Int): Nothing = decodeError {
    if (nanoDigitWeight > -3) "expected '[' or '\"'"
    else "expected ':' or '[' or '\"'"
  }

  @tailrec
  private[this] def parseUUID(pos: Int): UUID =
    if (pos + 36 < tail) {
      val ns           = nibbles
      val buf          = this.buf
      val mostSigBits1 =
        ns(buf(pos) & 0xff).toLong << 28 |
          (ns(buf(pos + 1) & 0xff) << 24 |
            ns(buf(pos + 2) & 0xff) << 20 |
            ns(buf(pos + 3) & 0xff) << 16 |
            ns(buf(pos + 4) & 0xff) << 12 |
            ns(buf(pos + 5) & 0xff) << 8 |
            ns(buf(pos + 6) & 0xff) << 4 |
            ns(buf(pos + 7) & 0xff))
      if (mostSigBits1 < 0L) hexDigitError()
      if (buf(pos + 8) != '-') tokenError('-')
      val mostSigBits2 =
        ns(buf(pos + 9) & 0xff) << 12 |
          ns(buf(pos + 10) & 0xff) << 8 |
          ns(buf(pos + 11) & 0xff) << 4 |
          ns(buf(pos + 12) & 0xff)
      if (mostSigBits2 < 0) hexDigitError()
      if (buf(pos + 13) != '-') tokenError('-')
      val mostSigBits3 =
        ns(buf(pos + 14) & 0xff) << 12 |
          ns(buf(pos + 15) & 0xff) << 8 |
          ns(buf(pos + 16) & 0xff) << 4 |
          ns(buf(pos + 17) & 0xff)
      if (mostSigBits3 < 0) hexDigitError()
      if (buf(pos + 18) != '-') tokenError('-')
      val leastSigBits1 =
        ns(buf(pos + 19) & 0xff) << 12 |
          ns(buf(pos + 20) & 0xff) << 8 |
          ns(buf(pos + 21) & 0xff) << 4 |
          ns(buf(pos + 22) & 0xff)
      if (leastSigBits1 < 0) hexDigitError()
      if (buf(pos + 23) != '-') tokenError('-')
      val leastSigBits2 =
        (ns(buf(pos + 24) & 0xff) << 16 |
          ns(buf(pos + 25) & 0xff) << 12 |
          ns(buf(pos + 26) & 0xff) << 8 |
          ns(buf(pos + 27) & 0xff) << 4 |
          ns(buf(pos + 28) & 0xff)).toLong << 28 |
          (ns(buf(pos + 29) & 0xff) << 24 |
            ns(buf(pos + 30) & 0xff) << 20 |
            ns(buf(pos + 31) & 0xff) << 16 |
            ns(buf(pos + 32) & 0xff) << 12 |
            ns(buf(pos + 33) & 0xff) << 8 |
            ns(buf(pos + 34) & 0xff) << 4 |
            ns(buf(pos + 35) & 0xff))
      if (leastSigBits2 < 0L) hexDigitError()
      if (buf(pos + 36) != '"') tokenError('"')
      head = pos + 37
      new UUID(
        mostSigBits1 << 32 | mostSigBits2.toLong << 16 | mostSigBits3,
        leastSigBits1.toLong << 48 | leastSigBits2
      )
    } else parseUUID(loadMoreOrError(pos))

  @tailrec
  private[this] def parseString(i: Int, minLim: Int, charBuf: Array[Char], pos: Int): Int =
    if (i + 3 < minLim) { // Based on SWAR routine of JSON string parsing: https://github.com/sirthias/borer/blob/fde9d1ce674d151b0fee1dd0c2565020c3f6633a/core/src/main/scala/io/bullet/borer/json/JsonParser.scala#L456
      val bs = ByteArrayAccess.getInt(buf, pos)
      val m  = ((bs - 0x20202020 ^ 0x3c3c3c3c) - 0x1010101 | (bs ^ 0x5d5d5d5d) + 0x1010101) & 0x80808080
      charBuf(i) = (bs & 0xff).toChar
      charBuf(i + 1) = (bs >> 8 & 0xff).toChar
      charBuf(i + 2) = (bs >> 16 & 0xff).toChar
      charBuf(i + 3) = (bs >> 24).toChar
      if (m != 0) {
        val offset = java.lang.Integer.numberOfTrailingZeros(m) >> 3
        if ((bs >> (offset << 3)).toByte == '"') {
          head = pos + offset + 1
          i + offset
        } else parseEncodedString(i + offset, charBuf.length - 1, charBuf, pos + offset)
      } else parseString(i + 4, minLim, charBuf, pos + 4)
    } else if (i < minLim) {
      val b = buf(pos)
      charBuf(i) = b.toChar
      if (b == '"') {
        head = pos + 1
        i
      } else if ((b - 0x20 ^ 0x3c) <= 0) parseEncodedString(i, charBuf.length - 1, charBuf, pos)
      else parseString(i + 1, minLim, charBuf, pos + 1)
    } else if (pos >= tail) {
      val newPos = loadMoreOrError(pos)
      parseString(i, Math.min(charBuf.length, i + tail - newPos), charBuf, newPos)
    } else parseString(i, Math.min(growCharBuf(i + 1), i + tail - pos), this.charBuf, pos)

  @tailrec
  private[this] def parseEncodedString(i: Int, lim: Int, charBuf: Array[Char], pos: Int): Int = {
    val remaining = tail - pos
    if (i < lim) {
      if (remaining > 0) {
        val b1 = buf(pos)
        if (b1 >= 0) {
          if (b1 == '"') {
            head = pos + 1
            i
          } else if (b1 != '\\') { // 0aaaaaaa (UTF-8 byte) -> 000000000aaaaaaa (UTF-16 char)
            if (b1 < ' ') unescapedControlCharacterError()
            charBuf(i) = b1.toChar
            parseEncodedString(i + 1, lim, charBuf, pos + 1)
          } else if (remaining > 1) {
            val b2 = buf(pos + 1)
            if (b2 != 'u') {
              charBuf(i) = (b2: @switch) match {
                case '"'  => '"'
                case 'n'  => '\n'
                case 'r'  => '\r'
                case 't'  => '\t'
                case 'b'  => '\b'
                case 'f'  => '\f'
                case '\\' => '\\'
                case '/'  => '/'
                case _    => escapeSequenceError()
              }
              parseEncodedString(i + 1, lim, charBuf, pos + 2)
            } else if (remaining > 5) {
              val ch1 = readEscapedUnicode(pos + 2, buf)
              charBuf(i) = ch1
              if ((ch1 & 0xf800) != 0xd800) parseEncodedString(i + 1, lim, charBuf, pos + 6)
              else if (remaining > 11) {
                if (buf(pos + 6) != '\\' || buf(pos + 7) != 'u') escapeSequenceError()
                val ch2 = readEscapedUnicode(pos + 8, buf)
                charBuf(i + 1) = ch2
                if (ch1 >= 0xdc00 || (ch2 & 0xfc00) != 0xdc00) decodeError("illegal surrogate character pair")
                parseEncodedString(i + 2, lim, charBuf, pos + 12)
              } else parseEncodedString(i, lim, charBuf, loadMoreOrError(pos))
            } else parseEncodedString(i, lim, charBuf, loadMoreOrError(pos))
          } else parseEncodedString(i, lim, charBuf, loadMoreOrError(pos))
        } else if ((b1 & 0xe0) == 0xc0) { // 110bbbbb 10aaaaaa (UTF-8 bytes) -> 00000bbbbbaaaaaa (UTF-16 char)
          if (remaining > 1) {
            val b2 = buf(pos + 1)
            val ch = (b1 << 6 ^ b2 ^ 0xf80).toChar // 0xF80 == 0xC0.toByte << 6 ^ 0x80.toByte
            charBuf(i) = ch
            if ((b2 & 0xc0) != 0x80 || ch < 0x80) malformedBytesError(b1, b2)
            parseEncodedString(i + 1, lim, charBuf, pos + 2)
          } else parseEncodedString(i, lim, charBuf, loadMoreOrError(pos))
        } else if ((b1 & 0xf0) == 0xe0) { // 1110cccc 10bbbbbb 10aaaaaa (UTF-8 bytes) -> ccccbbbbbbaaaaaa (UTF-16 char)
          if (remaining > 2) {
            val b2 = buf(pos + 1)
            val b3 = buf(pos + 2)
            val ch = (b1 << 12 ^ b2 << 6 ^ b3 ^ 0x1f80).toChar // 0x1F80 == (0x80.toByte << 6 ^ 0x80.toByte).toChar
            charBuf(i) = ch
            if ((b2 & 0xc0) != 0x80 || (b3 & 0xc0) != 0x80 || ch < 0x800 || (ch & 0xf800) == 0xd800) {
              malformedBytesError(b1, b2, b3)
            }
            parseEncodedString(i + 1, lim, charBuf, pos + 3)
          } else parseEncodedString(i, lim, charBuf, loadMoreOrError(pos))
        } else if ((b1 & 0xf8) == 0xf0) { // 11110ddd 10ddcccc 10bbbbbb 10aaaaaa (UTF-8 bytes) -> 110110uuuuccccbb 110111bbbbaaaaaa (UTF-16 chars), where uuuu = ddddd - 1
          if (remaining > 3) {
            val b2 = buf(pos + 1)
            val b3 = buf(pos + 2)
            val b4 = buf(pos + 3)
            val cp =
              b1 << 18 ^ b2 << 12 ^ b3 << 6 ^ b4 ^ 0x381f80 // 0x381F80 == 0xF0.toByte << 18 ^ 0x80.toByte << 12 ^ 0x80.toByte << 6 ^ 0x80.toByte
            val ch1 = ((cp >>> 10) + 0xd7c0).toChar // 0xD7C0 == 0xD800 - (0x10000 >>> 10)
            charBuf(i) = ch1
            charBuf(i + 1) = ((cp & 0x3ff) | 0xdc00).toChar
            if ((b2 & 0xc0) != 0x80 || (b3 & 0xc0) != 0x80 || (b4 & 0xc0) != 0x80 || (ch1 & 0xf800) != 0xd800) {
              malformedBytesError(b1, b2, b3, b4)
            }
            parseEncodedString(i + 2, lim, charBuf, pos + 4)
          } else parseEncodedString(i, lim, charBuf, loadMoreOrError(pos))
        } else malformedBytesError(b1)
      } else parseEncodedString(i, lim, charBuf, loadMoreOrError(pos))
    } else parseEncodedString(i, growCharBuf(i + 2) - 1, this.charBuf, pos) // 2 is length of surrogate pair
  }

  @tailrec
  private[this] def parseChar(pos: Int): Char = {
    val remaining = tail - pos
    if (remaining > 0) {
      val b1 = buf(pos)
      if (b1 >= 0) {
        if (b1 == '"') characterError()
        else if (b1 != '\\') { // 0aaaaaaa (UTF-8 byte) -> 000000000aaaaaaa (UTF-16 char)
          if (b1 < ' ') unescapedControlCharacterError()
          head = pos + 1
          return b1.toChar
        } else if (remaining > 1) {
          val b2 = buf(pos + 1)
          if (b2 != 'u') {
            head = pos + 2
            (b2: @switch) match {
              case 'b'  => return '\b'
              case 'f'  => return '\f'
              case 'n'  => return '\n'
              case 'r'  => return '\r'
              case 't'  => return '\t'
              case '"'  => return '"'
              case '/'  => return '/'
              case '\\' => return '\\'
              case _    => escapeSequenceError()
            }
          } else if (remaining > 5) {
            val ch = readEscapedUnicode(pos + 2, buf)
            head = pos + 6
            if ((ch & 0xf800) == 0xd800) surrogateCharacterError()
            return ch
          }
        }
      } else if ((b1 & 0xe0) == 0xc0) { // 110bbbbb 10aaaaaa (UTF-8 bytes) -> 00000bbbbbaaaaaa (UTF-16 char)
        if (remaining > 1) {
          val b2 = buf(pos + 1)
          val ch = (b1 << 6 ^ b2 ^ 0xf80).toChar // 0xF80 == 0xC0.toByte << 6 ^ 0x80.toByte
          head = pos + 2
          if ((b2 & 0xc0) != 0x80 || ch < 0x80) malformedBytesError(b1, b2)
          return ch
        }
      } else if ((b1 & 0xf0) == 0xe0) { // 1110cccc 10bbbbbb 10aaaaaa (UTF-8 bytes) -> ccccbbbbbbaaaaaa (UTF-16 char)
        if (remaining > 2) {
          val b2 = buf(pos + 1)
          val b3 = buf(pos + 2)
          val ch = (b1 << 12 ^ b2 << 6 ^ b3 ^ 0x1f80).toChar // 0x1F80 == (0x80.toByte << 6 ^ 0x80.toByte).toChar
          head = pos + 3
          if ((b2 & 0xc0) != 0x80 || (b3 & 0xc0) != 0x80 || ch < 0x800 || (ch & 0xf800) == 0xd800) {
            malformedBytesError(b1, b2, b3)
          }
          return ch
        }
      } else if ((b1 & 0xf8) == 0xf0) surrogateCharacterError()
      else malformedBytesError(b1)
    }
    parseChar(loadMoreOrError(pos))
  }

  @inline
  private[this] def readEscapedUnicode(pos: Int, buf: Array[Byte]): Char = {
    val ns = nibbles
    val x  =
      ns(buf(pos) & 0xff) << 12 |
        ns(buf(pos + 1) & 0xff) << 8 |
        ns(buf(pos + 2) & 0xff) << 4 |
        ns(buf(pos + 3) & 0xff)
    if (x < 0) hexDigitError()
    x.toChar
  }

  @noinline
  private[this] def hexDigitError(): Nothing = decodeError("expected hex digit")

  @noinline
  private[this] def characterError(): Nothing = decodeError("illegal character")

  @noinline
  private[this] def escapeSequenceError(): Nothing = decodeError("illegal escape sequence")

  @noinline
  private[this] def surrogateCharacterError(): Nothing = decodeError("illegal surrogate character")

  @noinline
  private[this] def unescapedControlCharacterError(): Nothing = decodeError("unescaped control character")

  @noinline
  private[this] def malformedBytesError(b1: Byte): Nothing = {
    var idx = appendString("malformed byte(s): 0x", 0)
    idx = appendHexByte(b1, idx, hexDigits)
    decodeError(idx)
  }

  @noinline
  private[this] def malformedBytesError(b1: Byte, b2: Byte): Nothing = {
    val ds  = hexDigits
    var idx = appendString("malformed byte(s): 0x", 0)
    idx = appendHexByte(b1, idx, ds)
    idx = appendString(", 0x", idx)
    idx = appendHexByte(b2, idx, ds)
    decodeError(idx)
  }

  @noinline
  private[this] def malformedBytesError(b1: Byte, b2: Byte, b3: Byte): Nothing = {
    val ds  = hexDigits
    var idx = appendString("malformed byte(s): 0x", 0)
    idx = appendHexByte(b1, idx, ds)
    idx = appendString(", 0x", idx)
    idx = appendHexByte(b2, idx, ds)
    idx = appendString(", 0x", idx)
    idx = appendHexByte(b3, idx, ds)
    decodeError(idx)
  }

  @noinline
  private[this] def malformedBytesError(b1: Byte, b2: Byte, b3: Byte, b4: Byte): Nothing = {
    val ds  = hexDigits
    var idx = appendString("malformed byte(s): 0x", 0)
    idx = appendHexByte(b1, idx, ds)
    idx = appendString(", 0x", idx)
    idx = appendHexByte(b2, idx, ds)
    idx = appendString(", 0x", idx)
    idx = appendHexByte(b3, idx, ds)
    idx = appendString(", 0x", idx)
    idx = appendHexByte(b4, idx, ds)
    decodeError(idx)
  }

  @noinline
  private[this] def appendHexByte(b: Byte, i: Int, ds: Array[Char]): Int = {
    ensureCharBufCapacity(i + 2)
    charBuf(i) = ds(b >> 4 & 0xf)
    charBuf(i + 1) = ds(b & 0xf)
    i + 2
  }

  @noinline
  private[this] def growCharBuf(required: Int): Int = {
    var charBufLen     = charBuf.length
    val maxCharBufSize = config.maxCharBufSize
    if (charBufLen == maxCharBufSize) tooLongStringError()
    charBufLen = (-1 >>> Integer.numberOfLeadingZeros(charBufLen | required)) + 1
    if (Integer.compareUnsigned(charBufLen, maxCharBufSize) > 0) charBufLen = maxCharBufSize
    charBuf = java.util.Arrays.copyOf(charBuf, charBufLen)
    charBufLen
  }

  @inline
  private[this] def ensureCharBufCapacity(required: Int): Unit =
    if (charBuf.length < required) growCharBuf(required): Unit

  @tailrec
  private def skipString(p: Int): Int = {
    var buf = this.buf
    var pos = p
    while (pos < tail) {
      val b = buf(pos)
      pos += 1
      if (b == '"') return pos
      if (b == '\\') {
        pos += 1
        if (pos > tail) {
          pos = loadMoreOrError(pos - 2)
          buf = this.buf
        }
      }
    }
    skipString(loadMoreOrError(pos))
  }

  private[this] def skipNumber(p: Int): Int = {
    var pos = p
    var buf = this.buf
    while (
      (pos < tail || {
        pos = loadMore(pos)
        buf = this.buf
        pos < tail
      }) && {
        val b = buf(pos)
        (b >= '0' && b <= '9') || b == '.' || (b | 0x20) == 'e' || b == '-' || b == '+'
      }
    ) pos += 1
    pos
  }

  @tailrec
  private[this] def skipObject(level: Int, pos: Int): Int =
    if (pos < tail) {
      val b = buf(pos)
      if (b == '"') skipObject(level, skipString(pos + 1))
      else
        skipObject(
          if (b == '{') level + 1
          else if (b != '}') level
          else if (level != 0) level - 1
          else return pos + 1,
          pos + 1
        )
    } else skipObject(level, loadMoreOrError(pos))

  @tailrec
  private[this] def skipArray(level: Int, pos: Int): Int =
    if (pos < tail) {
      val b = buf(pos)
      if (b == '"') skipArray(level, skipString(pos + 1))
      else
        skipArray(
          if (b == '[') level + 1
          else if (b != ']') level
          else if (level != 0) level - 1
          else return pos + 1,
          pos + 1
        )
    } else skipArray(level, loadMoreOrError(pos))

  @tailrec
  private[this] def skipFixedBytes(n: Int, pos: Int): Int = {
    val newPos = pos + n
    if (newPos <= tail) newPos
    else skipFixedBytes(n, loadMoreOrError(pos))
  }

  @noinline
  private[this] def loadMoreOrError(pos: Int): Int = {
    if ((bbuf eq null) && (in eq null)) endOfInputError()
    loadMore(pos, throwOnEndOfInput = true)
  }

  @noinline
  private[this] def loadMore(pos: Int): Int =
    if ((bbuf eq null) && (in eq null)) pos
    else loadMore(pos, throwOnEndOfInput = false)

  @noinline
  private[this] def loadMore(pos: Int, throwOnEndOfInput: Boolean): Int = {
    var newPos = pos
    val offset =
      if (markNum == 0) pos
      else marks(0)
    if (offset > 0) {
      newPos -= offset
      val buf       = this.buf
      val remaining = tail - offset
      var idx       = 0
      while (idx < remaining) {
        buf(idx) = buf(idx + offset)
        idx += 1
      }
      idx = 0
      while (idx < markNum) {
        marks(idx) -= offset
        idx += 1
      }
      tail = remaining
      head = newPos
    } else if (buf.length == tail) growBuf()
    var len = buf.length - tail
    if (bbuf ne null) {
      len = Math.min(bbuf.remaining, len)
      bbuf.get(buf, tail, len)
    } else len = Math.max(in.read(buf, tail, len), 0)
    if (throwOnEndOfInput && len == 0) endOfInputError()
    tail += len
    totalRead += len
    newPos
  }

  @noinline
  private[this] def growBuf(): Unit = {
    var bufLen     = buf.length
    val maxBufSize = config.maxBufSize
    if (bufLen == maxBufSize) tooLongInputError()
    bufLen <<= 1
    if (Integer.compareUnsigned(bufLen, maxBufSize) > 0) bufLen = maxBufSize
    buf = java.util.Arrays.copyOf(buf, bufLen)
  }

  @noinline
  private[this] def tooLongInputError(): Nothing = decodeError("too long part of input exceeded 'maxBufSize'")

  @noinline
  private[this] def tooLongStringError(): Nothing = decodeError("too long string exceeded 'maxCharBufSize'")

  @noinline
  private[this] def endOfInputError(): Nothing = decodeError("unexpected end of input")

  @inline
  private[this] def reallocateBufToPreferredSize(): Unit = buf = new Array[Byte](config.preferredBufSize)

  @inline
  private[this] def reallocateCharBufToPreferredSize(): Unit = charBuf = new Array[Char](config.preferredCharBufSize)
}

/**
 * The default math context and limits of the `BigInt` and `BigDecimal` reads of
 * [[JsonReader]].
 */
object JsonReader {
  private final val pow10Doubles: Array[Double] =
    Array(1, 1e+1, 1e+2, 1e+3, 1e+4, 1e+5, 1e+6, 1e+7, 1e+8, 1e+9, 1e+10, 1e+11, 1e+12, 1e+13, 1e+14, 1e+15, 1e+16,
      1e+17, 1e+18, 1e+19, 1e+20, 1e+21, 1e+22)
  private final val pow10Mantissas: Array[Long] = Array(
    -4671960508600951122L, -1228264617323800998L, -7685194413468457480L, -4994806998408183946L, -1631822729582842029L,
    -7937418233630358124L, -5310086773610559751L, -2025922448585811785L, -8183730558007214222L, -5617977179081629873L,
    -2410785455424649437L, -8424269937281487754L, -5918651403174471789L, -2786628235540701832L, -8659171674854020501L,
    -6212278575140137722L, -3153662200497784248L, -8888567902952197011L, -6499023860262858360L, -3512093806901185046L,
    -9112587656954322510L, -6779048552765515233L, -3862124672529506138L, -215969822234494768L, -7052510166537641086L,
    -4203951689744663454L, -643253593753441413L, -7319562523736982739L, -4537767136243840520L, -1060522901877412746L,
    -7580355841314464822L, -4863758783215693124L, -1468012460592228501L, -7835036815511224669L, -5182110000961642932L,
    -1865951482774665761L, -8083748704375247957L, -5492999862041672042L, -2254563809124702148L, -8326631408344020699L,
    -5796603242002637969L, -2634068034075909558L, -8563821548938525330L, -6093090917745768758L, -3004677628754823043L,
    -8795452545612846258L, -6382629663588669919L, -3366601061058449494L, -9021654690802612790L, -6665382345075878084L,
    -3720041912917459700L, -38366372719436721L, -6941508010590729807L, -4065198994811024355L, -469812725086392539L,
    -7211161980820077193L, -4402266457597708587L, -891147053569747830L, -7474495936122174250L, -4731433901725329908L,
    -1302606358729274481L, -7731658001846878407L, -5052886483881210105L, -1704422086424124727L, -7982792831656159810L,
    -5366805021142811859L, -2096820258001126919L, -8228041688891786181L, -5673366092687344822L, -2480021597431793123L,
    -8467542526035952558L, -5972742139117552794L, -2854241655469553088L, -8701430062309552536L, -6265101559459552766L,
    -3219690930897053053L, -8929835859451740015L, -6550608805887287114L, -3576574988931720989L, -9152888395723407474L,
    -6829424476226871438L, -3925094576856201394L, -294682202642863838L, -7101705404292871755L, -4265445736938701790L,
    -720121152745989333L, -7367604748107325189L, -4597819916706768583L, -1135588877456072824L, -7627272076051127371L,
    -4922404076636521310L, -1541319077368263733L, -7880853450996246689L, -5239380795317920458L, -1937539975720012668L,
    -8128491512466089774L, -5548928372155224313L, -2324474446766642487L, -8370325556870233411L, -5851220927660403859L,
    -2702340141148116920L, -8606491615858654931L, -6146428501395930760L, -3071349608317525546L, -8837122532839535322L,
    -6434717147622031249L, -3431710416100151157L, -9062348037703676329L, -6716249028702207507L, -3783625267450371480L,
    -117845565885576446L, -6991182506319567135L, -4127292114472071014L, -547429124662700864L, -7259672230555269896L,
    -4462904269766699466L, -966944318780986428L, -7521869226879198374L, -4790650515171610063L, -1376627125537124675L,
    -7777920981101784778L, -5110715207949843068L, -1776707991509915931L, -8027971522334779313L, -5423278384491086237L,
    -2167411962186469893L, -8272161504007625539L, -5728515861582144020L, -2548958808550292121L, -8510628282985014432L,
    -6026599335303880135L, -2921563150702462265L, -8743505996830120772L, -6317696477610263061L, -3285434578585440922L,
    -8970925639256982432L, -6601971030643840136L, -3640777769877412266L, -9193015133814464522L, -6879582898840692749L,
    -3987792605123478032L, -373054737976959636L, -7150688238876681629L, -4326674280168464132L, -796656831783192261L,
    -7415439547505577019L, -4657613415954583370L, -1210330751515841308L, -7673985747338482674L, -4980796165745715438L,
    -1614309188754756393L, -7926472270612804602L, -5296404319838617848L, -2008819381370884406L, -8173041140997884610L,
    -5604615407819967859L, -2394083241347571919L, -8413831053483314306L, -5905602798426754978L, -2770317479606055818L,
    -8648977452394866743L, -6199535797066195524L, -3137733727905356501L, -8878612607581929669L, -6486579741050024183L,
    -3496538657885142324L, -9102865688819295809L, -6766896092596731857L, -3846934097318526917L, -196981603220770742L,
    -7040642529654063570L, -4189117143640191558L, -624710411122851544L, -7307973034592864071L, -4523280274813692185L,
    -1042414325089727327L, -7569037980822161435L, -4849611457600313890L, -1450328303573004458L, -7823984217374209643L,
    -5168294253290374149L, -1848681798185579782L, -8072955151507069220L, -5479507920956448621L, -2237698882768172872L,
    -8316090829371189901L, -5783427518286599473L, -2617598379430861437L, -8553528014785370254L, -6080224000054324913L,
    -2988593981640518238L, -8785400266166405755L, -6370064314280619289L, -3350894374423386208L, -9011838011655698236L,
    -6653111496142234891L, -3704703351750405709L, -19193171260619233L, -6929524759678968877L, -4050219931171323192L,
    -451088895536766085L, -7199459587351560659L, -4387638465762062920L, -872862063775190746L, -7463067817500576073L,
    -4717148753448332187L, -1284749923383027329L, -7720497729755473937L, -5038936143766954517L, -1686984161281305242L,
    -7971894128441897632L, -5353181642124984136L, -2079791034228842266L, -8217398424034108273L, -5660062011615247437L,
    -2463391496091671392L, -8457148712698376476L, -5959749872445582691L, -2838001322129590460L, -8691279853972075893L,
    -6252413799037706963L, -3203831230369745799L, -8919923546622172981L, -6538218414850328322L, -3561087000135522498L,
    -9143208402725783417L, -6817324484979841368L, -3909969587797413806L, -275775966319379353L, -7089889006590693952L,
    -4250675239810979535L, -701658031336336515L, -7356065297226292178L, -4583395603105477319L, -1117558485454458744L,
    -7616003081050118571L, -4908317832885260310L, -1523711272679187483L, -7869848573065574033L, -5225624697904579637L,
    -1920344853953336643L, -8117744561361917258L, -5535494683275008668L, -2307682335666372931L, -8359830487432564938L,
    -5838102090863318269L, -2685941595151759932L, -8596242524610931813L, -6133617137336276863L, -3055335403242958174L,
    -8827113654667930715L, -6422206049907525490L, -3416071543957018958L, -9052573742614218705L, -6704031159840385477L,
    -3768352931373093942L, -98755145788979524L, -6979250993759194058L, -4112377723771604669L, -528786136287117932L,
    -7248020362820530564L, -4448339435098275301L, -948738275445456222L, -7510490449794491995L, -4776427043815727089L,
    -1358847786342270957L, -7766808894105001205L, -5096825099203863602L, -1759345355577441598L, -8017119874876982855L,
    -5409713825168840664L, -2150456263033662926L, -8261564192037121185L, -5715269221619013577L, -2532400508596379068L,
    -8500279345513818773L, -6013663163464885563L, -2905392935903719049L, -8733399612580906262L, -6305063497298744923L,
    -3269643353196043250L, -8961056123388608887L, -6589634135808373205L, -3625356651333078602L, -9183376934724255983L,
    -6867535149977932074L, -3972732919045027189L, -354230130378896082L, -7138922859127891907L, -4311967555482476980L,
    -778273425925708321L, -7403949918844649557L, -4643251380128424042L, -1192378206733142148L, -7662765406849295699L,
    -4966770740134231719L, -1596777406740401745L, -7915514906853832947L, -5282707615139903279L, -1991698500497491195L,
    -8162340590452013853L, -5591239719637629412L, -2377363631119648861L, -8403381297090862394L, -5892540602936190089L,
    -2753989735242849707L, -8638772612167862923L, -6186779746782440750L, -3121788665050663033L, -8868646943297746252L,
    -6474122660694794911L, -3480967307441105734L, -9093133594791772940L, -6754730975062328271L, -3831727700400522434L,
    -177973607073265139L, -7028762532061872568L, -4174267146649952806L, -606147914885053103L, -7296371474444240046L,
    -4508778324627912153L, -1024286887357502287L, -7557708332239520786L, -4835449396872013078L, -1432625727662628443L,
    -7812920107430224633L, -5154464115860392887L, -1831394126398103205L, -8062150356639896359L, -5466001927372482545L,
    -2220816390788215277L, -8305539271883716405L, -5770238071427257602L, -2601111570856684098L, -8543223759426509417L,
    -6067343680855748868L, -2972493582642298180L, -8775337516792518219L, -6357485877563259869L, -3335171328526686933L,
    -9002011107970261189L, -6640827866535438582L, -3689348814741910324L, -9223372036854775808L, -6917529027641081856L,
    -4035225266123964416L, -432345564227567616L, -7187745005283311616L, -4372995238176751616L, -854558029293551616L,
    -7451627795949551616L, -4702848726509551616L, -1266874889709551616L, -7709325833709551616L, -5024971273709551616L,
    -1669528073709551616L, -7960984073709551616L, -5339544073709551616L, -2062744073709551616L, -8206744073709551616L,
    -5646744073709551616L, -2446744073709551616L, -8446744073709551616L, -5946744073709551616L, -2821744073709551616L,
    -8681119073709551616L, -6239712823709551616L, -3187955011209551616L, -8910000909647051616L, -6525815118631426616L,
    -3545582879861895366L, -9133518327554766460L, -6805211891016070171L, -3894828845342699810L, -256850038250986858L,
    -7078060301547948643L, -4235889358507547899L, -683175679707046970L, -7344513827457986212L, -4568956265895094861L,
    -1099509313941480672L, -7604722348854507276L, -4894216917640746191L, -1506085128623544835L, -7858832233030797378L,
    -5211854272861108819L, -1903131822648998119L, -8106986416796705681L, -5522047002568494197L, -2290872734783229842L,
    -8349324486880600507L, -5824969590173362730L, -2669525969289315508L, -8585982758446904049L, -6120792429631242157L,
    -3039304518611664792L, -8817094351773372351L, -6409681921289327535L, -3400416383184271515L, -9042789267131251553L,
    -6691800565486676537L, -3753064688430957767L, -79644842111309304L, -6967307053960650171L, -4097447799023424810L,
    -510123730351893109L, -7236356359111015049L, -4433759430461380907L, -930513269649338230L, -7499099821171918250L,
    -4762188758037509908L, -1341049929119499481L, -7755685233340769032L, -5082920523248573386L, -1741964635633328828L,
    -8006256924911912374L, -5396135137712502563L, -2133482903713240300L, -8250955842461857044L, -5702008784649933400L,
    -2515824962385028846L, -8489919629131724885L, -6000713517987268202L, -2889205879056697349L, -8723282702051517699L,
    -6292417359137009220L, -3253835680493873621L, -8951176327949752869L, -6577284391509803182L, -3609919470959866074L,
    -9173728696990998152L, -6855474852811359786L, -3957657547586811828L, -335385916056126881L, -7127145225176161157L,
    -4297245513042813542L, -759870872876129024L, -7392448323188662496L, -4628874385558440216L, -1174406963520662366L,
    -7651533379841495835L, -4952730706374481889L, -1579227364540714458L, -7904546130479028392L, -5268996644671397586L,
    -1974559787411859078L, -8151628894773493780L, -5577850100039479321L, -2360626606621961247L, -8392920656779807636L,
    -5879464802547371641L, -2737644984756826647L, -8628557143114098510L, -6174010410465235234L, -3105826994654156138L,
    -8858670899299929442L, -6461652605697523899L, -3465379738694516970L, -9083391364325154962L, -6742553186979055799L,
    -3816505465296431844L, -158945813193151901L, -7016870160886801794L, -4159401682681114339L, -587566084924005019L,
    -7284757830718584993L, -4494261269970843337L, -1006140569036166268L, -7546366883288685774L, -4821272585683469313L,
    -1414904713676948737L, -7801844473689174817L, -5140619573684080617L, -1814088448677712867L, -8051334308064652398L,
    -5452481866653427593L, -2203916314889396588L, -8294976724446954723L, -5757034887131305500L, -2584607590486743971L,
    -8532908771695296838L, -6054449946191733143L, -2956376414312278525L, -8765264286586255934L, -6344894339805432014L,
    -3319431906329402113L, -8992173969096958177L, -6628531442943809817L, -3673978285252374367L, -9213765455923815836L,
    -6905520801477381891L, -4020214983419339459L, -413582710846786420L, -7176018221920323369L, -4358336758973016307L,
    -836234930288882479L, -7440175859071633406L, -4688533805412153853L, -1248981238337804412L, -7698142301602209614L,
    -5010991858575374113L, -1652053804791829737L, -7950062655635975442L, -5325892301117581398L, -2045679357969588844L,
    -8196078626372074883L, -5633412264537705700L, -2430079312244744221L, -8436328597794046994L, -5933724728815170839L,
    -2805469892591575644L, -8670947710510816634L, -6226998619711132888L, -3172062256211528206L, -8900067937773286985L,
    -6513398903789220827L, -3530062611309138130L, -9123818159709293187L, -6793086681209228580L, -3879672333084147821L,
    -237904397927796872L, -7066219276345954901L, -4221088077005055722L, -664674077828931749L, -7332950326284164199L,
    -4554501889427817345L, -1081441343357383777L, -7593429867239446717L, -4880101315621920492L, -1488440626100012711L,
    -7847804418953589800L, -5198069505264599346L, -1885900863153361279L, -8096217067111932656L, -5508585315462527915L,
    -2274045625900771990L, -8338807543829064350L, -5811823411358942533L, -2653093245771290262L, -8575712306248138270L,
    -6107954364382784934L, -3023256937051093263L, -8807064613298015146L, -6397144748195131028L, -3384744916816525881L,
    -9032994600651410532L, -6679557232386875260L, -3737760522056206171L, -60514634142869810L, -6955350673980375487L,
    -4082502324048081455L, -491441886632713915L, -7224680206786528053L, -4419164240055772162L, -912269281642327298L,
    -7487697328667536418L, -4747935642407032618L, -1323233534581402868L, -7744549986754458649L, -5069001465015685407L,
    -1724565812842218855L, -7995382660667468640L, -5382542307406947896L, -2116491865831296966L, -8240336443785642460L,
    -5688734536304665171L, -2499232151953443560L, -8479549122611984081L, -5987750384837592197L, -2873001962619602342L,
    -8713155254278333320L, -6279758049420528746L, -3238011543348273028L, -8941286242233752499L, -6564921784364802720L,
    -3594466212028615495L, -9164070410158966541L, -6843401994271320272L, -3942566474411762436L, -316522074587315140L,
    -7115355324258153819L, -4282508136895304370L, -741449152691742558L, -7380934748073420955L, -4614482416664388289L,
    -1156417002403097458L, -7640289654143017767L, -4938676049251384305L, -1561659043136842477L, -7893565929601608404L,
    -5255271393574622601L, -1957403223540890347L, -8140906042354138323L, -5564446534515285000L, -2343872149716718346L,
    -8382449121214030822L, -5866375383090150624L, -2721283210435300376L, -8618331034163144591L, -6161227774276542835L,
    -3089848699418290639L, -8848684464777513506L, -6449169562544503978L, -3449775934753242068L, -9073638986861858149L,
    -6730362715149934782L, -3801267375510030573L, -139898200960150313L, -7004965403241175802L, -4144520735624081848L,
    -568964901102714406L, -7273132090830278360L, -4479729095110460046L, -987975350460687153L, -7535013621679011327L,
    -4807081008671376254L, -1397165242411832414L, -7790757304148477115L, -5126760611758208489L, -1796764746270372707L,
    -8040506994060064798L, -5438947724147693094L, -2186998636757228463L, -8284403175614349646L, -5743817951090549153L,
    -2568086420435798537L, -8522583040413455942L, -6041542782089432023L, -2940242459184402125L, -8755180564631333184L,
    -6332289687361778576L, -3303676090774835316L, -8982326584375353929L, -6616222212041804507L, -3658591746624867729L,
    -9204148869281624187L, -6893500068174642330L, -4005189066790915008L, -394800315061255856L, -7164279224554366766L,
    -4343663012265570553L, -817892746904575288L, -7428711994456441411L, -4674203974643163860L, -1231068949876566920L,
    -7686947121313936181L, -4996997883215032323L, -1634561335591402499L, -7939129862385708418L, -5312226309554747619L,
    -2028596868516046619L, -8185402070463610993L, -5620066569652125837L
  )
  private final val nibbles: Array[Byte] = Array(
    -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
    -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, -1, -1,
    -1, -1, -1, -1, -1, 10, 11, 12, 13, 14, 15, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
    -1, -1, -1, -1, -1, -1, -1, -1, 10, 11, 12, 13, 14, 15, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
    -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
    -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
    -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
    -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
    -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1
  )
  private final val zoneOffsets: Array[ZoneOffset]          = new Array(145)
  private final val zoneIds: ConcurrentHashMap[Key, ZoneId] = new ConcurrentHashMap(256, 0.5f)
  private final val hexDigits: Array[Char]                  =
    Array('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')

  /**
   * The math context of `readBigDecimal()`, `readKeyAsBigDecimal()` and
   * `readStringAsBigDecimal()`: `MathContext.DECIMAL128`, which rounds to 34
   * significant digits with `HALF_EVEN`.
   */
  final val bigDecimalMathContext: MathContext = MathContext.DECIMAL128

  /**
   * The digit limit of `readBigDecimal()` and the other `BigDecimal` reads
   * without a `digitsLimit` parameter: a number with this many digits (308) or
   * more, counting the integer and fraction digits, is rejected.
   */
  final val bigDecimalDigitsLimit: Int = 308

  /**
   * The scale limit of `readBigDecimal()` and the other `BigDecimal` reads
   * without a `scaleLimit` parameter: a result whose scale is 6178 or more in
   * absolute value is rejected.
   */
  final val bigDecimalScaleLimit: Int = 6178

  /**
   * The digit limit of `readBigInt()` and the other `BigInt` reads without a
   * `digitsLimit` parameter: a number with this many digits (308) or more is
   * rejected, so at most 307 digits are read.
   */
  final val bigIntDigitsLimit: Int = 308
}

/**
 * A slice of the input holding a zone ID, with its hash, used to look up parsed
 * zone IDs in a cache.
 */
private class Key {
  private[this] var hash: Int       = 0
  private[this] var bs: Array[Byte] = null
  private[this] var from: Int       = 0
  private[this] var to: Int         = 0

  /**
   * Points this key at the bytes from `from` until `to` of `bs`, with their
   * precomputed hash.
   */
  @inline
  def set(hash: Int, bs: Array[Byte], from: Int, to: Int): Unit = {
    this.hash = hash
    this.bs = bs
    this.from = from
    this.to = to
  }

  /** Returns a key over a copy of its bytes, safe to keep in the cache. */
  def copy: Key = {
    val len = to - from
    val bs1 = new Array[Byte](len)
    System.arraycopy(bs, from, bs1, 0, len)
    val k = new Key
    k.set(hash, bs1, 0, len)
    k
  }

  @inline
  override def hashCode: Int = hash

  override def equals(obj: Any): Boolean = {
    val k    = obj.asInstanceOf[Key]
    val off  = from
    val koff = k.fromIndex
    val len  = to - off
    if (k.toIndex - koff != len) return false
    val bs  = this.bs
    val kbs = k.bytes
    var i   = 0
    while (i < len && kbs(koff + i) == bs(off + i)) i += 1
    i == len
  }

  @inline
  override def toString: String = new String(bs, 0, from, to - from): @nowarn

  @inline
  private def bytes: Array[Byte] = bs

  @inline
  private def fromIndex: Int = from

  @inline
  private def toIndex: Int = to
}
