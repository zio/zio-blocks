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

import org.bson.{
  BsonBinaryReader,
  BsonDateTime,
  BsonDocument,
  BsonDocumentReader,
  BsonDouble,
  BsonInt32,
  BsonNull,
  BsonReader,
  BsonString,
  BsonValue
}
import zio.blocks.schema._
import zio.blocks.schema.json.Json
import zio.test._

import java.nio.ByteBuffer
import java.time._
import java.util.{Currency, UUID}

/**
 * Malformed-input, type-validation and safe-error coverage, following the
 * shared BSON corpus decodeErrors (mongo-python-driver `test_bson_corpus.py`,
 * mongo-java-driver `GenericBsonTest` / `TestBSONCorpus`), MongoDB Node
 * `bson_corpus.spec.test.js`, and bson-rust's fuzz/nesting tests.
 */
object BsonCodecSecuritySpec extends SchemaBaseSpec {

  final case class WithId(id: UUID)

  object WithId {
    implicit val schema: Schema[WithId] = Schema.derived
  }

  final case class WithChar(c: Char)

  object WithChar {
    implicit val schema: Schema[WithChar] = Schema.derived
  }

  final case class WithNumbers(b: Byte, s: Short)

  object WithNumbers {
    implicit val schema: Schema[WithNumbers] = Schema.derived
  }

  final case class WithBigInt(n: BigInt)

  object WithBigInt {
    implicit val schema: Schema[WithBigInt] = Schema.derived
  }

  final case class WithJson(j: Json)

  object WithJson {
    implicit val schema: Schema[WithJson] = Schema.derived
  }

  final case class Item(name: String)

  object Item {
    implicit val schema: Schema[Item] = Schema.derived
  }

  private def fromHex(hex: String): Array[Byte] = {
    val clean = hex.replaceAll("\\s", "")
    clean.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray
  }

  private def decodeWithReader[A](codec: BsonCodec[A], doc: BsonDocument): Either[BsonDecoder.Error, A] = {
    val reader = new BsonDocumentReader(doc)
    try codec.decoder.decode(reader)
    finally reader.close()
  }

