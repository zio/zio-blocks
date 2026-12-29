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

package zio.blocks.schema.migration

import zio.blocks.schema._
import zio.test._

object MigrationPlanSpec extends SchemaBaseSpec {

  final case class PersonV1(name: String)
  object PersonV1 {
    implicit val schema: Schema[PersonV1] = Schema.derived
  }

  final case class PersonV2(name: String, age: Int)
  object PersonV2 {
    implicit val schema: Schema[PersonV2] = Schema.derived
  }

  final case class PersonV3(name: String, age: Int, city: String)
  object PersonV3 {
    implicit val schema: Schema[PersonV3] = Schema.derived
  }

  final case class WideV1(name: String, age: Int, city: String)
  object WideV1 {
    implicit val schema: Schema[WideV1] = Schema.derived
  }

  final case class Address(street: String)
  object Address {
    implicit val schema: Schema[Address] = Schema.derived
  }

  final case class NestedV1(name: String, address: Address)
  object NestedV1 {
    implicit val schema: Schema[NestedV1] = Schema.derived
  }

  final case class NestedV2(name: String, age: Int, address: Address)
  object NestedV2 {
    implicit val schema: Schema[NestedV2] = Schema.derived
  }

  final case class DeepV1(name: String, address: Address)
  object DeepV1 {
    implicit val schema: Schema[DeepV1] = Schema.derived
  }

  final case class DeepV2(name: String, address: DeepAddressV2)
  object DeepV2 {
    implicit val schema: Schema[DeepV2] = Schema.derived
  }

  final case class DeepAddressV2(street: String, zip: Int)
  object DeepAddressV2 {
    implicit val schema: Schema[DeepAddressV2] = Schema.derived
  }

  sealed trait StatusV1
  case object PendingV1 extends StatusV1
  object StatusV1 {
    implicit val schema: Schema[StatusV1] = Schema.derived
  }

  sealed trait StatusV2
  case object Enabled extends StatusV2
  object StatusV2 {
    implicit val schema: Schema[StatusV2] = Schema.derived
  }

  final case class ScoreV1(name: String, score: Int)
  object ScoreV1 {
    implicit val schema: Schema[ScoreV1] = Schema.derived
  }

  final case class ScoreV2(name: String, score: Int)
  object ScoreV2 {
    implicit val schema: Schema[ScoreV2] = Schema.derived
  }

  final case class TagsV1(name: String, tags: List[String])
  object TagsV1 {
    implicit val schema: Schema[TagsV1] = Schema.derived
  }

  final case class TagsV2(name: String, tags: List[String])
  object TagsV2 {
    implicit val schema: Schema[TagsV2] = Schema.derived
  }

  private def literal[A: Schema](value: A): SchemaExpr[Any, A] = SchemaExpr.literal(value)

  private def dynamicLiteral[A: Schema](value: A): DynamicSchemaExpr =
    DynamicSchemaExpr.Literal(Schema[A].toDynamicValue(value), Schema[A])

  private def root = DynamicOptic.root

  private def dynamicOutcome[A, B](migration: Migration[A, B], value: A): Either[SchemaError, B] = {
    val dynamicValue = migration.sourceSchema.toDynamicValue(value)
    migration.dynamicMigration(dynamicValue).flatMap(migration.targetSchema.fromDynamicValue)
  }

  private def sameResult[A, B](migration: Migration[A, B], value: A): Boolean =
    migration(value) == dynamicOutcome(migration, value)

