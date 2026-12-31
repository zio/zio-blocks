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

import org.apache.avro.io.{BinaryDecoder, BinaryEncoder, DecoderFactory, DirectBinaryEncoder}
import org.apache.avro.{Schema => AvroSchema}
import zio.blocks.bytes.{ByteSink, ByteSource}
import zio.blocks.chunk.Chunk
import zio.blocks.schema.SchemaError.ExpectationMismatch
import zio.blocks.schema.{DynamicOptic, SchemaError}
import zio.blocks.schema.codec.Codec
import java.io.OutputStream
import java.math.{BigInteger, MathContext}
import java.nio.ByteBuffer
import java.time._
import java.util.{Currency, UUID}
import scala.util.control.NonFatal

/**
 * Encodes values of type `A` as Avro binary data and decodes them back, in the
 * layout that its Avro schema, [[avroSchema]], describes. Get one with
 * `Schema#derive(AvroFormat)`. Use it to write records for Kafka topics, data
 * files or other Avro readers, and print [[avroSchema]] to give those readers
 * the matching `.avsc` schema.
 *
 * The bytes carry no field names, type name or schema, so the reader needs the
 * writer's schema. Decoding returns `Left` with a `SchemaError` whose message
 * ends with the path of the part that failed, as in
 * `Unexpected end of input at: .celsius`. Whole-message decoding from an
 * `Array[Byte]`, a range or a `ByteBuffer` requires the input to hold exactly
 * one value and rejects trailing bytes; `decode(InputStream)` is the streaming
 * path that reads one value and leaves any following bytes in the stream.
 * Because the bytes carry no type information, bytes written for one type can
 * also decode without an error as a different type whose fields have a similar
 * layout; this is a limitation of Avro binary, which the codec cannot detect.
 *
 * {{{
 * import zio.blocks.schema._
 *
 * case class SensorReading(sensorId: String, celsius: Double, takenAt: Long)
 * object SensorReading {
 *   implicit val schema: Schema[SensorReading] = Schema.derived
 * }
 *
 * val codec: AvroCodec[SensorReading] = SensorReading.schema.derive(AvroFormat)
 * val bytes   = codec.encode(SensorReading("t-01", 21.5, 1762329600L)) // 18 bytes
 * val decoded = codec.decode(bytes) // Right(SensorReading(t-01,21.5,1762329600))
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/schema/built-in-codecs/avro/ Avro Codec Module]]
 *
 * @tparam A
 *   The type of values this codec encodes and decodes.
 */
abstract class AvroCodec[A] extends Codec[A] {

  /**
   * The Avro schema that this codec writes and reads. Its `toString` gives the
   * schema as JSON, the `.avsc` form that other Avro libraries parse.
   *
   * {{{
   * import zio.blocks.schema._
   *
   * val json = Schema[Map[String, Double]].derive(AvroFormat).avroSchema.toString
   * // {"type":"map","values":"double"}
   * }}}
   */
  def avroSchema: AvroSchema

  /**
   * Reads one value from `decoder`, and throws when the input is malformed;
   * `decode` turns the exception into a `Left`. Implement it, together with
   * [[encodeValue]] and [[avroSchema]], to write a codec by hand, and call
   * `error(expectation)` to reject a value:
   *
   * {{{
   * import org.apache.avro.io.{BinaryDecoder, BinaryEncoder}
   *
   * val batteryLevel: AvroCodec[Int] = new AvroCodec[Int] {
   *   val avroSchema: org.apache.avro.Schema = AvroCodec.intCodec.avroSchema
   *
   *   def decodeValue(decoder: BinaryDecoder): Int = {
   *     val level = decoder.readInt()
   *     if (level >= 0 && level <= 100) level else error("Expected a level from 0 to 100")
   *   }
   *
   *   def encodeValue(value: Int, encoder: BinaryEncoder): Unit = encoder.writeInt(value)
   * }
   *
   * val rejected = batteryLevel.decode(AvroCodec.intCodec.encode(140)).left.map(_.getMessage)
   * // Left(Expected a level from 0 to 100 at: .)
   * }}}
   */
  def decodeValue(decoder: BinaryDecoder): A

  /**
   * Writes `value` to `encoder` in the layout that [[avroSchema]] describes.
   */
  def encodeValue(value: A, encoder: BinaryEncoder): Unit

  /**
   * Throws a decode error with the message `expectation`. `decode` returns it
   * as a `Left` whose message is `expectation`, then ` at: ` and the path of
   * the failing part, such as `Expected Byte at: .`.
   */
  def error(expectation: String): Nothing = throw new AvroCodecError(Nil, expectation)

  /**
   * Rethrows `error` as a decode error with `span` added to the front of its
   * path. Derived codecs call it when the codec of a field, element, map entry
   * or case fails, so the final message names where decoding stopped. Another
   * exception becomes a decode error with that exception's message, or
   * `Unexpected end of input` for a `java.io.EOFException`.
   */
  def error(span: DynamicOptic.Node, error: Throwable): Nothing = error match {
    case e: AvroCodecError =>
      e.spans = new ::(span, e.spans)
      throw e
    case _ =>
      throw new AvroCodecError(new ::(span, Nil), getMessage(error))
  }

  /**
   * Rethrows `error` as a decode error with `span1` and then `span2` added to
   * the front of its path, as `error(span, error)` does for one node.
   */
  def error(span1: DynamicOptic.Node, span2: DynamicOptic.Node, error: Throwable): Nothing = error match {
    case e: AvroCodecError =>
      e.spans = new ::(span1, new ::(span2, e.spans))
      throw e
    case _ =>
      throw new AvroCodecError(new ::(span1, new ::(span2, Nil)), getMessage(error))
  }

