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

package zio.blocks.schema.toon

import zio.blocks.chunk.Chunk
import zio.blocks.schema._
import zio.blocks.schema.toon.ToonTestUtils._
import zio.test._

/**
 * Hardening coverage compared with toon-format/toon reference tests and spec.
 */
object ToonHardeningSpec extends SchemaBaseSpec {

  case class Names(values: List[String])
  object Names { implicit val schema: Schema[Names] = Schema.derived }

  case class Row(name: String)
  object Row { implicit val schema: Schema[Row] = Schema.derived }

  case class Rows(items: List[Row])
  object Rows { implicit val schema: Schema[Rows] = Schema.derived }

  case class WeirdKeys(@Modifier.rename("a[b") ab: Int, @Modifier.rename("a{b") brace: Int)
  object WeirdKeys { implicit val schema: Schema[WeirdKeys] = Schema.derived }

  case class Server(host: String, port: Int)
  object Server { implicit val schema: Schema[Server] = Schema.derived }

  private def messageOf[A](result: Either[SchemaError, A]): String =
    result.fold(_.getMessage, _ => "")

  def spec: Spec[TestEnvironment, Any] = suite("ToonHardeningSpec")(
    suite("malformed headers")(
      test("rejects a negative array length") {
        val result = ToonCodec.dynamicValueCodec.decode("items[-1]:\n  - a\n", ReaderConfig)
        assertTrue(messageOf(result) == "Invalid array length: -1 (line: 1, column: 11) at: .")
      },
      test("rejects an empty array length") {
        val result = ToonCodec.dynamicValueCodec.decode("items[]: 1\n", ReaderConfig)
        assertTrue(messageOf(result) == "Empty array length (line: 1, column: 10) at: .")
      },
      test("rejects an overflowing array length") {
        val result = ToonCodec.dynamicValueCodec.decode("items[999999999999999999999]: 1\n", ReaderConfig)
        assertTrue(messageOf(result) == "Invalid array length: 999999999999999999999 (line: 1, column: 31) at: .")
      },
      test("rejects an unclosed tabular field list") {
        val result = ToonCodec.dynamicValueCodec.decode("items[1]{id,name: 1\n", ReaderConfig)
        assertTrue(messageOf(result) == "Expected closing } in field list (line: 1, column: 19) at: .")
      },
      test("parses an indented array header") {
        decodeDynamic(
          "outer:\n  nums[2]: 1,2",
          record("outer" -> record("nums" -> DynamicValue.Sequence(Chunk(dynamicInt(1), dynamicInt(2)))))
        )
      },
      test("preserves a tab delimiter in an array header") {
        decodeDynamic(
          "tags[3\t]: a\tb\tc",
          record("tags" -> DynamicValue.Sequence(Chunk(dynamicStr("a"), dynamicStr("b"), dynamicStr("c"))))
        )
      },
      test("preserves a pipe delimiter in an array header") {
        decodeDynamic(
          "tags[3|]: a|b|c",
          record("tags" -> DynamicValue.Sequence(Chunk(dynamicStr("a"), dynamicStr("b"), dynamicStr("c"))))
        )
      }
    ),
    suite("strict escape validation in inline and tabular contexts")(
      test("rejects unknown escape in an inline array in strict mode") {
        val codec  = Schema[Names].derive(ToonFormat)
        val result = codec.decode("values[1]: \"a\\q\"", ReaderConfig)
        assertTrue(result.isLeft && messageOf(result).contains("Invalid escape: \\q"))
      },
      test("keeps unknown escape in an inline array in non-strict mode") {
        val codec  = Schema[Names].derive(ToonFormat)
        val result = codec.decode("values[1]: \"a\\q\"", ReaderConfig.withStrict(false))
        assertTrue(result == Right(Names(List("a\\q"))))
      },
      test("rejects unknown escape in a tabular row in strict mode") {
        val codec  = Schema[Rows].derive(ToonFormat)
        val result = codec.decode("items[1]{name}:\n  \"a\\q\"", ReaderConfig)
        assertTrue(result.isLeft && messageOf(result).contains("Invalid escape: \\q"))
      },
      test("keeps unknown escape in a tabular row in non-strict mode") {
        val codec  = Schema[Rows].derive(ToonFormat)
        val result = codec.decode("items[1]{name}:\n  \"a\\q\"", ReaderConfig.withStrict(false))
        assertTrue(result == Right(Rows(List(Row("a\\q")))))
      },
      test("rejects a trailing backslash escape in a quoted inline value") {
        val codec  = Schema[Names].derive(ToonFormat)
        val result = codec.decode("values[1]: \"a\\\"", ReaderConfig)
        assertTrue(result.isLeft)
      }
    ),
    suite("indentation depth bounds")(
      test("fixed max depth rejects very deep input cleanly") {
        val levels = ToonReader.MaxDepth + 2
        val sb     = new java.lang.StringBuilder
        var i      = 0
        while (i < levels) {
          sb.append(" " * (i * 2)).append("k:\n")
          i += 1
        }
        sb.append(" " * (levels * 2)).append("v\n")
        val result = ToonCodec.dynamicValueCodec.decode(sb.toString, ReaderConfig)
        assertTrue(result.isLeft) &&
        assertTrue(messageOf(result).contains(s"Maximum nesting depth ${ToonReader.MaxDepth} exceeded"))
      }
    ),
    suite("prototype-like keys and escapes are data")(
      test("__proto__ and dotted prototype keys round-trip as literal record fields") {
        val value = record(
          "__proto__"                  -> record("polluted" -> dynamicBoolean(true)),
          "payload.__proto__.polluted" -> dynamicBoolean(false)
        )
        val codec   = ToonCodec.dynamicValueCodec
        val encoded = codec.encodeToString(value)
        val decoded = codec.decode(encoded)
        assertTrue(decoded == Right(value))
      },
      test("strings containing newlines, tabs, quotes, backslashes and delimiters round-trip") {
        val codec = Schema[Names].derive(ToonFormat)
        val value = Names(List("line1\nline2", "tab\there", "quote\"here", "back\\slash", "a,b", "a|b"))
        val text  = codec.encodeToString(value)
        val back  = codec.decode(text)
        assertTrue(back == Right(value))
      },
      test("quoted keys with unmatched bracket and brace characters round-trip") {
        val dynamicValue = record(
          "a[b" -> dynamicInt(1),
          "a{b" -> dynamicInt(2),
          "a]b" -> dynamicInt(3),
          "a}b" -> dynamicInt(4)
        )
        val dynamicCodec = ToonCodec.dynamicValueCodec
        val dynamicText  = dynamicCodec.encodeToString(dynamicValue)
        val derivedCodec = Schema[WeirdKeys].derive(ToonFormat)
        val derivedValue = WeirdKeys(1, 2)
        val derivedText  = derivedCodec.encodeToString(derivedValue)
        assertTrue(dynamicText == "\"a[b\": 1\n\"a{b\": 2\n\"a]b\": 3\n\"a}b\": 4") &&
        assertTrue(dynamicCodec.decode(dynamicText) == Right(dynamicValue)) &&
        assertTrue(derivedCodec.decode(derivedText) == Right(derivedValue))
      }
    ),
    suite("error handling")(
      test("unterminated string fails") {
        val codec  = Schema[Names].derive(ToonFormat)
        val result = codec.decode("values[1]: \"unterminated", ReaderConfig)
        assertTrue(result.isLeft && messageOf(result).contains("Unterminated string"))
      },
      test("missing colon fails") {
        val codec  = ToonCodec.dynamicValueCodec
        val result = codec.decode("outer:\n  inner: 1\n  badline\n", ReaderConfig)
        assertTrue(result.isLeft) && assertTrue(messageOf(result).contains("Expected key:value, no colon found"))
      },
      test("primitive errors report the line and column of the bad value") {
        val codec  = Schema[Server].derive(ToonFormat)
        val result = codec.decode("host: ok\nport: bad", ReaderConfig)
        assertTrue(messageOf(result) == "Expected int, got: bad (line: 2, column: 7) at: .port")
      },
      test("structural errors report the line and column") {
        val codec  = Schema[Server].derive(ToonFormat)
        val result = codec.decode("host: ok\nbadline", ReaderConfig)
        assertTrue(
          messageOf(result).contains("Expected key:value, no colon found"),
          messageOf(result).contains("(line: 2, column: 1)")
        )
      }
    )
  )
}
