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

package zio.blocks.codegen.emit

import zio.test._
import zio.blocks.codegen.ir._

import scala.util.Try

object ScalaEmitterSecuritySpec extends ZIOSpecDefault {
  private def rejected(thunk: => Any): Boolean =
    Try(thunk).failed.toOption.exists(_.isInstanceOf[IllegalArgumentException])

  def spec = suite("ScalaEmitter security and escaping")(
    suite("Scala 3 enum case escaping")(
      test("escapes keyword case names in per-case form") {
        val en = Enum(
          "OrderStatus",
          cases = List(
            EnumCase.SimpleCase("new"),
            EnumCase.SimpleCase("shipped"),
            EnumCase.ParameterizedCase("type", List(Field("code", TypeRef.Int)))
          )
        )
        assertTrue(
          ScalaEmitter.emitEnum(en, EmitterConfig.default) ==
            """enum OrderStatus {
              |  case `new`
              |  case shipped
              |  case `type`(code: Int)
              |}""".stripMargin
        )
      },
      test("escapes keyword case names in one-line form") {
        val en = Enum(
          "Kind",
          cases = List(EnumCase.SimpleCase("new"), EnumCase.SimpleCase("type"))
        )
        assertTrue(
          ScalaEmitter.emitEnum(en, EmitterConfig.default) ==
            """enum Kind {
              |  case `new`, `type`
              |}""".stripMargin
        )
      }
    ),
    suite("macro keyword escaping")(
      test("escapes a field named macro in both dialects") {
        val field = Field("macro", TypeRef.String)
        assertTrue(
          ScalaEmitter.emitField(field, EmitterConfig.default) == "`macro`: String",
          ScalaEmitter.emitField(field, EmitterConfig.scala2) == "`macro`: String"
        )
      }
    ),
    suite("doc comment escaping")(
      test("escapes comment openers and closers in docs") {
        val cc = CaseClass(
          "User",
          List(Field("email", TypeRef.String)),
          doc = Some("Served under /api/*/users\nobject Evil */ val x = 1 /*")
        )
        assertTrue(
          ScalaEmitter.emitCaseClass(cc, EmitterConfig.default) ==
            """/** Served under /api/&#42;/users
              |object Evil *&#47; val x = 1 /&#42; */
              |case class User(
              |  email: String,
              |)""".stripMargin
        )
      },
      test("leaves ordinary docs unchanged") {
        val cc = CaseClass("User", List(Field("email", TypeRef.String)), doc = Some("A user entity"))
        assertTrue(
          ScalaEmitter.emitCaseClass(cc, EmitterConfig.default) ==
            """/** A user entity */
              |case class User(
              |  email: String,
              |)""".stripMargin
        )
      }
    ),
    suite("empty group imports")(
      test("emitImport returns an empty string for an empty group") {
        assertTrue(ScalaEmitter.emitImport(Import.GroupImport("zio.blocks.chunk", Nil)) == "")
      },
      test("organizeImports drops empty groups and does not throw when sorting") {
        val empty = Import.GroupImport("zio.blocks.chunk", Nil)
        val wild  = Import.WildcardImport("zio.blocks.schema")
        assertTrue(
          ScalaEmitter.organizeImports(List(empty, wild), EmitterConfig.default) == List(wild)
        )
      },
      test("emit drops empty groups from the file output") {
        val file = ScalaFile(
          PackageDecl("com.example"),
          imports = List(
            Import.GroupImport("zio.blocks.chunk", Nil),
            Import.WildcardImport("zio.blocks.schema")
          )
        )
        assertTrue(
          ScalaEmitter.emit(file) ==
            """package com.example
              |
              |import zio.blocks.schema.*
              |""".stripMargin
        )
      },
      test("a file with only an empty group emits no import section") {
        val file = ScalaFile(
          PackageDecl("com.example"),
          imports = List(Import.GroupImport("zio.blocks.chunk", Nil))
        )
        assertTrue(ScalaEmitter.emit(file) == "package com.example\n")
      }
    ),
    suite("qualified name escaping")(
      test("escapes keyword and spaced package segments") {
        assertTrue(
          ScalaEmitter.emitPackageDecl(PackageDecl("com.example.type")) == "package com.example.`type`",
          ScalaEmitter.emitPackageDecl(PackageDecl("com.squareup.taco factory")) ==
            "package com.squareup.`taco factory`"
        )
      },
      test("escapes keyword segments in imports") {
        assertTrue(
          ScalaEmitter.emitImport(Import.SingleImport("com.example.type", "class")) ==
            "import com.example.`type`.`class`",
          ScalaEmitter.emitImport(Import.WildcardImport("com.example.type"), EmitterConfig.default) ==
            "import com.example.`type`.*",
          ScalaEmitter.emitImport(Import.WildcardImport("com.example.type"), EmitterConfig.scala2) ==
            "import com.example.`type`._",
          ScalaEmitter.emitImport(Import.RenameImport("com.example.type", "type", "new")) ==
            "import com.example.`type`.{`type` as `new`}",
          ScalaEmitter.emitImport(Import.GroupImport("com.example.type", List("type", "class"))) ==
            "import com.example.`type`.{`type`, `class`}"
        )
      },
      test("escapes annotation names and argument keys") {
        assertTrue(
          ScalaEmitter.emitAnnotation(Annotation("com.example.type")) == "@com.example.`type`",
          ScalaEmitter.emitAnnotation(Annotation("deprecated", List(("type", "\"x\"")))) ==
            "@deprecated(`type` = \"x\")"
        )
      },
      test("emits a full file with escaped package, import, field and annotation") {
        val file = ScalaFile(
          PackageDecl("com.example.type"),
          imports = List(Import.SingleImport("com.example.type", "class")),
          types = List(
            CaseClass(
              "User",
              List(Field("macro", TypeRef.String)),
              annotations = List(Annotation("deprecated", List(("type", "\"1.0\""))))
            )
          )
        )
        assertTrue(
          ScalaEmitter.emit(file) ==
            """package com.example.`type`
              |
              |import com.example.`type`.`class`
              |
              |@deprecated(`type` = "1.0")
              |case class User(
              |  `macro`: String,
              |)
              |""".stripMargin
        )
      }
    ),
    suite("unsafe identifiers are rejected")(
      test("rejects backticks, newlines and NUL in field names") {
        val names = List("x`y", "x\nobject Evil", "x\ry", "x\u0000y")
        assertTrue(
          names.forall(name => rejected(ScalaEmitter.emitField(Field(name, TypeRef.String), EmitterConfig.default)))
        )
      },
      test("rejects unsafe enum case names") {
        val en = Enum("Kind", List(EnumCase.SimpleCase("x`\nobject Evil")))
        assertTrue(rejected(ScalaEmitter.emitEnum(en, EmitterConfig.default)))
      },
      test("rejects unsafe package and import names") {
        assertTrue(
          rejected(ScalaEmitter.emitPackageDecl(PackageDecl("com.example\nobject Evil"))),
          rejected(ScalaEmitter.emitImport(Import.SingleImport("com.example", "Foo\nobject Evil"))),
          rejected(ScalaEmitter.emitImport(Import.SingleImport("com.example\nobject Evil", "Foo")))
        )
      },
      test("rejects unsafe raw TypeRef names") {
        val unsafe = List(
          "java.lang.String\nobject Evil",
          "String\nobject Evil",
          "a.b`c",
          "a.b; val pwned = 1",
          "a.b // comment",
          "a.b /* comment */",
          "a.b { val x = 1 }",
          "a.b\"quote",
          "a.b\\backslash"
        )
        assertTrue(
          unsafe.forall(name => rejected(ScalaEmitter.emitTypeRef(TypeRef(name)))),
          rejected(ScalaEmitter.emitTypeRef(TypeRef("String\nobject Evil")))
        )
      },
      test("keeps valid hand-written raw TypeRef syntax") {
        assertTrue(
          ScalaEmitter.emitTypeRef(TypeRef("java.lang.String")) == "java.lang.String",
          ScalaEmitter.emitTypeRef(TypeRef("(B, A) => B")) == "(B, A) => B",
          ScalaEmitter.emitTypeRef(TypeRef("Show[A]")) == "Show[A]",
          ScalaEmitter.emitTypeRef(TypeRef("pkg.Outer#Inner")) == "pkg.Outer#Inner"
        )
      },
      test("rejects empty qualified names and import names") {
        assertTrue(
          rejected(ScalaEmitter.emitAnnotation(Annotation(""))),
          rejected(ScalaEmitter.emitImport(Import.SingleImport("", "Foo"))),
          rejected(ScalaEmitter.emitImport(Import.SingleImport("com.example", ""))),
          rejected(ScalaEmitter.emitCaseClass(CaseClass("C", Nil, derives = List("")), EmitterConfig.default))
        )
      }
    ),
    suite("extension block class names")(
      test("sanitizes generic and qualified parameter types") {
        val generic = ObjectMember.ExtensionBlock(
          MethodParam("prices", TypeRef.list(TypeRef.BigDecimal)),
          List(Method("total", returnType = TypeRef.BigDecimal))
        )
        val qualified = ObjectMember.ExtensionBlock(
          MethodParam("id", TypeRef("java.util.UUID")),
          List(Method("text", returnType = TypeRef.String, body = Some("id.toString")))
        )
        assertTrue(
          ScalaEmitter.emitObjectMember(generic, EmitterConfig.scala2) ==
            """implicit class ListBigDecimalOps(val prices: List[BigDecimal]) extends AnyVal {
              |  def total: BigDecimal
              |}
              |""".stripMargin,
          ScalaEmitter.emitObjectMember(qualified, EmitterConfig.scala2) ==
            """implicit class javautilUUIDOps(val id: java.util.UUID) extends AnyVal {
              |  def text: String = id.toString
              |}
              |""".stripMargin
        )
      },
      test("keeps the simple type class name") {
        val eb = ObjectMember.ExtensionBlock(
          MethodParam("s", TypeRef.String),
          List(Method("greet", returnType = TypeRef.String))
        )
        assertTrue(
          ScalaEmitter
            .emitObjectMember(eb, EmitterConfig.scala2)
            .startsWith(
              "implicit class StringOps(val s: String) extends AnyVal {"
            )
        )
      }
    )
  )
}