  /**
   * Decodes one value from the bytes between the buffer's position and limit. A
   * buffer with an accessible backing array (`hasArray`) is read in place and
   * its position does not move; any other buffer, such as a direct or read-only
   * one, is copied first, which moves its position to its limit. The buffer's
   * remaining bytes must hold exactly one value: trailing bytes fail with
   * `Trailing bytes after the Avro value`.
   */
  def decode(input: ByteBuffer): Either[SchemaError, A] = {
    var pos             = input.position
    val len             = input.limit - pos
    var bs: Array[Byte] = null
    if (input.hasArray) {
      bs = input.array()
      pos += input.arrayOffset()
    } else {
      pos = 0
      bs = new Array[Byte](len)
      input.get(bs)
    }
    decode(bs, pos, pos + len)
  }

  /**
   * Writes `value` at the buffer's position and moves the position past it.
   * Throws `java.nio.BufferOverflowException` when the buffer has too little
   * room; the parts of the value written before the one that did not fit stay
   * in the buffer, so a string's length can be written without its bytes.
   */
  def encode(value: A, output: ByteBuffer): Unit = encode(
    value,
    new OutputStream {
      override def write(b: Int): Unit = output.put(b.toByte)

      override def write(bs: Array[Byte], off: Int, len: Int): Unit = output.put(bs, off, len)
    }
  )

  /**
   * Decodes one value from `input`. Returns `Left` when the bytes run out, with
   * the message `Unexpected end of input` and the path, when they hold a value
   * that the type does not accept, or when bytes remain after the value, with
   * `Trailing bytes after the Avro value`. Use `decode(InputStream)` to read
   * several concatenated values.
   *
   * {{{
   * import zio.blocks.schema._
   *
   * case class WindSample(stationId: String, speed: Double)
   * object WindSample {
   *   implicit val schema: Schema[WindSample] = Schema.derived
   * }
   *
   * val codec     = WindSample.schema.derive(AvroFormat)
   * val bytes     = codec.encode(WindSample("w-7", 12.5))
   * val decoded   = codec.decode(bytes) // Right(WindSample(w-7,12.5))
   * val truncated = codec.decode(bytes.take(4)).left.map(_.getMessage)
   * // Left(Unexpected end of input at: .speed)
   * }}}
   */
  def decode(input: Array[Byte]): Either[SchemaError, A] = decode(input, 0, input.length)

  /**
   * Decodes one value from the bytes of `input` between `from` (inclusive) and
   * `to` (exclusive), ignoring bytes outside the range. The slice must contain
   * exactly one value; trailing bytes inside the slice fail with
   * `Trailing bytes after the Avro value`.
   */
  protected override def decodeSlice(input: Array[Byte], from: Int, to: Int): Either[SchemaError, A] =
    try {
      val decoder = DecoderFactory.get().binaryDecoder(input, from, to - from, null)
      val value   = decodeValue(decoder)
      if (decoder.isEnd()) new Right(value)
      else new Left(trailingBytesError)
    } catch {
      case error if NonFatal(error) => new Left(toError(error))
      case _: StackOverflowError    => new Left(recursionError)
    }

  /**
   * Encodes `value` into a new byte array.
   *
   * {{{
   * import zio.blocks.schema._
   *
   * val bytes = Schema[List[Int]].derive(AvroFormat).encode(List(1, 2, 3))
   * // Array(6, 2, 4, 6, 0): a block of 3 items as zig-zag ints, then 0 to end the array
   * }}}
   */
  def encode(value: A): Array[Byte] = {
    val output = OutputBufferPool.borrow()
    try {
      encode(value, output)
      output.toByteArray
    } finally OutputBufferPool.release(output)
  }

  /**
   * Writes the Avro encoding to `sink` without first allocating a result array.
   * If encoding fails after bytes have been committed to the sink (because the
   * sink grew, rotated, or flushed earlier bytes), those committed positions
   * stay in the sink and the sink position is never moved back, so the sink may
   * hold a partial Avro value. Callers that need all-or-nothing encoding must
   * discard or restore the sink's contents themselves.
   */
  override def encodeTo(value: A, sink: ByteSink): Unit = {
    val out = new SinkOutputStream(sink)
    encodeValue(value, new DirectBinaryEncoder(out) {})
    out.commit()
  }

  /**
   * Decodes one value from the current region of `source`, or from the source's
   * stream adapter when it spans multiple regions. A single-region source is
   * decoded in place and its position is not advanced. A multi-region source is
   * read through `source.asInputStream`, which advances the source as bytes are
   * consumed. In both cases the remaining input must hold exactly one value:
   * trailing bytes fail with `Trailing bytes after the Avro value`. When a
   * multi-region source has trailing bytes, checking for them may advance the
   * source into the first non-empty trailing region before returning the error.
   * To read several concatenated values from one source, use
   * `decode(InputStream)`.
   */
  override def decodeFrom(source: ByteSource): Either[SchemaError, A] =
    if (source.isLast) decode(source.unsafeArray, source.position, source.limit)
    else
      decode(source.asInputStream).flatMap { value =>
        if (hasRemaining(source)) new Left(trailingBytesError) else new Right(value)
      }

  /**
   * Reads one value from `input` and leaves the stream after its last byte, so
   * values written one after another come back one per call. This is the
   * streaming path: bytes after the value remain unread in `input` and are not
   * an error. Returns `Left` with the message `Unexpected end of input` and the
   * path when the stream ends first. It does not close the stream.
   *
   * {{{
   * import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
   * import zio.blocks.schema._
   *
   * case class HumiditySample(sensorId: String, percent: Int)
   * object HumiditySample {
   *   implicit val schema: Schema[HumiditySample] = Schema.derived
   * }
   *
   * val codec = HumiditySample.schema.derive(AvroFormat)
   * val out   = new ByteArrayOutputStream()
   * codec.encode(HumiditySample("h-1", 48), out)
   * codec.encode(HumiditySample("h-2", 61), out)
   *
   * val in     = new ByteArrayInputStream(out.toByteArray)
   * val first  = codec.decode(in) // Right(HumiditySample(h-1,48))
   * val second = codec.decode(in) // Right(HumiditySample(h-2,61))
   * val third  = codec.decode(in).left.map(_.getMessage)
   * // Left(Unexpected end of input at: .sensorId)
   * }}}
   */
  def decode(input: java.io.InputStream): Either[SchemaError, A] =
    try new Right(decodeValue(DecoderFactory.get().directBinaryDecoder(input, null)))
    catch {
      case error if NonFatal(error) => new Left(toError(error))
      case _: StackOverflowError    => new Left(recursionError)
    }

