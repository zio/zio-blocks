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

import zio.test._
import zio.blocks.maybe.Maybe
import zio.blocks.schema._

object MigrationSpec extends ZIOSpecDefault {

  object RenameCaseFixtures {
    sealed trait StatusV1
    case object Active  extends StatusV1
    case object Pending extends StatusV1

    sealed trait StatusV2
    case object ActiveV2 extends StatusV2
    case object Enabled  extends StatusV2

    implicit val statusV1Schema: Schema[StatusV1] = Schema.derived[StatusV1]
    implicit val statusV2Schema: Schema[StatusV2] = Schema.derived[StatusV2]
  }

  object TransformCaseFixtures {
    sealed trait EventV1
    final case class UserV1(name: String) extends EventV1
    final case class SystemV1(code: Int)  extends EventV1

    sealed trait EventV2
    final case class UserV2(fullName: String, age: Int) extends EventV2
    final case class SystemV2(code: Int)                extends EventV2

    implicit val userV1Schema: Schema[UserV1]     = Schema.derived[UserV1]
    implicit val userV2Schema: Schema[UserV2]     = Schema.derived[UserV2]
    implicit val systemV1Schema: Schema[SystemV1] = Schema.derived[SystemV1]
    implicit val systemV2Schema: Schema[SystemV2] = Schema.derived[SystemV2]
    implicit val eventV1Schema: Schema[EventV1]   = Schema.derived[EventV1]
    implicit val eventV2Schema: Schema[EventV2]   = Schema.derived[EventV2]
  }

  // Color: all-no-field enum.  MixedColor: same "Red" case name, but also has a
  // data-carrying case.  Both produce DynamicValue.Variant("Red", Record.empty) —
  // but after the fix DynamicSchemaExpr.Literal carries the schema, so they differ.
  // MixedColor cases live in a companion to avoid a name clash with Color.Red.
  object EnumLiteralFixtures {
    sealed trait Color
    case object Red  extends Color
    case object Blue extends Color

    sealed trait MixedColor
    object MixedColor {
      case object Red             extends MixedColor
      case class Dark(shade: Int) extends MixedColor
    }

    case class TaskV1(name: String)
    case class TaskV2(name: String, color: Color)
    case class TaskV3(name: String, color: MixedColor)

    implicit val colorSchema: Schema[Color]           = Schema.derived[Color]
    implicit val mixedColorSchema: Schema[MixedColor] = Schema.derived[MixedColor]
    implicit val taskV1Schema: Schema[TaskV1]         = Schema.derived[TaskV1]
    implicit val taskV2Schema: Schema[TaskV2]         = Schema.derived[TaskV2]
    implicit val taskV3Schema: Schema[TaskV3]         = Schema.derived[TaskV3]
  }

  private def dynamicLiteral[A: Schema](value: A): DynamicSchemaExpr =
    DynamicSchemaExpr.Literal(Schema[A].toDynamicValue(value), Schema[A])

  private def literal[A: Schema](value: A): SchemaExpr[Any, A] =
    SchemaExpr.literal(value)

  private def identityExpr[A: Schema]: SchemaExpr[A, A] =
    SchemaExpr.optic(DynamicOptic.root, Schema[A])

