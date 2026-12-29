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

object MigrationDirectPlanSpec extends SchemaBaseSpec {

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

  final case class OptionalV1(age: Option[Int])
  object OptionalV1 {
    implicit val schema: Schema[OptionalV1] = Schema.derived
  }

  final case class OptionalV2(age: Int)
  object OptionalV2 {
    implicit val schema: Schema[OptionalV2] = Schema.derived
  }

  final case class AddressV1(street: String)
  object AddressV1 {
    implicit val schema: Schema[AddressV1] = Schema.derived
  }

  final case class AddressV2(streetName: String)
  object AddressV2 {
    implicit val schema: Schema[AddressV2] = Schema.derived
  }

  final case class HolderV1(name: String, address: AddressV1)
  object HolderV1 {
    implicit val schema: Schema[HolderV1] = Schema.derived
  }

  final case class HolderV2(name: String, address: AddressV2)
  object HolderV2 {
    implicit val schema: Schema[HolderV2] = Schema.derived
  }

  final case class DeepV1(name: String, address: Address)
  object DeepV1 {
    implicit val schema: Schema[DeepV1] = Schema.derived
  }

  final case class DeepAddressV2(street: String, zip: Int)
  object DeepAddressV2 {
    implicit val schema: Schema[DeepAddressV2] = Schema.derived
  }

  final case class DeepV2(name: String, address: DeepAddressV2)
  object DeepV2 {
    implicit val schema: Schema[DeepV2] = Schema.derived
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

  private def literal[A: Schema](value: A): SchemaExpr[Any, A] = SchemaExpr.literal(value)

  private def dynamicOutcome[A, B](migration: Migration[A, B], value: A): Either[SchemaError, B] = {
    val dynamicValue = migration.sourceSchema.toDynamicValue(value)
    migration.dynamicMigration(dynamicValue).flatMap(migration.targetSchema.fromDynamicValue)
  }

  private def sameResult[A, B](migration: Migration[A, B], value: A): Boolean =
    migration(value) == dynamicOutcome(migration, value)