  /**
   * Writes `value` to `output` with no buffering of its own. It neither flushes
   * nor closes the stream.
   */
  def encode(value: A, output: java.io.OutputStream): Unit = encodeValue(value, new DirectBinaryEncoder(output) {})

  private def recursionError: SchemaError = new SchemaError(
    new ::(ExpectationMismatch(DynamicOptic.root, "Maximum recursion depth exceeded"): SchemaError.Single, Nil)
  )

  private def trailingBytesError: SchemaError =
    SchemaError.expectationMismatch(Nil, "Trailing bytes after the Avro value")

  private def hasRemaining(source: ByteSource): Boolean =
    if (source.position < source.limit) true
    else !source.isLast && source.advance()

  private def toError(error: Throwable): SchemaError = new SchemaError(
    new ::(
      error match {
        case e: AvroCodecError =>
          var list  = e.spans
          val array = new Array[DynamicOptic.Node](list.size)
          var idx   = 0
          while (list ne Nil) {
            array(idx) = list.head
            idx += 1
            list = list.tail
          }
          new ExpectationMismatch(new DynamicOptic(Chunk.fromArray(array)), e.getMessage)
        case _ => new ExpectationMismatch(DynamicOptic.root, getMessage(error))
      },
      Nil
    )
  )

  private def getMessage(error: Throwable): String = error match {
    case _: java.io.EOFException => "Unexpected end of input"
    case _                       =>
      var msg = error.getMessage
      if (msg eq null) msg = s"${error.getClass.getName}: (no message)"
      msg
  }
}

/**
 * The built-in codecs for the primitive types, which [[AvroCodecDeriver]] uses
 * for primitive fields and values: `Schema[Int].derive(AvroFormat)` returns
 * [[intCodec]] itself. Each one names the Avro type that it writes. The
 * `java.time` records and the `fixed` types for `UUID` and `Currency` are not
 * the Avro logical types (`date`, `timestamp-millis`, `uuid` and the others).
 */
object AvroCodec {

  /**
   * The largest number of entries, 2147483639 (`Int.MaxValue - 8`), that a
   * derived sequence or map codec decodes. Larger input returns `Left` with
   * `Expected collection size not greater than 2147483639, got <n>`, or
   * `Expected map size ...` for a map.
   */
  val maxCollectionSize: Int = Integer.MAX_VALUE - 8

  /**
   * The largest number of zero-byte elements, 1048576, that derived sequence
   * and map codecs decode in one value. An element or map entry takes zero
   * bytes when its Avro type is `null`, a record whose fields all take zero
   * bytes, such as `Unit` or a case class without fields, or a `fixed` of size 0.
   * Because such elements take no input, a few bytes could otherwise declare
   * billions of them. The limit counts them across all blocks and all nested
   * collections of the value; going over it returns `Left` with
   * `Expected zero-byte collection elements not greater than 1048576, got <n>`,
   * or `Expected zero-byte map elements ...` for a map. Encoding is not
   * limited.
   */
  val maxZeroSizeElements: Int = 1 << 20

  /**
   * Reads one Avro collection or map block count. A non-negative count is
   * returned as is; a negative count is followed by the block's byte size (a
   * long), which is consumed and validated, and the count is normalized to a
   * positive value. `Long.MinValue` cannot be negated and is rejected.
   */
  private[avro] def readBlockCount(decoder: BinaryDecoder): Long = {
    val raw = decoder.readLong()
    if (raw == Long.MinValue) throw new AvroCodecError(Nil, "Invalid collection block count: " + raw)
    if (raw < 0) {
      val blockBytes = decoder.readLong()
      if (blockBytes < 0) throw new AvroCodecError(Nil, "Invalid collection block byte size: " + blockBytes)
      -raw
    } else raw
  }

  private[avro] def checkCollectionSize(count: Long, size: Long, kind: String): Unit =
    if (size > maxCollectionSize.toLong - count) {
      val got = if (size > Long.MaxValue - count) Long.MaxValue else count + size
      throw new AvroCodecError(
        Nil,
        s"Expected $kind size not greater than $maxCollectionSize, got $got"
      )
    }

  /**
   * The maximum number of nested records, variants, sequences, maps and dynamic
   * values that decoding enters. The next level fails with
   * `Maximum recursion depth exceeded`.
   */
  val maxNestingDepth: Int = 512

  private final class DecodeState {
    var depth: Int            = 0
    var zeroSizeElements: Int = 0
  }

  private val decodeState = new ThreadLocal[DecodeState] {
    override def initialValue(): DecodeState = new DecodeState
  }

  private[avro] def nested[A](body: => A): A = {
    val state = decodeState.get
    val depth = state.depth
    if (depth >= maxNestingDepth) throw new AvroCodecError(Nil, "Maximum recursion depth exceeded")
    if (depth == 0) state.zeroSizeElements = 0
    state.depth = depth + 1
    try body
    finally state.depth = depth
  }

  /**
   * Counts a block of `size` zero-byte elements against
   * [[maxZeroSizeElements]], before any of them is decoded. It must be called
   * inside `nested`, whose outermost call starts a new count.
   */
  private[avro] def checkZeroSizeElements(size: Long, kind: String): Unit = {
    val state = decodeState.get
    val count = state.zeroSizeElements
    if (size > maxZeroSizeElements - count) {
      throw new AvroCodecError(
        Nil,
        s"Expected zero-byte $kind elements not greater than $maxZeroSizeElements, got ${count + size}"
      )
    }
    state.zeroSizeElements = count + size.toInt
  }

