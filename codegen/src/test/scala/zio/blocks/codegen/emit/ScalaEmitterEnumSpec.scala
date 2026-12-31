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

object ScalaEmitterEnumSpec extends ZIOSpecDefault {
  def spec =
    suite("ScalaEmitter.emitEnum")(
      test("simple enum - all cases on one line") {
        val en = Enum(
          "Color",
          cases = List(
            EnumCase.SimpleCase("Red"),
            EnumCase.SimpleCase("Green"),
            EnumCase.SimpleCase("Blue")
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Color {
               |  case Red, Green, Blue
               |}""".stripMargin
        )
      },
      test("parameterized enum cases") {
        val en = Enum(
          "Shape",
          cases = List(
            EnumCase.ParameterizedCase("Circle", List(Field("radius", TypeRef.Double))),
            EnumCase.ParameterizedCase(
              "Rectangle",
              List(Field("width", TypeRef.Double), Field("height", TypeRef.Double))
            )
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Shape {
               |  case Circle(radius: Double)
               |  case Rectangle(width: Double, height: Double)
               |}""".stripMargin
        )
      },
      test("mixed simple and parameterized cases - each on own line") {
        val en = Enum(
          "Shape",
          cases = List(
            EnumCase.ParameterizedCase("Circle", List(Field("radius", TypeRef.Double))),
            EnumCase.ParameterizedCase(
              "Rectangle",
              List(Field("width", TypeRef.Double), Field("height", TypeRef.Double))
            ),
            EnumCase.SimpleCase("Unknown")
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Shape {
               |  case Circle(radius: Double)
               |  case Rectangle(width: Double, height: Double)
               |  case Unknown
               |}""".stripMargin
        )
      },
      test("enum with extends") {
        val en = Enum(
          "Color",
          cases = List(EnumCase.SimpleCase("Red")),
          extendsTypes = List(TypeRef("Serializable"))
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Color extends Serializable {
               |  case Red
               |}""".stripMargin
        )
      },
      test("enum with doc and annotations") {
        val en = Enum(
          "Priority",
          cases = List(EnumCase.SimpleCase("Low"), EnumCase.SimpleCase("High")),
          annotations = List(Annotation("since", List(("version", "\"1.0\"")))),
          doc = Some("Priority levels")
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|/** Priority levels */
               |@since(version = "1.0")
               |enum Priority {
               |  case Low, High
               |}""".stripMargin
        )
      },
      test("Scala 2 - enum emitted as sealed trait") {
        val en = Enum(
          "Color",
          cases = List(
            EnumCase.SimpleCase("Red"),
            EnumCase.SimpleCase("Green")
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.scala2)
        assertTrue(result.contains("sealed trait Color"))
        assertTrue(result.contains("case object Red extends Color"))
        assertTrue(result.contains("case object Green extends Color"))
        assertTrue(!result.contains("enum"))
      },
      test("Scala 2 - parameterized enum as sealed trait with case classes") {
        val en = Enum(
          "Shape",
          cases = List(
            EnumCase.ParameterizedCase("Circle", List(Field("radius", TypeRef.Double))),
            EnumCase.SimpleCase("Unknown")
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.scala2)
        assertTrue(result.contains("sealed trait Shape"))
        assertTrue(result.contains("case class Circle"))
        assertTrue(result.contains("radius: Double"))
        assertTrue(result.contains("case object Unknown extends Shape"))
      },
      test("Scala 2 - enum with extendsTypes preserved") {
        val en = Enum(
          "Status",
          cases = List(EnumCase.SimpleCase("Active"), EnumCase.SimpleCase("Inactive")),
          extendsTypes = List(TypeRef("Serializable"))
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.scala2)
        assertTrue(result.contains("sealed trait Status extends Serializable"))
      },
      test("parameterized case with annotated fields emits single-line") {
        val en = Enum(
          "Event",
          cases = List(
            EnumCase.ParameterizedCase(
              "Created",
              List(Field("name", TypeRef.String, annotations = List(Annotation("required"))))
            )
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Event {
               |  case Created(@required name: String)
               |}""".stripMargin
        )
      },
      test("enum with covariant type params writes them in the header") {
        val en = Enum(
          "Option",
          typeParams = List(TypeParam("A", Variance.Covariant)),
          cases = List(
            EnumCase.ParameterizedCase("Some", List(Field("value", TypeRef("A")))),
            EnumCase.SimpleCase("None")
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Option[+A] {
               |  case Some(value: A)
               |  case None extends Option[Nothing]
               |}""".stripMargin
        )
      },
      test(
        "generic enum simple cases extend the enum with Nothing for invariant params and Any for contravariant params"
      ) {
        val invariant = Enum(
          "Status",
          typeParams = List(TypeParam("A")),
          cases = List(
            EnumCase.ParameterizedCase("Active", List(Field("value", TypeRef("A")))),
            EnumCase.SimpleCase("Inactive")
          )
        )
        val contravariant = Enum(
          "Sink",
          typeParams = List(TypeParam("A", Variance.Contravariant)),
          cases = List(EnumCase.SimpleCase("Empty"))
        )
        val boundedContravariant = Enum(
          "BoundedSink",
          typeParams = List(
            TypeParam("A", Variance.Contravariant, upperBound = Some(TypeRef("Number")))
          ),
          cases = List(EnumCase.SimpleCase("Empty"))
        )
        assertTrue(
          ScalaEmitter.emitEnum(invariant, EmitterConfig.default) ==
            """|enum Status[A] {
               |  case Active(value: A)
               |  case Inactive extends Status[Nothing]
               |}""".stripMargin,
          ScalaEmitter.emitEnum(contravariant, EmitterConfig.default) ==
            """|enum Sink[-A] {
               |  case Empty extends Sink[Any]
               |}""".stripMargin,
          ScalaEmitter.emitEnum(boundedContravariant, EmitterConfig.default) ==
            """|enum BoundedSink[-A <: Number] {
               |  case Empty extends BoundedSink[Number]
               |}""".stripMargin
        )
      },
      test("enum with multiple type params") {
        val en = Enum(
          "Either",
          typeParams = List(
            TypeParam("E", Variance.Covariant),
            TypeParam("A", Variance.Covariant)
          ),
          cases = List(
            EnumCase.ParameterizedCase("Left", List(Field("value", TypeRef("E")))),
            EnumCase.ParameterizedCase("Right", List(Field("value", TypeRef("A"))))
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result.contains("enum Either[+E, +A]"),
          result.contains("case Left(value: E)"),
          result.contains("case Right(value: A)")
        )
      },
      test("enum with type params and extends") {
        val en = Enum(
          "Result",
          typeParams = List(TypeParam("E"), TypeParam("A")),
          cases = List(EnumCase.SimpleCase("Ok"), EnumCase.SimpleCase("Err")),
          extendsTypes = List(TypeRef("Serializable"))
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result.contains("enum Result[E, A]"),
          result.contains("extends Serializable")
        )
      },
      test("enum with derives emits the clause in Scala 3") {
        val en = Enum(
          "Color",
          cases = List(
            EnumCase.SimpleCase("Red"),
            EnumCase.SimpleCase("Green")
          ),
          derives = List("Schema", "JsonCodec")
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Color derives Schema, JsonCodec {
               |  case Red, Green
               |}""".stripMargin
        )
      },
      test("enum derives is dropped in Scala 2") {
        val en = Enum(
          "Color",
          cases = List(EnumCase.SimpleCase("Red")),
          derives = List("Schema")
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.scala2)
        assertTrue(!result.contains("derives"), result.contains("sealed trait Color"))
      },
      test("enum with companion object writes it after the Scala 3 enum") {
        val en = Enum(
          "Priority",
          cases = List(EnumCase.SimpleCase("Low"), EnumCase.SimpleCase("High")),
          companion = Some(
            CompanionObject(
              List(ObjectMember.ValMember("default", TypeRef("Priority"), "Priority.Low"))
            )
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Priority {
               |  case Low, High
               |}
               |
               |object Priority {
               |  val default: Priority = Priority.Low
               |}""".stripMargin
        )
      },
      test("enum with an empty companion emits valid braces") {
        val en = Enum(
          "Color",
          cases = List(EnumCase.SimpleCase("Red")),
          companion = Some(CompanionObject(Nil))
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result ==
            """|enum Color {
               |  case Red
               |}
               |
               |object Color {}""".stripMargin
        )
      },
      test("enum with type params and companion in Scala 2 mode becomes sealed trait") {
        val en = Enum(
          "Result",
          typeParams = List(TypeParam("A", Variance.Covariant)),
          cases = List(
            EnumCase.ParameterizedCase("Ok", List(Field("value", TypeRef("A")))),
            EnumCase.SimpleCase("Err")
          ),
          companion = Some(
            CompanionObject(
              List(ObjectMember.ValMember("empty", TypeRef("Result", List(TypeRef.Nothing)), "Err"))
            )
          )
        )
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.scala2)
        assertTrue(
          result ==
            """|sealed trait Result[+A]
               |
               |object Result {
               |  case class Ok[+A](
               |    value: A
               |  ) extends Result[A]
               |  case object Err extends Result[Nothing]
               |  val empty: Result[Nothing] = Err
               |}""".stripMargin
        )
      },
      test("parameterized case extendsTypes are emitted in Scala 3 and Scala 2") {
        val en = Enum(
          "Tree",
          cases = List(
            EnumCase.ParameterizedCase(
              "Leaf",
              List(Field("value", TypeRef.Int)),
              extendsTypes = List(TypeRef("Tree"))
            ),
            EnumCase.SimpleCase("Empty")
          )
        )
        val scala3 = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        val scala2 = ScalaEmitter.emitEnum(en, EmitterConfig.scala2)
        assertTrue(
          scala3 ==
            """|enum Tree {
               |  case Leaf(value: Int) extends Tree
               |  case Empty
               |}""".stripMargin,
          scala2 ==
            """|sealed trait Tree
               |
               |object Tree {
               |  case class Leaf(
               |    value: Int
               |  ) extends Tree
               |  case object Empty extends Tree
               |}""".stripMargin
        )
      },
      test("parameterized case adds external traits after the enum parent") {
        val en = Enum(
          "Shape",
          cases = List(
            EnumCase.ParameterizedCase(
              "Circle",
              List(Field("radius", TypeRef.Double)),
              extendsTypes = List(TypeRef("Round"))
            ),
            EnumCase.SimpleCase("Dot")
          )
        )
        val scala3 = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        val scala2 = ScalaEmitter.emitEnum(en, EmitterConfig.scala2)
        assertTrue(
          scala3.contains("case Circle(radius: Double) extends Shape with Round"),
          scala2.contains(") extends Round with Shape")
        )
      },
      test("empty enum") {
        val en     = Enum("Empty", cases = Nil)
        val result = ScalaEmitter.emitEnum(en, EmitterConfig.default)
        assertTrue(
          result.contains("enum Empty"),
          result.contains("{")
        )
      }
    )
}