  def spec: Spec[TestEnvironment, Any] = suite("MigrationDirectPlanSpec")(
    suite("direct builder plans")(
      test("addField builder compiles to a Direct plan and matches the dynamic path") {
        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build
        val input = PersonV1("Alice")

        assertTrue(
          migration.plan == MigrationPlan.Direct(2),
          !migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          migration(input) == Right(PersonV2("Alice", 0)),
          sameResult(migration, input)
        )
      },
      test("builder nested object and null fields use the Direct plan") {
        val migration = Migration
          .newBuilder[NestedV1, NestedV2]
          .addField(_.age, literal(0))
          .build
        val personMigration = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build
        val nested = NestedV1("Alice", Address("1 Main St"))

        assertTrue(
          migration.plan == MigrationPlan.Direct(3),
          migration(nested) == Right(NestedV2("Alice", 0, Address("1 Main St"))),
          sameResult(migration, nested),
          personMigration.plan == MigrationPlan.Direct(2),
          personMigration(PersonV1(null)) == Right(PersonV2(null, 0)),
          sameResult(personMigration, PersonV1(null))
        )
      },
      test("renameField, dropField, literal transformField and changeFieldType compile Direct") {
        case class RenameV1(name: String, age: Int)
        case class RenameV2(fullName: String, age: Int)
        implicit val r1: Schema[RenameV1] = Schema.derived
        implicit val r2: Schema[RenameV2] = Schema.derived

        case class DropV1(name: String, legacy: Int)
        case class DropV2(name: String)
        implicit val d1: Schema[DropV1] = Schema.derived
        implicit val d2: Schema[DropV2] = Schema.derived

        case class ChangeV1(name: String, score: Int)
        case class ChangeV2(name: String, score: String)
        implicit val c1: Schema[ChangeV1] = Schema.derived
        implicit val c2: Schema[ChangeV2] = Schema.derived

        val rename    = Migration.newBuilder[RenameV1, RenameV2].renameField(_.name, _.fullName).build
        val drop      = Migration.newBuilder[DropV1, DropV2].dropField(_.legacy, literal(0)).build
        val transform = Migration
          .newBuilder[ScoreV1, ScoreV2]
          .transformField(_.score, _.score, literal(42))
          .build
        val change = Migration
          .newBuilder[ChangeV1, ChangeV2]
          .changeFieldType(_.score, literal("42"))
          .build

        assertTrue(
          rename.plan == MigrationPlan.Direct(2),
          rename(RenameV1("Alice", 30)) == Right(RenameV2("Alice", 30)),
          sameResult(rename, RenameV1("Alice", 30)),
          drop.plan == MigrationPlan.Direct(1),
          drop(DropV1("Alice", 99)) == Right(DropV2("Alice")),
          sameResult(drop, DropV1("Alice", 99)),
          transform.plan == MigrationPlan.Direct(2),
          transform(ScoreV1("Alice", 10)) == Right(ScoreV2("Alice", 42)),
          sameResult(transform, ScoreV1("Alice", 10)),
          change.plan == MigrationPlan.Direct(2),
          change(ChangeV1("Alice", 7)) == Right(ChangeV2("Alice", "42")),
          sameResult(change, ChangeV1("Alice", 7))
        )
      },
      test("captured value expressions and empty-action builders compile Direct") {
        val computedAge = 7
        val add         = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(computedAge))
          .build
        val identity = Migration.newBuilder[PersonV1, PersonV1].build
        val input    = PersonV1("Alice")

        assertTrue(
          add.plan == MigrationPlan.Direct(2),
          add(input) == Right(PersonV2("Alice", 7)),
          sameResult(add, input),
          identity.plan == MigrationPlan.Direct(1),
          identity(input) == Right(input),
          sameResult(identity, input)
        )
      },
      test("builder held in a val keeps its Changeset markers") {
        val base      = Migration.newBuilder[PersonV1, PersonV2]
        val migration = base
          .addField(_.age, literal(0))
          .build
        val input = PersonV1("Alice")

        assertTrue(
          migration.plan == MigrationPlan.Direct(2),
          migration(input) == Right(PersonV2("Alice", 0)),
          sameResult(migration, input)
        )
      },
      test("composed migrations use the register plan and match the dynamic path") {
        val m12 = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build
        val PersonV3Schema = Schema.derived[PersonV3]
        val m23            = Migration
          .newBuilder[PersonV2, PersonV3](using PersonV2.schema, PersonV3Schema)
          .addField(_.city, literal("NY"))
          .build
        val composed = m12 ++ m23
        val input    = PersonV1("Alice")

        assertTrue(
          composed.plan == MigrationPlan.Register(3),
          composed(input) == Right(PersonV3("Alice", 0, "NY")),
          sameResult(composed, input)
        )
      }
    ),
    suite("direct fallback and demotion")(
      test("hidden collection action demotes to the dynamic fallback and matches") {
        val migration = Migration
          .newBuilder[TagsV1, TagsV2]
          .transformElements(_.tags, literal("x"))
          .build
        val input = TagsV1("Alice", List("a", "b"))

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          migration.plan.fallbackReason.exists(_.contains("TransformElements")),
          migration(input) == Right(TagsV2("Alice", List("x", "x"))),
          sameResult(migration, input)
        )
      },
      test("mandateField demotes to the dynamic fallback and matches") {
        val migration = Migration
          .newBuilder[OptionalV1, OptionalV2]
          .mandateField(_.age, _.age, literal(0))
          .build
        val input = OptionalV1(None)

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          sameResult(migration, input)
        )
      },
      test("nested selector action demotes to the dynamic fallback and matches") {
        val migration = Migration
          .newBuilder[DeepV1, DeepV2]
          .addField(_.address.zip, literal(0))
          .build
        val input = DeepV1("Alice", Address("1 Main St"))

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          migration.plan.fallbackReason.exists(_.contains("nested")),
          migration(input) == Right(DeepV2("Alice", DeepAddressV2("1 Main St", 0))),
          sameResult(migration, input)
        )
      },
      test("non-literal transform demotes to the dynamic fallback and matches") {
        val missing   = SchemaExpr.optic[ScoreV1, Int](DynamicOptic.root.field("missing"), ScoreV1.schema)
        val migration = Migration
          .newBuilder[ScoreV1, ScoreV2]
          .transformField(_.score, _.score, missing)
          .build
        val input = ScoreV1("Alice", 10)

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          migration.plan.fallbackReason.exists(_.contains("literal")),
          sameResult(migration, input),
          dynamicOutcome(migration, input).isLeft
        )
      },
      test("variant migration demotes to the dynamic fallback and matches") {
        val migration = Migration
          .newBuilder[StatusV1, StatusV2]
          .renameCase("PendingV1", "Enabled")
          .build
        val input = PendingV1: StatusV1

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          migration(input) == Right(Enabled: StatusV2),
          sameResult(migration, input)
        )
      },
      test("migrateField demotes to the dynamic fallback and matches") {
        val addressMigration = Migration
          .newBuilder[AddressV1, AddressV2]
          .renameField(_.street, _.streetName)
          .build
        val migration = Migration
          .newBuilder[HolderV1, HolderV2]
          .migrateField(_.address, addressMigration)
          .build
        val input = HolderV1("Alice", AddressV1("1 Main St"))

        assertTrue(
          migration.plan.isInstanceOf[MigrationPlan.DynamicFallback],
          migration(input) == Right(HolderV2("Alice", AddressV2("1 Main St"))),
          sameResult(migration, input)
        )
      }
    )
  )
}