  /** Whether every value that `schema` describes is encoded in zero bytes. */
  private[avro] def isZeroSize(schema: AvroSchema): Boolean = {
    val visited = new java.util.IdentityHashMap[AvroSchema, AvroSchema]

    def loop(schema: AvroSchema): Boolean = schema.getType match {
      case AvroSchema.Type.NULL   => true
      case AvroSchema.Type.FIXED  => schema.getFixedSize == 0
      case AvroSchema.Type.RECORD =>
        (visited.put(schema, schema) eq null) && {
          val it  = schema.getFields.iterator()
          var res = true
          while (res && it.hasNext) res = loop(it.next().schema())
          visited.remove(schema)
          res
        }
      case _ => false
    }

    loop(schema)
  }

  /** Writes `Unit` as Avro `null`, which takes no bytes. */
  val unitCodec: AvroCodec[Unit] = new AvroCodec[Unit] {
    val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.NULL)

    def decodeValue(decoder: BinaryDecoder): Unit = ()

    def encodeValue(value: Unit, encoder: BinaryEncoder): Unit = ()
  }

  /** Writes a `Boolean` as Avro `boolean`, one byte. */
  val booleanCodec: AvroCodec[Boolean] = new AvroCodec[Boolean] {
    val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.BOOLEAN)

    def decodeValue(decoder: BinaryDecoder): Boolean = decoder.readBoolean()

    def encodeValue(value: Boolean, encoder: BinaryEncoder): Unit = encoder.writeBoolean(value)
  }

  /**
   * Writes a `Byte` as Avro `int`. Decoding an `int` outside the `Byte` range
   * fails with `Expected Byte`.
   */
  val byteCodec: AvroCodec[Byte] = new AvroCodec[Byte] {
    val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.INT)

    def decodeValue(decoder: BinaryDecoder): Byte = {
      val x = decoder.readInt()
      if (x >= Byte.MinValue && x <= Byte.MaxValue) x.toByte
      else error("Expected Byte")
    }

    def encodeValue(value: Byte, encoder: BinaryEncoder): Unit = encoder.writeInt(value)
  }

  /**
   * Writes a `Short` as Avro `int`. Decoding an `int` outside the `Short` range
   * fails with `Expected Short`.
   */
  val shortCodec: AvroCodec[Short] = new AvroCodec[Short] {
    val avroSchema: AvroSchema = byteCodec.avroSchema

    def decodeValue(decoder: BinaryDecoder): Short = {
      val x = decoder.readInt()
      if (x >= Short.MinValue && x <= Short.MaxValue) x.toShort
      else error("Expected Short")
    }

    def encodeValue(value: Short, encoder: BinaryEncoder): Unit = encoder.writeInt(value)
  }

  /**
   * Writes an `Int` as Avro `int`, a zig-zag variable-length number of one to
   * five bytes.
   */
  val intCodec: AvroCodec[Int] = new AvroCodec[Int] {
    val avroSchema: AvroSchema = shortCodec.avroSchema

    def decodeValue(decoder: BinaryDecoder): Int = decoder.readInt()

    def encodeValue(value: Int, encoder: BinaryEncoder): Unit = encoder.writeInt(value)
  }

  /**
   * Writes a `Long` as Avro `long`, a zig-zag variable-length number of one to
   * ten bytes.
   */
  val longCodec: AvroCodec[Long] = new AvroCodec[Long] {
    val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.LONG)

    def decodeValue(decoder: BinaryDecoder): Long = decoder.readLong()

    def encodeValue(value: Long, encoder: BinaryEncoder): Unit = encoder.writeLong(value)
  }

  /** Writes a `Float` as Avro `float`, four bytes. */
  val floatCodec: AvroCodec[Float] = new AvroCodec[Float] {
    val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.FLOAT)

    def decodeValue(decoder: BinaryDecoder): Float = decoder.readFloat()

    def encodeValue(value: Float, encoder: BinaryEncoder): Unit = encoder.writeFloat(value)
  }

  /** Writes a `Double` as Avro `double`, eight bytes. */
  val doubleCodec: AvroCodec[Double] = new AvroCodec[Double] {
    val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.DOUBLE)

    def decodeValue(decoder: BinaryDecoder): Double = decoder.readDouble()

    def encodeValue(value: Double, encoder: BinaryEncoder): Unit = encoder.writeDouble(value)
  }

  /**
   * Writes a `Char` as Avro `int`, its UTF-16 code unit, not as a one-letter
   * string. Decoding an `int` outside the `Char` range fails with
   * `Expected Char`.
   */
  val charCodec: AvroCodec[Char] = new AvroCodec[Char] {
    val avroSchema: AvroSchema = intCodec.avroSchema

    def decodeValue(decoder: BinaryDecoder): Char = {
      val x = decoder.readInt()
      if (x >= Char.MinValue && x <= Char.MaxValue) x.toChar
      else error("Expected Char")
    }

    def encodeValue(value: Char, encoder: BinaryEncoder): Unit = encoder.writeInt(value)
  }

  /**
   * Writes a `String` as Avro `string`: its UTF-8 length, then the UTF-8 bytes.
   */
  val stringCodec: AvroCodec[String] = new AvroCodec[String] {
    val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.STRING)

    def decodeValue(decoder: BinaryDecoder): String = decoder.readString()

    def encodeValue(value: String, encoder: BinaryEncoder): Unit = encoder.writeString(value)
  }

  /**
   * Writes a `BigInt` as Avro `bytes`, its two's-complement big-endian bytes.
   */
  val bigIntCodec: AvroCodec[BigInt] = new AvroCodec[BigInt] {
    val avroSchema: AvroSchema = AvroSchema.create(AvroSchema.Type.BYTES)

    def decodeValue(decoder: BinaryDecoder): BigInt = BigInt(decoder.readBytes(null).array())

    def encodeValue(value: BigInt, encoder: BinaryEncoder): Unit = encoder.writeBytes(value.toByteArray)
  }

  /**
   * Writes a `BigDecimal` as the Avro record `scala.BigDecimal`: `mantissa`
   * (`bytes`, the unscaled value), `scale`, `precision` and `roundingMode`
   * (each `int`; the last two come from its `MathContext`). It is not the Avro
   * `decimal` logical type.
   */
  val bigDecimalCodec: AvroCodec[BigDecimal] = new AvroCodec[BigDecimal] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](4)
      fields.add(new AvroSchema.Field("mantissa", bigIntCodec.avroSchema))
      fields.add(new AvroSchema.Field("scale", intAvroSchema))
      fields.add(new AvroSchema.Field("precision", intAvroSchema))
      fields.add(new AvroSchema.Field("roundingMode", intAvroSchema))
      createAvroRecord("scala", "BigDecimal", fields)
    }

    def decodeValue(decoder: BinaryDecoder): BigDecimal = {
      val mantissa     = decoder.readBytes(null).array()
      val scale        = decoder.readInt()
      val precision    = decoder.readInt()
      val roundingMode = java.math.RoundingMode.valueOf(decoder.readInt())
      val mc           = new MathContext(precision, roundingMode)
      new BigDecimal(new java.math.BigDecimal(new BigInteger(mantissa), scale), mc)
    }

    def encodeValue(value: BigDecimal, encoder: BinaryEncoder): Unit = {
      val bd = value.underlying
      val mc = value.mc
      encoder.writeBytes(ByteBuffer.wrap(bd.unscaledValue.toByteArray))
      encoder.writeInt(bd.scale)
      encoder.writeInt(mc.getPrecision)
      encoder.writeInt(mc.getRoundingMode.ordinal)
    }
  }

  /** Writes a `DayOfWeek` as Avro `int`, from 1 (Monday) to 7 (Sunday). */
  val dayOfWeekCodec: AvroCodec[DayOfWeek] = new AvroCodec[DayOfWeek] {
    val avroSchema: AvroSchema = intCodec.avroSchema

    def decodeValue(decoder: BinaryDecoder): DayOfWeek = DayOfWeek.of(decoder.readInt())

    def encodeValue(value: DayOfWeek, encoder: BinaryEncoder): Unit = encoder.writeInt(value.getValue)
  }

  /**
   * Writes a `Duration` as the Avro record `java.time.Duration`, with `seconds`
   * (`long`) and `nano` (`int`).
   */
  val durationCodec: AvroCodec[Duration] = new AvroCodec[Duration] {
    val avroSchema: AvroSchema = {
      val fields = new java.util.ArrayList[AvroSchema.Field](2)
      fields.add(new AvroSchema.Field("seconds", longCodec.avroSchema))
      fields.add(new AvroSchema.Field("nano", intCodec.avroSchema))
      createAvroRecord("java.time", "Duration", fields)
    }

    def decodeValue(decoder: BinaryDecoder): Duration = Duration.ofSeconds(decoder.readLong(), decoder.readInt())

    def encodeValue(value: Duration, encoder: BinaryEncoder): Unit = {
      encoder.writeLong(value.getSeconds)
      encoder.writeInt(value.getNano)
    }
  }

  /**
   * Writes an `Instant` as the Avro record `java.time.Instant`, with
   * `epochSecond` (`long`) and `nano` (`int`).
   */
  val instantCodec: AvroCodec[Instant] = new AvroCodec[Instant] {
    val avroSchema: AvroSchema = {
      val fields = new java.util.ArrayList[AvroSchema.Field](2)
      fields.add(new AvroSchema.Field("epochSecond", longCodec.avroSchema))
      fields.add(new AvroSchema.Field("nano", intCodec.avroSchema))
      createAvroRecord("java.time", "Instant", fields)
    }

    def decodeValue(decoder: BinaryDecoder): Instant = Instant.ofEpochSecond(decoder.readLong(), decoder.readInt())

    def encodeValue(value: Instant, encoder: BinaryEncoder): Unit = {
      encoder.writeLong(value.getEpochSecond)
      encoder.writeInt(value.getNano)
    }
  }

  /**
   * Writes a `LocalDate` as the Avro record `java.time.LocalDate`, with the
   * `int` fields `year`, `month` and `day`.
   */
  val localDateCodec: AvroCodec[LocalDate] = new AvroCodec[LocalDate] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](3)
      fields.add(new AvroSchema.Field("year", intAvroSchema))
      fields.add(new AvroSchema.Field("month", intAvroSchema))
      fields.add(new AvroSchema.Field("day", intAvroSchema))
      createAvroRecord("java.time", "LocalDate", fields)
    }

    def decodeValue(decoder: BinaryDecoder): LocalDate =
      LocalDate.of(decoder.readInt(), decoder.readInt(), decoder.readInt())

    def encodeValue(value: LocalDate, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getYear)
      encoder.writeInt(value.getMonthValue)
      encoder.writeInt(value.getDayOfMonth)
    }
  }

  /**
   * Writes a `LocalDateTime` as the Avro record `java.time.LocalDateTime`, with
   * the `int` fields `year`, `month`, `day`, `hour`, `minute`, `second` and
   * `nano`.
   */
  val localDateTimeCodec: AvroCodec[LocalDateTime] = new AvroCodec[LocalDateTime] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](7)
      fields.add(new AvroSchema.Field("year", intAvroSchema))
      fields.add(new AvroSchema.Field("month", intAvroSchema))
      fields.add(new AvroSchema.Field("day", intAvroSchema))
      fields.add(new AvroSchema.Field("hour", intAvroSchema))
      fields.add(new AvroSchema.Field("minute", intAvroSchema))
      fields.add(new AvroSchema.Field("second", intAvroSchema))
      fields.add(new AvroSchema.Field("nano", intAvroSchema))
      createAvroRecord("java.time", "LocalDateTime", fields)
    }

    def decodeValue(decoder: BinaryDecoder): LocalDateTime =
      LocalDateTime
        .of(
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt()
        )

    def encodeValue(value: LocalDateTime, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getYear)
      encoder.writeInt(value.getMonthValue)
      encoder.writeInt(value.getDayOfMonth)
      encoder.writeInt(value.getHour)
      encoder.writeInt(value.getMinute)
      encoder.writeInt(value.getSecond)
      encoder.writeInt(value.getNano)
    }
  }

  /**
   * Writes a `LocalTime` as the Avro record `java.time.LocalTime`, with the
   * `int` fields `hour`, `minute`, `second` and `nano`.
   */
  val localTimeCodec: AvroCodec[LocalTime] = new AvroCodec[LocalTime] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](4)
      fields.add(new AvroSchema.Field("hour", intAvroSchema))
      fields.add(new AvroSchema.Field("minute", intAvroSchema))
      fields.add(new AvroSchema.Field("second", intAvroSchema))
      fields.add(new AvroSchema.Field("nano", intAvroSchema))
      createAvroRecord("java.time", "LocalTime", fields)
    }

    def decodeValue(decoder: BinaryDecoder): LocalTime =
      LocalTime.of(decoder.readInt(), decoder.readInt(), decoder.readInt(), decoder.readInt())

    def encodeValue(value: LocalTime, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getHour)
      encoder.writeInt(value.getMinute)
      encoder.writeInt(value.getSecond)
      encoder.writeInt(value.getNano)
    }
  }

  /** Writes a `Month` as Avro `int`, from 1 (January) to 12 (December). */
  val monthCodec: AvroCodec[Month] = new AvroCodec[Month] {
    val avroSchema: AvroSchema = intCodec.avroSchema

    def decodeValue(decoder: BinaryDecoder): Month = Month.of(decoder.readInt())

    def encodeValue(value: Month, encoder: BinaryEncoder): Unit = encoder.writeInt(value.getValue)
  }

  /**
   * Writes a `MonthDay` as the Avro record `java.time.MonthDay`, with the `int`
   * fields `month` and `day`.
   */
  val monthDayCodec: AvroCodec[MonthDay] = new AvroCodec[MonthDay] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](2)
      fields.add(new AvroSchema.Field("month", intAvroSchema))
      fields.add(new AvroSchema.Field("day", intAvroSchema))
      createAvroRecord("java.time", "MonthDay", fields)
    }

    def decodeValue(decoder: BinaryDecoder): MonthDay = MonthDay.of(decoder.readInt(), decoder.readInt())

    def encodeValue(value: MonthDay, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getMonthValue)
      encoder.writeInt(value.getDayOfMonth)
    }
  }

  /**
   * Writes an `OffsetDateTime` as the Avro record `java.time.OffsetDateTime`:
   * the `int` fields of `localDateTimeCodec`, then `offset`, the offset in
   * seconds.
   */
  val offsetDateTimeCodec: AvroCodec[OffsetDateTime] = new AvroCodec[OffsetDateTime] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](8)
      fields.add(new AvroSchema.Field("year", intAvroSchema))
      fields.add(new AvroSchema.Field("month", intAvroSchema))
      fields.add(new AvroSchema.Field("day", intAvroSchema))
      fields.add(new AvroSchema.Field("hour", intAvroSchema))
      fields.add(new AvroSchema.Field("minute", intAvroSchema))
      fields.add(new AvroSchema.Field("second", intAvroSchema))
      fields.add(new AvroSchema.Field("nano", intAvroSchema))
      fields.add(new AvroSchema.Field("offset", intAvroSchema))
      createAvroRecord("java.time", "OffsetDateTime", fields)
    }

    def decodeValue(decoder: BinaryDecoder): OffsetDateTime =
      OffsetDateTime.of(
        decoder.readInt(),
        decoder.readInt(),
        decoder.readInt(),
        decoder.readInt(),
        decoder.readInt(),
        decoder.readInt(),
        decoder.readInt(),
        ZoneOffset.ofTotalSeconds(decoder.readInt())
      )

    def encodeValue(value: OffsetDateTime, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getYear)
      encoder.writeInt(value.getMonthValue)
      encoder.writeInt(value.getDayOfMonth)
      encoder.writeInt(value.getHour)
      encoder.writeInt(value.getMinute)
      encoder.writeInt(value.getSecond)
      encoder.writeInt(value.getNano)
      encoder.writeInt(value.getOffset.getTotalSeconds)
    }
  }

  /**
   * Writes an `OffsetTime` as the Avro record `java.time.OffsetTime`: the `int`
   * fields of `localTimeCodec`, then `offset`, the offset in seconds.
   */
  val offsetTimeCodec: AvroCodec[OffsetTime] = new AvroCodec[OffsetTime] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](5)
      fields.add(new AvroSchema.Field("hour", intAvroSchema))
      fields.add(new AvroSchema.Field("minute", intAvroSchema))
      fields.add(new AvroSchema.Field("second", intAvroSchema))
      fields.add(new AvroSchema.Field("nano", intAvroSchema))
      fields.add(new AvroSchema.Field("offset", intAvroSchema))
      createAvroRecord("java.time", "OffsetTime", fields)
    }

    def decodeValue(decoder: BinaryDecoder): OffsetTime =
      OffsetTime.of(
        decoder.readInt(),
        decoder.readInt(),
        decoder.readInt(),
        decoder.readInt(),
        ZoneOffset.ofTotalSeconds(decoder.readInt())
      )

    def encodeValue(value: OffsetTime, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getHour)
      encoder.writeInt(value.getMinute)
      encoder.writeInt(value.getSecond)
      encoder.writeInt(value.getNano)
      encoder.writeInt(value.getOffset.getTotalSeconds)
    }
  }

  /**
   * Writes a `Period` as the Avro record `java.time.Period`, with the `int`
   * fields `years`, `months` and `days`.
   */
  val periodCodec: AvroCodec[Period] = new AvroCodec[Period] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](3)
      fields.add(new AvroSchema.Field("years", intAvroSchema))
      fields.add(new AvroSchema.Field("months", intAvroSchema))
      fields.add(new AvroSchema.Field("days", intAvroSchema))
      createAvroRecord("java.time", "Period", fields)
    }

    def decodeValue(decoder: BinaryDecoder): Period = Period.of(decoder.readInt(), decoder.readInt(), decoder.readInt())

    def encodeValue(value: Period, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getYears)
      encoder.writeInt(value.getMonths)
      encoder.writeInt(value.getDays)
    }
  }

  /** Writes a `Year` as Avro `int`. */
  val yearCodec: AvroCodec[Year] = new AvroCodec[Year] {
    val avroSchema: AvroSchema = intCodec.avroSchema

    def decodeValue(decoder: BinaryDecoder): Year = Year.of(decoder.readInt())

    def encodeValue(value: Year, encoder: BinaryEncoder): Unit = encoder.writeInt(value.getValue)
  }

  /**
   * Writes a `YearMonth` as the Avro record `java.time.YearMonth`, with the
   * `int` fields `year` and `month`.
   */
  val yearMonthCodec: AvroCodec[YearMonth] = new AvroCodec[YearMonth] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](2)
      fields.add(new AvroSchema.Field("year", intAvroSchema))
      fields.add(new AvroSchema.Field("month", intAvroSchema))
      createAvroRecord("java.time", "YearMonth", fields)
    }

    def decodeValue(decoder: BinaryDecoder): YearMonth = YearMonth.of(decoder.readInt(), decoder.readInt())

    def encodeValue(value: YearMonth, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getYear)
      encoder.writeInt(value.getMonthValue)
    }
  }

  /** Writes a `ZoneId` as Avro `string`, its ID such as `Asia/Tehran`. */
  val zoneIdCodec: AvroCodec[ZoneId] = new AvroCodec[ZoneId] {
    val avroSchema: AvroSchema = stringCodec.avroSchema

    def decodeValue(decoder: BinaryDecoder): ZoneId = ZoneId.of(decoder.readString())

    def encodeValue(value: ZoneId, encoder: BinaryEncoder): Unit = encoder.writeString(value.toString)
  }

  /** Writes a `ZoneOffset` as Avro `int`, the offset in seconds. */
  val zoneOffsetCodec: AvroCodec[ZoneOffset] = new AvroCodec[ZoneOffset] {
    val avroSchema: AvroSchema = intCodec.avroSchema

    def decodeValue(decoder: BinaryDecoder): ZoneOffset = ZoneOffset.ofTotalSeconds(decoder.readInt())

    def encodeValue(value: ZoneOffset, encoder: BinaryEncoder): Unit = encoder.writeInt(value.getTotalSeconds)
  }

  /**
   * Writes a `ZonedDateTime` as the Avro record `java.time.ZonedDateTime`: the
   * `int` fields of `localDateTimeCodec`, `offset` (seconds) and `zone`
   * (`string`, the zone ID).
   */
  val zonedDateTimeCodec: AvroCodec[ZonedDateTime] = new AvroCodec[ZonedDateTime] {
    val avroSchema: AvroSchema = {
      val intAvroSchema = intCodec.avroSchema
      val fields        = new java.util.ArrayList[AvroSchema.Field](9)
      fields.add(new AvroSchema.Field("year", intAvroSchema))
      fields.add(new AvroSchema.Field("month", intAvroSchema))
      fields.add(new AvroSchema.Field("day", intAvroSchema))
      fields.add(new AvroSchema.Field("hour", intAvroSchema))
      fields.add(new AvroSchema.Field("minute", intAvroSchema))
      fields.add(new AvroSchema.Field("second", intAvroSchema))
      fields.add(new AvroSchema.Field("nano", intAvroSchema))
      fields.add(new AvroSchema.Field("offset", intAvroSchema))
      fields.add(new AvroSchema.Field("zone", stringCodec.avroSchema))
      createAvroRecord("java.time", "ZonedDateTime", fields)
    }

    def decodeValue(decoder: BinaryDecoder): ZonedDateTime =
      ZonedDateTime.ofInstant(
        LocalDateTime.of(
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt(),
          decoder.readInt()
        ),
        ZoneOffset.ofTotalSeconds(decoder.readInt()),
        ZoneId.of(decoder.readString())
      )

    def encodeValue(value: ZonedDateTime, encoder: BinaryEncoder): Unit = {
      encoder.writeInt(value.getYear)
      encoder.writeInt(value.getMonthValue)
      encoder.writeInt(value.getDayOfMonth)
      encoder.writeInt(value.getHour)
      encoder.writeInt(value.getMinute)
      encoder.writeInt(value.getSecond)
      encoder.writeInt(value.getNano)
      encoder.writeInt(value.getOffset.getTotalSeconds)
      encoder.writeString(value.getZone.toString)
    }
  }

  /**
   * Writes a `Currency` as the Avro `fixed` type `java.util.Currency` of 3
   * bytes, its ISO 4217 code such as `EUR`.
   */
  val currencyCodec: AvroCodec[Currency] = new AvroCodec[java.util.Currency] {
    val avroSchema: AvroSchema = AvroSchema.createFixed("Currency", null, "java.util", 3)

    def decodeValue(decoder: BinaryDecoder): java.util.Currency = {
      val bs = new Array[Byte](3)
      decoder.readFixed(bs, 0, 3)
      java.util.Currency.getInstance(new String(bs))
    }

    def encodeValue(value: java.util.Currency, encoder: BinaryEncoder): Unit = {
      val s = value.toString
      encoder.writeFixed(Array(s.charAt(0).toByte, s.charAt(1).toByte, s.charAt(2).toByte))
    }
  }

  /**
   * Writes a `UUID` as the Avro `fixed` type `java.util.UUID` of 16 bytes: the
   * most significant 64 bits, then the least significant, both big-endian. It
   * is not the Avro `uuid` logical type, which is a string.
   */
  val uuidCodec: AvroCodec[UUID] = new AvroCodec[java.util.UUID] {
    val avroSchema: AvroSchema = AvroSchema.createFixed("UUID", null, "java.util", 16)

    def decodeValue(decoder: BinaryDecoder): java.util.UUID = {
      val bs = new Array[Byte](16)
      decoder.readFixed(bs)
      val hi =
        (bs(0) & 0xff).toLong << 56 |
          (bs(1) & 0xff).toLong << 48 |
          (bs(2) & 0xff).toLong << 40 |
          (bs(3) & 0xff).toLong << 32 |
          (bs(4) & 0xff).toLong << 24 |
          (bs(5) & 0xff) << 16 |
          (bs(6) & 0xff) << 8 |
          (bs(7) & 0xff)
      val lo =
        (bs(8) & 0xff).toLong << 56 |
          (bs(9) & 0xff).toLong << 48 |
          (bs(10) & 0xff).toLong << 40 |
          (bs(11) & 0xff).toLong << 32 |
          (bs(12) & 0xff).toLong << 24 |
          (bs(13) & 0xff) << 16 |
          (bs(14) & 0xff) << 8 |
          (bs(15) & 0xff)
      new java.util.UUID(hi, lo)
    }

    def encodeValue(value: java.util.UUID, encoder: BinaryEncoder): Unit = {
      val hi = value.getMostSignificantBits
      val lo = value.getLeastSignificantBits
      val bs = Array(
        (hi >> 56).toByte,
        (hi >> 48).toByte,
        (hi >> 40).toByte,
        (hi >> 32).toByte,
        (hi >> 24).toByte,
        (hi >> 16).toByte,
        (hi >> 8).toByte,
        hi.toByte,
        (lo >> 56).toByte,
        (lo >> 48).toByte,
        (lo >> 40).toByte,
        (lo >> 32).toByte,
        (lo >> 24).toByte,
        (lo >> 16).toByte,
        (lo >> 8).toByte,
        lo.toByte
      )
      encoder.writeFixed(bs)
    }
  }

  private def createAvroRecord(
    namespace: String,
    name: String,
    fields: java.util.ArrayList[AvroSchema.Field]
  ): AvroSchema = AvroSchema.createRecord(name, null, namespace, false, fields)
}

