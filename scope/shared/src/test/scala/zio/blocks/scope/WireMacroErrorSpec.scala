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

package zio.blocks.scope

import zio.test._

/**
 * Tests that Scope macros produce correct compile-time error messages.
 *
 * Uses ZIO Test's typeCheck macro to verify that:
 *   1. Invalid usages fail to compile
 *   2. Error messages contain expected content (type names, hints, etc.)
 *
 * Note: Error message formatting (colors, box-drawing) varies between Scala
 * versions and terminals. These tests focus on semantic content.
 */
object WireMacroErrorSpec extends ZIOSpecDefault {

  // Test fixtures - traits and classes for triggering errors
  trait DatabaseTrait {
    def query(): String
  }

  abstract class AbstractService

  // For subtype conflict testing
  trait Animal
  trait Dog extends Animal

  def spec = suite("Wire macro errors")(
    suite("NotAClass errors")(
      test("Wire.shared[T] for trait fails with helpful message") {
        typeCheck("""
          import zio.blocks.scope._
          trait MyTrait
          Wire.shared[MyTrait]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg => msg.contains("Scope Error") && msg.contains("not a class"))
          )
        }
      },
      test("Wire.unique[T] for trait fails with helpful message") {
        typeCheck("""
          import zio.blocks.scope._
          trait MyTrait
          Wire.unique[MyTrait]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg => msg.contains("Scope Error") && msg.contains("not a class"))
          )
        }
      },
      test("error suggests using Wire.Shared/Wire.Unique directly") {
        typeCheck("""
          import zio.blocks.scope._
          trait MyTrait
          Wire.shared[MyTrait]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg => msg.contains("Wire.Shared") || msg.contains("Wire.Unique"))
          )
        }
      },
      test("error for abstract class shows correct message") {
        typeCheck("""
          import zio.blocks.scope._
          abstract class MyAbstract
          Wire.shared[MyAbstract]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg => msg.contains("Scope Error") && msg.contains("not a class"))
          )
        }
      }
    ),
    suite("SubtypeConflict errors")(
      test("subtype conflict is detected for class with related type params") {
        typeCheck("""
          import zio.blocks.scope._
          import java.io.{InputStream, FileInputStream}

          class BadService(input: InputStream, file: FileInputStream)
          Wire.shared[BadService]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("subtype") ||
                msg.contains("Dependency type conflict") ||
                msg.contains("FileInputStream") ||
                msg.contains("InputStream")
            )
          )
        }
      },
      test("subtype conflict error suggests wrapping types") {
        typeCheck("""
          import zio.blocks.scope._
          import java.io.{InputStream, FileInputStream}

          class BadService(input: InputStream, file: FileInputStream)
          Wire.shared[BadService]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("wrap") ||
                msg.contains("wrapper") ||
                msg.contains("distinct") ||
                msg.contains("subtype")
            )
          )
        }
      }
    ),

    suite("DependencyCycle errors")(
      test("reports E10 with the cycle path instead of crashing the macro") {
        typeCheck("""
          import zio.blocks.scope._

          class InventoryRepo(prices: PriceService)
          class PriceService(inventory: InventoryRepo)
          class Catalog(inventory: InventoryRepo)

          Resource.from[Catalog]()
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("Scope Error") &&
                msg.contains("Dependency cycle detected") &&
                msg.contains("InventoryRepo") &&
                msg.contains("PriceService") &&
                !msg.contains("NoSuchElementException")
            )
          )
        }
      },
      test("reports E10 for a self-referential constructor") {
        typeCheck("""
          import zio.blocks.scope._

          class SelfDependent(self: SelfDependent)

          Resource.from[SelfDependent]()
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("Dependency cycle detected") &&
                msg.contains("SelfDependent") &&
                !msg.contains("NoSuchElementException")
            )
          )
        }
      },
      test("reports E10 for a cycle through an explicit wire's output type") {
        typeCheck("""
          import zio.blocks.scope._

          trait Service
          class ServiceImpl(self: ServiceImpl) extends Service

          Resource.from[Service](Wire.shared[ServiceImpl])
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("Dependency cycle detected") &&
                msg.contains("ServiceImpl") &&
                !msg.contains("NoSuchElementException")
            )
          )
        }
      },
      test("reports E10 for a cycle whose dependency uses an aliased wire type") {
        typeCheck("""
          import zio.blocks.scope._

          trait Service
          class ServiceImpl(self: Service) extends Service

          Resource.from[Service](Wire.shared[ServiceImpl])
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg =>
              msg.contains("Dependency cycle detected") &&
                msg.contains("Service") &&
                msg.contains("ServiceImpl") &&
                !msg.contains("NoSuchElementException")
            )
          )
        }
      },
      test("accepts a valid shared diamond through a subtype wire") {
        typeCheck("""
          import zio.blocks.scope._

          trait Store
          class StoreImpl extends Store
          class Prices(store: Store)
          class Inventory(store: Store, prices: Prices)
          class Catalog(inventory: Inventory, prices: Prices)

          Resource.from[Catalog](Wire.shared[StoreImpl])
        """).map { result =>
          assertTrue(result.isRight)
        }
      }
    ),

    suite("error message format")(
      test("error contains Scope Error header") {
        typeCheck("""
          import zio.blocks.scope._
          trait SomeTrait
          Wire.shared[SomeTrait]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg => msg.contains("Scope Error"))
          )
        }
      },
      test("error contains type name in message") {
        typeCheck("""
          import zio.blocks.scope._
          trait SpecificTraitName
          Wire.shared[SpecificTraitName]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg => msg.contains("SpecificTraitName"))
          )
        }
      },
      test("error has box-drawing characters for visual formatting") {
        typeCheck("""
          import zio.blocks.scope._
          trait FormattedError
          Wire.shared[FormattedError]
        """).map { result =>
          assertTrue(
            result.isLeft,
            result.left.exists(msg => msg.contains("──") && msg.contains("Scope Error"))
          )
        }
      }
    )
  )
}