  def spec: Spec[TestEnvironment, Any] = suite("MigrationSpec")(
    suite("Laws")(
      test("identity element - left") {
        case class V1(name: String)
        case class V2(name: String, age: Int)

        implicit val s1: Schema[V1] = Schema.derived
        implicit val s2: Schema[V2] = Schema.derived

        val m     = Migration.newBuilder[V1, V2].addField(_.age, literal(0)).build
        val input = V1("Alice")
        assertTrue((Migration.identity[V1] ++ m)(input) == m(input))
      },

      test("identity element - right") {
        case class V1(name: String)
        case class V2(name: String, age: Int)

        implicit val s1: Schema[V1] = Schema.derived
        implicit val s2: Schema[V2] = Schema.derived

        val m     = Migration.newBuilder[V1, V2].addField(_.age, literal(0)).build
        val input = V1("Alice")
        assertTrue((m ++ Migration.identity[V2])(input) == m(input))
      },

      test("associativity") {
        case class V1(name: String)
        case class V2(name: String, age: Int)
        case class V3(name: String, age: Int, city: String)
        case class V4(fullName: String, age: Int, city: String)

        implicit val s1: Schema[V1] = Schema.derived
        implicit val s2: Schema[V2] = Schema.derived
        implicit val s3: Schema[V3] = Schema.derived
        implicit val s4: Schema[V4] = Schema.derived

        val m1 = Migration.newBuilder[V1, V2].addField(_.age, literal(0)).build
        val m2 = Migration.newBuilder[V2, V3].addField(_.city, literal("")).build
        val m3 = Migration.newBuilder[V3, V4].renameField(_.name, _.fullName).build

        val input = V1("Alice")
        assertTrue(((m1 ++ m2) ++ m3)(input) == (m1 ++ (m2 ++ m3))(input))
      },

      test("double-reverse involution") {
        case class V1(name: String)
        case class V2(name: String, age: Int)

        implicit val s1: Schema[V1] = Schema.derived
        implicit val s2: Schema[V2] = Schema.derived

        val m = Migration.newBuilder[V1, V2].addField(_.age, literal(0)).build
        assertTrue(m.reverse.reverse.actions == m.actions)
      },

      test("semantic inverse for rename") {
        case class V1(firstName: String)
        case class V2(fullName: String)

        implicit val s1: Schema[V1] = Schema.derived
        implicit val s2: Schema[V2] = Schema.derived

        val m         = Migration.newBuilder[V1, V2].renameField(_.firstName, _.fullName).build
        val input     = V1("Alice")
        val roundTrip = m(input).flatMap(m.reverse(_))
        assertTrue(roundTrip == Right(input))
      }
    ),

    suite("Selector Syntax")(
      test("simple field selector") {
        case class PersonV1(name: String)
        case class PersonV2(name: String, age: Int)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build

        val input  = PersonV1("Alice")
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice", 0)))
      },

      test("renameField selector syntax") {
        case class PersonV1(firstName: String)
        case class PersonV2(fullName: String)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .renameField(_.firstName, _.fullName)
          .build

        val input  = PersonV1("Alice")
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice")))
      },

      test("dropField selector syntax") {
        case class PersonV1(name: String, age: Int)
        case class PersonV2(name: String)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .dropField(_.age, literal(0))
          .build

        val input  = PersonV1("Alice", 30)
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice")))
      },

      test("transformField selector syntax") {
        case class PersonV1(age: Int)
        case class PersonV2(age: Long)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .transformField(_.age, _.age, literal(30L))
          .build

        val input  = PersonV1(30)
        val result = migration(input)

        assertTrue(result == Right(PersonV2(30L)))
      },

      test("changeFieldType selector syntax") {
        case class PersonV1(score: Int)
        case class PersonV2(score: String)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .changeFieldType(_.score, literal("42"))
          .build

        val input  = PersonV1(42)
        val result = migration(input)

        assertTrue(result == Right(PersonV2("42")))
      },

      test("mandateField builder records mandate action") {
        case class PersonV1(age: Option[Int])
        case class PersonV2(age: Int)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val builder = Migration
          .newBuilder[PersonV1, PersonV2]
          .mandateField(_.age, _.age, literal(0))

        assertTrue(
          builder.actions.length == 1,
          builder.actions.head.isInstanceOf[MigrationAction.MandateField]
        )
      },

      test("optionalizeField builder records optionalize action") {
        case class PersonV1(age: Int)
        case class PersonV2(age: Option[Int])

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val builder = Migration
          .newBuilder[PersonV1, PersonV2]
          .optionalizeField(_.age, _.age)

        assertTrue(
          builder.actions.length == 1,
          builder.actions.head.isInstanceOf[MigrationAction.OptionalizeField]
        )
      },

      test("optionalizeField converts required field to Option") {
        case class PersonV1(age: Int)
        case class PersonV2(age: Option[Int])

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .optionalizeField(_.age, _.age)
          .build

        assertTrue(migration(PersonV1(30)) == Right(PersonV2(Some(30))))
      },

      test("optionalizeField converts required field to Maybe") {
        case class PersonV1(age: Int)
        case class PersonV2(age: Maybe[Int])

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .optionalizeField(_.age, _.age)
          .build

        assertTrue(migration(PersonV1(30)) == Right(PersonV2(Maybe.present(30))))
      },

      test("mandateField converts Option field to required field") {
        case class PersonV1(age: Option[Int])
        case class PersonV2(age: Int)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .mandateField(_.age, _.age, literal(0))
          .build

        assertTrue(
          migration(PersonV1(Some(5))) == Right(PersonV2(5)),
          migration(PersonV1(None)) == Right(PersonV2(0))
        )
      },

      test("mandateField converts Maybe field to required field") {
        case class PersonV1(age: Maybe[Int])
        case class PersonV2(age: Int)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .mandateField(_.age, _.age, literal(0))
          .build

        assertTrue(
          migration(PersonV1(Maybe.present(5))) == Right(PersonV2(5)),
          migration(PersonV1(Maybe.absent)) == Right(PersonV2(0))
        )
      },

      test("transformElements evaluates per element") {
        case class Container(items: List[Int])

        implicit val schema: Schema[Container] = Schema.derived[Container]

        val migration = Migration
          .newBuilder[Container, Container]
          .transformElements(_.items, literal(0))
          .build

        assertTrue(migration(Container(List(1, 2, 3))) == Right(Container(List(0, 0, 0))))
      },

      test("transformKeys evaluates per key") {
        case class Container(data: Map[String, Int])

        implicit val schema: Schema[Container] = Schema.derived[Container]

        val migration = Migration
          .newBuilder[Container, Container]
          .transformKeys(_.data, literal("key"))
          .build

        assertTrue(migration(Container(Map("a" -> 1))) == Right(Container(Map("key" -> 1))))
      },

      test("transformValues evaluates per value") {
        case class Container(data: Map[String, Int])

        implicit val schema: Schema[Container] = Schema.derived[Container]

        val migration = Migration
          .newBuilder[Container, Container]
          .transformValues(_.data, literal(0))
          .build

        assertTrue(migration(Container(Map("a" -> 1, "b" -> 2))) == Right(Container(Map("a" -> 0, "b" -> 0))))
      },

      test("renameCase builder records enum rename action") {
        import RenameCaseFixtures._

        val builder = Migration
          .newBuilder[StatusV1, StatusV2]
          .renameCase("Pending", "Enabled")

        assertTrue(
          builder.actions.length == 1,
          builder.actions.head.isInstanceOf[MigrationAction.RenameCase]
        )
      },
      test("transformCase builder records enum case migration") {
        import TransformCaseFixtures._

        val builder = Migration
          .newBuilder[EventV1, EventV2]
          .transformCase[UserV1, UserV2]("UserV1")(
            _.renameField(_.name, _.fullName).addField(_.age, literal(0))
          )

        assertTrue(
          builder.actions.length == 1,
          builder.actions.head.isInstanceOf[MigrationAction.TransformCase]
        )
      },
      test("renameCase executes enum rename on DynamicValue") {
        import RenameCaseFixtures._

        val migration = Migration
          .newBuilder[StatusV1, StatusV2]
          .renameCase("Pending", "Enabled")
          .build

        val result = migration(Pending: StatusV1)

        assertTrue(result == Right(Enabled: StatusV2))
      },
      test("renameCase does not affect other cases") {
        import RenameCaseFixtures._

        val migration = Migration
          .newBuilder[StatusV1, StatusV2]
          .renameCase("Pending", "Enabled")
          .renameCase("Active", "ActiveV2")
          .build

        val result = migration(Active: StatusV1)

        assertTrue(result == Right(ActiveV2: StatusV2))
      },
      test("transformCase executes nested migration on matching case") {
        import TransformCaseFixtures._

        val migration = Migration
          .newBuilder[EventV1, EventV2]
          .transformCase[UserV1, UserV2]("UserV1")(
            _.renameField(_.name, _.fullName).addField(_.age, literal(0))
          )
          .transformCase[SystemV1, SystemV2]("SystemV1")(
            _.transformField(_.code, _.code, identityExpr[Int])
          )
          .build

        val result = migration(UserV1("Alice"): EventV1)

        assertTrue(result == Right(UserV2("Alice", 0): EventV2))
      }
    ),

    suite("Migration Companion Methods")(
      test("Migration.identity creates empty migration") {
        case class Person(name: String)
        implicit val schema: Schema[Person] = Schema.derived[Person]

        val migration = Migration.identity[Person]
        assertTrue(migration.isEmpty && migration.size == 0)
      },

      test("Migration.fromDynamic wraps DynamicMigration") {
        case class PersonV1(name: String)
        case class PersonV2(name: String, age: Int)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val dynamicMigration = DynamicMigration.single(
          MigrationAction.AddField(
            DynamicOptic.root.field("age"),
            dynamicLiteral(0)
          )
        )
        val migration = Migration.fromDynamic[PersonV1, PersonV2](dynamicMigration)
        assertTrue(migration.size == 1 && migration.dynamicMigration == dynamicMigration)
      },

      test("Migration.++ composes migrations") {
        case class PersonV1(name: String)
        case class PersonV2(name: String, age: Int)
        case class PersonV3(name: String, age: Int, city: String)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]
        implicit val v3Schema: Schema[PersonV3] = Schema.derived[PersonV3]

        val m1 = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build
        val m2 = Migration
          .newBuilder[PersonV2, PersonV3]
          .addField(_.city, literal(""))
          .build
        val composed = m1 ++ m2
        assertTrue(composed.size == 2)
      },

      test("Migration.reverse swaps schemas") {
        case class PersonV1(name: String)
        case class PersonV2(name: String, age: Int)

        implicit val v1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val v2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build
        val reversed = migration.reverse
        assertTrue(reversed.sourceSchema == v2Schema && reversed.targetSchema == v1Schema)
      }
    ),