/**
 * An output stream adapter that writes directly into a
 * [[zio.blocks.bytes.ByteSink]].
 */
private final class SinkOutputStream(sink: ByteSink) extends OutputStream {
  private[this] var buf = sink.array
  private[this] var pos = sink.position
  private[this] var lim = sink.limit

  private[this] def ensure(n: Int): Unit =
    if (lim - pos < n) {
      sink.commit(pos)
      sink.ensureWritable(n)
      buf = sink.array
      pos = sink.position
      lim = sink.limit
    }

  override def write(b: Int): Unit = {
    ensure(1)
    buf(pos) = b.toByte
    pos += 1
  }

  override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
    if (bytes eq null) throw new NullPointerException("bytes")
    if (offset < 0 || length < 0 || offset > bytes.length - length) {
      throw new IndexOutOfBoundsException("invalid byte range")
    }
    var off = offset
    var rem = length
    while (rem > 0) {
      ensure(1)
      val n = Math.min(rem, lim - pos)
      System.arraycopy(bytes, off, buf, pos, n)
      off += n
      pos += n
      rem -= n
    }
  }

  def commit(): Unit = sink.commit(pos)
}

/** A decode error with the path of the failing part; it has no stack trace. */
private class AvroCodecError(var spans: List[DynamicOptic.Node], message: String)
    extends Throwable(message, null, false, false)

