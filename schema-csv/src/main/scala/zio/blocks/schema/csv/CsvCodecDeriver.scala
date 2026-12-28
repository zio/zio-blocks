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

package zio.blocks.schema.csv

import zio.blocks.chunk.Chunk
import zio.blocks.schema._
import zio.blocks.schema.binding._
import zio.blocks.schema.derive._
import zio.blocks.typeid.TypeId
import zio.blocks.docs.Doc

import java.nio.charset.StandardCharsets.UTF_8
import java.util.{Currency, UUID}
import scala.util.control.NonFatal

/**
 * The [[zio.blocks.schema.derive.Deriver]] behind [[CsvFormat]]; prefer
 * `Schema#derive(CsvFormat)`. It builds a [[CsvCodec]] for:
 *   - the 30 primitive types of [[zio.blocks.schema.PrimitiveType]], such as
 *     `Int`, `String`, `Instant` and `UUID`. Such a codec writes the bare
 *     value, unquoted and with no line terminator, reads the whole input as the
 *     value, and has the one column `value`. A `Boolean`, `DayOfWeek` or
 *     `Month` cell is read in any letter case; other cells go to the matching
 *     JDK or Scala parser, such as `Integer.parseInt` or `Instant.parse`, and a
 *     `Currency` is its code.
 *   - records, encoded as one row of UTF-8 bytes using [[CsvConfig.default]].
 *     The codec quotes cells itself; decoding parses the row with
 *     [[CsvReader.readRow]]. A field that is itself a record (an `AnyVal` case
 *     class included) becomes one quoted cell holding that record's row, line
 *     break included (a known bug). Field modifiers such as `Modifier.rename`
 *     and `Modifier.transient` have no effect (a known bug).
 *   - wrappers built with `Schema#transform`, through the codec of the wrapped
 *     type.
 *
 * Other types throw `UnsupportedOperationException` when the codec is derived:
 * a sealed trait or `Option` (`CSV does not support variant/sum types. Use a
 * flat case class instead.`), a collection (`CSV does not support sequence
 * fields.`), a map (`CSV does not support map fields.`) and a `DynamicValue`
 * (`CSV does not support dynamic values.`).
 *
 * Every cell is encoded as UTF-8 bytes with no fixed length limit; a cell is
 * quoted only when it holds the delimiter, a quote character or a line break.
 *
 * @see
 *   [[https://zioblocks.com/reference/schema/built-in-codecs/csv/ CSV Codec Module]]
 */
object CsvCodecDeriver extends Deriver[CsvCodec] {

