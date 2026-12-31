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

import zio.blocks.chunk.Chunk
import zio.blocks.schema.{DynamicSchema, DynamicValue, PrimitiveValue, Schema}
import zio.blocks.schema.DynamicValue.{Primitive, Record, Sequence, Variant}
import zio.blocks.schema.DynamicValueGen.genDynamicValue
import zio.test._

object MessagePackDynamicValueSpec extends ZIOSpecDefault {

  private val codec = Schema[DynamicValue].derive(MessagePackFormat)

  def spec: Spec[Any, Nothing] = suite("MessagePackDynamicValueSpec")(
    suite("DynamicValue roundtrip")(
      test("arbitrary DynamicValue roundtrips") {
        check(genDynamicValue) { value =>
          val encoded = codec.encode(value)
          val decoded = codec.decode(encoded)
          assertTrue(decoded == Right(value))
        }
      },
      test("Primitive Unit") {
        val value   = Primitive(PrimitiveValue.Unit)
        val encoded = codec.encode(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("Primitive Boolean") {
        check(Gen.boolean) { b =>
          val value   = Primitive(PrimitiveValue.Boolean(b))
          val encoded = codec.encode(value)
          val decoded = codec.decode(encoded)
          assertTrue(decoded == Right(value))
        }
      },
      test("Primitive Long") {
        check(Gen.long) { l =>
          val value   = Primitive(PrimitiveValue.Long(l))
          val encoded = codec.encode(value)
          val decoded = codec.decode(encoded)
          assertTrue(decoded == Right(value))
        }
      },
      test("Primitive String") {
        check(Gen.alphaNumericStringBounded(0, 100)) { s =>
          val value   = Primitive(PrimitiveValue.String(s))
          val encoded = codec.encode(value)
          val decoded = codec.decode(encoded)
          assertTrue(decoded == Right(value))
        }
      },
      test("Primitive Float") {
        check(Gen.float) { f =>
          val value   = Primitive(PrimitiveValue.Float(f))
          val encoded = codec.encode(value)
          val decoded = codec.decode(encoded)
          assertTrue(decoded == Right(value))
        }
      },
      test("Primitive Double") {
        check(Gen.double) { d =>
          val value   = Primitive(PrimitiveValue.Double(d))
          val encoded = codec.encode(value)
          val decoded = codec.decode(encoded)
          assertTrue(decoded == Right(value))
        }
      },
      test("Primitive BigInt") {
        check(Gen.bigInt(BigInt(-1000000000), BigInt(1000000000))) { bi =>
          val value   = Primitive(PrimitiveValue.BigInt(bi))
          val encoded = codec.encode(value)
          val decoded = codec.decode(encoded)
          assertTrue(decoded == Right(value))
        }
      },
      test("Primitive BigDecimal") {
        check(Gen.bigDecimal(BigDecimal(-1000000), BigDecimal(1000000))) { bd =>
          val value   = Primitive(PrimitiveValue.BigDecimal(bd))
          val encoded = codec.encode(value)
          val decoded = codec.decode(encoded)
          assertTrue(decoded == Right(value))
        }
      },
      test("Record") {
        val value = Record(
          Chunk(
            ("name", Primitive(PrimitiveValue.String("test"))),
            ("age", Primitive(PrimitiveValue.Int(42)))
          )
        )
        val encoded = codec.encode(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("Sequence") {
        val value = Sequence(
          Chunk(
            Primitive(PrimitiveValue.Int(1)),
            Primitive(PrimitiveValue.String("two")),
            Primitive(PrimitiveValue.Boolean(true))
          )
        )
        val encoded = codec.encode(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("Variant") {
        val value   = Variant("SomeCase", Primitive(PrimitiveValue.String("inner")))
        val encoded = codec.encode(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("Map with string keys") {
        val value = DynamicValue.Map(
          Chunk(
            (Primitive(PrimitiveValue.String("key1")), Primitive(PrimitiveValue.Int(1))),
            (Primitive(PrimitiveValue.String("key2")), Primitive(PrimitiveValue.Int(2)))
          )
        )
        val encoded = codec.encode(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("Map with int keys") {
        val value = DynamicValue.Map(
          Chunk(
            (Primitive(PrimitiveValue.Int(1)), Primitive(PrimitiveValue.String("one"))),
            (Primitive(PrimitiveValue.Int(2)), Primitive(PrimitiveValue.String("two")))
          )
        )
        val encoded = codec.encode(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("nested Record") {
        val value = Record(
          Chunk(
            (
              "outer",
              Record(
                Chunk(
                  ("inner", Primitive(PrimitiveValue.String("value")))
                )
              )
            )
          )
        )
        val encoded = codec.encode(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("nested Sequence") {
        val value = Sequence(
          Chunk(
            Sequence(Chunk(Primitive(PrimitiveValue.Int(1)))),
            Sequence(Chunk(Primitive(PrimitiveValue.Int(2))))
          )
        )
        val encoded = codec.encode(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("DynamicSchema round-trips with its primitive types and variants intact") {
        final case class Two(a: Int, b: String)
        object Two {
          implicit val schema: Schema[Two] = Schema.derived
        }
        val stored      = Schema[Two].toDynamicSchema
        val schemaCodec = Schema[DynamicSchema].derive(MessagePackFormat)
        val encoded     = schemaCodec.encode(stored)
        val decoded     = schemaCodec.decode(encoded)
        assertTrue(decoded == Right(stored))
      }
    )
  )

}
