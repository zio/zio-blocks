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
import zio.blocks.schema.{DynamicOptic, PrimitiveType, Reflect, Schema, Validation}
import zio.blocks.typeid.TypeId
import zio.http.{Headers, QueryParams}
import zio.test._

import java.time._
import java.util.Currency

object ParamPrimitiveStringCodecSpec extends ZIOSpecDefault {

  final case class Delivery(orderId: Long, deliverBy: LocalDate, since: Instant, unit: Unit)
  object Delivery {
    implicit val schema: Schema[Delivery] = Schema.derived
  }

  final case class RangeBox(limit: Int)
  object RangeBox {
    implicit val schema: Schema[RangeBox] = Schema.derived
  }

  private def intSchema(validation: Validation[Int]): Schema[Int] =
    new Schema(
      Reflect.Primitive[Binding, Int](
        PrimitiveType.Int(validation),
        TypeId.int,
        Binding.Primitive()
      )
    )

  private def intRange(min: Int, max: Int): Schema[Int] =
    intSchema(Validation.Numeric.Range(Some(min), Some(max)))

  private def stringSchema(validation: Validation[String]): Schema[String] =
    new Schema(
      Reflect.Primitive[Binding, String](
        PrimitiveType.String(validation),
        TypeId.string,
        Binding.Primitive()
      )
    )

  private def doubleSchema(validation: Validation[Double]): Schema[Double] =
    new Schema(
      Reflect.Primitive[Binding, Double](
        PrimitiveType.Double(validation),
        TypeId.double,
        Binding.Primitive()
      )
    )

  private def floatSchema(validation: Validation[Float]): Schema[Float] =
    new Schema(
      Reflect.Primitive[Binding, Float](
        PrimitiveType.Float(validation),
        TypeId.float,
        Binding.Primitive()
      )
    )

  private def stringPattern(regex: String): Schema[String] =
    stringSchema(Validation.String.Pattern(regex))

  private def roundTripsBoth[A](encoded: String, value: A)(implicit schema: Schema[A]): Boolean = {
    val queryCodec  = schema.derive(DefaultQueryFormat)
    val headerCodec = schema.derive(DefaultHeaderFormat)
    QueryParams("v" -> encoded).query[A]("v") == Right(value) &&
    Headers("v" -> encoded).header[A]("v") == Right(value) &&
    queryCodec.encodeToQueryParams(value).getFirst("value").contains(encoded) &&
    headerCodec.encodeToHeaders(value).rawGet("value").contains(encoded)
  }

  private def malformedOnBoth[A](encoded: String, expectedCause: String)(implicit schema: Schema[A]): Boolean =
    QueryParams("v" -> encoded).query[A]("v") == Left(QueryParamError.Malformed("v", encoded, expectedCause)) &&
      Headers("v" -> encoded).header[A]("v") == Left(HeaderError.Malformed("v", encoded, expectedCause))