  override def derivePrimitive[A](
    primitiveType: PrimitiveType[A],
    typeId: TypeId[A],
    binding: Binding.Primitive[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  ): Lazy[CsvCodec[A]] = {
    if (binding.isInstanceOf[Binding[?, ?]]) {
      Lazy(primitiveType match {
        case _: PrimitiveType.Unit.type      => unitCodec
        case _: PrimitiveType.Boolean        => booleanCodec
        case _: PrimitiveType.Byte           => byteCodec
        case _: PrimitiveType.Short          => shortCodec
        case _: PrimitiveType.Int            => intCodec
        case _: PrimitiveType.Long           => longCodec
        case _: PrimitiveType.Float          => floatCodec
        case _: PrimitiveType.Double         => doubleCodec
        case _: PrimitiveType.Char           => charCodec
        case _: PrimitiveType.String         => stringCodec
        case _: PrimitiveType.BigInt         => bigIntCodec
        case _: PrimitiveType.BigDecimal     => bigDecimalCodec
        case _: PrimitiveType.DayOfWeek      => dayOfWeekCodec
        case _: PrimitiveType.Duration       => durationCodec
        case _: PrimitiveType.Instant        => instantCodec
        case _: PrimitiveType.LocalDate      => localDateCodec
        case _: PrimitiveType.LocalDateTime  => localDateTimeCodec
        case _: PrimitiveType.LocalTime      => localTimeCodec
        case _: PrimitiveType.Month          => monthCodec
        case _: PrimitiveType.MonthDay       => monthDayCodec
        case _: PrimitiveType.OffsetDateTime => offsetDateTimeCodec
        case _: PrimitiveType.OffsetTime     => offsetTimeCodec
        case _: PrimitiveType.Period         => periodCodec
        case _: PrimitiveType.Year           => yearCodec
        case _: PrimitiveType.YearMonth      => yearMonthCodec
        case _: PrimitiveType.ZoneId         => zoneIdCodec
        case _: PrimitiveType.ZoneOffset     => zoneOffsetCodec
        case _: PrimitiveType.ZonedDateTime  => zonedDateTimeCodec
        case _: PrimitiveType.Currency       => currencyCodec
        case _: PrimitiveType.UUID           => uuidCodec
      })
    } else binding.asInstanceOf[BindingInstance[CsvCodec, ?, A]].instance
  }.asInstanceOf[Lazy[CsvCodec[A]]]

  override def deriveRecord[F[_, _], A](
    fields: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Record[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[CsvCodec[A]] =
    if (binding.isInstanceOf[Binding[?, ?]]) Lazy {
      val recordBinding = binding.asInstanceOf[Binding.Record[A]]
      val len           = fields.length
      val isRecursive   = fields.exists(_.value.isInstanceOf[Reflect.Deferred[F, ?]])
      var cachedInfo    =
        if (isRecursive) recursiveRecordCache.get.get(typeId)
        else null
      val deriveCodecs = cachedInfo eq null
      if (deriveCodecs) {
        val names    = new Array[String](len)
        val codecs   = new Array[CsvCodec[Any]](len)
        val typeTags = new Array[Int](len)
        val offsets  = new Array[Long](len)
        cachedInfo = new CsvRecordInfo(names, codecs, typeTags, offsets)
        var idx = 0
        while (idx < len) {
          names(idx) = fields(idx).name
          idx += 1
        }
        if (isRecursive) recursiveRecordCache.get.put(typeId, cachedInfo)
      }
      val fieldNames    = cachedInfo.fieldNames
      val fieldCodecs   = cachedInfo.fieldCodecs
      val fieldTypeTags = cachedInfo.fieldTypeTags
      val fieldOffsets  = cachedInfo.fieldOffsets
      var offset        = 0L
      var idx           = 0
      while (idx < len) {
        val field = fields(idx)
        if (deriveCodecs) {
          val fieldReflect = field.value
          val codec        = D.instance(fieldReflect.metadata).force.asInstanceOf[CsvCodec[Any]]
          fieldCodecs(idx) = codec
          fieldTypeTags(idx) = Reflect.typeTag(fieldReflect)
          fieldOffsets(idx) = offset
          offset = RegisterOffset.add(Reflect.registerOffset(fieldReflect), offset)
        }
        idx += 1
      }
      val headers = IndexedSeq.newBuilder[String]
      idx = 0
      while (idx < len) {
        headers += fieldNames(idx)
        idx += 1
      }
      val headerResult = headers.result()
      new CsvCodec[A] {
        private[csv] val deconstructor      = recordBinding.deconstructor
        private[csv] val constructor        = recordBinding.constructor
        private[csv] val usedRegisters      = constructor.usedRegisters
        val headerNames: IndexedSeq[String] = headerResult

        def encode(value: A): Array[Byte] = {
          val regs = Registers(usedRegisters)
          deconstructor.deconstruct(regs, 0, value)
          val out = new java.io.ByteArrayOutputStream(64)
          var idx = 0
          while (idx < len) {
            if (idx > 0) out.write(',')
            val fieldCodec  = fieldCodecs(idx)
            val fieldOffset = fieldOffsets(idx)
            val fieldValue  = readFieldFromRegisters(fieldTypeTags(idx), regs, fieldOffset)
            writeCsvCell(out, fieldCodec.encode(fieldValue))
            idx += 1
          }
          out.write('\r')
          out.write('\n')
          out.toByteArray
        }

        def decode(input: Array[Byte]): Either[SchemaError, A] = decode(input, 0, input.length)

        protected override def decodeSlice(input: Array[Byte], from: Int, to: Int): Either[SchemaError, A] = {
          val str = new String(input, from, to - from, UTF_8)
          CsvReader.readRow(str, 0, CsvConfig.default) match {
            case Left(err)                => new Left(SchemaError.expectationMismatch(Nil, err.getMessage))
            case Right((parsedFields, _)) =>
              if (parsedFields.length != len)
                new Left(SchemaError.expectationMismatch(Nil, s"Expected $len fields, got ${parsedFields.length}"))
              else {
                val regs = Registers(usedRegisters)
                var idx  = 0
                while (idx < len) {
                  val fieldCodec  = fieldCodecs(idx)
                  val fieldOffset = fieldOffsets(idx)
                  val fieldStr    = parsedFields(idx)
                  fieldCodec.decode(fieldStr.getBytes(UTF_8)) match {
                    case Left(err)         => return new Left(err)
                    case Right(fieldValue) =>
                      writeFieldToRegisters(fieldTypeTags(idx), regs, fieldOffset, fieldValue)
                  }
                  idx += 1
                }
                new Right(constructor.construct(regs, 0))
              }
          }
        }
      }
    }
    else binding.asInstanceOf[BindingInstance[CsvCodec, ?, A]].instance

  override def deriveVariant[F[_, _], A](
    cases: IndexedSeq[Term[F, A, ?]],
    typeId: TypeId[A],
    binding: Binding.Variant[A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[CsvCodec[A]] =
    throw new UnsupportedOperationException("CSV does not support variant/sum types. Use a flat case class instead.")

  override def deriveSequence[F[_, _], C[_], A](
    element: Reflect[F, A],
    typeId: TypeId[C[A]],
    binding: Binding.Seq[C, A],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[C[A]],
    examples: Seq[C[A]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[CsvCodec[C[A]]] =
    throw new UnsupportedOperationException("CSV does not support sequence fields.")

  override def deriveMap[F[_, _], M[_, _], K, V](
    key: Reflect[F, K],
    value: Reflect[F, V],
    typeId: TypeId[M[K, V]],
    binding: Binding.Map[M, K, V],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[M[K, V]],
    examples: Seq[M[K, V]]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[CsvCodec[M[K, V]]] =
    throw new UnsupportedOperationException("CSV does not support map fields.")

  override def deriveDynamic[F[_, _]](
    binding: Binding.Dynamic,
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[DynamicValue],
    examples: Seq[DynamicValue]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[CsvCodec[DynamicValue]] =
    throw new UnsupportedOperationException("CSV does not support dynamic values.")

  override def deriveWrapper[F[_, _], A, B](
    wrapped: Reflect[F, B],
    typeId: TypeId[A],
    binding: Binding.Wrapper[A, B],
    doc: Doc,
    modifiers: Seq[Modifier.Reflect],
    defaultValue: Option[A],
    examples: Seq[A]
  )(implicit F: HasBinding[F], D: HasInstance[F]): Lazy[CsvCodec[A]] =
    if (binding.isInstanceOf[Binding[?, ?]]) {
      val wrapperBinding = binding.asInstanceOf[Binding.Wrapper[A, B]]
      D.instance(wrapped.metadata).map { codec =>
        new CsvCodec[A] {
          private val wrap                    = wrapperBinding.wrap
          private val unwrap                  = wrapperBinding.unwrap
          private val wrappedCodec            = codec
          val headerNames: IndexedSeq[String] = wrappedCodec.headerNames

          def encode(value: A): Array[Byte] = wrappedCodec.encode(unwrap(value))

          def decode(input: Array[Byte]): Either[SchemaError, A] = decode(input, 0, input.length)

          protected override def decodeSlice(input: Array[Byte], from: Int, to: Int): Either[SchemaError, A] =
            wrappedCodec.decode(input, from, to) match {
              case Right(b) => new Right(wrap(b))
              case left     => left.asInstanceOf[Either[SchemaError, A]]
            }
        }
      }
    } else binding.asInstanceOf[BindingInstance[CsvCodec, ?, A]].instance

  override def instanceOverrides: IndexedSeq[InstanceOverride] = {
    recursiveRecordCache.remove()
    super.instanceOverrides
  }

  override def modifierOverrides: IndexedSeq[ModifierOverride] = Chunk.empty

  private[csv] final class CsvRecordInfo(
    val fieldNames: Array[String],
    val fieldCodecs: Array[CsvCodec[Any]],
    val fieldTypeTags: Array[Int],
    val fieldOffsets: Array[Long]
  )

  private[csv] val recursiveRecordCache =
    new ThreadLocal[java.util.HashMap[TypeId[?], CsvRecordInfo]] {
      override def initialValue: java.util.HashMap[TypeId[?], CsvRecordInfo] =
        new java.util.HashMap
    }

  private val CommaByte: Byte = ','.toByte
  private val QuoteByte: Byte = '"'.toByte
  private val CrByte: Byte    = '\r'.toByte
  private val LfByte: Byte    = '\n'.toByte

  private def writeCsvCell(out: java.io.ByteArrayOutputStream, cell: Array[Byte]): Unit = {
    var needsQuoting = false
    var hasQuote     = false
    var i            = 0
    while (i < cell.length) {
      val b = cell(i)
      if (b == CommaByte || b == CrByte || b == LfByte) needsQuoting = true
      else if (b == QuoteByte) {
        needsQuoting = true
        hasQuote = true
      }
      i += 1
    }
    if (!needsQuoting) out.write(cell, 0, cell.length)
    else {
      out.write('"')
      if (hasQuote) {
        i = 0
        while (i < cell.length) {
          val b = cell(i)
          if (b == QuoteByte) out.write('"')
          out.write(b)
          i += 1
        }
      } else out.write(cell, 0, cell.length)
      out.write('"')
    }
  }

  // ---------------------------------------------------------------------------
  // Primitive codecs
  // ---------------------------------------------------------------------------

  private def typeError(str: String, typeName: String, cause: Throwable): SchemaError =
    SchemaError.expectationMismatch(Nil, s"Cannot parse '$str' as $typeName: ${cause.getMessage}")

  private val singleHeader: IndexedSeq[String] = IndexedSeq("value")

  private abstract class CsvStringCodec[A] extends CsvCodec[A] {
    val headerNames: IndexedSeq[String] = singleHeader
    protected def encodeString(value: A): String
    protected def decodeString(str: String): Either[SchemaError, A]
    def encode(value: A): Array[Byte]                                                                  = encodeString(value).getBytes(UTF_8)
    def decode(input: Array[Byte]): Either[SchemaError, A]                                             = decode(input, 0, input.length)
    protected override def decodeSlice(input: Array[Byte], from: Int, to: Int): Either[SchemaError, A] =
      decodeString(new String(input, from, to - from, UTF_8))
  }

  private val unitCodec: CsvCodec[Unit] = new CsvStringCodec[Unit] {
    protected def encodeString(value: Unit): String                    = ""
    protected def decodeString(str: String): Either[SchemaError, Unit] = new Right(())
  }

  private val booleanCodec: CsvCodec[Boolean] = new CsvStringCodec[Boolean] {
    protected def encodeString(value: Boolean): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, Boolean] =
      str.toLowerCase match {
        case "true"  => new Right(true)
        case "false" => new Right(false)
        case _       => new Left(SchemaError.expectationMismatch(Nil, s"Cannot parse '$str' as Boolean"))
      }
  }

  private val byteCodec: CsvCodec[Byte] = new CsvStringCodec[Byte] {
    protected def encodeString(value: Byte): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, Byte] =
      try new Right(java.lang.Byte.parseByte(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Byte", e)) }
  }

  private val shortCodec: CsvCodec[Short] = new CsvStringCodec[Short] {
    protected def encodeString(value: Short): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, Short] =
      try new Right(java.lang.Short.parseShort(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Short", e)) }
  }

  private val intCodec: CsvCodec[scala.Int] = new CsvStringCodec[scala.Int] {
    protected def encodeString(value: scala.Int): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, scala.Int] =
      try new Right(java.lang.Integer.parseInt(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Int", e)) }
  }

  private val longCodec: CsvCodec[Long] = new CsvStringCodec[Long] {
    protected def encodeString(value: Long): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, Long] =
      try new Right(java.lang.Long.parseLong(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Long", e)) }
  }

  private val floatCodec: CsvCodec[Float] = new CsvStringCodec[Float] {
    protected def encodeString(value: Float): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, Float] =
      try new Right(java.lang.Float.parseFloat(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Float", e)) }
  }

  private val doubleCodec: CsvCodec[Double] = new CsvStringCodec[Double] {
    protected def encodeString(value: Double): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, Double] =
      try new Right(java.lang.Double.parseDouble(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Double", e)) }
  }

  private val charCodec: CsvCodec[Char] = new CsvStringCodec[Char] {
    protected def encodeString(value: Char): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, Char] =
      if (str.length == 1) new Right(str.charAt(0))
      else new Left(SchemaError.expectationMismatch(Nil, s"Cannot parse '$str' as Char: expected single character"))
  }

  private val stringCodec: CsvCodec[String] = new CsvStringCodec[String] {
    protected def encodeString(value: String): String                    = value
    protected def decodeString(str: String): Either[SchemaError, String] = new Right(str)
  }

  private val bigIntCodec: CsvCodec[BigInt] = new CsvStringCodec[BigInt] {
    protected def encodeString(value: BigInt): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, BigInt] =
      try new Right(BigInt(str))
      catch { case NonFatal(e) => new Left(typeError(str, "BigInt", e)) }
  }

  private val bigDecimalCodec: CsvCodec[BigDecimal] = new CsvStringCodec[BigDecimal] {
    protected def encodeString(value: BigDecimal): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, BigDecimal] =
      try new Right(BigDecimal(str))
      catch { case NonFatal(e) => new Left(typeError(str, "BigDecimal", e)) }
  }

  private val dayOfWeekCodec: CsvCodec[java.time.DayOfWeek] = new CsvStringCodec[java.time.DayOfWeek] {
    protected def encodeString(value: java.time.DayOfWeek): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.DayOfWeek] =
      try new Right(java.time.DayOfWeek.valueOf(str.toUpperCase))
      catch { case NonFatal(e) => new Left(typeError(str, "DayOfWeek", e)) }
  }

  private val durationCodec: CsvCodec[java.time.Duration] = new CsvStringCodec[java.time.Duration] {
    protected def encodeString(value: java.time.Duration): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.Duration] =
      try new Right(java.time.Duration.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Duration", e)) }
  }

  private val instantCodec: CsvCodec[java.time.Instant] = new CsvStringCodec[java.time.Instant] {
    protected def encodeString(value: java.time.Instant): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.Instant] =
      try new Right(java.time.Instant.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Instant", e)) }
  }

  private val localDateCodec: CsvCodec[java.time.LocalDate] = new CsvStringCodec[java.time.LocalDate] {
    protected def encodeString(value: java.time.LocalDate): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.LocalDate] =
      try new Right(java.time.LocalDate.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "LocalDate", e)) }
  }

  private val localDateTimeCodec: CsvCodec[java.time.LocalDateTime] = new CsvStringCodec[java.time.LocalDateTime] {
    protected def encodeString(value: java.time.LocalDateTime): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.LocalDateTime] =
      try new Right(java.time.LocalDateTime.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "LocalDateTime", e)) }
  }

  private val localTimeCodec: CsvCodec[java.time.LocalTime] = new CsvStringCodec[java.time.LocalTime] {
    protected def encodeString(value: java.time.LocalTime): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.LocalTime] =
      try new Right(java.time.LocalTime.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "LocalTime", e)) }
  }

  private val monthCodec: CsvCodec[java.time.Month] = new CsvStringCodec[java.time.Month] {
    protected def encodeString(value: java.time.Month): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.Month] =
      try new Right(java.time.Month.valueOf(str.toUpperCase))
      catch { case NonFatal(e) => new Left(typeError(str, "Month", e)) }
  }