    suite("Migration Composition with migrateField")(
      test("migrateField with explicit migration") {
        case class User(name: String, age: Int)
        case class UserV2(name: String, age: Int, email: String)
        case class Profile(id: Int, user: User)
        case class ProfileV2(id: Int, user: UserV2)

        implicit val userSchema: Schema[User]           = Schema.derived[User]
        implicit val userV2Schema: Schema[UserV2]       = Schema.derived[UserV2]
        implicit val profileSchema: Schema[Profile]     = Schema.derived[Profile]
        implicit val profileV2Schema: Schema[ProfileV2] = Schema.derived[ProfileV2]

        val userMigration: Migration[User, UserV2] = Migration
          .newBuilder[User, UserV2]
          .addField(_.email, literal("default@example.com"))
          .build

        val profileMigration = Migration
          .newBuilder[Profile, ProfileV2]
          .migrateField(_.user, userMigration)
          .build

        val input  = Profile(1, User("Alice", 30))
        val result = profileMigration(input)

        assertTrue(result == Right(ProfileV2(1, UserV2("Alice", 30, "default@example.com"))))
      },

      test("migrateField with implicit migration") {
        case class Address(street: String, city: String)
        case class AddressV2(street: String, city: String, zip: String)
        case class Company(name: String, address: Address)
        case class CompanyV2(name: String, address: AddressV2)

        implicit val addressSchema: Schema[Address]     = Schema.derived[Address]
        implicit val addressV2Schema: Schema[AddressV2] = Schema.derived[AddressV2]
        implicit val companySchema: Schema[Company]     = Schema.derived[Company]
        implicit val companyV2Schema: Schema[CompanyV2] = Schema.derived[CompanyV2]

        implicit val addressMigration: Migration[Address, AddressV2] = Migration
          .newBuilder[Address, AddressV2]
          .addField(_.zip, literal("00000"))
          .build

        val companyMigration = Migration
          .newBuilder[Company, CompanyV2]
          .migrateField(_.address)
          .build

        val input  = Company("Acme", Address("123 Main St", "Springfield"))
        val result = companyMigration(input)

        assertTrue(result == Right(CompanyV2("Acme", AddressV2("123 Main St", "Springfield", "00000"))))
      },

      test("migrateField tracks nested fields for validation") {
        case class Inner(a: Int, b: String)
        case class InnerV2(a: Int, b: String, c: Boolean)
        case class Outer(x: String, inner: Inner)
        case class OuterV2(x: String, inner: InnerV2)

        implicit val innerSchema: Schema[Inner]     = Schema.derived[Inner]
        implicit val innerV2Schema: Schema[InnerV2] = Schema.derived[InnerV2]
        implicit val outerSchema: Schema[Outer]     = Schema.derived[Outer]
        implicit val outerV2Schema: Schema[OuterV2] = Schema.derived[OuterV2]

        val innerMigration: Migration[Inner, InnerV2] = Migration
          .newBuilder[Inner, InnerV2]
          .addField(_.c, literal(false))
          .build

        val outerMigration = Migration
          .newBuilder[Outer, OuterV2]
          .migrateField(_.inner, innerMigration)
          .build

        val input  = Outer("test", Inner(42, "hello"))
        val result = outerMigration(input)

        assertTrue(result == Right(OuterV2("test", InnerV2(42, "hello", false))))
      },

      test("migrateField with differing nested leaf names") {
        case class DetailV1(info: String, count: Int)
        case class DetailV2(info: String, total: Int, verified: Boolean)
        case class ReportV1(title: String, detail: DetailV1)
        case class ReportV2(title: String, detail: DetailV2)

        implicit val detailV1Schema: Schema[DetailV1] = Schema.derived[DetailV1]
        implicit val detailV2Schema: Schema[DetailV2] = Schema.derived[DetailV2]
        implicit val reportV1Schema: Schema[ReportV1] = Schema.derived[ReportV1]
        implicit val reportV2Schema: Schema[ReportV2] = Schema.derived[ReportV2]

        val detailMigration: Migration[DetailV1, DetailV2] = Migration
          .newBuilder[DetailV1, DetailV2]
          .renameField(_.count, _.total)
          .addField(_.verified, literal(true))
          .build

        val reportMigration = Migration
          .newBuilder[ReportV1, ReportV2]
          .migrateField(_.detail, detailMigration)
          .build

        val input  = ReportV1("r1", DetailV1("ok", 3))
        val result = reportMigration(input)

        assertTrue(result == Right(ReportV2("r1", DetailV2("ok", 3, true))))
      },

      test("MigrateField action reverse works correctly") {
        val innerMigration = DynamicMigration.single(
          MigrationAction.AddField(
            DynamicOptic.root.field("newField"),
            dynamicLiteral(42)
          )
        )
        val action   = MigrationAction.MigrateField(DynamicOptic.root.field("nested"), innerMigration)
        val reversed = action.reverse

        assertTrue(
          reversed.isInstanceOf[MigrationAction.MigrateField] &&
            reversed
              .asInstanceOf[MigrationAction.MigrateField]
              .migration
              .actions
              .head
              .isInstanceOf[MigrationAction.DropField]
        )
      },

      test("MigrateField executes nested migration at path") {
        val input = DynamicValue.Record(
          "id"   -> DynamicValue.Primitive(PrimitiveValue.Int(1)),
          "data" -> DynamicValue.Record(
            "name" -> DynamicValue.Primitive(PrimitiveValue.String("test"))
          )
        )

        val nestedMigration = DynamicMigration.single(
          MigrationAction.AddField(
            DynamicOptic.root.field("age"),
            dynamicLiteral(25)
          )
        )

        val migration = DynamicMigration.single(
          MigrationAction.MigrateField(DynamicOptic.root.field("data"), nestedMigration)
        )

        val expected = DynamicValue.Record(
          "id"   -> DynamicValue.Primitive(PrimitiveValue.Int(1)),
          "data" -> DynamicValue.Record(
            "name" -> DynamicValue.Primitive(PrimitiveValue.String("test")),
            "age"  -> DynamicValue.Primitive(PrimitiveValue.Int(25))
          )
        )

        assertTrue(migration(input) == Right(expected))
      },

      test("migrateField combined with other operations") {
        case class Settings(theme: String)
        case class SettingsV2(theme: String, fontSize: Int)
        case class Config(name: String, settings: Settings)
        case class ConfigV2(title: String, settings: SettingsV2)

        implicit val settingsSchema: Schema[Settings]     = Schema.derived[Settings]
        implicit val settingsV2Schema: Schema[SettingsV2] = Schema.derived[SettingsV2]
        implicit val configSchema: Schema[Config]         = Schema.derived[Config]
        implicit val configV2Schema: Schema[ConfigV2]     = Schema.derived[ConfigV2]

        val settingsMigration: Migration[Settings, SettingsV2] = Migration
          .newBuilder[Settings, SettingsV2]
          .addField(_.fontSize, literal(12))
          .build

        val configMigration = Migration
          .newBuilder[Config, ConfigV2]
          .renameField(_.name, _.title)
          .migrateField(_.settings, settingsMigration)
          .build

        val input  = Config("MyConfig", Settings("dark"))
        val result = configMigration(input)

        assertTrue(result == Right(ConfigV2("MyConfig", SettingsV2("dark", 12))))
      }
    ),

