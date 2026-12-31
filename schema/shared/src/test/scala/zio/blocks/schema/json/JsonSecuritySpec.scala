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

package zio.blocks.schema.json

import zio.blocks.schema.{DynamicOptic, Schema, SchemaBaseSpec}
import zio.test._
import java.nio.charset.StandardCharsets.UTF_8

/**
 * Adversarial and RFC 8259 conformance vectors adapted from nst/JSONTestSuite,
 * serde_json's parser tests and Starcounter-Jack/JSON-Patch's prototype
 * protection tests.
 */
object JsonSecuritySpec extends SchemaBaseSpec {
  final case class Chain(next: Option[Chain])

  object Chain {
    implicit val schema: Schema[Chain] = Schema.derived
  }

  def spec: Spec[TestEnvironment, Any] = suite("JsonSecuritySpec")(
    suite("malformed JSON (RFC 8259 / JSONTestSuite n_ vectors)")(
      test("rejects illegal numbers and literals") {
        val invalid = List(
          "01",
          "-01",
          "007",
          "1.",
          ".1",
          "1e",
          "1e+",
          "+1",
          "NaN",
          "Infinity",
          "-Infinity",
          "0x10",
          "1 2"
        )
        assertTrue(invalid.forall(input => Json.parse(input).isLeft))
      },
      test("rejects non-JSON whitespace and unescaped control characters") {
        val invalid = List(
          "[1,\u000b2]",
          "[\u000c]",
          "\"line\nbreak\"",
          "\"tab\tchar\"",
          "\"\u0000\"",
          "[1,]",
          "{\"a\":1,}",
          "{\"a\" 1}",
          "{\"a\":}"
        )
        assertTrue(invalid.forall(input => Json.parse(input).isLeft))
      },
      test("rejects invalid UTF-8 byte sequences") {
        def bytes(values: Int*): Array[Byte] = values.map(_.toByte).toArray
        val invalid                          = List(
          bytes('"', 0xff, '"'),
          bytes('"', 0xc3, 0x28, '"'),
          bytes('"', 0xe0, 0x80, 0xaf, '"'),
          bytes('"', 0xed, 0xa0, 0x80, '"')
        )
        assertTrue(invalid.forall(input => Json.parse(input).isLeft))
      },
      test("rejects lone surrogate escapes and invalid surrogate pairs") {
        assertTrue(
          Json.parse("\"\\ud800\"").isLeft,
          Json.parse("\"\\udc00\"").isLeft,
          Json.parse("\"\\ud800\\ud800\"").isLeft,
          Json.parse("\"\\ud800x\"").isLeft
        )
      },
      test("rejects trailing non-whitespace content") {
        assertTrue(
          Json.parse("null x").isLeft,
          Json.parse("[] []").isLeft,
          Json.parse("{}#").isLeft
        )
      }
    ),
    suite("valid JSON (JSONTestSuite y_ vectors)")(
      test("accepts unicode escapes, surrogate pairs and raw UTF-8") {
        val pair = Json.parse("\"\\ud834\\udd1e\"").toOption.get
        val raw  = Json.parse("\"\uD834\uDD1E\"".getBytes(UTF_8)).toOption.get
        val utf8 =
          Json.parse(Array[Byte]('"', 0xf0.toByte, 0x9d.toByte, 0x84.toByte, 0x9e.toByte, '"'.toByte)).toOption.get
        assertTrue(pair == Json.String("\uD834\uDD1E"), raw == pair, utf8 == pair)
      },
      test("accepts zero, negative zero and exponent forms") {
        assertTrue(
          Json.parse("0").isRight,
          Json.parse("-0").isRight,
          Json.parse("0.5").isRight,
          Json.parse("0e+1").isRight,
          Json.parse("-0.0e-0").isRight
        )
      },
      test("preserves duplicate object keys and lets get select the first") {
        val parsed = Json.parseUnsafe("""{"a":1,"a":2}""").asInstanceOf[Json.Object]
        assertTrue(
          parsed.value.length == 2,
          parsed.get("a").one == Right(Json.Number(1)),
          Json.parse(parsed.print) == Right(parsed)
        )
      }
    ),
    suite("path and prototype-pollution safety")(
      test("prototype-shaped keys round-trip as ordinary object fields") {
        val input =
          """{"__proto__":{"polluted":true},"constructor":{"prototype":{"x":1}},"prototype":"value"}"""
        val json    = Json.parseUnsafe(input)
        val proto   = DynamicOptic.root.field("__proto__").field("polluted")
        val updated = json.set(proto, Json.False)
        assertTrue(
          json.get("__proto__").get("polluted").as[Boolean] == Right(true),
          json.get("constructor").get("prototype").get("x").as[BigDecimal] == Right(BigDecimal(1)),
          json.get("prototype").as[String] == Right("value"),
          updated.get("__proto__").get("polluted").as[Boolean] == Right(false),
          updated.get("constructor").get("prototype").get("x").as[BigDecimal] == Right(BigDecimal(1)),
          Json.parse(json.print) == Right(json),
          Json.parse(updated.print) == Right(updated)
        )
      },
      test("JSON Patch paths treat ~0, ~1, slashes and prototype names as literal field names") {
        val source = Json.parseUnsafe(
          """{"a~1b":1,"a/b":2,"~0":3,"a~0b":4,"__proto__":{"x":1},"constructor":5,".dot":[1]}"""
        )
        val updated = source
          .set(DynamicOptic.root.field("a~1b"), Json.Number(10))
          .set(DynamicOptic.root.field("a/b"), Json.Number(20))
          .set(DynamicOptic.root.field("~0"), Json.Number(30))
          .set(DynamicOptic.root.field("a~0b"), Json.Number(40))
          .set(DynamicOptic.root.field("__proto__").field("x"), Json.Number(2))
        val patch  = JsonPatch.diff(source, updated)
        val result = patch.apply(source)
        assertTrue(
          result == Right(updated),
          updated.get("a~1b").as[BigDecimal] == Right(BigDecimal(10)),
          updated.get("a/b").as[BigDecimal] == Right(BigDecimal(20)),
          updated.get("~0").as[BigDecimal] == Right(BigDecimal(30)),
          updated.get("a~0b").as[BigDecimal] == Right(BigDecimal(40)),
          updated.get("__proto__").get("x").as[BigDecimal] == Right(BigDecimal(2)),
          updated.get("constructor").as[BigDecimal] == Right(BigDecimal(5))
        )
      },
      test("JSON Patch keeps prototype-shaped keys through object and nested edits") {
        val source = Json.parseUnsafe("""{"__proto__":{"a":1},"constructor":{"prototype":{"b":2}}}""")
        val target = Json.parseUnsafe("""{"__proto__":{"a":2,"c":3},"constructor":{"prototype":{"b":4}}}""")
        val patch  = JsonPatch.diff(source, target)
        assertTrue(
          patch.apply(source) == Right(target),
          patch.apply(source).exists(_.get("__proto__").get("c").as[BigDecimal] == Right(BigDecimal(3)))
        )
      }
    ),
    suite("resource limits")(
      test("rejects deeply nested arrays with a typed error instead of stack overflow") {
        val deep   = "[" * 100000
        val result = Json.parse(deep)
        assertTrue(result.isLeft, result.left.exists(_.message.contains("nesting depth exceeded 'maxDepth'")))
      },
      test("rejects deeply nested objects with a typed error instead of stack overflow") {
        val deep   = "{\"a\":" * 1500 + "1" + "}" * 1500
        val result = Json.parse(deep)
        assertTrue(result.isLeft, result.left.exists(_.message.contains("nesting depth exceeded 'maxDepth'")))
      },
      test("accepts nesting well below the limit") {
        val depth = 500
        val json  = "[" * depth + "0" + "]" * depth
        assertTrue(Json.parse(json).isRight)
      },
      test("ReaderConfig maxDepth bounds Json and derived recursive codecs") {
        val config = ReaderConfig.withMaxDepth(2)
        assertTrue(
          Json.parse("[[1]]", config).isRight,
          Json.parse("[[[1]]]", config).isLeft,
          implicitly[Schema[Chain]].jsonCodec.decode("""{"next":{"next":null}}""", config).isRight,
          implicitly[Schema[Chain]].jsonCodec.decode("""{"next":{"next":{"next":null}}}""", config).isLeft
        )
      },
      test("rejects deep derived recursion at the configured limit") {
        val depth  = 100
        val json   = "{\"next\":" * depth + "null" + "}" * depth
        val result =
          implicitly[Schema[Chain]].jsonCodec.decode(json, ReaderConfig.withMaxDepth(5))
        assertTrue(result.isLeft, result.left.exists(_.message.contains("nesting depth exceeded 'maxDepth'")))
      }
    )
  )
}