  def spec: Spec[TestEnvironment, Any] = suite("ParamPrimitiveCodec")(
    suite("java.time, Currency and Unit primitives")(
      test("round-trip through query and header accessors and derived codecs") {
        val offsetDateTime = OffsetDateTime.parse("2026-11-05T10:15:30+01:00")
        val offsetTime     = OffsetTime.parse("10:15:30+01:00")
        val zonedDateTime  = ZonedDateTime.parse("2026-11-05T10:15:30+01:00[Europe/Paris]")
        assertTrue(
          roundTripsBoth("THURSDAY", DayOfWeek.THURSDAY),
          roundTripsBoth("PT1H30M", Duration.ofMinutes(90)),
          roundTripsBoth("2026-11-05T09:15:30Z", Instant.parse("2026-11-05T09:15:30Z")),
          roundTripsBoth("2026-11-05", LocalDate.of(2026, 11, 5)),
          roundTripsBoth("2026-11-05T10:15:30", LocalDateTime.of(2026, 11, 5, 10, 15, 30)),
          roundTripsBoth("10:15:30", LocalTime.of(10, 15, 30)),
          roundTripsBoth("NOVEMBER", Month.NOVEMBER),
          roundTripsBoth("--11-05", MonthDay.of(11, 5)),
          roundTripsBoth("2026-11-05T10:15:30+01:00", offsetDateTime),
          roundTripsBoth("10:15:30+01:00", offsetTime),
          roundTripsBoth("P1Y2M3D", Period.parse("P1Y2M3D")),
          roundTripsBoth("2026", Year.of(2026)),
          roundTripsBoth("2026-11", YearMonth.of(2026, 11)),
          roundTripsBoth("Europe/Paris", ZoneId.of("Europe/Paris")),
          roundTripsBoth("+01:00", ZoneOffset.of("+01:00")),
          roundTripsBoth("2026-11-05T10:15:30+01:00[Europe/Paris]", zonedDateTime),
          roundTripsBoth("()", ())
        )
      },
      test("Currency round-trips through query and header accessors and derived codecs") {
        assertTrue(roundTripsBoth("EUR", Currency.getInstance("EUR")))
      } @@ TestAspect.exceptJS,
      test("derived query and header codecs round-trip a record with the new primitive fields") {
        val codecQuery  = Schema[Delivery].derive(DefaultQueryFormat)
        val codecHeader = Schema[Delivery].derive(DefaultHeaderFormat)
        val value       = Delivery(
          7L,
          LocalDate.of(2026, 11, 5),
          Instant.parse("2026-11-05T09:15:30Z"),
          ()
        )
        val queryParams = codecQuery.encodeToQueryParams(value)
        val headers     = codecHeader.encodeToHeaders(value)
        assertTrue(
          codecQuery.decode(queryParams) == Right(value),
          codecHeader.decode(headers) == Right(value),
          queryParams.getFirst("deliverBy").contains("2026-11-05"),
          queryParams.getFirst("unit").contains("()")
        )
      },
      test("report Malformed for invalid java.time, Currency and Unit values") {
        assertTrue(
          malformedOnBoth[LocalDate]("not-a-date", "Cannot parse 'not-a-date' as LocalDate"),
          malformedOnBoth[Instant]("not-an-instant", "Cannot parse 'not-an-instant' as Instant"),
          malformedOnBoth[Duration]("forever", "Cannot parse 'forever' as Duration"),
          malformedOnBoth[DayOfWeek]("FUNDAY", "Cannot parse 'FUNDAY' as DayOfWeek"),
          malformedOnBoth[Month]("SMARCH", "Cannot parse 'SMARCH' as Month"),
          malformedOnBoth[ZoneId]("Not/AZone", "Cannot parse 'Not/AZone' as ZoneId"),
          malformedOnBoth[Currency]("eu", "Cannot parse 'eu' as Currency"),
          malformedOnBoth[Unit]("no", "Cannot parse 'no' as Unit")
        )
      }
    ),
    suite("Validation")(
      test("query and header accessors enforce numeric Range and String Pattern validation") {
        val range   = intRange(1, 100)
        val pattern = stringPattern("^[a-z]+$")
        assertTrue(
          QueryParams("limit" -> "50").query[Int]("limit")(using range) == Right(50),
          QueryParams("limit" -> "500").query[Int]("limit")(using range) == Left(
            QueryParamError.Malformed("limit", "500", "Validation failed: value 500 not in range")
          ),
          Headers("limit" -> "500").header[Int]("limit")(using range) == Left(
            HeaderError.Malformed("limit", "500", "Validation failed: value 500 not in range")
          ),
          QueryParams("name" -> "alice").query[String]("name")(using pattern) == Right("alice"),
          QueryParams("name" -> "Alice1").query[String]("name")(using pattern) == Left(
            QueryParamError.Malformed("name", "Alice1", "Validation failed: string does not match pattern '^[a-z]+$'")
          ),
          Headers("name" -> "Alice1").header[String]("name")(using pattern) == Left(
            HeaderError.Malformed("name", "Alice1", "Validation failed: string does not match pattern '^[a-z]+$'")
          )
        )
      },
      test("checks every numeric Validation variant") {
        val positive    = intSchema(Validation.Numeric.Positive)
        val negative    = intSchema(Validation.Numeric.Negative)
        val nonPositive = intSchema(Validation.Numeric.NonPositive)
        val nonNegative = intSchema(Validation.Numeric.NonNegative)
        val allowed     = intSchema(Validation.Numeric.Set(Set(1, 2, 3)))
        assertTrue(
          QueryParams("v" -> "1").query[Int]("v")(using positive) == Right(1),
          QueryParams("v" -> "0").query[Int]("v")(using positive) == Left(
            QueryParamError.Malformed("v", "0", "Validation failed: value must be positive")
          ),
          QueryParams("v" -> "-1").query[Int]("v")(using negative) == Right(-1),
          QueryParams("v" -> "0").query[Int]("v")(using negative) == Left(
            QueryParamError.Malformed("v", "0", "Validation failed: value must be negative")
          ),
          QueryParams("v" -> "0").query[Int]("v")(using nonPositive) == Right(0),
          QueryParams("v" -> "1").query[Int]("v")(using nonPositive) == Left(
            QueryParamError.Malformed("v", "1", "Validation failed: value must be non-positive")
          ),
          QueryParams("v" -> "0").query[Int]("v")(using nonNegative) == Right(0),
          QueryParams("v" -> "-1").query[Int]("v")(using nonNegative) == Left(
            QueryParamError.Malformed("v", "-1", "Validation failed: value must be non-negative")
          ),
          QueryParams("v" -> "2").query[Int]("v")(using allowed) == Right(2),
          QueryParams("v" -> "4").query[Int]("v")(using allowed) == Left(
            QueryParamError.Malformed("v", "4", "Validation failed: value 4 not in allowed set")
          )
        )
      },
      test("checks every String Validation variant") {
        val nonEmpty = stringSchema(Validation.String.NonEmpty)
        val empty    = stringSchema(Validation.String.Empty)
        val blank    = stringSchema(Validation.String.Blank)
        val nonBlank = stringSchema(Validation.String.NonBlank)
        val length   = stringSchema(Validation.String.Length(Some(2), Some(4)))
        assertTrue(
          QueryParams("v" -> "a").query[String]("v")(using nonEmpty) == Right("a"),
          QueryParams("v" -> "").query[String]("v")(using nonEmpty) == Left(
            QueryParamError.Malformed("v", "", "Validation failed: string must be non-empty")
          ),
          QueryParams("v" -> "").query[String]("v")(using empty) == Right(""),
          QueryParams("v" -> "a").query[String]("v")(using empty) == Left(
            QueryParamError.Malformed("v", "a", "Validation failed: string must be empty")
          ),
          QueryParams("v" -> "  ").query[String]("v")(using blank) == Right("  "),
          QueryParams("v" -> "a").query[String]("v")(using blank) == Left(
            QueryParamError.Malformed("v", "a", "Validation failed: string must be blank")
          ),
          QueryParams("v" -> "a").query[String]("v")(using nonBlank) == Right("a"),
          QueryParams("v" -> "  ").query[String]("v")(using nonBlank) == Left(
            QueryParamError.Malformed("v", "  ", "Validation failed: string must be non-blank")
          ),
          QueryParams("v" -> "abc").query[String]("v")(using length) == Right("abc"),
          QueryParams("v" -> "a").query[String]("v")(using length) == Left(
            QueryParamError.Malformed("v", "a", "Validation failed: string length 1 not in range [2, 4]")
          ),
          Headers("v" -> "abc").header[String]("v")(using length) == Right("abc"),
          Headers("v" -> "abcde").header[String]("v")(using length) == Left(
            HeaderError.Malformed("v", "abcde", "Validation failed: string length 5 not in range [2, 4]")
          )
        )
      },
      test("treats negative zero as zero and rejects NaN for Float and Double validation") {
        val doubleNegative    = doubleSchema(Validation.Numeric.Negative)
        val doubleNonNegative = doubleSchema(Validation.Numeric.NonNegative)
        val doubleRange       = doubleSchema(Validation.Numeric.Range(Some(0.0d), None))
        val floatPositive     = floatSchema(Validation.Numeric.Positive)
        val floatNonNegative  = floatSchema(Validation.Numeric.NonNegative)
        val floatRange        = floatSchema(Validation.Numeric.Range(Some(0.0f), None))
        assertTrue(
          QueryParams("v" -> "-0.0").query[Double]("v")(using doubleNegative).isLeft,
          QueryParams("v" -> "-0.0").query[Double]("v")(using doubleNonNegative).isRight,
          QueryParams("v" -> "-0.0").query[Double]("v")(using doubleRange).isRight,
          QueryParams("v" -> "NaN").query[Double]("v")(using doubleNonNegative).isLeft,
          QueryParams("v" -> "NaN").query[Double]("v")(using doubleRange).isLeft,
          QueryParams("v" -> "-0.0").query[Float]("v")(using floatPositive).isLeft,
          QueryParams("v" -> "-0.0").query[Float]("v")(using floatNonNegative).isRight,
          QueryParams("v" -> "-0.0").query[Float]("v")(using floatRange).isRight,
          QueryParams("v" -> "NaN").query[Float]("v")(using floatRange).isLeft
        )
      },
      test("truncates large numeric values in Validation error messages") {
        val bigIntRange = new Schema(
          Reflect.Primitive[Binding, BigInt](
            PrimitiveType.BigInt(Validation.Numeric.Range(Some(BigInt(1)), Some(BigInt(10)))),
            TypeId.bigInt,
            Binding.Primitive()
          )
        )
        val longRaw = "9" * 1000
        val error   = QueryParams("v" -> longRaw).query[BigInt]("v")(using bigIntRange).left.toOption.collect {
          case e: QueryParamError.Malformed => e
        }
        assertTrue(
          error.exists(e => !e.message.contains(longRaw)),
          error.exists(e => !e.cause.contains(longRaw)),
          error.exists(_.cause.contains("(1000 chars)"))
        )
      },
      test("reports an invalid Pattern as a Validation error rather than a parse failure") {
        val invalid = stringSchema(Validation.String.Pattern("["))
        val result  = QueryParams("v" -> "abc").query[String]("v")(using invalid)
        assertTrue(
          result == Left(QueryParamError.Malformed("v", "abc", "Validation failed: invalid pattern '['"))
        )
      },
      test("derived codecs enforce Validation on top-level primitives and record fields") {
        val queryRange  = intRange(1, 100).derive(DefaultQueryFormat)
        val headerRange = intRange(1, 100).derive(DefaultHeaderFormat)
        val updatedBox  = Schema[RangeBox]
          .updated(DynamicOptic.root.field("limit")) {
            new Reflect.Updater[Binding] {
              def update[A](reflect: Reflect[Binding, A]): Reflect[Binding, A] =
                reflect match {
                  case primitive: Reflect.Primitive[Binding, ?]
                      if primitive.primitiveType.isInstanceOf[PrimitiveType.Int] =>
                    val typed = primitive.asInstanceOf[Reflect.Primitive[Binding, A]]
                    new Reflect.Primitive[Binding, A](
                      PrimitiveType.Int(Validation.Numeric.Range(Some(1), Some(100))).asInstanceOf[PrimitiveType[A]],
                      typed.typeId,
                      typed.primitiveBinding,
                      typed.doc,
                      typed.modifiers,
                      typed.storedDefaultValue,
                      typed.storedExamples
                    )
                  case other => other
                }
            }
          }
          .get
        val queryBox  = updatedBox.derive(DefaultQueryFormat)
        val headerBox = updatedBox.derive(DefaultHeaderFormat)
        assertTrue(
          queryRange.decode(QueryParams("value" -> "50")) == Right(50),
          queryRange.decode(QueryParams("value" -> "500")).isLeft,
          queryRange
            .decode(QueryParams("value" -> "500"))
            .swap
            .exists(_.message.contains("Validation failed: value 500 not in range")),
          headerRange.decode(Headers("value" -> "500")).isLeft,
          queryBox.decode(QueryParams("limit" -> "50")) == Right(RangeBox(50)),
          queryBox.decode(QueryParams("limit" -> "500")).isLeft,
          queryBox
            .decode(QueryParams("limit" -> "500"))
            .swap
            .exists(_.message.contains("Validation failed: value 500 not in range")),
          headerBox.decode(Headers("limit" -> "500")).isLeft
        )
      }
    ),
    suite("orElse")(
      test("throws on malformed values but returns the default when absent") {
        val queryMalformed  = scala.util.Try(QueryParams("page" -> "abc").queryOrElse[Int]("page", 1))
        val headerMalformed = scala.util.Try(Headers("x-page" -> "abc").headerOrElse[Int]("x-page", 1))
        assertTrue(
          QueryParams.empty.queryOrElse[Int]("page", 1) == 1,
          Headers.empty.headerOrElse[Int]("x-page", 1) == 1,
          queryMalformed.isFailure,
          queryMalformed.failed.toOption.exists(_.isInstanceOf[IllegalArgumentException]),
          headerMalformed.isFailure,
          headerMalformed.failed.toOption.exists(_.isInstanceOf[IllegalArgumentException])
        )
      }
    )
  ) @@ TestAspect.timeout(zio.Duration.fromSeconds(60))
}