    suite("Nested Type Migrations")(
      test("nested addField migration works through migrateField") {
        case class AddressV1(street: String, city: String)
        case class PersonV1(name: String, address: AddressV1)

        case class AddressV2(street: String, city: String, zip: String)
        case class PersonV2(name: String, address: AddressV2)

        implicit val addressV1Schema: Schema[AddressV1] = Schema.derived[AddressV1]
        implicit val personV1Schema: Schema[PersonV1]   = Schema.derived[PersonV1]
        implicit val addressV2Schema: Schema[AddressV2] = Schema.derived[AddressV2]
        implicit val personV2Schema: Schema[PersonV2]   = Schema.derived[PersonV2]

        val addressMigration = Migration
          .newBuilder[AddressV1, AddressV2]
          .addField(_.zip, literal("00000"))
          .build

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .migrateField(_.address, addressMigration)
          .build

        val input  = PersonV1("Alice", AddressV1("123 Main St", "NYC"))
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice", AddressV2("123 Main St", "NYC", "00000"))))
      },

      test("2-level nested case class migration - rename nested field") {
        case class AddressV1(street: String, city: String)
        case class PersonV1(name: String, address: AddressV1)

        case class AddressV2(streetName: String, city: String)
        case class PersonV2(name: String, address: AddressV2)

        implicit val addressV1Schema: Schema[AddressV1] = Schema.derived[AddressV1]
        implicit val personV1Schema: Schema[PersonV1]   = Schema.derived[PersonV1]
        implicit val addressV2Schema: Schema[AddressV2] = Schema.derived[AddressV2]
        implicit val personV2Schema: Schema[PersonV2]   = Schema.derived[PersonV2]

        val addressMigration = Migration
          .newBuilder[AddressV1, AddressV2]
          .renameField(_.street, _.streetName)
          .build

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .migrateField(_.address, addressMigration)
          .build

        val input  = PersonV1("Bob", AddressV1("456 Oak Ave", "LA"))
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Bob", AddressV2("456 Oak Ave", "LA"))))
      },

      test("3-level nested case class migration - Company with Department with Employee") {
        case class EmployeeV1(name: String, salary: Int)
        case class DepartmentV1(name: String, employee: EmployeeV1)
        case class CompanyV1(name: String, department: DepartmentV1)

        case class EmployeeV2(name: String, salary: Int, bonus: Int)
        case class DepartmentV2(name: String, employee: EmployeeV2)
        case class CompanyV2(name: String, department: DepartmentV2)

        implicit val employeeV1Schema: Schema[EmployeeV1]     = Schema.derived[EmployeeV1]
        implicit val departmentV1Schema: Schema[DepartmentV1] = Schema.derived[DepartmentV1]
        implicit val companyV1Schema: Schema[CompanyV1]       = Schema.derived[CompanyV1]
        implicit val employeeV2Schema: Schema[EmployeeV2]     = Schema.derived[EmployeeV2]
        implicit val departmentV2Schema: Schema[DepartmentV2] = Schema.derived[DepartmentV2]
        implicit val companyV2Schema: Schema[CompanyV2]       = Schema.derived[CompanyV2]

        val migration = Migration
          .newBuilder[CompanyV1, CompanyV2]
          .transformField(_.department.name, _.department.name, identityExpr[String])
          .transformField(_.department.employee.name, _.department.employee.name, identityExpr[String])
          .transformField(_.department.employee.salary, _.department.employee.salary, identityExpr[Int])
          .addField(_.department.employee.bonus, literal(1000))
          .build

        val input = CompanyV1(
          "TechCorp",
          DepartmentV1("Engineering", EmployeeV1("Charlie", 80000))
        )
        val result = migration(input)

        assertTrue(
          result == Right(
            CompanyV2(
              "TechCorp",
              DepartmentV2("Engineering", EmployeeV2("Charlie", 80000, 1000))
            )
          )
        )
      },

      test("4-level nested case class migration") {
        case class L4V1(value: String)
        case class L3V1(name: String, l4: L4V1)
        case class L2V1(id: Int, l3: L3V1)
        case class L1V1(title: String, l2: L2V1)

        case class L4V2(value: String, metadata: String)
        case class L3V2(name: String, l4: L4V2)
        case class L2V2(id: Int, l3: L3V2)
        case class L1V2(title: String, l2: L2V2)

        implicit val l4V1Schema: Schema[L4V1] = Schema.derived[L4V1]
        implicit val l3V1Schema: Schema[L3V1] = Schema.derived[L3V1]
        implicit val l2V1Schema: Schema[L2V1] = Schema.derived[L2V1]
        implicit val l1V1Schema: Schema[L1V1] = Schema.derived[L1V1]
        implicit val l4V2Schema: Schema[L4V2] = Schema.derived[L4V2]
        implicit val l3V2Schema: Schema[L3V2] = Schema.derived[L3V2]
        implicit val l2V2Schema: Schema[L2V2] = Schema.derived[L2V2]
        implicit val l1V2Schema: Schema[L1V2] = Schema.derived[L1V2]

        val migration = Migration
          .newBuilder[L1V1, L1V2]
          .addField(_.l2.l3.l4.metadata, literal("default"))
          .build

        val input = L1V1(
          "Root",
          L2V1(1, L3V1("Middle", L4V1("Leaf")))
        )
        val result = migration(input)

        assertTrue(
          result == Right(
            L1V2(
              "Root",
              L2V2(1, L3V2("Middle", L4V2("Leaf", "default")))
            )
          )
        )
      },

      test("Option fields are preserved while adding outer fields") {
        case class Address(city: String)
        case class PersonV1(name: String, address: Option[Address])
        case class PersonV2(name: String, address: Option[Address], active: Boolean)

        implicit val addressSchema: Schema[Address]   = Schema.derived[Address]
        implicit val personV1Schema: Schema[PersonV1] = Schema.derived[PersonV1]
        implicit val personV2Schema: Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.active, literal(true))
          .build

        val inputWithSome  = PersonV1("Dave", Some(Address("Boston")))
        val resultWithSome = migration(inputWithSome)

        assertTrue(resultWithSome == Right(PersonV2("Dave", Some(Address("Boston")), true)))
      },

