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

/**
 * Tests for the Smithy 2.0 IDL constructs listed in the Smithy specification
 * (`docs/source-2.0/spec/idl.rst`): member defaults, text blocks, inline
 * operation input/output, mixins, target elision, `use`-imported traits and
 * string escapes.
 */
object SmithyV2ConstructsSpec extends ZIOSpecDefault {

  private val header = "$version: \"2\"\nnamespace com.example\n\n"

  private def parse(body: String): Either[SmithyError, SmithyModel] =
    SmithyModel.parse(header + body)

  private def parseOk(body: String): SmithyModel =
    parse(body) match {
      case Right(m)  => m
      case Left(err) => throw new AssertionError("Parse failed: " + err.formatMessage)
    }

  private def parseDocument(document: String): SmithyModel =
    SmithyModel.parse(document) match {
      case Right(m)  => m
      case Left(err) => throw new AssertionError("Parse failed: " + err.formatMessage)
    }

  private def roundTrip(input: String): (SmithyModel, SmithyModel) = {
    val first  = parseOk(input)
    val second = SmithyModel.parse(first.prettyPrint) match {
      case Right(m)  => m
      case Left(err) => throw new AssertionError("Reparse failed: " + err.formatMessage + "\n" + first.prettyPrint)
    }
    (first, second)
  }

  private def member(id: ShapeId, name: String, traits: List[TraitApplication] = Nil): MemberDefinition =
    MemberDefinition(name, id, traits)

  private val defaultTrait = ShapeId("smithy.api", "default")

