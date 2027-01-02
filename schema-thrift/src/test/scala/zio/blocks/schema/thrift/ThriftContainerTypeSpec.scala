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

package zio.blocks.schema.thrift

import org.apache.thrift.protocol._
import org.apache.thrift.transport.TMemoryBuffer
import zio.blocks.chunk.Chunk
import zio.blocks.schema._
import zio.test._

import java.nio.ByteBuffer
import java.time._
import java.util.{Currency, UUID}

/** Checks of the element, key and value types in list and map headers. */
object ThriftContainerTypeSpec extends SchemaBaseSpec {
  final case class Id(value: Long)

  object Id {
    implicit val schema: Schema[Id] = Schema[Long].transform[Id](Id(_), _.value)
  }

  final case class Item(name: String, count: Int)

  object Item {
    implicit val schema: Schema[Item] = Schema.derived
  }

  sealed trait Color

  object Color {
    case object Red   extends Color
    case object Green extends Color

    implicit val schema: Schema[Color] = Schema.derived
  }

  final case class Readings(values: List[Long])

  object Readings {
    implicit val schema: Schema[Readings] = Schema.derived
  }

  final case class Index(entries: Map[String, List[Long]])

  object Index {
    implicit val schema: Schema[Index] = Schema.derived
  }

  final case class Tree(children: List[Tree], named: Map[String, Tree])

  object Tree {
    implicit val schema: Schema[Tree] = Schema.derived
  }

  private def written(write: TProtocol => Unit): Array[Byte] = {
    val buffer = new TMemoryBuffer(64)
    write(new TBinaryProtocol(buffer))
    java.util.Arrays.copyOf(buffer.getArray, buffer.length)
  }

  private def message[A](codec: ThriftCodec[A], bytes: Array[Byte]): String =
    codec.decode(bytes).fold(_.getMessage, value => s"decoded $value")

  private def roundTrips[A](value: A)(implicit schema: Schema[A]): TestResult = {
    val codec  = schema.derive(ThriftFormat)
    val buffer = new TMemoryBuffer(64)
    codec.encodeValue(value, new TCompactProtocol(buffer))
    assertTrue(
      codec.decode(codec.encode(value)) == Right(value),
      codec.decodeValue(new TCompactProtocol(buffer)) == value
    )
  }

  private def emptyList(elemType: Byte): Array[Byte] = written(_.writeListBegin(new TList(elemType, 0)))

  private def emptyMap(keyType: Byte, valueType: Byte): Array[Byte] =
    written(_.writeMapBegin(new TMap(keyType, valueType, 0)))