      test("List fields are preserved while adding outer fields") {
        case class Item(name: String)
        case class ContainerV1(items: List[Item])
        case class ContainerV2(items: List[Item], archived: Boolean)

        implicit val itemSchema: Schema[Item]               = Schema.derived[Item]
        implicit val containerV1Schema: Schema[ContainerV1] = Schema.derived[ContainerV1]
        implicit val containerV2Schema: Schema[ContainerV2] = Schema.derived[ContainerV2]

        val migration = Migration
          .newBuilder[ContainerV1, ContainerV2]
          .addField(_.archived, literal(false))
          .build

        val input = ContainerV1(
          List(Item("Item1"), Item("Item2"))
        )
        val result = migration(input)

        assertTrue(result == Right(ContainerV2(List(Item("Item1"), Item("Item2")), false)))
      },

      test("Map fields are preserved while adding outer fields") {
        case class Config(value: String)
        case class SettingsV1(configs: Map[String, Config])
        case class SettingsV2(configs: Map[String, Config], version: Int)

        implicit val configSchema: Schema[Config]         = Schema.derived[Config]
        implicit val settingsV1Schema: Schema[SettingsV1] = Schema.derived[SettingsV1]
        implicit val settingsV2Schema: Schema[SettingsV2] = Schema.derived[SettingsV2]

        val migration = Migration
          .newBuilder[SettingsV1, SettingsV2]
          .addField(_.version, literal(2))
          .build

        val input = SettingsV1(
          Map("setting1" -> Config("on"), "setting2" -> Config("off"))
        )
        val result = migration(input)

        assertTrue(result == Right(SettingsV2(Map("setting1" -> Config("on"), "setting2" -> Config("off")), 2)))
      },

