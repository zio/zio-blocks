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
import zio.blocks.scope.internal.Finalizers

import scala.collection.mutable

object FinalizersSpec extends ZIOSpecDefault {

  def spec = suite("Finalizers")(
    test("run in LIFO order") {
      val order      = mutable.Buffer[Int]()
      val finalizers = new Finalizers
      finalizers.add(order += 1)
      finalizers.add(order += 2)
      finalizers.add(order += 3)
      finalizers.runAll()
      assertTrue(order.toList == List(3, 2, 1))
    },
    test("exception in finalizer is returned in Finalization") {
      val finalizers = new Finalizers
      finalizers.add(throw new RuntimeException("finalizer boom"))
      val fin = finalizers.runAll()
      assertTrue(
        fin.errors.size == 1,
        fin.errors.headOption.exists(_.getMessage == "finalizer boom")
      )
    },
    test("isClosed returns correct state") {
      val finalizers = new Finalizers
      assertTrue(!finalizers.isClosed)
      finalizers.runAll()
      assertTrue(finalizers.isClosed)
    },
    test("size returns correct count") {
      val finalizers = new Finalizers
      assertTrue(finalizers.size == 0)
      finalizers.add(())
      assertTrue(finalizers.size == 1)
      finalizers.add(())
      assertTrue(finalizers.size == 2)
    },
    test("add after close is ignored") {
      val finalizers = new Finalizers
      finalizers.runAll()
      finalizers.add(())
      assertTrue(finalizers.size == 0)
    },
    test("runAll is idempotent") {
      val finalizers = new Finalizers
      var count      = 0
      finalizers.add(count += 1)
      finalizers.runAll()
      finalizers.runAll()
      assertTrue(count == 1)
    },
    test("all finalizers run even if one throws") {
      val order      = mutable.Buffer[Int]()
      val finalizers = new Finalizers
      finalizers.add(order += 1)
      finalizers.add(throw new RuntimeException("boom"))
      finalizers.add(order += 3)
      finalizers.runAll()
      assertTrue(order.toList == List(3, 1))
    },
    test("a finalizer throwing an Error still runs the rest and is collected") {
      val order      = mutable.Buffer[Int]()
      val finalizers = new Finalizers
      finalizers.add(order += 1)
      finalizers.add(throw new AssertionError("fatal"))
      finalizers.add(order += 3)
      val fin = finalizers.runAll()
      assertTrue(
        order.toList == List(3, 1),
        fin.errors.size == 1,
        fin.errors.headOption.exists(_.isInstanceOf[AssertionError]),
        fin.errors.headOption.exists(_.getMessage == "fatal")
      )
    },
    test("if block throws and finalizers throw: primary thrown, finalizer errors suppressed") {
      val finalizers = new Finalizers
      finalizers.add(throw new RuntimeException("finalizer1"))
      finalizers.add(throw new RuntimeException("finalizer2"))

      val primary = new RuntimeException("primary")
      val result  = try {
        try throw primary
        finally {
          finalizers.runAll().suppress(primary)
        }
        None
      } catch {
        case e: RuntimeException => Some(e)
      }

      assertTrue(
        result.exists(_.getMessage == "primary"),
        result.exists(_.getSuppressed.length == 2),
        result.exists(_.getSuppressed.map(_.getMessage).toSet == Set("finalizer1", "finalizer2"))
      )
    },
    test("orThrow does nothing when no finalizers throw") {
      val finalizers = new Finalizers
      var count      = 0
      finalizers.add(count += 1)
      finalizers.add(count += 1)
      finalizers.runAll().orThrow()
      assertTrue(count == 2)
    },
    test("orThrow throws single exception") {
      val finalizers = new Finalizers
      finalizers.add(throw new RuntimeException("boom"))
      val result = try {
        finalizers.runAll().orThrow()
        None
      } catch {
        case e: RuntimeException => Some(e)
      }
      assertTrue(
        result.exists(_.getMessage == "boom"),
        result.exists(_.getSuppressed.isEmpty)
      )
    },
    test("orThrow throws first exception with rest suppressed") {
      val finalizers = new Finalizers
      finalizers.add(throw new RuntimeException("finalizer1"))
      finalizers.add(throw new RuntimeException("finalizer2"))
      finalizers.add(throw new RuntimeException("finalizer3"))
      val result = try {
        finalizers.runAll().orThrow()
        None
      } catch {
        case e: RuntimeException => Some(e)
      }
      assertTrue(
        result.exists(_.getMessage == "finalizer3"),
        result.exists(_.getSuppressed.length == 2),
        result.exists(_.getSuppressed.map(_.getMessage).toSet == Set("finalizer1", "finalizer2"))
      )
    },
    test("suppress adds no suppressed when no finalizers throw") {
      val finalizers = new Finalizers
      finalizers.add(())
      val initial = new RuntimeException("primary")
      val result  = finalizers.runAll().suppress(initial)
      assertTrue(
        result eq initial,
        result.getSuppressed.isEmpty
      )
    },
    test("suppress adds single finalizer error as suppressed") {
      val finalizers = new Finalizers
      finalizers.add(throw new RuntimeException("fin1"))
      val initial = new RuntimeException("primary")
      val result  = finalizers.runAll().suppress(initial)
      assertTrue(
        result eq initial,
        result.getSuppressed.length == 1,
        result.getSuppressed.head.getMessage == "fin1"
      )
    },
    test("suppress adds all finalizer errors as suppressed") {
      val finalizers = new Finalizers
      finalizers.add(throw new RuntimeException("fin1"))
      finalizers.add(throw new RuntimeException("fin2"))
      finalizers.add(throw new RuntimeException("fin3"))
      val initial = new RuntimeException("primary")
      val result  = finalizers.runAll().suppress(initial)
      assertTrue(
        result eq initial,
        result.getSuppressed.length == 3,
        result.getSuppressed.map(_.getMessage).toSet == Set("fin1", "fin2", "fin3")
      )
    },
    test("if block succeeds and finalizers throw multiple: first thrown, rest suppressed") {
      val finalizers = new Finalizers
      finalizers.add(throw new RuntimeException("finalizer1"))
      finalizers.add(throw new RuntimeException("finalizer2"))
      finalizers.add(throw new RuntimeException("finalizer3"))

      val fin    = finalizers.runAll()
      val result = if (fin.nonEmpty) {
        val first = fin.errors.head
        fin.errors.tail.foreach(first.addSuppressed)
        Some(first)
      } else None

      assertTrue(
        result.exists(_.getMessage == "finalizer3"),
        result.exists(_.getSuppressed.length == 2),
        result.exists(_.getSuppressed.map(_.getMessage).toSet == Set("finalizer1", "finalizer2"))
      )
    }
  )
}
