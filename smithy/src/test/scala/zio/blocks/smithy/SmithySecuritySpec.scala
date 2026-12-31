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

package zio.blocks.smithy

import zio.test._

import scala.util.Try

object SmithySecuritySpec extends ZIOSpecDefault {
  private def parseModel(body: String): Either[SmithyError, SmithyModel] =
    SmithyModel.parse("$version: \"2\"\nnamespace com.example\n" + body)

  def spec = suite("Smithy security and robustness")(
    suite("ShapeId.parse")(
      test("rejects a trailing '#' after the shape name") {
        assertTrue(
          ShapeId.parse("com.example#Order#") ==
            Left("ShapeId must have exactly one '#' separator, got: com.example#Order#")
        )
      },
      test("reports an empty name for 'namespace#'") {
        assertTrue(
          ShapeId.parse("com.example#") == Left("ShapeId name cannot be empty")
        )
      }
    ),
    suite("quoted metadata keys")(
      test("parses quoted metadata keys") {
        val input =
          """$version: "2"
            |metadata "foo.1" = "def"
            |metadata "foo 4" = "x"
            |metadata normal = true
            |namespace com.example
            |string Foo""".stripMargin
        val model = SmithyModel.parse(input).toOption.get
        assertTrue(
          model.metadata == Map(
            "foo.1"  -> NodeValue.String("def"),
            "foo 4"  -> NodeValue.String("x"),
            "normal" -> NodeValue.Boolean(true)
          )
        )
      },
      test("prints non-identifier metadata keys as quoted strings and round-trips") {
        val input =
          """$version: "2"
            |metadata "foo.1" = "def"
            |metadata "foo 4" = "x"
            |metadata normal = true
            |namespace com.example
            |string Foo""".stripMargin
        val model1  = SmithyModel.parse(input).toOption.get
        val printed = model1.prettyPrint
        val model2  = SmithyModel.parse(printed)
        assertTrue(
          printed ==
            """$version: "2"
              |
              |namespace com.example
              |
              |metadata "foo 4" = "x"
              |metadata "foo.1" = "def"
              |metadata normal = true
              |
              |string Foo
              |""".stripMargin,
          model2 == Right(model1)
        )
      },
      test("escapes quotes, backslashes and newlines in quoted metadata keys") {
        val model = SmithyModel(
          "2",
          "com.example",
          Nil,
          Map("a\"b\nc\\d" -> NodeValue.String("v")),
          Nil
        )
        val printed = model.prettyPrint
        assertTrue(
          printed ==
            """$version: "2"
              |
              |namespace com.example
              |
              |metadata "a\"b\nc\\d" = "v"
              |""".stripMargin,
          SmithyModel.parse(printed) == Right(model)
        )
      }
    ),
    suite("unicode string escapes")(
      test("decodes \\uXXXX escapes including surrogate pairs") {
        val input =
          "$version: \"2\"\nnamespace com.example\n" +
            "metadata s = \"a\\u0041b\\u00e9\\uD83D\\uDE00\"\nstring Foo"
        val model = SmithyModel.parse(input).toOption.get
        assertTrue(model.metadata("s") == NodeValue.String("aAb\u00e9\ud83d\ude00"))
      },
      test("rejects an unterminated unicode escape") {
        val result = SmithyModel.parse("$version: \"2\"\nnamespace com.example\nmetadata s = \"a\\u12")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Unterminated unicode escape in string"
        )
      },
      test("rejects a non-hex unicode escape") {
        val result = parseModel("metadata s = \"a\\u00ZZb\"\nstring Foo")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Invalid unicode escape in string"
        )
      },
      test("round-trips control characters escaped as \\uXXXX by the printer") {
        val model = SmithyModel(
          "2",
          "com.example",
          Nil,
          Map("key" -> NodeValue.String("a\u0001b")),
          Nil
        )
        val printed = model.prettyPrint
        assertTrue(
          printed ==
            """$version: "2"
              |
              |namespace com.example
              |
              |metadata key = "a\u0001b"
              |""".stripMargin,
          SmithyModel.parse(printed) == Right(model)
        )
      }
    ),
    suite("nesting depth limits")(
      test("returns a typed Left instead of overflowing on deeply nested arrays") {
        val depth  = 150
        val result =
          SmithyModel.parse(s"$$version: \"2\"\nmetadata deep = ${"[" * depth}1${"]" * depth}\nnamespace com.example")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Maximum nesting depth exceeded (max is 100)"
        )
      },
      test("returns a typed Left instead of overflowing on deeply nested trait values") {
        val depth  = 150
        val result = parseModel(s"@custom(${"{a: " * depth}1${"}" * depth})\nstring Foo")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Maximum nesting depth exceeded (max is 100)"
        )
      },
      test("still accepts node values below the nesting limit") {
        val depth  = 20
        val result = parseModel(s"metadata deep = ${"[" * depth}1${"]" * depth}\nstring Foo")
        assertTrue(result.isRight)
      },
      test("accepts exactly 100 nested arrays and rejects 101") {
        def nested(depth: Int): Either[SmithyError, SmithyModel] =
          parseModel(s"metadata deep = ${"[" * depth}1${"]" * depth}\nstring Foo")
        assertTrue(nested(100).isRight, nested(101).isLeft)
      }
    ),
    suite("printer escaping and validation")(
      test("escapes the version string so it cannot inject IDL statements") {
        val model   = SmithyModel("2\"\nstring Injected", "com.example", Nil, Map.empty, Nil)
        val printed = model.prettyPrint
        assertTrue(
          printed ==
            "$version: \"2\\\"\\nstring Injected\"\n\nnamespace com.example\n",
          SmithyModel.parse(printed) == Right(model)
        )
      },
      test("rejects a namespace containing newlines or invalid segments") {
        val newlineNs = SmithyModel("2", "com.example\nstring Injected", Nil, Map.empty, Nil)
        val emptyNs   = SmithyModel("2", "", Nil, Map.empty, Nil)
        assertTrue(
          Try(newlineNs.prettyPrint).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException]),
          Try(emptyNs.prettyPrint).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException])
        )
      },
      test("rejects shape and member names that are not identifiers") {
        val badShape = SmithyModel(
          "2",
          "com.example",
          Nil,
          Map.empty,
          List(ShapeDefinition("User\nstring Injected", StringShape("User\nstring Injected")))
        )
        val badMember = SmithyModel(
          "2",
          "com.example",
          Nil,
          Map.empty,
          List(
            ShapeDefinition(
              "User",
              StructureShape(
                "User",
                Nil,
                List(MemberDefinition("a\nstring Injected", ShapeId("", "String")))
              )
            )
          )
        )
        assertTrue(
          Try(badShape.prettyPrint).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException]),
          Try(badMember.prettyPrint).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException])
        )
      },
      test("rejects apply targets containing whitespace or injection characters") {
        val bad = SmithyModel(
          "2",
          "com.example",
          Nil,
          Map.empty,
          Nil,
          List(ApplyStatement("User\nstring Injected", List(TraitApplication.required)))
        )
        assertTrue(
          Try(bad.prettyPrint).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException])
        )
      },
      test("writes documentation containing a carriage return as an escaped string trait") {
        val model = SmithyModel(
          "2",
          "com.example",
          Nil,
          Map.empty,
          List(
            ShapeDefinition("Doc", StringShape("Doc", List(TraitApplication.documentation("a\rb"))))
          )
        )
        val printed = model.prettyPrint
        assertTrue(
          printed == "$version: \"2\"\n\nnamespace com.example\n\n@documentation(\"a\\rb\")\nstring Doc\n",
          SmithyModel.parse(printed) == Right(model)
        )
      },
      test("quotes non-ASCII metadata keys and rejects non-ASCII identifiers") {
        val model = SmithyModel(
          "2",
          "com.example",
          Nil,
          Map("\u00e9" -> NodeValue.String("v")),
          Nil
        )
        val printed  = model.prettyPrint
        val badShape = SmithyModel(
          "2",
          "com.example",
          Nil,
          Map.empty,
          List(ShapeDefinition("U\u0308ser", StringShape("U\u0308ser")))
        )
        val badNamespace = SmithyModel("2", "com.ex\u00e4mple", Nil, Map.empty, Nil)
        assertTrue(
          printed == "$version: \"2\"\n\nnamespace com.example\n\nmetadata \"\u00e9\" = \"v\"\n",
          SmithyModel.parse(printed) == Right(model),
          Try(badShape.prettyPrint).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException]),
          Try(badNamespace.prettyPrint).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException])
        )
      }
    )
  )
}
