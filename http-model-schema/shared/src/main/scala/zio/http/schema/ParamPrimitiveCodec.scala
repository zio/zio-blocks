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

package zio.http.schema

import zio.blocks.schema.binding.Binding
import zio.blocks.schema.{PrimitiveType, Reflect, Schema, Validation}

import java.time._
import java.util.{Currency, UUID}

/**
 * Primitive `<->` string parsing shared by the query/header transports. Strings
 * are only the wire; the domain here is primitives.
 */
private[schema] object ParamPrimitiveCodec {

  /**
   * Parses `raw` as the given primitive type, with the rules and messages of
   * the `query` and `header` extension methods. Decodes `raw` as a `T`, or
   * returns the reason it cannot, when `schema` is one of the supported
   * primitives.
   *
   * This is the one shared string-to-primitive entry point for the
   * `QueryParamsSchemaOps` / `HeadersSchemaOps` extension methods; the derivers
   * reach the same parser through
   * [[ParamPrimitiveCodec.decodePrimitiveString]]. It supports every primitive
   * schema, parsing each with the Scala or JDK parser of its canonical string
   * form: `String` (the value as is), `Boolean` (`true` or `false`, any letter
   * case), `Char` (exactly one character), `Byte`, `Short`, `Int`, `Long`,
   * `Float`, `Double`, `BigInt`, `BigDecimal`, `java.util.UUID`,
   * `java.util.Currency` (its ISO 4217 code), `Unit` (`()`), and the
   * `java.time` types (`Duration`, `Instant`, `LocalDate`, `LocalDateTime`,
   * `LocalTime`, `OffsetDateTime`, `OffsetTime`, `Period`, `MonthDay`, `Year`,
   * `YearMonth`, `ZoneId`, `ZoneOffset`, `ZonedDateTime`, and the enum names
   * `DayOfWeek` and `Month`). A parse failure is a `Left` with the reason,
   * `Cannot parse 'abc' as Int` or, for `Char`, `Expected single character but
   * got 'abc'`; the callers wrap it in `Malformed`.
   *
   * The primitive's `Validation`, when present, is checked after parsing; a
   * value outside the constraint fails with `Validation failed: <reason>`, as
   * in `Validation failed: value not in range`. On Scala.js, `Currency`
   * resolves ISO codes through `java.util.Currency`, which needs the
   * `locales-full-currencies-db` artifact on the classpath.
   *
   * Any other schema fails on every value: an `Option`, a collection, a wrapper
   * or a record gives "Unsupported schema type for string decoding".
   *
   * {{{
   * import zio.http.QueryParams
   * import zio.http.schema._
   *
   * val params = QueryParams(
   *   "order"   -> "550e8400-e29b-41d4-a716-446655440000",
   *   "express" -> "TRUE",
   *   "qty"     -> "",
   *   "grade"   -> "AB"
   * )
   *
   * params.query[java.util.UUID]("order") // Right(550e8400-e29b-41d4-a716-446655440000)
   * params.query[Boolean]("express")      // Right(true)
   * params.query[Int]("qty")              // Left(Malformed(qty,,Cannot parse '' as Int))
   * params.query[Char]("grade")           // Left(Malformed(grade,AB,Expected single character but got 'AB'))
   * params.query[Option[Int]]("qty")      // Left(Malformed(qty,,Unsupported schema type for string decoding))
   * }}}
   */
  def decode[T](raw: String, schema: Schema[T]): Either[String, T] =
    schema.reflect match {
      case p: Reflect.Primitive[Binding, T] @unchecked =>
        decodePrimitiveString(raw, p.primitiveType)
      case _ =>
        Left("Unsupported schema type for string decoding")
    }

  private[schema] def decodePrimitiveString[A](raw: String, primitiveType: PrimitiveType[A]): Either[String, A] = {
    val parsed: Either[String, A] =
      try {
        Right(primitiveType match {
          case _: PrimitiveType.String     => raw.asInstanceOf[A]
          case _: PrimitiveType.Int        => raw.toInt.asInstanceOf[A]
          case _: PrimitiveType.Long       => raw.toLong.asInstanceOf[A]
          case _: PrimitiveType.Boolean    => raw.toBoolean.asInstanceOf[A]
          case _: PrimitiveType.Double     => raw.toDouble.asInstanceOf[A]
          case _: PrimitiveType.Float      => raw.toFloat.asInstanceOf[A]
          case _: PrimitiveType.Short      => raw.toShort.asInstanceOf[A]
          case _: PrimitiveType.Byte       => raw.toByte.asInstanceOf[A]
          case _: PrimitiveType.BigInt     => scala.BigInt(raw).asInstanceOf[A]
          case _: PrimitiveType.BigDecimal => scala.BigDecimal(raw).asInstanceOf[A]
          case _: PrimitiveType.UUID       => UUID.fromString(raw).asInstanceOf[A]
          case _: PrimitiveType.Char       =>
            if (raw.length == 1) raw.charAt(0).asInstanceOf[A]
            else return Left(s"Expected single character but got '${truncateEcho(raw)}'")
          case PrimitiveType.Unit =>
            if (raw == "()") ().asInstanceOf[A]
            else throw cannotParse(raw, "Unit")
          case _: PrimitiveType.DayOfWeek      => DayOfWeek.valueOf(raw).asInstanceOf[A]
          case _: PrimitiveType.Duration       => Duration.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.Instant        => Instant.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.LocalDate      => LocalDate.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.LocalDateTime  => LocalDateTime.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.LocalTime      => LocalTime.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.Month          => Month.valueOf(raw).asInstanceOf[A]
          case _: PrimitiveType.MonthDay       => MonthDay.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.OffsetDateTime => OffsetDateTime.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.OffsetTime     => OffsetTime.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.Period         => Period.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.Year           => Year.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.YearMonth      => YearMonth.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.ZoneId         => ZoneId.of(raw).asInstanceOf[A]
          case _: PrimitiveType.ZoneOffset     => ZoneOffset.of(raw).asInstanceOf[A]
          case _: PrimitiveType.ZonedDateTime  => ZonedDateTime.parse(raw).asInstanceOf[A]
          case _: PrimitiveType.Currency       => Currency.getInstance(raw).asInstanceOf[A]
        })
      } catch {
        case _: DateTimeException =>
          Left(cannotParseMessage(raw, typeName(primitiveType)))
        case _: NumberFormatException =>
          Left(cannotParseMessage(raw, typeName(primitiveType)))
        case _: IllegalArgumentException =>
          Left(cannotParseMessage(raw, typeName(primitiveType)))
        case _: NoSuchElementException =>
          Left(cannotParseMessage(raw, typeName(primitiveType)))
      }
    parsed.flatMap { value =>
      validateParsed(value, primitiveType.validation) match {
        case Some(reason) => Left(s"Validation failed: $reason")
        case None         => Right(value)
      }
    }
  }

  private[schema] def renderPrimitive[A](value: A, primitiveType: PrimitiveType[A]): String = primitiveType match {
    case _: PrimitiveType.String         => value.asInstanceOf[String]
    case _: PrimitiveType.Int            => value.toString
    case _: PrimitiveType.Long           => value.toString
    case _: PrimitiveType.Boolean        => value.toString
    case _: PrimitiveType.Double         => value.toString
    case _: PrimitiveType.Float          => value.toString
    case _: PrimitiveType.Short          => value.toString
    case _: PrimitiveType.Byte           => value.toString
    case _: PrimitiveType.BigInt         => value.toString
    case _: PrimitiveType.BigDecimal     => value.toString
    case _: PrimitiveType.UUID           => value.asInstanceOf[UUID].toString
    case _: PrimitiveType.Char           => value.toString
    case PrimitiveType.Unit              => "()"
    case _: PrimitiveType.DayOfWeek      => value.toString
    case _: PrimitiveType.Duration       => value.toString
    case _: PrimitiveType.Instant        => value.toString
    case _: PrimitiveType.LocalDate      => value.toString
    case _: PrimitiveType.LocalDateTime  => value.toString
    case _: PrimitiveType.LocalTime      => value.toString
    case _: PrimitiveType.Month          => value.toString
    case _: PrimitiveType.MonthDay       => value.toString
    case _: PrimitiveType.OffsetDateTime => value.toString
    case _: PrimitiveType.OffsetTime     => value.toString
    case _: PrimitiveType.Period         => value.toString
    case _: PrimitiveType.Year           => value.toString
    case _: PrimitiveType.YearMonth      => value.toString
    case _: PrimitiveType.ZoneId         => value.asInstanceOf[ZoneId].getId
    case _: PrimitiveType.ZoneOffset     => value.asInstanceOf[ZoneOffset].getId
    case _: PrimitiveType.ZonedDateTime  => value.toString
    case _: PrimitiveType.Currency       => value.toString
  }

  /**
   * Unboxed renderers for the record fast path: same output as
   * [[renderPrimitive]] for the matching type, but the value stays unboxed. The
   * record deriver calls these only for fields whose type it verified at
   * derivation time, so the caller guarantees the type matches.
   */
  private[schema] def renderInt(value: Int): String         = value.toString
  private[schema] def renderLong(value: Long): String       = value.toString
  private[schema] def renderFloat(value: Float): String     = value.toString
  private[schema] def renderDouble(value: Double): String   = value.toString
  private[schema] def renderBoolean(value: Boolean): String = value.toString
  private[schema] def renderByte(value: Byte): String       = value.toString
  private[schema] def renderChar(value: Char): String       = value.toString
  private[schema] def renderShort(value: Short): String     = value.toString

  /**
   * Renders an object-tagged primitive (`String`, `UUID`, `BigInt`,
   * `BigDecimal`) that the record fast path read as a reference. Same output as
   * [[renderPrimitive]] for those types.
   */
  private[schema] def renderObject[A](value: AnyRef, primitiveType: PrimitiveType[A]): String =
    primitiveType match {
      case _: PrimitiveType.String     => value.asInstanceOf[String]
      case _: PrimitiveType.UUID       => value.asInstanceOf[UUID].toString
      case _: PrimitiveType.BigInt     => value.asInstanceOf[scala.BigInt].toString
      case _: PrimitiveType.BigDecimal => value.asInstanceOf[scala.BigDecimal].toString
      case _                           => throw new UnsupportedOperationException(s"Unsupported primitive type: $primitiveType")
    }

  /**
   * Unboxed parsers for the record fast path: same values and failure reasons
   * as [[decodePrimitiveString]] for the matching type, but failures throw
   * `IllegalArgumentException` carrying the reason instead of allocating an
   * `Either`, and successes never box. The record deriver catches the exception
   * and wraps it exactly like the boxed path does.
   */
  private[schema] def parseInt(raw: String): Int =
    try raw.toInt
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "Int") }

  private[schema] def parseLong(raw: String): Long =
    try raw.toLong
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "Long") }

  private[schema] def parseFloat(raw: String): Float =
    try raw.toFloat
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "Float") }

  private[schema] def parseDouble(raw: String): Double =
    try raw.toDouble
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "Double") }

  private[schema] def parseBoolean(raw: String): Boolean =
    try raw.toBoolean
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "Boolean") }

  private[schema] def parseByte(raw: String): Byte =
    try raw.toByte
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "Byte") }

  private[schema] def parseChar(raw: String): Char =
    if (raw.length == 1) raw.charAt(0)
    else throw new IllegalArgumentException(s"Expected single character but got '${truncateEcho(raw)}'")

  private[schema] def parseShort(raw: String): Short =
    try raw.toShort
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "Short") }

  private[schema] def parseString(raw: String): String = raw

  private[schema] def parseUUID(raw: String): UUID =
    try UUID.fromString(raw)
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "UUID") }

  private[schema] def parseBigInt(raw: String): scala.BigInt =
    try scala.BigInt(raw)
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "BigInt") }

  private[schema] def parseBigDecimal(raw: String): scala.BigDecimal =
    try scala.BigDecimal(raw)
    catch { case _: IllegalArgumentException => throw cannotParse(raw, "BigDecimal") }

  /**
   * Parses an object-tagged primitive (`String`, `UUID`, `BigInt`,
   * `BigDecimal`) into a reference. Same values and failure reasons as
   * [[decodePrimitiveString]] for those types.
   */
  private[schema] def parseObject[A](raw: String, primitiveType: PrimitiveType[A]): AnyRef =
    primitiveType match {
      case _: PrimitiveType.String     => raw
      case _: PrimitiveType.UUID       => parseUUID(raw)
      case _: PrimitiveType.BigInt     => parseBigInt(raw)
      case _: PrimitiveType.BigDecimal => parseBigDecimal(raw)
      case _                           => throw new UnsupportedOperationException(s"Unsupported primitive type: $primitiveType")
    }

  private def cannotParse(raw: String, typeName: String): IllegalArgumentException =
    new IllegalArgumentException(cannotParseMessage(raw, typeName))

  private def cannotParseMessage(raw: String, typeName: String): String =
    s"Cannot parse '${truncateEcho(raw)}' as $typeName"

  private def validateParsed[A](value: A, validation: Validation[A]): Option[String] =
    validation match {
      case _: Validation.None.type             => None
      case _: Validation.Numeric.Positive.type =>
        if (numericSign(value).contains(1)) None else Some("value must be positive")
      case _: Validation.Numeric.Negative.type =>
        if (numericSign(value).contains(-1)) None else Some("value must be negative")
      case _: Validation.Numeric.NonPositive.type =>
        if (numericSign(value).exists(_ <= 0)) None else Some("value must be non-positive")
      case _: Validation.Numeric.NonNegative.type =>
        if (numericSign(value).exists(_ >= 0)) None else Some("value must be non-negative")
      case r: Validation.Numeric.Range[_] =>
        if (!isNumeric(value)) Some("Range validation only applies to numeric types")
        else {
          val min      = r.min.asInstanceOf[Option[Any]]
          val max      = r.max.asInstanceOf[Option[Any]]
          val minOk    = min.forall(bound => compareNumeric(value, bound).exists(_ >= 0))
          val maxOk    = max.forall(bound => compareNumeric(value, bound).exists(_ <= 0))
          val rendered = truncateEcho(value.toString)
          if (minOk && maxOk) None else Some(s"value $rendered not in range")
        }
      case s: Validation.Numeric.Set[_] =>
        if (!isNumeric(value)) Some("Set validation only applies to numeric types")
        else if (s.values.asInstanceOf[Set[Any]].contains(value)) None
        else Some(s"value ${truncateEcho(value.toString)} not in allowed set")
      case _: Validation.String.NonEmpty.type =>
        value match {
          case str: String if str.nonEmpty => None
          case _                           => Some("string must be non-empty")
        }
      case _: Validation.String.Empty.type =>
        value match {
          case str: String if str.isEmpty => None
          case _                          => Some("string must be empty")
        }
      case _: Validation.String.Blank.type =>
        value match {
          case str: String if str.trim.isEmpty => None
          case _                               => Some("string must be blank")
        }
      case _: Validation.String.NonBlank.type =>
        value match {
          case str: String if str.trim.nonEmpty => None
          case _                                => Some("string must be non-blank")
        }
      case l: Validation.String.Length =>
        value match {
          case str: String =>
            val length = str.length
            val minOk  = l.min.forall(length >= _)
            val maxOk  = l.max.forall(length <= _)
            if (minOk && maxOk) None
            else Some(s"string length $length not in range [${l.min.getOrElse("-∞")}, ${l.max.getOrElse("∞")}]")
          case _ => Some("expected string for Length validation")
        }
      case p: Validation.String.Pattern =>
        value match {
          case str: String =>
            try {
              if (str.matches(p.regex)) None else Some(s"string does not match pattern '${p.regex}'")
            } catch {
              case _: java.util.regex.PatternSyntaxException => Some(s"invalid pattern '${p.regex}'")
            }
          case _ => Some("expected string for Pattern validation")
        }
    }

  private def isNumeric(value: Any): Boolean = value match {
    case _: Byte | _: Short | _: Int | _: Long | _: Float | _: Double | _: BigInt | _: BigDecimal => true
    case _                                                                                        => false
  }

  private def numericSign(value: Any): Option[Int] = value match {
    case v: Byte       => Some(java.lang.Byte.compare(v, 0.toByte))
    case v: Short      => Some(java.lang.Short.compare(v, 0.toShort))
    case v: Int        => Some(java.lang.Integer.compare(v, 0))
    case v: Long       => Some(java.lang.Long.compare(v, 0L))
    case v: Float      => if (v.isNaN) None else Some(if (v > 0f) 1 else if (v < 0f) -1 else 0)
    case v: Double     => if (v.isNaN) None else Some(if (v > 0d) 1 else if (v < 0d) -1 else 0)
    case v: BigInt     => Some(v.compare(BigInt(0)))
    case v: BigDecimal => Some(v.compare(BigDecimal(0)))
    case _             => None
  }

  private def compareNumeric(left: Any, right: Any): Option[Int] = (left, right) match {
    case (a: Byte, b: Byte)   => Some(java.lang.Byte.compare(a, b))
    case (a: Short, b: Short) => Some(java.lang.Short.compare(a, b))
    case (a: Int, b: Int)     => Some(java.lang.Integer.compare(a, b))
    case (a: Long, b: Long)   => Some(java.lang.Long.compare(a, b))
    case (a: Float, b: Float) =>
      if (a.isNaN || b.isNaN) None else Some(if (a > b) 1 else if (a < b) -1 else 0)
    case (a: Double, b: Double) =>
      if (a.isNaN || b.isNaN) None else Some(if (a > b) 1 else if (a < b) -1 else 0)
    case (a: BigInt, b: BigInt)         => Some(a.compare(b))
    case (a: BigDecimal, b: BigDecimal) => Some(a.compare(b))
    case _                              => None
  }

  /**
   * Caps how much of an attacker-supplied wire value is echoed back in an error
   * message. A pathological value, such as a multi-megabyte query parameter,
   * must not be copied whole into `Malformed`, which callers may log. Values at
   * most [[MaxErrorEcho]] characters are returned as is; longer ones keep their
   * first [[MaxErrorEcho]] characters, then `…(<n> chars)` records the original
   * length.
   */
  private[schema] final val MaxErrorEcho: Int = 200

  private[schema] def truncateEcho(raw: String): String =
    if (raw.length <= MaxErrorEcho) raw
    else s"${raw.take(MaxErrorEcho)}…(${raw.length} chars)"

  private def typeName[A](primitiveType: PrimitiveType[A]): String = primitiveType match {
    case _: PrimitiveType.String         => "String"
    case _: PrimitiveType.Int            => "Int"
    case _: PrimitiveType.Long           => "Long"
    case _: PrimitiveType.Boolean        => "Boolean"
    case _: PrimitiveType.Double         => "Double"
    case _: PrimitiveType.Float          => "Float"
    case _: PrimitiveType.Short          => "Short"
    case _: PrimitiveType.Byte           => "Byte"
    case _: PrimitiveType.BigInt         => "BigInt"
    case _: PrimitiveType.BigDecimal     => "BigDecimal"
    case _: PrimitiveType.UUID           => "UUID"
    case _: PrimitiveType.Char           => "Char"
    case PrimitiveType.Unit              => "Unit"
    case _: PrimitiveType.DayOfWeek      => "DayOfWeek"
    case _: PrimitiveType.Duration       => "Duration"
    case _: PrimitiveType.Instant        => "Instant"
    case _: PrimitiveType.LocalDate      => "LocalDate"
    case _: PrimitiveType.LocalDateTime  => "LocalDateTime"
    case _: PrimitiveType.LocalTime      => "LocalTime"
    case _: PrimitiveType.Month          => "Month"
    case _: PrimitiveType.MonthDay       => "MonthDay"
    case _: PrimitiveType.OffsetDateTime => "OffsetDateTime"
    case _: PrimitiveType.OffsetTime     => "OffsetTime"
    case _: PrimitiveType.Period         => "Period"
    case _: PrimitiveType.Year           => "Year"
    case _: PrimitiveType.YearMonth      => "YearMonth"
    case _: PrimitiveType.ZoneId         => "ZoneId"
    case _: PrimitiveType.ZoneOffset     => "ZoneOffset"
    case _: PrimitiveType.ZonedDateTime  => "ZonedDateTime"
    case _: PrimitiveType.Currency       => "Currency"
  }
}
