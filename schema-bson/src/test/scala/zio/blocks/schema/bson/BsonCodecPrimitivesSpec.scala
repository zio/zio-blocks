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

package zio.blocks.schema.bson

import zio.Scope
import zio.blocks.schema._
import zio.blocks.schema.JavaTimeGen._
import zio.test._
import java.time._

/**
 * Comprehensive tests for BSON codec support of all primitive types. Tests
 * include:
 *   - Round-trip encoding/decoding
 *   - Edge cases (min/max values, special values)
 *   - Proper BSON type mapping
 */
object BsonCodecPrimitivesSpec extends SchemaBaseSpec {
  // Note: no explicit Spec ascription so the Env intersection compiles on both
  // Scala 2.13 (`with`) and Scala 3.10 (`&`, where `with` is an error).
  def spec = suite("BsonCodecPrimitivesSpec")(
    test("Unit round-trip") {
      val codec       = BsonSchemaCodec.bsonCodec(Schema.unit)
      val value: Unit = ()
      val bson        = codec.encoder.toBsonValue(value)
      assertTrue(
        bson.isDocument,
        bson.asDocument().isEmpty,
        bson.as[Unit](using codec.decoder) == Right(value)
      )
    },
    test("Boolean round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.boolean)
      check(Gen.boolean) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(
          bson.asBoolean().getValue == x,
          bson.as[Boolean](using codec.decoder) == Right(x)
        )
      }
    },
    test("Byte round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.byte)
      check(Gen.byte) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(
          bson.asInt32().getValue == x,
          bson.as[Byte](using codec.decoder) == Right(x)
        )
      }
    },
    test("Short round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.short)
      check(Gen.short) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(
          bson.asInt32().getValue == x,
          bson.as[Short](using codec.decoder) == Right(x)
        )
      }
    },
    test("Int round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.int)
      check(Gen.int) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(
          bson.asInt32().getValue == x,
          bson.as[Int](using codec.decoder) == Right(x)
        )
      }
    },
    test("Long round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.long)
      check(Gen.long) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(
          bson.asInt64().getValue == x,
          bson.as[Long](using codec.decoder) == Right(x)
        )
      }
    },
    test("Float round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.float)
      check(Gen.float) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[Float](using codec.decoder) == Right(x))
      }
    },
    test("Double round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.double)
      check(Gen.double) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[Double](using codec.decoder) == Right(x))
      }
    },
    test("Char round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.char)
      check(Gen.char) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[Char](using codec.decoder) == Right(x))
      }
    },
    test("String round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.string)
      check(Gen.string) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[String](using codec.decoder) == Right(x))
      }
    },
    test("BigInt round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.bigInt)
      check(Gen.bigInt(BigInt("-" + "9" * 20), BigInt("9" * 20))) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[BigInt](using codec.decoder) == Right(x))
      }
    },
    test("BigDecimal round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.bigDecimal)
      check(Gen.bigDecimal(BigDecimal("-" + "9" * 20), BigDecimal("9" * 20))) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[BigDecimal](using codec.decoder) == Right(x))
      }
    },
    test("DayOfWeek round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.dayOfWeek)
      check(genDayOfWeek) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[DayOfWeek](using codec.decoder) == Right(x))
      }
    },
    test("Duration round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.duration)
      check(genDuration) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[Duration](using codec.decoder) == Right(x))
      }
    },
    test("Instant round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.instant)
      check(genInstant) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[Instant](using codec.decoder) == Right(x))
      }
    },
    test("LocalDate round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.localDate)
      check(genLocalDate) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[LocalDate](using codec.decoder) == Right(x))
      }
    },
    test("LocalDateTime round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.localDateTime)
      check(genLocalDateTime) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[LocalDateTime](using codec.decoder) == Right(x))
      }
    },
    test("LocalTime round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.localTime)
      check(genLocalTime) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[LocalTime](using codec.decoder) == Right(x))
      }
    },
    test("Month round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.month)
      check(genMonth) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[Month](using codec.decoder) == Right(x))
      }
    },
    test("MonthDay round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.monthDay)
      check(genMonthDay) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[MonthDay](using codec.decoder) == Right(x))
      }
    },
    test("OffsetDateTime round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.offsetDateTime)
      check(genOffsetDateTime) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[OffsetDateTime](using codec.decoder) == Right(x))
      }
    },
    test("OffsetTime round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.offsetTime)
      check(genOffsetTime) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[OffsetTime](using codec.decoder) == Right(x))
      }
    },
    test("Period round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.period)
      check(genPeriod) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[Period](using codec.decoder) == Right(x))
      }
    },
    test("Year round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.year)
      check(genYear) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[Year](using codec.decoder) == Right(x))
      }
    },
    test("YearMonth round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.yearMonth)
      check(genYearMonth) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[YearMonth](using codec.decoder) == Right(x))
      }
    },
    test("ZoneId round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.zoneId)
      check(genZoneId) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[ZoneId](using codec.decoder) == Right(x))
      }
    },
    test("ZoneOffset round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.zoneOffset)
      check(genZoneOffset) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[ZoneOffset](using codec.decoder) == Right(x))
      }
    },
    test("ZonedDateTime round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.zonedDateTime)
      check(genZonedDateTime) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[ZonedDateTime](using codec.decoder) == Right(x))
      }
    },
    test("Currency round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.currency)
      check(Gen.currency) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[java.util.Currency](using codec.decoder) == Right(x))
      }
    },
    test("UUID round-trip") {
      val codec = BsonSchemaCodec.bsonCodec(Schema.uuid)
      check(Gen.uuid) { x =>
        val bson = codec.encoder.toBsonValue(x)
        assertTrue(bson.as[java.util.UUID](using codec.decoder) == Right(x))
      }
    }
  )
}
