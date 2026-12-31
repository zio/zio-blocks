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

import zio.test.*
import zio.blocks.schema.*

object MigrationBuildValidationSpec extends ZIOSpecDefault {

  private def literal[A: Schema](value: A): SchemaExpr[Any, A] =
    SchemaExpr.literal(value)

  def spec: Spec[TestEnvironment, Any] = suite("MigrationBuildValidationSpec")(
    suite("build validation")(
      test("build succeeds when all fields are handled via auto-mapping") {
        case class PersonV1(name: String, age: Int)
        case class PersonV2(name: String, age: Int)

        given Schema[PersonV1] = Schema.derived[PersonV1]
        given Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .build

        val input  = PersonV1("Alice", 30)
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice", 30)))
      },
      test("build succeeds when new field is added") {
        case class PersonV1(name: String)
        case class PersonV2(name: String, age: Int)

        given Schema[PersonV1] = Schema.derived[PersonV1]
        given Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build

        val input  = PersonV1("Alice")
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice", 0)))
      },
      test("build succeeds when field is dropped") {
        case class PersonV1(name: String, age: Int)
        case class PersonV2(name: String)

        given Schema[PersonV1] = Schema.derived[PersonV1]
        given Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .dropField(_.age, literal(0))
          .build

        val input  = PersonV1("Alice", 30)
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice")))
      },
      test("build succeeds when field is renamed") {
        case class PersonV1(firstName: String)
        case class PersonV2(fullName: String)

        given Schema[PersonV1] = Schema.derived[PersonV1]
        given Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .renameField(_.firstName, _.fullName)
          .build

        val input  = PersonV1("Alice")
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice")))
      },
      test("build succeeds when field is transformed") {
        case class PersonV1(age: Int)
        case class PersonV2(age: Long)

        given Schema[PersonV1] = Schema.derived[PersonV1]
        given Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .transformField(_.age, _.age, literal(30L))
          .build

        val input  = PersonV1(30)
        val result = migration(input)

        assertTrue(result == Right(PersonV2(30L)))
      },
      test("build succeeds when required field is optionalized") {
        case class V1(age: Int)
        case class V2(age: Option[Int])

        given Schema[V1] = Schema.derived[V1]
        given Schema[V2] = Schema.derived[V2]

        val migration = Migration
          .newBuilder[V1, V2]
          .optionalizeField(_.age, _.age)
          .build

        val input  = V1(30)
        val result = migration(input)

        assertTrue(result == Right(V2(Some(30))))
      },
      test("optionalizeField fails to compile when source field is already Option") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class V1(nickname: Option[String])
          case class V2(nickname: Option[String])

          given Schema[V1] = Schema.derived[V1]
          given Schema[V2] = Schema.derived[V2]

          Migration.newBuilder[V1, V2].optionalizeField(_.nickname, _.nickname).build
          """
        }.map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(_.contains("non-optional"))
          )
        }
      },
      test("optionalizeField fails to compile when source field is already Maybe") {
        typeCheck {
          """
          import zio.blocks.maybe.Maybe
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class V1(nickname: Maybe[String])
          case class V2(nickname: Maybe[String])

          given Schema[V1] = Schema.derived[V1]
          given Schema[V2] = Schema.derived[V2]

          Migration.newBuilder[V1, V2].optionalizeField(_.nickname, _.nickname).build
          """
        }.map { result =>
          assertTrue(result.isLeft)
        }
      },
      test("mandateField fails to compile when source field is not optional") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class V1(age: Int)
          case class V2(age: Int)

          given Schema[V1] = Schema.derived[V1]
          given Schema[V2] = Schema.derived[V2]

          Migration.newBuilder[V1, V2].mandateField(_.age, _.age, SchemaExpr.literal(0)).build
          """
        }.map { result =>
          assertTrue(result.isLeft)
        }
      },
      test("optionalizeField fails to compile when target field is not optional") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class V1(age: Int)
          case class V2(age: Int)

          given Schema[V1] = Schema.derived[V1]
          given Schema[V2] = Schema.derived[V2]