      test("Nested field rename in deeply nested path") {
        case class L3V1(oldField: Int)
        case class L2V1(l3: L3V1)
        case class L1V1(l2: L2V1)

        case class L3V2(newField: Int)
        case class L2V2(l3: L3V2)
        case class L1V2(l2: L2V2)

        implicit val l3V1Schema: Schema[L3V1] = Schema.derived[L3V1]
        implicit val l2V1Schema: Schema[L2V1] = Schema.derived[L2V1]
        implicit val l1V1Schema: Schema[L1V1] = Schema.derived[L1V1]
        implicit val l3V2Schema: Schema[L3V2] = Schema.derived[L3V2]
        implicit val l2V2Schema: Schema[L2V2] = Schema.derived[L2V2]
        implicit val l1V2Schema: Schema[L1V2] = Schema.derived[L1V2]

        val migration = Migration
          .newBuilder[L1V1, L1V2]
          .renameField(_.l2.l3.oldField, _.l2.l3.newField)
          .build

        val input  = L1V1(L2V1(L3V1(42)))
        val result = migration(input)

        assertTrue(result == Right(L1V2(L2V2(L3V2(42)))))
      },

      test("Multiple operations on nested types - add and rename fields") {
        case class InnerV1(a: Int, b: String)
        case class OuterV1(outer: String, inner: InnerV1)

        case class InnerV2(a: Int, c: String, d: Boolean)
        case class OuterV2(outer: String, inner: InnerV2)

        implicit val innerV1Schema: Schema[InnerV1] = Schema.derived[InnerV1]
        implicit val outerV1Schema: Schema[OuterV1] = Schema.derived[OuterV1]
        implicit val innerV2Schema: Schema[InnerV2] = Schema.derived[InnerV2]
        implicit val outerV2Schema: Schema[OuterV2] = Schema.derived[OuterV2]

        val innerMigration = Migration
          .newBuilder[InnerV1, InnerV2]
          .renameField(_.b, _.c)
          .addField(_.d, literal(true))
          .build

        val migration = Migration
          .newBuilder[OuterV1, OuterV2]
          .migrateField(_.inner, innerMigration)
          .build

        val input  = OuterV1("Test", InnerV1(10, "hello"))
        val result = migration(input)

        assertTrue(result == Right(OuterV2("Test", InnerV2(10, "hello", true))))
      }
    ),

    suite("Deep Nested Selectors")(
      test("renameField with deep nested selector") {
        case class Address1(street: String, city: String)
        case class Person1(name: String, address: Address1)

        case class Address2(streetName: String, city: String)
        case class Person2(name: String, address: Address2)

        implicit val a1Schema: Schema[Address1] = Schema.derived
        implicit val p1Schema: Schema[Person1]  = Schema.derived
        implicit val a2Schema: Schema[Address2] = Schema.derived
        implicit val p2Schema: Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .renameField(_.address.street, _.address.streetName)
          .build

        val input  = Person1("Alice", Address1("123 Main", "NYC"))
        val result = migration(input)

        assertTrue(result == Right(Person2("Alice", Address2("123 Main", "NYC"))))
      },
      test("addField with deep nested selector") {
        case class Address1(street: String)
        case class Person1(name: String, address: Address1)

        case class Address2(street: String, number: Int)
        case class Person2(name: String, address: Address2)

        implicit val a1Schema: Schema[Address1] = Schema.derived
        implicit val p1Schema: Schema[Person1]  = Schema.derived
        implicit val a2Schema: Schema[Address2] = Schema.derived
        implicit val p2Schema: Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .addField(_.address.number, literal(0))
          .build

        val input  = Person1("Alice", Address1("123 Main"))
        val result = migration(input)

        assertTrue(result == Right(Person2("Alice", Address2("123 Main", 0))))
      },
      test("dropField with deep nested selector") {
        case class Address1(street: String, zip: String)
        case class Person1(name: String, address: Address1)

        case class Address2(street: String)
        case class Person2(name: String, address: Address2)

        implicit val a1Schema: Schema[Address1] = Schema.derived
        implicit val p1Schema: Schema[Person1]  = Schema.derived
        implicit val a2Schema: Schema[Address2] = Schema.derived
        implicit val p2Schema: Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .dropField(_.address.zip, literal("00000"))
          .build

        val input  = Person1("Alice", Address1("123 Main", "10001"))
        val result = migration(input)

        assertTrue(result == Right(Person2("Alice", Address2("123 Main"))))
      },
      test("combined deep rename and add with nested selectors") {
        case class Address1(street: String)
        case class Person1(name: String, address: Address1)

        case class Address2(streetName: String, number: Int)
        case class Person2(name: String, address: Address2)

        implicit val a1Schema: Schema[Address1] = Schema.derived
        implicit val p1Schema: Schema[Person1]  = Schema.derived
        implicit val a2Schema: Schema[Address2] = Schema.derived
        implicit val p2Schema: Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .renameField(_.address.street, _.address.streetName)
          .addField(_.address.number, literal(0))
          .build

        val input  = Person1("Alice", Address1("123 Main"))
        val result = migration(input)

        assertTrue(result == Right(Person2("Alice", Address2("123 Main", 0))))
      },
      test("3-level deep addField") {
        case class Street1(name: String)
        case class Address1(street: Street1, city: String)
        case class Person1(name: String, address: Address1)

        case class Street2(name: String, number: Int)
        case class Address2(street: Street2, city: String)
        case class Person2(name: String, address: Address2)

        implicit val s1: Schema[Street1]  = Schema.derived
        implicit val a1: Schema[Address1] = Schema.derived
        implicit val p1: Schema[Person1]  = Schema.derived
        implicit val s2: Schema[Street2]  = Schema.derived
        implicit val a2: Schema[Address2] = Schema.derived
        implicit val p2: Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .addField(_.address.street.number, literal(0))
          .build

        val input  = Person1("Alice", Address1(Street1("Main"), "NYC"))
        val result = migration(input)

        assertTrue(result == Right(Person2("Alice", Address2(Street2("Main", 0), "NYC"))))
      },
      test("3-level deep renameField") {
        case class Street1(name: String)
        case class Address1(street: Street1)
        case class Person1(info: Address1)

        case class Street2(label: String)
        case class Address2(street: Street2)
        case class Person2(info: Address2)

        implicit val s1: Schema[Street1]  = Schema.derived
        implicit val a1: Schema[Address1] = Schema.derived
        implicit val p1: Schema[Person1]  = Schema.derived
        implicit val s2: Schema[Street2]  = Schema.derived
        implicit val a2: Schema[Address2] = Schema.derived
        implicit val p2: Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .renameField(_.info.street.name, _.info.street.label)
          .build

        val input  = Person1(Address1(Street1("Main")))
        val result = migration(input)

        assertTrue(result == Right(Person2(Address2(Street2("Main")))))
      },
      test("3-level deep combined rename and drop") {
        case class Geo1(lat: Double, lng: Double, alt: Double)
        case class Location1(geo: Geo1)
        case class Event1(location: Location1)

        case class Geo2(latitude: Double, lng: Double)
        case class Location2(geo: Geo2)
        case class Event2(location: Location2)

        implicit val g1: Schema[Geo1]      = Schema.derived
        implicit val l1: Schema[Location1] = Schema.derived
        implicit val e1: Schema[Event1]    = Schema.derived
        implicit val g2: Schema[Geo2]      = Schema.derived
        implicit val l2: Schema[Location2] = Schema.derived
        implicit val e2: Schema[Event2]    = Schema.derived

        val migration = Migration
          .newBuilder[Event1, Event2]
          .renameField(_.location.geo.lat, _.location.geo.latitude)
          .dropField(_.location.geo.alt, literal(0.0))
          .build

        val input  = Event1(Location1(Geo1(40.7, -74.0, 10.0)))
        val result = migration(input)

        assertTrue(result == Right(Event2(Location2(Geo2(40.7, -74.0)))))
      },
      test("deep nested migrateField composes validated builders") {
        case class Addr1(street: String, city: String)
        case class Org1(name: String, addr: Addr1)

        case class Addr2(street: String, city: String, zip: String)
        case class Org2(name: String, addr: Addr2)

        implicit val a1: Schema[Addr1] = Schema.derived
        implicit val o1: Schema[Org1]  = Schema.derived
        implicit val a2: Schema[Addr2] = Schema.derived
        implicit val o2: Schema[Org2]  = Schema.derived

        val addrMigration = Migration
          .newBuilder[Addr1, Addr2]
          .addField(_.zip, literal("00000"))
          .build

        val migration = Migration
          .newBuilder[Org1, Org2]
          .migrateField(_.addr, addrMigration)
          .build

        val input  = Org1("Acme", Addr1("123 Main", "NYC"))
        val result = migration(input)

        assertTrue(result == Right(Org2("Acme", Addr2("123 Main", "NYC", "00000"))))
      }
    ),

    suite("Recursive Type Limitations")(
      test("recursive type identity migration works") {
        case class ListNode(value: Int, next: Option[ListNode])

        implicit lazy val listNodeSchema: Schema[ListNode] = Schema.derived[ListNode]

        val migration = Migration.identity[ListNode]

        val input  = ListNode(1, Some(ListNode(2, None)))
        val result = migration(input)

        assertTrue(result == Right(input))
      }
    ),

    // DynamicSchemaExpr.Literal now carries Schema[_] alongside DynamicValue.
    // Two sealed traits whose same-named case produce Variant("Red", Record.empty) are
    // now distinguishable because the Literal retains the originating schema.
    suite("Enum case default literal — schema preserved")(
      // DynamicValue itself is still ambiguous; the fix is in the Literal wrapper.
      test("all-no-field and mixed enum produce identical DynamicValue for the same case name") {
        import EnumLiteralFixtures._
        assertTrue(Schema[Color].toDynamicValue(Red) == Schema[MixedColor].toDynamicValue(MixedColor.Red))
      },
      // Schema is preserved at both the SchemaExpr and DynamicSchemaExpr layers.
      test("SchemaExpr.literal preserves isEnumeration in outputSchema") {
        import EnumLiteralFixtures._
        assertTrue(
          SchemaExpr.literal[Any, Color](Red).outputSchema.reflect.isEnumeration,
          !SchemaExpr.literal[Any, MixedColor](MixedColor.Red).outputSchema.reflect.isEnumeration
        )
      },
      // Literal carries the schema so the two are now distinguishable.
      test("DynamicSchemaExpr.Literal is distinct for all-no-field vs mixed enum") {
        import EnumLiteralFixtures._
        assertTrue(
          SchemaExpr.literal[Any, Color](Red).dynamic != SchemaExpr.literal[Any, MixedColor](MixedColor.Red).dynamic
        )
      },
      // Migration representation contract restored — addField produces distinct DynamicMigrations.
      test("addField for all-no-field vs mixed enum produces distinct DynamicMigrations") {
        import EnumLiteralFixtures._
        val migToV2 = Migration.newBuilder[TaskV1, TaskV2].addField(_.color, literal(Red: Color)).build
        val migToV3 = Migration.newBuilder[TaskV1, TaskV3].addField(_.color, literal(MixedColor.Red: MixedColor)).build
        assertTrue(migToV2.dynamicMigration != migToV3.dynamicMigration)
      },
      // Schema carried in the Literal lets an interpreter distinguish enum types.
      // isEnumeration is recoverable from the action's default DynamicSchemaExpr.
      test("AddField literal schema correctly reports isEnumeration for each sealed trait") {
        import EnumLiteralFixtures._
        val migToV2     = Migration.newBuilder[TaskV1, TaskV2].addField(_.color, literal(Red: Color)).build
        val migToV3     = Migration.newBuilder[TaskV1, TaskV3].addField(_.color, literal(MixedColor.Red: MixedColor)).build
        val colorIsEnum = migToV2.dynamicMigration.actions.head match {
          case MigrationAction.AddField(_, DynamicSchemaExpr.Literal(_, schema)) =>
            schema.reflect.isEnumeration
          case _ => false
        }
        val mixedIsEnum = migToV3.dynamicMigration.actions.head match {
          case MigrationAction.AddField(_, DynamicSchemaExpr.Literal(_, schema)) =>
            schema.reflect.isEnumeration
          case _ => true
        }
        assertTrue(colorIsEnum, !mixedIsEnum)
      }
    )
  )
}
