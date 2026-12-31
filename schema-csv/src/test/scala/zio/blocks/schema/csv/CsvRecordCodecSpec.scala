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

import zio.blocks.bytes.ByteSource
import zio.blocks.schema._
import zio.test._

import java.nio.charset.StandardCharsets.UTF_8

object CsvRecordCodecSpec extends SchemaBaseSpec {

  case class Person(name: String, age: Int)

  object Person {
    implicit val schema: Schema[Person] = Schema.derived
  }

  case class Point(x: Double, y: Double, z: Double)

  object Point {
    implicit val schema: Schema[Point] = Schema.derived
  }

  case class SingleField(value: String)

  object SingleField {
    implicit val schema: Schema[SingleField] = Schema.derived
  }

  case class MixedTypes(name: String, age: Int, score: Double, active: Boolean, initial: Char)

  object MixedTypes {
    implicit val schema: Schema[MixedTypes] = Schema.derived
  }

  private def deriveCodec[A](implicit s: Schema[A]): CsvCodec[A] =
    s.derive(CsvFormat)

  private def roundTrip[A](codec: CsvCodec[A], value: A): Either[SchemaError, A] = {
    val bytes = codec.encode(value)
    codec.decode(bytes)
  }

  def spec = suite("CsvRecordCodecSpec")(
    suite("headerNames")(
      test("Person has correct headers") {
        val codec = deriveCodec[Person]
        assertTrue(codec.headerNames == IndexedSeq("name", "age"))
      },
      test("Point has correct headers") {
        val codec = deriveCodec[Point]
        assertTrue(codec.headerNames == IndexedSeq("x", "y", "z"))
      },
      test("SingleField has correct headers") {
        val codec = deriveCodec[SingleField]
        assertTrue(codec.headerNames == IndexedSeq("value"))
      },
      test("MixedTypes has correct headers") {
        val codec = deriveCodec[MixedTypes]
        assertTrue(codec.headerNames == IndexedSeq("name", "age", "score", "active", "initial"))
      }
    ),
    suite("encode")(
      test("Person encodes to CSV row") {
        val codec   = deriveCodec[Person]
        val encoded = new String(codec.encode(Person("Alice", 30)), UTF_8)
        assertTrue(encoded == "Alice,30\r\n")
      },
      test("Person with special characters encodes with quoting") {
        val codec   = deriveCodec[Person]
        val encoded = new String(codec.encode(Person("O'Brien, Jr.", 45)), UTF_8)
        assertTrue(encoded == "\"O'Brien, Jr.\",45\r\n")
      }
    ),
    suite("decode")(
      test("Person decodes from CSV row") {
        val codec  = deriveCodec[Person]
        val result = codec.decode("Alice,30\r\n".getBytes(UTF_8))
        assertTrue(result == Right(Person("Alice", 30)))
      },
      test("Person decodes without trailing newline") {
        val codec  = deriveCodec[Person]
        val result = codec.decode("Bob,25".getBytes(UTF_8))
        assertTrue(result == Right(Person("Bob", 25)))
      },
      test("wrong field count returns error") {
        val codec  = deriveCodec[Person]
        val result = codec.decode("Alice,30,extra".getBytes(UTF_8))
        assertTrue(result.isLeft)
      }
    ),
    suite("round-trip")(
      test("Person round-trips") {
        val codec = deriveCodec[Person]
        val value = Person("Alice", 30)
        assertTrue(roundTrip(codec, value) == Right(value))
      },
      test("Point round-trips") {
        val codec = deriveCodec[Point]
        val value = Point(1.5, 2.7, -3.14)
        assertTrue(roundTrip(codec, value) == Right(value))
      },
      test("SingleField round-trips") {
        val codec = deriveCodec[SingleField]
        val value = SingleField("hello")
        assertTrue(roundTrip(codec, value) == Right(value))
      },
      test("MixedTypes round-trips") {
        val codec = deriveCodec[MixedTypes]
        val value = MixedTypes("Test", 42, 3.14, true, 'X')
        assertTrue(roundTrip(codec, value) == Right(value))
      }
    ),
    suite("custom codec defaults")(
      test("whole-array decoder supports nonzero ranges and ByteSource") {
        val codec: CsvCodec[String] = new CsvCodec[String] {
          val headerNames: IndexedSeq[String]                         = IndexedSeq("value")
          def encode(value: String): Array[Byte]                      = value.getBytes(UTF_8)
          def decode(input: Array[Byte]): Either[SchemaError, String] = Right(new String(input, UTF_8))
        }
        val expected = "alpha,beta\r\n"
        val framed   = ("xx" + expected + "yy").getBytes(UTF_8)
        val from     = 2
        val to       = from + expected.getBytes(UTF_8).length
        assertTrue(
          codec.decode(framed, from, to) == Right(expected),
          codec.decodeFrom(ByteSource(framed, from, to)) == Right(expected)
        )
      }
    )
  )
}
