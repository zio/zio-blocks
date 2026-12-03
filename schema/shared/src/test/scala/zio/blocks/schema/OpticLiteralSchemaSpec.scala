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

package zio.blocks.schema

import zio.test._

object OpticLiteralSchemaSpec extends SchemaBaseSpec {

  case class Tag(value: String)

  object Tag {
    implicit val schema: Schema[Tag] = Schema.string.transform(Tag(_), _.value)
  }

  case class Item(tag: Tag, qty: Int, limit: Int, levels: List[Int], scores: Map[String, Int])

  object Item extends CompanionOptics[Item] {
    implicit val schema: Schema[Item]  = Schema.derived
    val tag: Lens[Item, Tag]           = $(_.tag)
    val qty: Lens[Item, Int]           = $(_.qty)
    val limit: Lens[Item, Int]         = $(_.limit)
    val level: Traversal[Item, Int]    = $(_.levels.each)
    val scoreA: Optional[Item, Int]    = $(_.scores.atKey("a"))
  }

  private def literal(expr: SchemaExpr[Item, Boolean]): Option[DynamicSchemaExpr.Literal] = expr.dynamic match {
    case DynamicSchemaExpr.Relational(_, l: DynamicSchemaExpr.Literal, _) => Some(l)
    case _                                                               => None
  }

  private def usesFocusSchema(expr: SchemaExpr[Item, Boolean], focus: Reflect.Bound[_]): Boolean =
    literal(expr).exists(_.schema.reflect eq focus)

  private val item = Item(Tag("a"), 2, 3, List(1, 2, 3), Map("a" -> 5))

  def spec: Spec[TestEnvironment, Any] = suite("OpticLiteralSchemaSpec")(
    test("a literal comparison describes the literal with the optic's focus schema") {
      assertTrue(
        usesFocusSchema(Item.qty === 1, Item.qty.focus),
        usesFocusSchema(Item.qty != 1, Item.qty.focus),
        usesFocusSchema(Item.qty > 1, Item.qty.focus),
        usesFocusSchema(Item.qty >= 1, Item.qty.focus),
        usesFocusSchema(Item.qty < 1, Item.qty.focus),
        usesFocusSchema(Item.qty <= 1, Item.qty.focus),
        usesFocusSchema(Item.tag === Tag("a"), Item.tag.focus)
      )
    },
    test("a composed optic (a traversal, a map key) uses its own focus schema and evaluates correctly") {
      assertTrue(
        usesFocusSchema(Item.level > 1, Item.level.focus),
        usesFocusSchema(Item.scoreA === 5, Item.scoreA.focus),
        (Item.level > 1).eval(item) == Right(Seq(false, true, true)),
        (Item.scoreA === 5).eval(item) == Right(Seq(true))
      )
    },
    test("a Schema in scope where the comparison is written is not used to encode the literal") {
      // Encodes a Tag differently from the field's own schema (an Int rather than a String).
      implicit val intEncoded: Schema[Tag] = Schema.int.transform(n => Tag(n.toString), _ => 0)
      val expr                             = Item.tag === Tag("a")
      val fieldEncoding                    = Tag.schema.toDynamicValue(Tag("a"))
      assertTrue(
        intEncoded.toDynamicValue(Tag("a")) != fieldEncoding,
        literal(expr).exists(_.value == fieldEncoding),
        expr.eval(item) == Right(Seq(true))
      )
    },
    test("comparisons built from one optic share its cached schemas") {
      assertTrue(literal(Item.qty === 1).exists(s => literal(Item.qty > 1).exists(_.schema eq s.schema)))
    },
    test("optic-to-optic comparisons evaluate correctly") {
      assertTrue(
        (Item.qty === Item.limit).eval(item) == Right(Seq(false)),
        (Item.qty != Item.limit).eval(item) == Right(Seq(true)),
        (Item.qty > Item.limit).eval(item) == Right(Seq(false)),
        (Item.qty >= Item.limit).eval(item) == Right(Seq(false)),
        (Item.qty < Item.limit).eval(item) == Right(Seq(true)),
        (Item.qty <= Item.limit).eval(item) == Right(Seq(true))
      )
    },
    test("literal comparisons evaluate as before") {
      assertTrue(
        (Item.qty === 2).eval(item) == Right(Seq(true)),
        (Item.qty != 2).eval(item) == Right(Seq(false)),
        (Item.qty > 1).eval(item) == Right(Seq(true)),
        (Item.qty >= 3).eval(item) == Right(Seq(false)),
        (Item.qty < 3).eval(item) == Right(Seq(true)),
        (Item.qty <= 1).eval(item) == Right(Seq(false)),
        (Item.tag === Tag("b")).eval(item) == Right(Seq(false))
      )
    }
  )
}