  def spec: Spec[TestEnvironment, Any] = suite("MigrationPlanSpec")(
    suite("runtime register plans")(
      test("addField is specialized and matches the dynamic path") {
        val migration = Migration.fromDynamic[PersonV1, PersonV2](
          DynamicMigration.single(
            MigrationAction.AddField(root.field("age"), literal(0).toDynamic)
          )
        )
        val input = PersonV1("Alice")

        assertTrue(
          migration.plan == MigrationPlan.Register(2),
          migration.plan.isSpecialized,
          migration.plan.fallbackReason.isEmpty,
          migration(input) == Right(PersonV2("Alice", 0)),
          sameResult(migration, input)
        )
      },
      test("builder-built migration uses a specialized plan") {
        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build
        val input = PersonV1("Alice")

        assertTrue(
          migration.plan.isSpecialized,
          migration.plan.steps == 2,
          migration(input) == Right(PersonV2("Alice", 0)),
          sameResult(migration, input)
        )
      },
      test("renameField, dropField, transformField and changeFieldType are specialized") {
        case class RenameV1(name: String, age: Int)
        case class RenameV2(fullName: String, age: Int)
        implicit val rename1: Schema[RenameV1] = Schema.derived
        implicit val rename2: Schema[RenameV2] = Schema.derived

        case class DropV1(name: String, legacy: Int)
        case class DropV2(name: String)
        implicit val drop1: Schema[DropV1] = Schema.derived
        implicit val drop2: Schema[DropV2] = Schema.derived

        case class ChangeV1(name: String, score: Int)
        case class ChangeV2(name: String, score: String)
        implicit val change1: Schema[ChangeV1] = Schema.derived
        implicit val change2: Schema[ChangeV2] = Schema.derived

        val rename = Migration.fromDynamic[RenameV1, RenameV2](
          DynamicMigration.single(MigrationAction.RenameField(root.field("name"), "fullName"))
        )
        val drop = Migration.fromDynamic[DropV1, DropV2](
          DynamicMigration.single(MigrationAction.DropField(root.field("legacy"), literal(0).toDynamic))
        )
        val transform = Migration.fromDynamic[ScoreV1, ScoreV2](
          DynamicMigration.single(
            MigrationAction.TransformField(root.field("score"), dynamicLiteral(42))
          )
        )
        val change = Migration.fromDynamic[ChangeV1, ChangeV2](
          DynamicMigration.single(
            MigrationAction.ChangeFieldType(root.field("score"), dynamicLiteral("42"))
          )
        )

        assertTrue(
          rename.plan == MigrationPlan.Register(2),
          sameResult(rename, RenameV1("Alice", 30)),
          rename(RenameV1("Alice", 30)) == Right(RenameV2("Alice", 30)),
          drop.plan == MigrationPlan.Register(1),
          sameResult(drop, DropV1("Alice", 99)),
          drop(DropV1("Alice", 99)) == Right(DropV2("Alice")),
          transform.plan == MigrationPlan.Register(2),
          sameResult(transform, ScoreV1("Alice", 10)),
          transform(ScoreV1("Alice", 10)) == Right(ScoreV2("Alice", 42)),
          change.plan == MigrationPlan.Register(2),
          sameResult(change, ChangeV1("Alice", 7)),
          change(ChangeV1("Alice", 7)) == Right(ChangeV2("Alice", "42"))
        )
      },
      test("unchanged nested object field and null field values match the dynamic path") {
        val nested = Migration.fromDynamic[NestedV1, NestedV2](
          DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        )
        val person = Migration.fromDynamic[PersonV1, PersonV2](
          DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        )

        assertTrue(
          nested.plan == MigrationPlan.Register(3),
          sameResult(nested, NestedV1("Alice", Address("1 Main St"))),
          nested(NestedV1("Alice", Address("1 Main St"))) == Right(NestedV2("Alice", 0, Address("1 Main St"))),
          person.plan == MigrationPlan.Register(2),
          sameResult(person, PersonV1(null)),
          person(PersonV1(null)) == Right(PersonV2(null, 0))
        )
      },
      test("identity and reverse are planned and match the dynamic path") {
        val identity = Migration.identity[PersonV1]
        val forward  = Migration.fromDynamic[PersonV1, PersonV2](
          DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        )
        val reversed = forward.reverse

        assertTrue(
          identity.plan == MigrationPlan.Register(1),
          sameResult(identity, PersonV1("Alice")),
          reversed.plan == MigrationPlan.Register(1),
          sameResult(reversed, PersonV2("Alice", 30)),
          reversed(PersonV2("Alice", 30)) == Right(PersonV1("Alice"))
        )
      }
    ),
    suite("composition plans")(
      test("++ specializes combined actions when the intermediate schema matches") {
        val m12 = Migration.fromDynamic[PersonV1, PersonV2](
          DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        )
        val m23 = Migration.fromDynamic[PersonV2, PersonV3](
          DynamicMigration.single(MigrationAction.AddField(root.field("city"), literal("NY").toDynamic))
        )
        val composed = m12 ++ m23
        val input    = PersonV1("Alice")

        assertTrue(
          composed.plan == MigrationPlan.Register(3),
          sameResult(composed, input),
          composed(input) == m12(input).flatMap(m23.apply),
          composed(input) == Right(PersonV3("Alice", 0, "NY"))
        )
      },
      test("++ falls back to the dynamic path when the intermediate schema differs") {
        val alternateSchema = Schema[PersonV2](PersonV2.schema.reflect.doc("alternate"))
        val m12             = Migration.fromDynamic[PersonV1, PersonV2](
          DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        )
        val m23 = Migration.fromDynamic[PersonV2, PersonV3](
          DynamicMigration.single(MigrationAction.AddField(root.field("city"), literal("NY").toDynamic))
        )(alternateSchema, PersonV3.schema)
        val composed = m12 ++ m23
        val input    = PersonV1("Alice")

        assertTrue(
          composed.plan == MigrationPlan.DynamicFallback("intermediate schema mismatch in ++"),
          sameResult(composed, input),
          composed(input) == Right(PersonV3("Alice", 0, "NY"))
        )
      },
      test("associativity and identity laws keep working") {
        val m12 = Migration.fromDynamic[PersonV1, PersonV2](
          DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        )
        val m23 = Migration.fromDynamic[PersonV2, PersonV3](
          DynamicMigration.single(MigrationAction.AddField(root.field("city"), literal("NY").toDynamic))
        )
        val input = PersonV1("Alice")

        assertTrue(
          (Migration.identity[PersonV1] ++ m12)(input) == m12(input),
          (m12 ++ Migration.identity[PersonV2])(input) == m12(input),
          ((m12 ++ m23) ++ Migration.identity[PersonV3])(input) == (m12 ++ (m23 ++ Migration.identity[PersonV3]))(input)
        )
      }
    ),
    suite("dynamic fallback parity")(
      test("missing target field falls back with the same structured error") {
        val migration = Migration.fromDynamic[PersonV1, PersonV3](
          DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        )
        val dynamic = dynamicOutcome(migration, PersonV1("Alice"))

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          migration.plan.fallbackReason.exists(_.contains("not provided")),
          sameResult(migration, PersonV1("Alice")),
          dynamic.left.exists(_.errors.head.isInstanceOf[SchemaError.MissingField])
        )
      },
      test("missing source field for DropField falls back with FieldNotFound") {
        val migration = Migration.fromDynamic[PersonV1, PersonV1](
          DynamicMigration.single(MigrationAction.DropField(root.field("missing"), literal(0).toDynamic))
        )
        val dynamic = dynamicOutcome(migration, PersonV1("Alice"))

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          migration.plan.fallbackReason.exists(_.contains("not found")),
          sameResult(migration, PersonV1("Alice")),
          dynamic.left.exists(_.errors.head.isInstanceOf[SchemaError.MigrationError])
        )
      },
      test("duplicate AddField and RenameField fall back with FieldAlreadyExists") {
        val addDuplicate = Migration.fromDynamic[PersonV1, PersonV1](
          DynamicMigration.single(MigrationAction.AddField(root.field("name"), literal("Bob").toDynamic))
        )
        val renameDuplicate = Migration.fromDynamic[PersonV2, PersonV2](
          DynamicMigration.single(MigrationAction.RenameField(root.field("age"), "name"))
        )

        assertTrue(
          addDuplicate.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          addDuplicate.plan.fallbackReason.exists(_.contains("already exists")),
          sameResult(addDuplicate, PersonV1("Alice")),
          renameDuplicate.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          renameDuplicate.plan.fallbackReason.exists(_.contains("already exists")),
          sameResult(renameDuplicate, PersonV2("Alice", 30))
        )
      },
      test("nested paths and variants fall back and match the dynamic path") {
        val nested = Migration.fromDynamic[DeepV1, DeepV2](
          DynamicMigration.single(
            MigrationAction.AddField(root.field("address").field("zip"), literal(0).toDynamic)
          )
        )
        val variant = Migration.fromDynamic[StatusV1, StatusV2](
          DynamicMigration.single(MigrationAction.RenameCase(root, "PendingV1", "Enabled"))
        )

        assertTrue(
          nested.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          nested.plan.fallbackReason.exists(_.contains("nested")),
          sameResult(nested, DeepV1("Alice", Address("1 Main St"))),
          variant.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          variant.plan.fallbackReason.exists(_.contains("not a record")),
          sameResult(variant, PendingV1: StatusV1)
        )
      },
      test("unsupported actions and failing transforms fall back and match") {
        val elements = Migration.fromDynamic[TagsV1, TagsV2](
          DynamicMigration.single(
            MigrationAction.TransformElements(root.field("tags"), dynamicLiteral("x"))
          )
        )
        val failing = Migration.fromDynamic[ScoreV1, ScoreV2](
          DynamicMigration.single(
            MigrationAction.TransformField(
              root.field("score"),
              DynamicSchemaExpr.Select(root.field("missing"))
            )
          )
        )
        val irreversible = Migration
          .fromDynamic[ScoreV1, ScoreV2](
            DynamicMigration.single(
              MigrationAction.TransformField(root.field("score"), dynamicLiteral(42))
            )
          )
          .reverse

        assertTrue(
          elements.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          sameResult(elements, TagsV1("Alice", List("a", "b"))),
          failing.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          failing.plan.fallbackReason.exists(_.contains("literal")),
          sameResult(failing, ScoreV1("Alice", 10)),
          irreversible.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          sameResult(irreversible, ScoreV2("Alice", 42))
        )
      },
      test("malformed literals and action paths fall back and match") {
        val malformedLiteral = Migration.fromDynamic[PersonV1, PersonV2](
          DynamicMigration.single(
            MigrationAction.AddField(root.field("age"), dynamicLiteral("not-an-int"))
          )
        )
        val nonPrimitiveLiteral = Migration.fromDynamic[PersonV1, PersonV2](
          DynamicMigration.single(
            MigrationAction.AddField(root.field("age"), dynamicLiteral(List(1, 2)))
          )
        )
        val malformedPath = Migration.fromDynamic[PersonV1, PersonV1](
          DynamicMigration.single(MigrationAction.DropField(root.at(0), literal(0).toDynamic))
        )

        assertTrue(
          malformedLiteral.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          malformedLiteral.plan.fallbackReason.exists(_.contains("does not decode")),
          sameResult(malformedLiteral, PersonV1("Alice")),
          nonPrimitiveLiteral.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          nonPrimitiveLiteral.plan.fallbackReason.exists(_.contains("not a primitive value")),
          sameResult(nonPrimitiveLiteral, PersonV1("Alice")),
          malformedPath.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          malformedPath.plan.fallbackReason.exists(_.contains("not a field")),
          sameResult(malformedPath, PersonV1("Alice"))
        )
      },
      test("unconsumed source fields and unsafe reflects fall back to the dynamic path") {
        val leftover = Migration.fromDynamic[WideV1, PersonV2](
          DynamicMigration.empty
        )(WideV1.schema, PersonV2.schema)
        val dynamicField = Migration.fromDynamic[DynV1, DynV2](
          DynamicMigration.empty
        )
        val input = WideV1("Alice", 30, "NY")
        val dyn   = DynamicValue.Primitive(PrimitiveValue.Int(1))

        assertTrue(
          leftover.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          leftover.plan.fallbackReason.exists(_.contains("not consumed")),
          sameResult(leftover, input),
          dynamicField.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          dynamicField.plan.fallbackReason.exists(_.contains("not safe to specialize")),
          sameResult(dynamicField, DynV1(dyn))
        )
      }
    ),
    suite("withDirectCandidate selection")(
      test("selects Direct when the compile-time shape matches and runs the direct lambda") {
        val dm       = DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        val expected = Vector(
          "name" -> MigrationPlanCompiler.PlanBinding.Copy("name"),
          "age"  -> MigrationPlanCompiler.PlanBinding.Const
        )
        val migration = Migration.withDirectCandidate[PersonV1, PersonV2](
          PersonV1.schema,
          PersonV2.schema,
          dm,
          expected,
          consts => (value: PersonV1) => Right(PersonV2(value.name, consts(1).asInstanceOf[Int]))
        )

        assertTrue(
          migration.plan == MigrationPlan.Direct(2),
          migration(PersonV1("Alice")) == Right(PersonV2("Alice", 0)),
          sameResult(migration, PersonV1("Alice"))
        )
      },
      test("selects Register when the expected shape disagrees") {
        val dm            = DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        val wrongExpected = Vector(
          "name" -> MigrationPlanCompiler.PlanBinding.Const,
          "age"  -> MigrationPlanCompiler.PlanBinding.Copy("age")
        )
        val migration = Migration.withDirectCandidate[PersonV1, PersonV2](
          PersonV1.schema,
          PersonV2.schema,
          dm,
          wrongExpected,
          consts => (value: PersonV1) => Right(PersonV2(value.name, consts(1).asInstanceOf[Int]))
        )

        assertTrue(
          migration.plan == MigrationPlan.Register(2),
          migration(PersonV1("Alice")) == Right(PersonV2("Alice", 0)),
          sameResult(migration, PersonV1("Alice"))
        )
      },
      test("selects Register when the direct factory throws") {
        val dm       = DynamicMigration.single(MigrationAction.AddField(root.field("age"), literal(0).toDynamic))
        val expected = Vector(
          "name" -> MigrationPlanCompiler.PlanBinding.Copy("name"),
          "age"  -> MigrationPlanCompiler.PlanBinding.Const
        )
        val migration = Migration.withDirectCandidate[PersonV1, PersonV2](
          PersonV1.schema,
          PersonV2.schema,
          dm,
          expected,
          _ => throw new IllegalStateException("direct factory failure")
        )

        assertTrue(
          migration.plan == MigrationPlan.Register(2),
          migration(PersonV1("Alice")) == Right(PersonV2("Alice", 0))
        )
      },
      test("selects DynamicFallback when register compilation fails") {
        val dm        = DynamicMigration.single(MigrationAction.TransformElements(root.field("tags"), dynamicLiteral("x")))
        val migration = Migration.withDirectCandidate[TagsV1, TagsV2](
          TagsV1.schema,
          TagsV2.schema,
          dm,
          Vector.empty,
          _ => (value: TagsV1) => Right(TagsV2(value.name, value.tags))
        )
        val input = TagsV1("Alice", List("a"))

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          sameResult(migration, input)
        )
      }
    ),
    suite("Migration companion compatibility")(
      test("apply/unapply expose the data fields and equality is structural") {
        val dm        = DynamicMigration.empty
        val m1        = Migration(PersonV1.schema, PersonV1.schema, dm)
        val m2        = Migration(PersonV1.schema, PersonV1.schema, dm)
        val extracted = m1 match {
          case Migration(src, tgt, dyn) => (src == PersonV1.schema, tgt == PersonV1.schema, dyn == dm)
        }

        assertTrue(
          m1 == m2,
          m1.hashCode() == m2.hashCode(),
          extracted._1,
          extracted._2,
          extracted._3,
          Migration.unapply(m1).isDefined,
          Migration.unapply(null.asInstanceOf[Migration[PersonV1, PersonV1]]).isEmpty
        )
      }
    )
  )

  private final case class DynV1(value: DynamicValue)
  private object DynV1 {
    implicit val schema: Schema[DynV1] = Schema.derived[DynV1]
  }

  private final case class DynV2(value: DynamicValue)
  private object DynV2 {
    implicit val schema: Schema[DynV2] = Schema.derived[DynV2]
  }
}