  def spec: Spec[TestEnvironment, Any] = suite("ThriftContainerTypeSpec")(
    suite("mismatched types")(
      test("rejects list<byte> read as list<i64>") {
        val bytes = Schema[List[Byte]].derive(ThriftFormat).encode(List.fill(8)(1.toByte))
        assertTrue(
          message(Schema[List[Long]].derive(ThriftFormat), bytes) == "Expected Thrift list element type 10, got 3 at: ."
        )
      },
      test("rejects a set with the wrong element type") {
        val bytes = written { p =>
          p.writeSetBegin(new TSet(TType.I64, 1))
          p.writeI64(1L)
        }
        assertTrue(
          message(Schema[Set[Int]].derive(ThriftFormat), bytes) == "Expected Thrift list element type 8, got 10 at: ."
        )
      },
      test("reports the field of a mismatched list") {
        val bytes = written { p =>
          p.writeFieldBegin(new TField("values", TType.LIST, 1))
          p.writeListBegin(new TList(TType.I32, 2))
          p.writeI32(1)
          p.writeI32(2)
          p.writeFieldStop()
        }
        assertTrue(
          message(Schema[Readings].derive(ThriftFormat), bytes) ==
            "Expected Thrift list element type 10, got 8 at: .values"
        )
      },
      test("reports the index of a mismatched nested list") {
        val bytes = written { p =>
          p.writeListBegin(new TList(TType.LIST, 1))
          p.writeListBegin(new TList(TType.BYTE, 1))
          p.writeByte(1)
        }
        assertTrue(
          message(Schema[List[List[Long]]].derive(ThriftFormat), bytes) ==
            "Expected Thrift list element type 10, got 3 at: .at(0)"
        )
      },
      test("rejects a mismatched map key type") {
        val bytes = Schema[Map[Int, Long]].derive(ThriftFormat).encode(Map(1 -> 2L))
        assertTrue(
          message(Schema[Map[Long, Long]].derive(ThriftFormat), bytes) ==
            "Expected Thrift map key type 10, got 8 at: ."
        )
      },
      test("rejects a mismatched map value type") {
        val bytes = Schema[Map[String, Byte]].derive(ThriftFormat).encode(Map("a" -> 1.toByte))
        assertTrue(
          message(Schema[Map[String, Long]].derive(ThriftFormat), bytes) ==
            "Expected Thrift map value type 10, got 3 at: ."
        )
      },
      test("reports the field and map key of a mismatched nested list") {
        val bytes = written { p =>
          p.writeFieldBegin(new TField("entries", TType.MAP, 1))
          p.writeMapBegin(new TMap(TType.STRING, TType.LIST, 1))
          p.writeString("a")
          p.writeListBegin(new TList(TType.BYTE, 1))
          p.writeByte(1)
          p.writeFieldStop()
        }
        assertTrue(
          message(Schema[Index].derive(ThriftFormat), bytes) ==
            """Expected Thrift list element type 10, got 3 at: .entries.atKey("a")"""
        )
      },
      test("rejects mismatched types read with TCompactProtocol") {
        val buffer = new TMemoryBuffer(64)
        Schema[Map[String, Byte]].derive(ThriftFormat).encodeValue(Map("a" -> 1.toByte), new TCompactProtocol(buffer))
        val codec  = Schema[Map[String, Long]].derive(ThriftFormat)
        val result = scala.util.Try(codec.decodeValue(new TCompactProtocol(buffer)))
        assertTrue(result.failed.toOption.map(_.getMessage).contains("Expected Thrift map value type 10, got 3"))
      }
    ),
    suite("valid input")(
      test("accepts any element type in an empty list") {
        val codec = Schema[List[Long]].derive(ThriftFormat)
        assertTrue(
          codec.decode(emptyList(TType.STOP)) == Right(Nil),
          codec.decode(emptyList(TType.VOID)) == Right(Nil),
          codec.decode(emptyList(TType.BYTE)) == Right(Nil),
          codec.decode(emptyList(TType.STRUCT)) == Right(Nil)
        )
      },
      test("accepts any key and value types in an empty map") {
        val codec = Schema[Map[String, Long]].derive(ThriftFormat)
        assertTrue(
          codec.decode(emptyMap(TType.STOP, TType.STOP)) == Right(Map.empty[String, Long]),
          codec.decode(emptyMap(TType.BYTE, TType.STRUCT)) == Right(Map.empty[String, Long])
        )
      },
      test("accepts the TCompactProtocol empty map, which has no key and value types") {
        val buffer = new TMemoryBuffer(8)
        new TCompactProtocol(buffer).writeMapBegin(new TMap(TType.STRING, TType.I64, 0))
        val size  = buffer.length
        val codec = Schema[Map[String, Long]].derive(ThriftFormat)
        assertTrue(size == 1, codec.decodeValue(new TCompactProtocol(buffer)) == Map.empty[String, Long])
      },
      test("accepts a set where a list is expected") {
        val bytes = written { p =>
          p.writeListBegin(new TList(TType.SET, 1))
          p.writeSetBegin(new TSet(TType.I32, 1))
          p.writeI32(7)
        }
        val mapBytes = written { p =>
          p.writeMapBegin(new TMap(TType.SET, TType.SET, 1))
          p.writeSetBegin(new TSet(TType.I32, 1))
          p.writeI32(1)
          p.writeSetBegin(new TSet(TType.I32, 1))
          p.writeI32(2)
        }
        def setField(id: Short): Array[Byte] = written { p =>
          p.writeFieldBegin(new TField("values", TType.SET, id))
          p.writeSetBegin(new TSet(TType.I64, 1))
          p.writeI64(5L)
          p.writeFieldStop()
        }
        val union = Schema.derived[String | List[Long]] // List is case id 2
        assertTrue(
          Schema[List[Set[Int]]].derive(ThriftFormat).decode(bytes) == Right(List(Set(7))),
          Schema[Map[Set[Int], List[Int]]].derive(ThriftFormat).decode(mapBytes) == Right(Map(Set(1) -> List(2))),
          Schema[Readings].derive(ThriftFormat).decode(setField(1)) == Right(Readings(List(5L))),
          union.derive(ThriftFormat).decode(setField(2)) == Right(List(5L))
        )
      },
      test("reads binary as string and string as binary") {
        val binaries = written { p =>
          p.writeListBegin(new TList(TType.STRING, 1))
          p.writeBinary(ByteBuffer.wrap("hi".getBytes("UTF-8")))
        }
        val strings = written { p =>
          p.writeListBegin(new TList(TType.STRING, 1))
          p.writeString("*")
        }
        assertTrue(
          Schema[List[String]].derive(ThriftFormat).decode(binaries) == Right(List("hi")),
          Schema[List[BigInt]].derive(ThriftFormat).decode(strings) == Right(List(BigInt(42)))
        )
      },
      test("reads wrappers labelled struct by 0.0.58 and earlier") {
        val field = written { p =>
          p.writeFieldBegin(new TField("_1", TType.STRUCT, 1))
          p.writeI64(5L)
          p.writeFieldStop()
        }
        val list = written { p =>
          p.writeListBegin(new TList(TType.STRUCT, 1))
          p.writeI64(5L)
        }
        val map = written { p =>
          p.writeMapBegin(new TMap(TType.STRUCT, TType.STRUCT, 1))
          p.writeI64(1L)
          p.writeI64(2L)
        }
        assertTrue(
          Schema[List[Id]].derive(ThriftFormat).decode(list) == Right(List(Id(5L))),
          Schema[Map[Id, Id]].derive(ThriftFormat).decode(map) == Right(Map(Id(1L) -> Id(2L))),
          Schema.derived[Tuple1[Id]].derive(ThriftFormat).decode(field) == Right(Tuple1(Id(5L)))
        )
      }
    ),
    suite("round trips of every element type")(
      test("primitives") {
        roundTrips(List((), ())) &&
        roundTrips(List(true, false)) &&
        roundTrips(List(1.toByte)) &&
        roundTrips(List(1.toShort)) &&
        roundTrips(List(1)) &&
        roundTrips(List(1L)) &&
        roundTrips(List(1.5f)) &&
        roundTrips(List(1.5)) &&
        roundTrips(List('a')) &&
        roundTrips(List("a")) &&
        roundTrips(List(BigInt(1))) &&
        roundTrips(List(BigDecimal("1.5")))
      },
      test("time, UUID and currency types") {
        val dateTime = LocalDateTime.of(2026, 11, 5, 10, 30)
        roundTrips(List(DayOfWeek.MONDAY)) &&
        roundTrips(List(Month.MAY)) &&
        roundTrips(List(Year.of(2026))) &&
        roundTrips(List(YearMonth.of(2026, 11))) &&
        roundTrips(List(MonthDay.of(11, 5))) &&
        roundTrips(List(Period.ofDays(1))) &&
        roundTrips(List(Duration.ofSeconds(1))) &&
        roundTrips(List(Instant.EPOCH)) &&
        roundTrips(List(dateTime.toLocalDate)) &&
        roundTrips(List(dateTime.toLocalTime)) &&
        roundTrips(List(dateTime)) &&
        roundTrips(List(OffsetTime.of(dateTime.toLocalTime, ZoneOffset.UTC))) &&
        roundTrips(List(OffsetDateTime.of(dateTime, ZoneOffset.UTC))) &&
        roundTrips(List(ZonedDateTime.of(dateTime, ZoneId.of("Europe/Berlin")))) &&
        roundTrips(List(ZoneId.of("Europe/Berlin"))) &&
        roundTrips(List(ZoneOffset.ofHours(1))) &&
        roundTrips(List(Currency.getInstance("EUR"))) &&
        roundTrips(List(new UUID(1L, 2L)))
      },
      test("options, eithers, records, variants, wrappers and collections") {
        implicit val pair: Schema[(Int, String)] = Schema.derived
        roundTrips(List(Option(1), None)) &&
        roundTrips(List[Either[String, Int]](Left("a"), Right(1))) &&
        roundTrips(List((1, "a"))) &&
        roundTrips(List(Item("a", 1))) &&
        roundTrips(List[Color](Color.Red, Color.Green)) &&
        roundTrips(List(Id(1L))) &&
        roundTrips(List(List(1), Nil)) &&
        roundTrips(List(Set(1))) &&
        roundTrips(List(Chunk(1))) &&
        roundTrips(List(Map("a" -> 1), Map.empty[String, Int])) &&
        roundTrips(Tree(List(Tree(Nil, Map.empty)), Map("a" -> Tree(Nil, Map.empty))))
      },
      test("DynamicValue elements, keys and values") {
        val int: DynamicValue = new DynamicValue.Primitive(new PrimitiveValue.Int(1))
        roundTrips(List[DynamicValue](int, DynamicValue.Null, new DynamicValue.Sequence(Chunk(int)))) &&
        roundTrips(Map(int -> int))
      },
      test("map keys and values") {
        roundTrips(Map(true -> 1.toByte)) &&
        roundTrips(Map(1.toShort -> 'a')) &&
        roundTrips(Map(1 -> 1L)) &&
        roundTrips(Map(1.5f -> 1.5)) &&
        roundTrips(Map("a" -> BigInt(1))) &&
        roundTrips(Map(Id(1L) -> Id(2L))) &&
        roundTrips(Map(Item("a", 1) -> Option(1))) &&
        roundTrips(Map[Color, List[Boolean]](Color.Red -> List(true))) &&
        roundTrips(Map(() -> Map(1 -> Set("a")))) &&
        roundTrips(Map.empty[Int, Int])
      }
    )
  )
}