  private val monthDayCodec: CsvCodec[java.time.MonthDay] = new CsvStringCodec[java.time.MonthDay] {
    protected def encodeString(value: java.time.MonthDay): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.MonthDay] =
      try new Right(java.time.MonthDay.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "MonthDay", e)) }
  }

  private val offsetDateTimeCodec: CsvCodec[java.time.OffsetDateTime] =
    new CsvStringCodec[java.time.OffsetDateTime] {
      protected def encodeString(value: java.time.OffsetDateTime): String                    = value.toString
      protected def decodeString(str: String): Either[SchemaError, java.time.OffsetDateTime] =
        try new Right(java.time.OffsetDateTime.parse(str))
        catch { case NonFatal(e) => new Left(typeError(str, "OffsetDateTime", e)) }
    }

  private val offsetTimeCodec: CsvCodec[java.time.OffsetTime] = new CsvStringCodec[java.time.OffsetTime] {
    protected def encodeString(value: java.time.OffsetTime): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.OffsetTime] =
      try new Right(java.time.OffsetTime.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "OffsetTime", e)) }
  }

  private val periodCodec: CsvCodec[java.time.Period] = new CsvStringCodec[java.time.Period] {
    protected def encodeString(value: java.time.Period): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.Period] =
      try new Right(java.time.Period.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Period", e)) }
  }

  private val yearCodec: CsvCodec[java.time.Year] = new CsvStringCodec[java.time.Year] {
    protected def encodeString(value: java.time.Year): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.Year] =
      try new Right(java.time.Year.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Year", e)) }
  }

  private val yearMonthCodec: CsvCodec[java.time.YearMonth] = new CsvStringCodec[java.time.YearMonth] {
    protected def encodeString(value: java.time.YearMonth): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.YearMonth] =
      try new Right(java.time.YearMonth.parse(str))
      catch { case NonFatal(e) => new Left(typeError(str, "YearMonth", e)) }
  }

  private val zoneIdCodec: CsvCodec[java.time.ZoneId] = new CsvStringCodec[java.time.ZoneId] {
    protected def encodeString(value: java.time.ZoneId): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.ZoneId] =
      try new Right(java.time.ZoneId.of(str))
      catch { case NonFatal(e) => new Left(typeError(str, "ZoneId", e)) }
  }

  private val zoneOffsetCodec: CsvCodec[java.time.ZoneOffset] = new CsvStringCodec[java.time.ZoneOffset] {
    protected def encodeString(value: java.time.ZoneOffset): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, java.time.ZoneOffset] =
      try new Right(java.time.ZoneOffset.of(str))
      catch { case NonFatal(e) => new Left(typeError(str, "ZoneOffset", e)) }
  }

  private val zonedDateTimeCodec: CsvCodec[java.time.ZonedDateTime] =
    new CsvStringCodec[java.time.ZonedDateTime] {
      protected def encodeString(value: java.time.ZonedDateTime): String                    = value.toString
      protected def decodeString(str: String): Either[SchemaError, java.time.ZonedDateTime] =
        try new Right(java.time.ZonedDateTime.parse(str))
        catch { case NonFatal(e) => new Left(typeError(str, "ZonedDateTime", e)) }
    }

  private val currencyCodec: CsvCodec[Currency] = new CsvStringCodec[Currency] {
    protected def encodeString(value: Currency): String                    = value.getCurrencyCode
    protected def decodeString(str: String): Either[SchemaError, Currency] =
      try new Right(Currency.getInstance(str))
      catch { case NonFatal(e) => new Left(typeError(str, "Currency", e)) }
  }

  private val uuidCodec: CsvCodec[UUID] = new CsvStringCodec[UUID] {
    protected def encodeString(value: UUID): String                    = value.toString
    protected def decodeString(str: String): Either[SchemaError, UUID] =
      try new Right(UUID.fromString(str))
      catch { case NonFatal(e) => new Left(typeError(str, "UUID", e)) }
  }

  private def readFieldFromRegisters(
    typeTag: Int,
    regs: Registers,
    offset: RegisterOffset.RegisterOffset
  ): Any =
    (typeTag: @scala.annotation.switch) match {
      case 0 => regs.getObject(offset)
      case 1 => regs.getInt(offset)
      case 2 => regs.getLong(offset)
      case 3 => regs.getFloat(offset)
      case 4 => regs.getDouble(offset)
      case 5 => regs.getBoolean(offset)
      case 6 => regs.getByte(offset)
      case 7 => regs.getChar(offset)
      case 8 => regs.getShort(offset)
      case _ => ()
    }

  private def writeFieldToRegisters(
    typeTag: Int,
    regs: Registers,
    offset: RegisterOffset.RegisterOffset,
    value: Any
  ): Unit =
    (typeTag: @scala.annotation.switch) match {
      case 0 => regs.setObject(offset, value.asInstanceOf[AnyRef])
      case 1 => regs.setInt(offset, value.asInstanceOf[Int])
      case 2 => regs.setLong(offset, value.asInstanceOf[Long])
      case 3 => regs.setFloat(offset, value.asInstanceOf[Float])
      case 4 => regs.setDouble(offset, value.asInstanceOf[Double])
      case 5 => regs.setBoolean(offset, value.asInstanceOf[Boolean])
      case 6 => regs.setByte(offset, value.asInstanceOf[Byte])
      case 7 => regs.setChar(offset, value.asInstanceOf[Char])
      case 8 => regs.setShort(offset, value.asInstanceOf[Short])
      case _ => ()
    }
}