  def spec = suite("Smithy 2.0 IDL constructs")(
    suite("member defaults")(
      test("a member default desugars to the @default trait") {
        val model = parseOk("structure Order { quantity: Integer = 1 }")
        val s     = model.findShape("Order").get.shape.asInstanceOf[StructureShape]
        assertTrue(
          s.members == List(
            member(
              ShapeId("", "Integer"),
              "quantity",
              List(TraitApplication(defaultTrait, Some(NodeValue.Number(BigDecimal(1)))))
            )
          )
        )
      },
      test("string and structure defaults are preserved through a round trip") {
        val input =
          """structure Order {
            |    label: String = "rush"
            |    priority: Integer = 2
            |}""".stripMargin
        val (first, second) = roundTrip(input)
        val s               = first.findShape("Order").get.shape.asInstanceOf[StructureShape]
        assertTrue(
          first == second,
          s.members.head.traits == List(
            TraitApplication(defaultTrait, Some(NodeValue.String("rush")))
          )
        )
      }
    ),
    suite("text blocks")(
      test("dedents incidental whitespace and keeps a trailing newline") {
        val body =
          "@documentation(\"\"\"\n    <div>\n        <p>Hello!</p>\n    </div>\n    \"\"\")\nstructure Order { id: String }"
        val model  = parseOk(body)
        val traits = model.findShape("Order").get.shape.traits
        assertTrue(
          traits == List(
            TraitApplication.documentation("<div>\n    <p>Hello!</p>\n</div>\n")
          )
        )
      },
      test("a closing delimiter on the content line adds no trailing newline") {
        val body =
          "@documentation(\"\"\"\n    <div>\n        <p>Hello!</p>\n    </div>\"\"\")\nstructure Order { id: String }"
        val model  = parseOk(body)
        val traits = model.findShape("Order").get.shape.traits
        assertTrue(
          traits == List(
            TraitApplication.documentation("<div>\n    <p>Hello!</p>\n</div>")
          )
        )
      },
      test("escaped newlines inside a text block expand to nothing") {
        val body =
          "@documentation(\"\"\"\nFoo \\\nBaz \\\nBam\"\"\")\nstructure Order { id: String }"
        val model  = parseOk(body)
        val traits = model.findShape("Order").get.shape.traits
        assertTrue(traits == List(TraitApplication.documentation("Foo Baz Bam")))
      },
      test("an escaped triple quote is content in a text block") {
        val body =
          "@documentation(\"\"\"\nfoo \\\"\"\"\nbaz\"\"\")\nstructure Order { id: String }"
        val model  = parseOk(body)
        val traits = model.findShape("Order").get.shape.traits
        assertTrue(traits == List(TraitApplication.documentation("foo \"\"\"\nbaz")))
      },
      test("an opening delimiter without a newline is rejected") {
        val result = parse("@documentation(\"\"\"same line\"\"\") structure Order { id: String }")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Text block opening delimiter must be followed by a newline"
        )
      },
      test("an unterminated text block is rejected") {
        val result = parse("@documentation(\"\"\"\nnever closed)\nstructure Order { id: String }")
        assertTrue(result.isLeft, result.swap.toOption.get.message == "Unterminated text block")
      }
    ),
    suite("string escapes")(
      test("an escaped newline in a quoted string expands to nothing") {
        val input =
          "$version: \"2\"\nmetadata s = \"foo\\\nbar\"\nnamespace com.example"
        val model = parseDocument(input)
        assertTrue(model.metadata("s") == NodeValue.String("foobar"))
      },
      test("unknown escapes are rejected") {
        val result = parse("metadata bad = \"hello\\xworld\"")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "Unknown string escape: \\x"
        )
      }
    ),
    suite("inline operation input and output")(
      test("inline input and output become named structures with input/output traits") {
        val model = parseOk(
          """operation GetUser {
            |    input := {
            |        userId: String
            |    }
            |    output := @deprecated {
            |        username: String
            |        userId: String
            |    }
            |}""".stripMargin
        )
        val op     = model.findShape("GetUser").get.shape.asInstanceOf[OperationShape]
        val input  = model.findShape("GetUserInput").get.shape.asInstanceOf[StructureShape]
        val output = model.findShape("GetUserOutput").get.shape.asInstanceOf[StructureShape]
        assertTrue(
          op.input == Some(ShapeId("", "GetUserInput")),
          op.output == Some(ShapeId("", "GetUserOutput")),
          input.traits == List(TraitApplication(ShapeId("smithy.api", "input"), None)),
          input.members == List(member(ShapeId("", "String"), "userId")),
          output.traits == List(
            TraitApplication(ShapeId("smithy.api", "output"), None),
            TraitApplication(ShapeId("smithy.api", "deprecated"), None)
          ),
          output.members.map(_.name) == List("username", "userId")
        )
      },
      test("inline operation shapes round-trip through prettyPrint") {
        val input =
          """operation Ping {
            |    input := { id: String }
            |    output := { ok: Boolean }
            |}""".stripMargin
        val (first, second) = roundTrip(input)
        assertTrue(first == second, first.findShape("PingInput").isDefined, first.findShape("PingOutput").isDefined)
      },
      test("control statements customize the generated shape names") {
        val input =
          "$version: \"2\"\n$operationInputSuffix: \"Request\"\n$operationOutputSuffix: \"Response\"\n" +
            "namespace com.example\n\noperation GetUser {\n    input := { id: String }\n    output := { id: String }\n}"
        val model = parseDocument(input)
        assertTrue(
          model.findShape("GetUserRequest").isDefined,
          model.findShape("GetUserResponse").isDefined,
          model.findShape("GetUser").get.shape.asInstanceOf[OperationShape].input.map(_.name) == Some(
            "GetUserRequest"
          )
        )
      }
    ),
    suite("mixins")(
      test("structure mixins are parsed, printed and round-tripped") {
        val input =
          """@mixin
            |structure Audited { createdAt: Timestamp }
            |
            |structure Order with [Audited] {
            |    id: String
            |}""".stripMargin
        val (first, second) = roundTrip(input)
        val order           = first.findShape("Order").get.shape.asInstanceOf[StructureShape]
        assertTrue(
          first == second,
          order.mixins == List(ShapeId("", "Audited")),
          first.prettyPrint.contains("structure Order with [Audited] {")
        )
      },
      test("simple shape mixins use the spec's SensitiveString example") {
        val input =
          """@mixin
            |@sensitive
            |string SensitiveString
            |
            |string SensitiveText with [SensitiveString]""".stripMargin
        val model           = parseOk(input)
        val text            = model.findShape("SensitiveText").get.shape.asInstanceOf[StringShape]
        val (first, second) = roundTrip(input)
        assertTrue(
          text.mixins == List(ShapeId("", "SensitiveString")),
          first == second
        )
      }
    ),
    suite("target elision")(
      test("a structure can elide member targets from a resource it references") {
        val input =
          """resource User {
            |    identifiers: {
            |        name: String
            |        uuid: String
            |    }
            |}
            |
            |structure UserSummary for User {
            |    $name
            |    age: Short
            |}""".stripMargin
        val model           = parseOk(input)
        val summary         = model.findShape("UserSummary").get.shape.asInstanceOf[StructureShape]
        val (first, second) = roundTrip(input)
        assertTrue(
          summary.members == List(member(ShapeId("", "String"), "name"), member(ShapeId("", "Short"), "age")),
          first == second
        )
      },
      test("a structure can elide a member target from a mixin") {
        val input =
          """@mixin
            |structure IdBearer { id: String }
            |
            |structure IdRequired with [IdBearer] {
            |    @required
            |    $id
            |}""".stripMargin
        val model           = parseOk(input)
        val s               = model.findShape("IdRequired").get.shape.asInstanceOf[StructureShape]
        val (first, second) = roundTrip(input)
        assertTrue(
          s.members == List(
            member(ShapeId("", "String"), "id", List(TraitApplication.required))
          ),
          first == second
        )
      },
      test("an unresolved elided member is rejected with its location") {
        val result = parse("structure Broken for Missing { $id }")
        val err    = result.swap.toOption.get
        assertTrue(
          err.message == "Unresolved elided member 'id' in shape 'Broken'",
          err.line >= 4
        )
      }
    ),
    suite("use-imported traits")(
      test("a bare trait name resolves through a use statement first") {
        val model = parseOk(
          """use com.acme.traits#audited
            |
            |@audited
            |structure Order { id: String }""".stripMargin
        )
        val traits = model.findShape("Order").get.shape.traits
        assertTrue(traits == List(TraitApplication(ShapeId("com.acme.traits", "audited"), None)))
      },
      test("a bare trait name resolves to the current namespace when the shape is local") {
        val model = parseOk(
          """@localTrait
            |structure Order { id: String }
            |
            |@trait
            |structure localTrait {}""".stripMargin
        )
        assertTrue(
          model.findShape("Order").get.shape.traits == List(
            TraitApplication(ShapeId("com.example", "localTrait"), None)
          ),
          model.findShape("localTrait").get.shape.traits == List(
            TraitApplication(ShapeId("smithy.api", "trait"), None)
          )
        )
      },
      test("an unimported bare trait name falls back to the prelude") {
        val model = parseOk(
          """@required
            |structure Order { id: String }""".stripMargin
        )
        assertTrue(
          model.findShape("Order").get.shape.traits == List(TraitApplication.required)
        )
      },
      test("an explicitly qualified trait id is not resolved through a use statement") {
        val model = parseOk(
          """use com.acme.traits#audited
            |
            |@smithy.api#audited
            |structure Order { id: String }""".stripMargin
        )
        assertTrue(
          model.findShape("Order").get.shape.traits == List(
            TraitApplication(ShapeId("smithy.api", "audited"), None)
          )
        )
      },
      test("a smithy.api trait is printed fully qualified when a local shape has the same name") {
        val model = parseOk(
          """@smithy.api#required
            |structure Order { id: String }
            |
            |structure required {}""".stripMargin
        )
        val printed = model.prettyPrint
        assertTrue(
          printed.contains("@smithy.api#required"),
          SmithyModel.parse(printed) == Right(model)
        )
      },
      test("a smithy.api trait is printed fully qualified when a use import shadows it") {
        val model = parseOk(
          """use com.other#required
            |
            |@smithy.api#required
            |structure Order { id: String }""".stripMargin
        )
        val printed = model.prettyPrint
        assertTrue(
          printed.contains("@smithy.api#required"),
          SmithyModel.parse(printed) == Right(model)
        )
      }
    ),
    suite("unsupported constructs")(
      test("set shapes are rejected with a clear message") {
        val result = parse("set Tags { member: String }")
        assertTrue(
          result.isLeft,
          result.swap.toOption.get.message == "set shapes are not supported; use list with uniqueItems"
        )
      }
    )
  )
}