/**
 * An unsynchronized output stream that collects bytes in an array, which
 * `AvroCodec#encode(value)` uses instead of `java.io.ByteArrayOutputStream`.
 * The array starts at 64 bytes and, when full, doubles or grows to the needed
 * length, whichever is larger.
 */
private class ByteArrayOutputStream extends java.io.OutputStream {
  private var buf   = new Array[Byte](64)
  private var count = 0

  override def write(b: Int): Unit = {
    if (count >= buf.length) buf = java.util.Arrays.copyOf(buf, buf.length << 1)
    buf(count) = b.toByte
    count += 1
  }

  override def write(bs: Array[Byte], off: Int, len: Int): Unit = {
    val newLen = count + len
    if (newLen > buf.length) buf = java.util.Arrays.copyOf(buf, Math.max(buf.length << 1, newLen))
    System.arraycopy(bs, off, buf, count, len)
    count = newLen
  }

  def reset(): Unit =
    count = 0

  def capacity: Int = buf.length

  def toByteArray: Array[Byte] = java.util.Arrays.copyOf(buf, count)
}

/**
 * Per-thread pool of [[ByteArrayOutputStream]] instances for
 * `AvroCodec#encode(value)`. A nested encode on the same thread gets a fresh
 * unpooled stream so it cannot overwrite the outer encode's bytes. Buffers
 * larger than 128 KiB are dropped on release so they are not pinned.
 */
private object OutputBufferPool {
  private final val MaxRetainedCapacity = 128 * 1024

  private final class Slot {
    var stream: ByteArrayOutputStream = null
    var depth: Int                    = 0
  }

  private val threadLocal = new ThreadLocal[Slot] {
    override def initialValue(): Slot = new Slot
  }

  def borrow(): ByteArrayOutputStream = {
    val slot = threadLocal.get()
    if (slot.depth != 0) new ByteArrayOutputStream
    else {
      var stream = slot.stream
      if (stream eq null) {
        stream = new ByteArrayOutputStream
        slot.stream = stream
      }
      stream.reset()
      slot.depth = 1
      stream
    }
  }

  def release(stream: ByteArrayOutputStream): Unit = {
    val slot = threadLocal.get()
    if (slot.stream eq stream) {
      slot.depth = 0
      stream.reset()
      if (stream.capacity > MaxRetainedCapacity) {
        slot.stream = null
        threadLocal.remove()
      }
    }
  }
}
