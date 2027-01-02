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
import zio.blocks.schema._
import zio.test._

import scala.collection.mutable.ArrayBuffer

/**
 * Malformed-input, resource-bound, duplicate-key and canonical-encoding
 * coverage, following the upstream suites of msgpack-java
 * (`UntrustedInputTest`, `PayloadSizeLimitTest`), msgpack-python
 * (`test_limits.py`, `test_except.py`), rmp (decode tests, rmpv depth limit)
 * and kawanet/msgpack-test-suite.
 */
object MessagePackSecuritySpec extends SchemaBaseSpec {

  final case class TwoInts(value1: Int, value2: Int)

  object TwoInts {
    implicit val schema: Schema[TwoInts] = Schema.derived
  }

  final case class Recursive(value: Int, next: Option[Recursive])

  object Recursive {
    implicit val schema: Schema[Recursive] = Schema.derived
  }

  private val dynamicCodec = Schema[DynamicValue].derive(MessagePackFormat)

  private def fromHex(hex: String): Array[Byte] = MessagePackTestUtils.fromHex(hex)

  private def failsWith[A](result: Either[SchemaError, A], expected: String): Boolean =
    result.isLeft && result.left.toOption.exists(_.getMessage.contains(expected))

  private def recursiveBytes(levels: Int): Array[Byte] = {
    val bytes = ArrayBuffer.empty[Byte]
    val map2  = fromHex("82")
    val key1  = fromHex("a576616c7565") // "value"
    val key2  = fromHex("a46e657874")   // "next"
    var i     = 0
    while (i < levels - 1) {
      bytes ++= map2
      bytes ++= key1
      bytes += 1
      bytes ++= key2
      bytes += 0x91.toByte
      i += 1
    }
    bytes ++= map2
    bytes ++= key1
    bytes += 1
    bytes ++= key2
    bytes += 0x90.toByte
    bytes.toArray
  }