          Migration.newBuilder[V1, V2].optionalizeField(_.age, _.age).build
          """
        }.map { result =>
          assertTrue(result.isLeft)
        }
      },
      test("build fails to compile when target field is missing") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration
          
          case class V1(name: String)
          case class V2(name: String, age: Int)

          given Schema[V1] = Schema.derived[V1]
          given Schema[V2] = Schema.derived[V2]

          Migration.newBuilder[V1, V2].build
          """
        }.map { result =>
          assertTrue(result.isLeft)
        }
      },
      test("build fails to compile when source field is not handled") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration
          
          case class V1(name: String, age: Int)
          case class V2(name: String)

          given Schema[V1] = Schema.derived[V1]
          given Schema[V2] = Schema.derived[V2]

          Migration.newBuilder[V1, V2].build
          """
        }.map { result =>
          assertTrue(result.isLeft)
        }
      },
      test("builder can be inspected before build") {
        case class PersonV1(name: String)
        case class PersonV2(name: String, age: Int)

        given Schema[PersonV1] = Schema.derived[PersonV1]
        given Schema[PersonV2] = Schema.derived[PersonV2]

        val builder = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))

        assertTrue(builder.actions.length == 1)
      },
      test("build succeeds with migrateField for nested type migration") {
        case class AddressV1(street: String, city: String)
        case class AddressV2(street: String, city: String, zip: String)
        case class PersonV1(name: String, address: AddressV1)
        case class PersonV2(name: String, address: AddressV2)

        given Schema[AddressV1] = Schema.derived[AddressV1]
        given Schema[AddressV2] = Schema.derived[AddressV2]
        given Schema[PersonV1]  = Schema.derived[PersonV1]
        given Schema[PersonV2]  = Schema.derived[PersonV2]

        val addressMigration = Migration
          .newBuilder[AddressV1, AddressV2]
          .addField(_.zip, literal("00000"))
          .build

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .migrateField(_.address, addressMigration)
          .build

        val input  = PersonV1("Alice", AddressV1("123 Main St", "Springfield"))
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice", AddressV2("123 Main St", "Springfield", "00000"))))
      },
      test("build fails to compile when nested field is missing without migrateField") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class AddressV1(street: String, city: String)
          case class AddressV2(street: String, city: String, zip: String)
          case class PersonV1(name: String, address: AddressV1)
          case class PersonV2(name: String, address: AddressV2)

          given Schema[AddressV1] = Schema.derived[AddressV1]
          given Schema[AddressV2] = Schema.derived[AddressV2]
          given Schema[PersonV1]  = Schema.derived[PersonV1]
          given Schema[PersonV2]  = Schema.derived[PersonV2]

          Migration.newBuilder[PersonV1, PersonV2].build
          """
        }.map { result =>
          assertTrue(result.isLeft)
        }
      },
      test("build succeeds with migrateField when dropping nested field") {
        case class AddressV1(street: String, city: String, zip: String)
        case class AddressV2(street: String, city: String)
        case class PersonV1(name: String, address: AddressV1)
        case class PersonV2(name: String, address: AddressV2)

        given Schema[AddressV1] = Schema.derived[AddressV1]
        given Schema[AddressV2] = Schema.derived[AddressV2]
        given Schema[PersonV1]  = Schema.derived[PersonV1]
        given Schema[PersonV2]  = Schema.derived[PersonV2]

        val addressMigration = Migration
          .newBuilder[AddressV1, AddressV2]
          .dropField(_.zip, literal("00000"))
          .build

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .migrateField(_.address, addressMigration)
          .build

        val input  = PersonV1("Alice", AddressV1("123 Main St", "Springfield", "12345"))
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice", AddressV2("123 Main St", "Springfield"))))
      },
      test("build succeeds when nested types are identical (auto-mapped)") {
        case class Address(street: String, city: String)
        case class PersonV1(name: String, address: Address)
        case class PersonV2(name: String, address: Address, age: Int)

        given Schema[Address]  = Schema.derived[Address]
        given Schema[PersonV1] = Schema.derived[PersonV1]
        given Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .addField(_.age, literal(0))
          .build

        val input  = PersonV1("Alice", Address("123 Main St", "Springfield"))
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice", Address("123 Main St", "Springfield"), 0)))
      },
      test("build succeeds with deep nested addField") {
        case class Address1(street: String)
        case class Person1(name: String, address: Address1)

        case class Address2(street: String, number: Int)
        case class Person2(name: String, address: Address2)

        given Schema[Address1] = Schema.derived
        given Schema[Person1]  = Schema.derived
        given Schema[Address2] = Schema.derived
        given Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .addField(_.address.number, literal(0))
          .build

        val input  = Person1("Alice", Address1("123 Main"))
        val result = migration(input)

        assertTrue(result == Right(Person2("Alice", Address2("123 Main", 0))))
      },
      test("build succeeds with deep nested renameField") {
        case class Address1(street: String, city: String)
        case class Person1(name: String, address: Address1)

        case class Address2(streetName: String, city: String)
        case class Person2(name: String, address: Address2)

        given Schema[Address1] = Schema.derived
        given Schema[Person1]  = Schema.derived
        given Schema[Address2] = Schema.derived
        given Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .renameField(_.address.street, _.address.streetName)
          .build

        val input  = Person1("Alice", Address1("123 Main", "NYC"))
        val result = migration(input)

        assertTrue(result == Right(Person2("Alice", Address2("123 Main", "NYC"))))
      },
      test("build succeeds with 3-level deep addField") {
        case class Street1(name: String)
        case class Address1(street: Street1, city: String)
        case class Person1(name: String, address: Address1)

        case class Street2(name: String, number: Int)
        case class Address2(street: Street2, city: String)
        case class Person2(name: String, address: Address2)

        given Schema[Street1]  = Schema.derived
        given Schema[Address1] = Schema.derived
        given Schema[Person1]  = Schema.derived
        given Schema[Street2]  = Schema.derived
        given Schema[Address2] = Schema.derived
        given Schema[Person2]  = Schema.derived

        val migration = Migration
          .newBuilder[Person1, Person2]
          .addField(_.address.street.number, literal(0))
          .build

        val input  = Person1("Alice", Address1(Street1("Main"), "NYC"))
        val result = migration(input)

        assertTrue(result == Right(Person2("Alice", Address2(Street2("Main", 0), "NYC"))))
      },
      test("build fails when deep nested target field not provided") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class Street1(name: String)
          case class Address1(street: Street1)
          case class Person1(info: Address1)

          case class Street2(name: String, number: Int)
          case class Address2(street: Street2)
          case class Person2(info: Address2)

          given Schema[Street1]  = Schema.derived
          given Schema[Address1] = Schema.derived
          given Schema[Person1]  = Schema.derived
          given Schema[Street2]  = Schema.derived
          given Schema[Address2] = Schema.derived
          given Schema[Person2]  = Schema.derived

          Migration.newBuilder[Person1, Person2].build
          """
        }.map { result =>
          assertTrue(result.isLeft)
        }
      },
      test("phantom type tracks deep field path correctly") {
        case class Inner1(x: Int)
        case class Outer1(inner: Inner1, y: String)

        case class Inner2(x: Int, z: Boolean)
        case class Outer2(inner: Inner2, y: String)

        given Schema[Inner1] = Schema.derived
        given Schema[Outer1] = Schema.derived
        given Schema[Inner2] = Schema.derived
        given Schema[Outer2] = Schema.derived

        val migration = Migration
          .newBuilder[Outer1, Outer2]
          .addField(_.inner.z, literal(false))
          .build

        val input  = Outer1(Inner1(42), "hello")
        val result = migration(input)

        assertTrue(result == Right(Outer2(Inner2(42, false), "hello")))
      },
      test("phantom type distinguishes depth: shallow field does not satisfy deep requirement") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class Inner1(x: Int)
          case class Outer1(inner: Inner1, extra: String)

          case class Inner2(x: Int, extra: String)
          case class Outer2(inner: Inner2, extra: String)

          given Schema[Inner1] = Schema.derived
          given Schema[Outer1] = Schema.derived
          given Schema[Inner2] = Schema.derived
          given Schema[Outer2] = Schema.derived

          Migration.newBuilder[Outer1, Outer2].build
          """
        }.map { result =>
          assertTrue(result.isLeft)
        }
      },
      test("build succeeds with migrateField for nested structural target fields") {
        typeCheck {
          """
          import scala.language.reflectiveCalls
          import scala.reflect.Selectable.reflectiveSelectable
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          type StreetV1 = { def name: String }
          type AddressV1 = { def street: StreetV1; def city: String }
          type PersonV1 = { def name: String; def address: AddressV1 }

          type StreetV2 = { def name: String; def number: Int }
          type AddressV2 = { def street: StreetV2; def city: String }
          type PersonV2 = { def name: String; def address: AddressV2 }

          given Schema[StreetV1] = Schema.derived[StreetV1]
          given Schema[AddressV1] = Schema.derived[AddressV1]
          given Schema[PersonV1] = Schema.derived[PersonV1]
          given Schema[StreetV2] = Schema.derived[StreetV2]
          given Schema[AddressV2] = Schema.derived[AddressV2]
          given Schema[PersonV2] = Schema.derived[PersonV2]

          val streetMigration: Migration[StreetV1, StreetV2] = Migration
            .newBuilder[StreetV1, StreetV2]
            .addField(_.number, SchemaExpr.literal(0))
            .build

          val addressMigration: Migration[AddressV1, AddressV2] = Migration
            .newBuilder[AddressV1, AddressV2]
            .migrateField(_.street, streetMigration)
            .build

          Migration
            .newBuilder[PersonV1, PersonV2]
            .migrateField(_.address, addressMigration)
            .build
          """
        }.map { result =>
          assertTrue(result.isRight)
        }
      } @@ TestAspect.exceptJS,
      test("build fails to compile on duplicate AddField for same target") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class V1(name: String)
          case class V2(name: String, age: Int)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .addField(_.age, SchemaExpr.literal(0))
            .addField(_.age, SchemaExpr.literal(1))
            .build
          """
        }.map { result =>
          // The reported error is the call-site transition abort.
          assertTrue(result.isLeft, result.left.exists(_.contains("already exists")))
        }
      },
      test("build fails to compile when rename target collides with auto-mapped field") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class V1(name: String, fullName: String)
          case class V2(fullName: String)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .renameField(_.name, _.fullName)
            .build
          """
        }.map { result =>
          // The reported error is the call-site transition abort.
          assertTrue(result.isLeft, result.left.exists(_.contains("already exists")))
        }
      },
      test("build fails to compile when two ops provide the same target field") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class V1(name: String, extra: String)
          case class V2(name: String, total: Int)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .addField(_.total, SchemaExpr.literal(0))
            .renameField(_.extra, _.total)
            .build
          """
        }.map { result =>
          // `addField` and `renameField` are structurally different Changeset members, so
          // the type is NOT collapsed — the call-site name-based check catches it.
          assertTrue(result.isLeft, result.left.exists(_.contains("already exists")))
        }
      },
      test("build succeeds chaining rename and transform on disjoint targets") {
        case class PersonV1(name: String, age: Int)
        case class PersonV2(fullName: String, age: Long)

        given Schema[PersonV1] = Schema.derived[PersonV1]
        given Schema[PersonV2] = Schema.derived[PersonV2]

        val migration = Migration
          .newBuilder[PersonV1, PersonV2]
          .renameField(_.name, _.fullName)
          .transformField(_.age, _.age, literal(30L))
          .build

        val input  = PersonV1("Alice", 30)
        val result = migration(input)

        assertTrue(result == Right(PersonV2("Alice", 30L)))
      },
      test("build fails to compile when addField targets a field present in the source type") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class V1(name: String, age: Int)
          case class V2(name: String, age: Int)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .addField(_.age, SchemaExpr.literal(0))
            .build
          """
        }.map { result =>
          // The reported error is the call-site transition abort.
          assertTrue(result.isLeft, result.left.exists(_.contains("already exists")))
        }
      },
      test("build fails to compile when dropping an already-dropped field") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class V1(name: String)
          case class V2(name: String)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .dropField(_.name, SchemaExpr.literal("x"))
            .dropField(_.name, SchemaExpr.literal("x"))
            .build
          """
        }.map { result =>
          // The reported error is the call-site transition abort.
          assertTrue(result.isLeft, result.left.exists(_.contains("is not present")))
        }
      },
      test("build fails to compile when rename targets an existing field") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class V1(a: String, b: String)
          case class V2(a: String, b: String)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .renameField(_.a, _.b)
            .build
          """
        }.map { result =>
          // The reported error is the call-site transition abort.
          assertTrue(result.isLeft, result.left.exists(_.contains("already exists")))
        }
      },
      test("build succeeds dropping then re-adding the same field") {
        case class V1(name: String, legacy: Int)
        case class V2(name: String, legacy: Int)

        given Schema[V1] = Schema.derived[V1]
        given Schema[V2] = Schema.derived[V2]

        val migration = Migration
          .newBuilder[V1, V2]
          .dropField(_.legacy, literal(0))
          .addField(_.legacy, literal(5))
          .build

        val input  = V1("x", 1)
        val result = migration(input)

        assertTrue(result == Right(V2("x", 5)))
      },
      test("build fails to compile when dropping a child of an already-dropped parent field") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class Address(street: String)
          case class V1(name: String, address: Address)
          case class V2(name: String)
          given Schema[Address] = Schema.derived
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .dropField(_.address, SchemaExpr.literal(Address("x")))
            .dropField(_.address.street, SchemaExpr.literal(""))
            .build
          """
        }.map { result =>
          assertTrue(result.isLeft, result.left.exists(_.contains("is not present")))
        }
      },
      test("build fails to compile when adding a nested field under a missing parent") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class Extra(zip: Int)
          case class V1(name: String)
          case class V2(name: String, extra: Extra)
          given Schema[Extra] = Schema.derived
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .addField(_.extra.zip, SchemaExpr.literal(0))
            .build
          """
        }.map { result =>
          assertTrue(result.isLeft, result.left.exists(_.contains("requires parent field")))
        }
      },
      test("renameField fails to compile when source and target field names are identical") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration.Migration

          case class V1(name: String)
          case class V2(name: String)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2].renameField(_.name, _.name).build
          """
        }.map { result =>
          assertTrue(result.isLeft, result.left.exists(_.contains("different source and target field names")))
        }
      },
      test("mandateField fails to compile when target field is optional") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class V1(x: Option[Int])
          case class V2(x: Option[Int])
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2].mandateField(_.x, _.x, SchemaExpr.literal(0)).build
          """
        }.map { result =>
          assertTrue(result.isLeft, result.left.exists(_.contains("non-optional type")))
        }
      },
      test("transformElements fails to compile on a field that was already dropped") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class V1(name: String, items: List[Int])
          case class V2(name: String)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .dropField(_.items, SchemaExpr.literal(List.empty[Int]))
            .transformElements(_.items, SchemaExpr.literal(0))
            .build
          """
        }.map { result =>
          assertTrue(result.isLeft, result.left.exists(_.contains("is not present")))
        }
      },
      test("dropping a nested source field that migrateField renamed away fails to compile") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class InnerV1(street: String)
          case class InnerV2(streetName: String)
          case class V1(address: InnerV1)
          case class V2(address: InnerV2)
          given Schema[InnerV1] = Schema.derived
          given Schema[InnerV2] = Schema.derived
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          val innerMigration = Migration
            .newBuilder[InnerV1, InnerV2]
            .renameField(_.street, _.streetName)
            .build

          Migration.newBuilder[V1, V2]
            .migrateField(_.address, innerMigration)
            .dropField(_.address.street, SchemaExpr.literal(""))
            .build
          """
        }.map { result =>
          assertTrue(result.isLeft, result.left.exists(_.contains("is not present")))
        }
      },
      test("addField under a missing parent fails for an unenumerable source type") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration.Migration

          case class Extra(zip: Int)
          case class V1()
          case class V2(extra: Extra)
          given Schema[Extra] = Schema.derived
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          Migration.newBuilder[V1, V2]
            .addField(_.extra.zip, SchemaExpr.literal(0))
            .build
          """
        }.map { result =>
          assertTrue(result.isLeft, result.left.exists(_.contains("requires parent field")))
        }
      }
    ),
    suite("Changeset type inference")(
      test("addField accumulates AddField in Changeset") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration._

          case class V1(name: String)
          case class V2(name: String, age: Int)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          val x: Int = Migration.newBuilder[V1, V2].addField(_.age, SchemaExpr.literal(0))
          """
        }.map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(_.contains("Changeset.AddField[(\"age\" : String)]"))
          )
        }
      },
      test("dropField accumulates DropField in Changeset") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration._

          case class V1(name: String, age: Int)
          case class V2(name: String)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          val x: Int = Migration.newBuilder[V1, V2].dropField(_.age, SchemaExpr.literal(0))
          """
        }.map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(_.contains("Changeset.DropField[(\"age\" : String)]"))
          )
        }
      },
      test("renameField accumulates RenameField in Changeset") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.migration._

          case class V1(name: String)
          case class V2(fullName: String)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          val x: Int = Migration.newBuilder[V1, V2].renameField(_.name, _.fullName)
          """
        }.map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("Changeset.RenameField[(\"name\" : String)") &&
                msg.contains("(\"fullName\" : String)]")
            )
          )
        }
      },
      test("transformField accumulates TransformField in Changeset") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration._

          case class V1(age: Int)
          case class V2(age: Long)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          val x: Int = Migration.newBuilder[V1, V2].transformField(_.age, _.age, SchemaExpr.literal(0L))
          """
        }.map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("Changeset.TransformField[(\"age\" : String)") &&
                msg.contains("(\"age\" : String)]")
            )
          )
        }
      },
      test("chained operations accumulate all operations in Changeset") {
        typeCheck {
          """
          import zio.blocks.schema.Schema
          import zio.blocks.schema.SchemaExpr
          import zio.blocks.schema.migration._

          case class V1(name: String, age: Int)
          case class V2(fullName: String, age: Int, email: String)
          given Schema[V1] = Schema.derived
          given Schema[V2] = Schema.derived

          val x: Int = Migration.newBuilder[V1, V2]
            .renameField(_.name, _.fullName)
            .addField(_.email, SchemaExpr.literal(""))
          """
        }.map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("Changeset.RenameField[(\"name\" : String)") &&
                msg.contains("(\"fullName\" : String)]")
            ),
            result.left.exists(_.contains("Changeset.AddField[(\"email\" : String)]"))
          )
        }
      }
    )
  )
}