  def spec: Spec[TestEnvironment, Any] = suite("BsonCodecSecuritySpec")(
    suite("parser failures become Left errors")(
      test("malformed UUID, Currency, ZoneId and java.time strings return Left") {
        val uuid     = Schema[UUID].derive(BsonCodecDeriver)
        val currency = Schema[Currency].derive(BsonCodecDeriver)
        val zoneId   = Schema[ZoneId].derive(BsonCodecDeriver)
        val day      = Schema[DayOfWeek].derive(BsonCodecDeriver)
        val month    = Schema[Month].derive(BsonCodecDeriver)
        val year     = Schema[Year].derive(BsonCodecDeriver)
        val duration = Schema[Duration].derive(BsonCodecDeriver)
        assertTrue(
          uuid.decoder.fromBsonValue(new BsonString("not-a-uuid")).isLeft,
          currency.decoder.fromBsonValue(new BsonString("NOT")).isLeft,
          zoneId.decoder.fromBsonValue(new BsonString("Mars/Olympus")).isLeft,
          day.decoder.fromBsonValue(new BsonString("friday")).isLeft,
          month.decoder.fromBsonValue(new BsonString("november")).isLeft,
          year.decoder.fromBsonValue(new BsonString("not-a-year")).isLeft,
          duration.decoder.fromBsonValue(new BsonString("not-a-duration")).isLeft
        )
      },
      test("a record field parser failure carries the field path through decode") {
        val codec = WithId.schema.derive(BsonCodecDeriver)
        val doc   = new BsonDocument("id", new BsonString("not-a-uuid"))
        val value = codec.decoder.fromBsonValue(doc)
        val read  = decodeWithReader(codec, doc)
        assertTrue(
          value.isLeft && value.left.toOption.exists(_.render.contains(".id")),
          read.isLeft && read.left.toOption.exists(_.render.contains(".id"))
        )
      },
      test("malformed BigInt and unsupported Json fields carry the field path") {
        val bigIntCodec = WithBigInt.schema.derive(BsonCodecDeriver)
        val bigDoc      = new BsonDocument("n", new BsonString("not-a-number"))
        val bigValue    = bigIntCodec.decoder.fromBsonValue(bigDoc)
        val bigRead     = decodeWithReader(bigIntCodec, bigDoc)
        val jsonCodec   = WithJson.schema.derive(BsonCodecDeriver)
        val jsonDoc     = new BsonDocument("j", new BsonDateTime(0L))
        val jsonValue   = jsonCodec.decoder.fromBsonValue(jsonDoc)
        val jsonRead    = decodeWithReader(jsonCodec, jsonDoc)
        assertTrue(
          bigValue.isLeft && bigValue.left.toOption.exists(_.render.contains(".n")),
          bigRead.isLeft && bigRead.left.toOption.exists(_.render.contains(".n")),
          jsonValue.isLeft && jsonValue.left.toOption.exists(_.render.contains(".j")),
          jsonRead.isLeft && jsonRead.left.toOption.exists(_.render.contains(".j"))
        )
      }
    ),
    suite("wrong types and primitive validation")(
      test("wrong BSON types return Left through both decode paths") {
        val codec = WithId.schema.derive(BsonCodecDeriver)
        val doc   = new BsonDocument("id", new BsonInt32(7))
        val value = codec.decoder.fromBsonValue(doc)
        val read  = decodeWithReader(codec, doc)
        assertTrue(
          value.isLeft && value.left.toOption.exists(_.render.contains(".id")),
          read.isLeft && read.left.toOption.exists(_.render.contains(".id"))
        )
      },
      test("Char rejects a string that is not one character") {
        val codec = WithChar.schema.derive(BsonCodecDeriver)
        val doc   = new BsonDocument("c", new BsonString("ab"))
        val value = codec.decoder.fromBsonValue(doc)
        val read  = decodeWithReader(codec, doc)
        assertTrue(
          value.isLeft && value.left.toOption.exists(_.message.contains("Expected single character string")),
          read.isLeft && read.left.toOption.exists(_.message.contains("Expected single character string"))
        )
      },
      test("Byte and Short reject out-of-range INT32 values and accept boundaries") {
        val byteCodec  = Schema[Byte].derive(BsonCodecDeriver)
        val shortCodec = Schema[Short].derive(BsonCodecDeriver)
        val codec      = WithNumbers.schema.derive(BsonCodecDeriver)
        val bad        = new BsonDocument("b", new BsonInt32(300)).append("s", new BsonInt32(70000))
        val low        = new BsonDocument("b", new BsonInt32(-128)).append("s", new BsonInt32(-32768))
        val high       = new BsonDocument("b", new BsonInt32(127)).append("s", new BsonInt32(32767))
        val valueBad   = codec.decoder.fromBsonValue(bad)
        val readBad    = decodeWithReader(codec, bad)
        assertTrue(
          byteCodec.decoder.fromBsonValue(new BsonInt32(300)).isLeft,
          shortCodec.decoder.fromBsonValue(new BsonInt32(70000)).isLeft,
          valueBad.isLeft && valueBad.left.toOption.exists(_.render.contains(".b")),
          readBad.isLeft && readBad.left.toOption.exists(_.render.contains(".b")),
          codec.decoder.fromBsonValue(low) == Right(WithNumbers(-128, -32768)),
          codec.decoder.fromBsonValue(high) == Right(WithNumbers(127, 32767)),
          decodeWithReader(codec, low) == Right(WithNumbers(-128, -32768))
        )
      }
    ),
    suite("malformed raw BSON input")(
      test("malformed documents from the shared BSON corpus fail cleanly through BsonReader") {
        val codec     = Item.schema.derive(BsonCodecDeriver)
        val malformed = Seq(
          "0400000000",                          // document size smaller than minimum
          "0500000001",                          // missing EOO terminator
          "0c0000000200000000000000",            // string length 0 with missing payload
          "0b000000026669656c6400",              // truncated field name
          "090000001061000500",                  // truncated int32 field value
          "1000000002610004000000616263ff00",    // invalid UTF-8 in string
          "120000000200ffffffff666f6f6261720000" // negative string length
        )
        val outcomes = malformed.map { hex =>
          val bytes = fromHex(hex)
          scala.util.Try {
            val reader = new BsonBinaryReader(ByteBuffer.wrap(bytes))
            try codec.decoder.decode(reader)
            finally reader.close()
          }
        }
        assertTrue(outcomes.forall(t => t.isSuccess && t.get.isLeft))
      },
      test("a custom decoder exception is converted to Left, including StackOverflowError") {
        val throwing = new BsonDecoder[String] {
          def decodeUnsafe(
            reader: BsonReader,
            trace: List[BsonTrace],
            ctx: BsonDecoder.BsonDecoderContext
          ): String = throw new IllegalArgumentException("boom")
          def fromBsonValueUnsafe(
            value: BsonValue,
            trace: List[BsonTrace],
            ctx: BsonDecoder.BsonDecoderContext
          ): String = throw new IllegalStateException("boom")
        }
        val overflowing = new BsonDecoder[String] {
          def decodeUnsafe(
            reader: BsonReader,
            trace: List[BsonTrace],
            ctx: BsonDecoder.BsonDecoderContext
          ): String = throw new StackOverflowError()
          def fromBsonValueUnsafe(
            value: BsonValue,
            trace: List[BsonTrace],
            ctx: BsonDecoder.BsonDecoderContext
          ): String = throw new StackOverflowError()
        }
        val reader         = new BsonDocumentReader(new BsonDocument())
        val overflowReader = new BsonDocumentReader(new BsonDocument())
        try {
          val a = throwing.decode(reader)
          val b = throwing.fromBsonValue(new BsonDouble(1.0))
          val c = overflowing.fromBsonValue(new BsonNull())
          val d = overflowing.decode(overflowReader)
          assertTrue(
            a.isLeft && a.left.toOption.exists(_.message.contains("boom")),
            b.isLeft && b.left.toOption.exists(_.message.contains("boom")),
            c.isLeft && c.left.toOption.exists(_.message.contains("Maximum recursion depth exceeded")),
            d.isLeft && d.left.toOption.exists(_.message.contains("Maximum recursion depth exceeded"))
          )
        } finally {
          reader.close()
          overflowReader.close()
        }
      }
    )
  )
}