  def spec: Spec[Any, Any] = suite("MessagePackSecuritySpec")(
    suite("malformed and truncated input")(
      test("rejects string and binary lengths that exceed the input") {
        val string = MessagePackCodec.stringCodec.decode(fromHex("db7fffffff"))
        val binary = MessagePackCodec.binaryCodec.decode(fromHex("c67fffffff"))
        assertTrue(
          failsWith(string, "String length 2147483647 exceeds remaining bytes 0"),
          failsWith(binary, "Binary length 2147483647 exceeds remaining bytes 0")
        )
      },
      test("rejects malformed char UTF-8 and truncated char strings without leaving the input range") {
        val codec      = MessagePackCodec.charCodec
        val badTwo     = codec.decode(fromHex("a2c341"))
        val badThree   = codec.decode(fromHex("a3e34141"))
        val truncated  = codec.decode(fromHex("a2c3"))
        val truncated3 = codec.decode(fromHex("a3e381"))
        val empty      = codec.decode(fromHex("a0"))
        val sliceBytes = fromHex("00a2c3ff")
        val slice      = codec.decode(sliceBytes, 1, 3)
        assertTrue(
          failsWith(badTwo, "Invalid 2-byte UTF-8 sequence"),
          failsWith(badThree, "Invalid 3-byte UTF-8 sequence"),
          failsWith(truncated, "Unexpected end of input"),
          failsWith(truncated3, "Unexpected end of input"),
          failsWith(empty, "Expected single char, got string of length 0 bytes"),
          failsWith(slice, "Unexpected end of input")
        )
      },
      test("rejects uint8 values outside the Byte range") {
        val codec = MessagePackCodec.byteCodec
        assertTrue(
          failsWith(codec.decode(fromHex("ccc8")), "Value 200 exceeds Byte range"),
          codec.decode(fromHex("cc7f")) == Right(Byte.MaxValue),
          codec.decode(fromHex("d080")) == Right(Byte.MinValue)
        )
      },
      test("rejects negative array32 and map32 counts") {
        assertTrue(
          failsWith(
            Schema[List[Int]].derive(MessagePackFormat).decode(fromHex("ddffffffff")),
            "Array length exceeds maximum (2GB)"
          ),
          failsWith(
            Schema[Map[String, Int]].derive(MessagePackFormat).decode(fromHex("dfffffffff")),
            "Map length exceeds maximum (2GB)"
          )
        )
      },
      test("rejects DynamicValue containers whose declared length exceeds the input") {
        val array = dynamicCodec.decode(fromHex("92a853657175656e6365dd7fffffff"))
        val map   = dynamicCodec.decode(fromHex("92a34d6170dd7fffffff"))
        assertTrue(
          failsWith(array, "exceeds remaining bytes"),
          failsWith(map, "exceeds remaining bytes")
        )
      },
      test("round-trips DynamicValue containers larger than the initial capacity") {
        val ints: Chunk[DynamicValue] =
          Chunk.fromArray(Array.tabulate(100)(i => new DynamicValue.Primitive(new PrimitiveValue.Int(i))))
        val values: List[DynamicValue] = List(0, 1, 16, 17, 100).flatMap { n =>
          val some = ints.take(n)
          List(
            new DynamicValue.Sequence(some),
            new DynamicValue.Record(some.map(v => (v.toString, v))),
            new DynamicValue.Map(some.map(v => (v, v))),
            new DynamicValue.Sequence(Chunk(new DynamicValue.Sequence(some), new DynamicValue.Sequence(some)))
          )
        }
        assertTrue(values.map(v => dynamicCodec.decode(dynamicCodec.encode(v))) == values.map(Right(_)))
      },
      test("rejects invalid UTF-8 strings instead of replacing bytes") {
        val codec       = MessagePackCodec.stringCodec
        val lone        = codec.decode(fromHex("a180"))
        val overlong    = codec.decode(fromHex("a2c080"))
        val surrogate   = codec.decode(fromHex("a3eda080"))
        val tooHigh     = codec.decode(fromHex("a4f4908080"))
        val truncated   = codec.decode(fromHex("a2e282"))
        val validAstral = codec.decode(fromHex("a4f09f9880"))
        assertTrue(
          failsWith(lone, "Invalid UTF-8 in string"),
          failsWith(overlong, "Invalid UTF-8 in string"),
          failsWith(surrogate, "Invalid UTF-8 in string"),
          failsWith(tooHigh, "Invalid UTF-8 in string"),
          failsWith(truncated, "Invalid UTF-8 in string"),
          validAstral == Right("\uD83D\uDE00")
        )
      },
      test("rejects oversized container headers without pre-allocating the declared size") {
        val list = Schema[List[Int]].derive(MessagePackFormat)
        val map  = Schema[Map[String, Int]].derive(MessagePackFormat)
        assertTrue(
          failsWith(list.decode(fromHex("dcffff01")), "Unexpected end of input"),
          failsWith(list.decode(fromHex("dd7fffffff01")), "Unexpected end of input"),
          map.decode(fromHex("deffff01")).isLeft,
          map.decode(fromHex("df7fffffff01")).isLeft
        )
      },
      test("skipValue rejects truncated values and unknown tags") {
        val reader                         = new MessagePackReader()
        def skipError(hex: String): String = {
          val bytes = fromHex(hex)
          reader.reset(bytes, 0, bytes.length)
          val error = scala.util
            .Try(reader.skipValue())
            .failed
            .toOption
            .getOrElse(throw new RuntimeException("skipValue accepted malformed input"))
          error.getMessage
        }
        assertTrue(
          skipError("a56162").contains("String length 5 exceeds remaining bytes 2"),
          skipError("c4050102").contains("Binary length 5 exceeds remaining bytes 2"),
          skipError("ca00").contains("Number length 4 exceeds remaining bytes 1"),
          skipError("c1").contains("Unknown MessagePack type: 193")
        )
      },
      test("readFieldNameEquals does not read past the input limit") {
        val reader    = new MessagePackReader()
        val truncated = fromHex("a36162")
        reader.reset(truncated, 0, truncated.length)
        val truncatedMatch = reader.readFieldNameEquals(Array[Byte](97, 98, 99))
        val padded         = fromHex("a3616263")
        reader.reset(padded, 0, 3)
        val sliceMatch = reader.readFieldNameEquals(Array[Byte](97, 98, 99))
        assertTrue(!truncatedMatch, !sliceMatch)
      },
      test("skipValue enforces the nesting depth limit") {
        val tooDeep = Array.fill(MessagePackReader.MaxNestingDepth + 1)(0x91.toByte)
        val atLimit = Array.fill(MessagePackReader.MaxNestingDepth)(0x91.toByte) ++ Array(0x01.toByte)
        val reader  = new MessagePackReader()
        reader.reset(tooDeep, 0, tooDeep.length)
        val error = scala.util
          .Try(reader.skipValue())
          .failed
          .toOption
          .getOrElse(throw new RuntimeException("skipValue accepted deep input"))
        reader.reset(atLimit, 0, atLimit.length)
        val atLimitAccepted = scala.util.Try(reader.skipValue()).isSuccess
        assertTrue(error.getMessage.contains("Maximum nesting depth"), atLimitAccepted)
      }
    ),
    suite("duplicate map keys")(
      test("rejects a duplicate record field instead of leaving a field at its zero value") {
        val bytes = fromHex("82a676616c75653101a676616c75653102")
        val codec = TwoInts.schema.derive(MessagePackFormat)
        assertTrue(failsWith(codec.decode(bytes), "Duplicate field: value1"))
      },
      test("rejects duplicate keys in Duration, MonthDay, Period, YearMonth and BigDecimal") {
        val durationBytes =
          fromHex("82a77365636f6e647301a77365636f6e647302")
        val monthDayBytes   = fromHex("82a56d6f6e746801a56d6f6e746802")
        val periodBytes     = fromHex("83a5796561727301a5796561727302a46461797303")
        val yearMonthBytes  = fromHex("82a47965617201a47965617202")
        val bigDecimalBytes =
          fromHex("83a9707265636973696f6e01a9707265636973696f6e02a8756e7363616c6564c40200ff")
        assertTrue(
          failsWith(MessagePackCodec.durationCodec.decode(durationBytes), "Duplicate Duration field: seconds"),
          failsWith(MessagePackCodec.monthDayCodec.decode(monthDayBytes), "Duplicate MonthDay field: month"),
          failsWith(MessagePackCodec.periodCodec.decode(periodBytes), "Duplicate Period field: years"),
          failsWith(MessagePackCodec.yearMonthCodec.decode(yearMonthBytes), "Duplicate YearMonth field: year"),
          failsWith(MessagePackCodec.bigDecimalCodec.decode(bigDecimalBytes), "Duplicate BigDecimal field: precision")
        )
      }
    ),
    suite("recursion bounds")(
      test("decodes bounded recursive records and rejects nesting past max depth") {
        val codec                = Schema[Recursive].derive(MessagePackFormat)
        val shallow              = codec.decode(recursiveBytes(4))
        val deep                 = codec.decode(recursiveBytes(300))
        var nested: DynamicValue = new DynamicValue.Primitive(PrimitiveValue.Long(1))
        var i                    = 0
        while (i < 300) {
          nested = new DynamicValue.Sequence(Chunk(nested))
          i += 1
        }
        val dynamic = dynamicCodec.decode(dynamicCodec.encode(nested))
        assertTrue(
          shallow == Right(Recursive(1, Some(Recursive(1, Some(Recursive(1, Some(Recursive(1, None)))))))),
          failsWith(deep, "Maximum nesting depth"),
          failsWith(dynamic, "Maximum nesting depth")
        )
      }
    ),
    suite("canonical encodings")(
      test("decodes all integer format variants for Long") {
        val codec = MessagePackCodec.longCodec
        val cases = Seq(
          0L -> Seq(
            "00",
            "cc00",
            "cd0000",
            "ce00000000",
            "cf0000000000000000",
            "d000",
            "d10000",
            "d200000000",
            "d30000000000000000"
          ),
          127L -> Seq(
            "7f",
            "cc7f",
            "cd007f",
            "ce0000007f",
            "cf000000000000007f",
            "d07f",
            "d1007f",
            "d20000007f",
            "d3000000000000007f"
          ),
          128L -> Seq(
            "cc80",
            "cd0080",
            "ce00000080",
            "cf0000000000000080",
            "d10080",
            "d200000080",
            "d30000000000000080"
          ),
          255L -> Seq(
            "ccff",
            "cd00ff",
            "ce000000ff",
            "cf00000000000000ff",
            "d100ff",
            "d2000000ff",
            "d300000000000000ff"
          ),
          -1L   -> Seq("ff", "d0ff", "d1ffff", "d2ffffffff", "d3ffffffffffffffff"),
          -32L  -> Seq("e0", "d0e0", "d1ffe0", "d2ffffffe0", "d3ffffffffffffffe0"),
          -33L  -> Seq("d0df", "d1ffdf", "d2ffffffdf", "d3ffffffffffffffdf"),
          -128L -> Seq("d080", "d1ff80", "d2ffffff80", "d3ffffffffffffff80")
        )
        assertTrue(cases.forall { case (value, encodings) =>
          encodings.forall(hex => codec.decode(fromHex(hex)) == Right(value))
        })
      },
      test("decodes all string, binary, array and map header variants") {
        val stringCodec = MessagePackCodec.stringCodec
        val binCodec    = MessagePackCodec.binaryCodec
        val listCodec   = Schema[List[Int]].derive(MessagePackFormat)
        val mapCodec    = Schema[Map[String, Int]].derive(MessagePackFormat)
        assertTrue(
          Seq("a161", "d90161", "da000161", "db0000000161").forall(hex =>
            stringCodec.decode(fromHex(hex)) == Right("a")
          ),
          Seq("c40101", "c5000101", "c60000000101").forall(hex =>
            binCodec.decode(fromHex(hex)).map(_.toSeq) == Right(Seq(1))
          ),
          Seq("9101", "dc000101", "dd0000000101").forall(hex => listCodec.decode(fromHex(hex)) == Right(List(1))),
          Seq("81a16101", "de0001a16101", "df00000001a16101").forall(hex =>
            mapCodec.decode(fromHex(hex)) == Right(Map("a" -> 1))
          )
        )
      }
    )
  )
}
