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

package zio.blocks.async

import zio.test._
import zio.test.Assertion._

import scala.compiletime.testing.typeCheckErrors

/**
 * Enforces the Scala 3 body shape of `Async.promise` and `Async.cancellable`:
 * an explicit function-valued binder `(c: Completer[A]) => ...` must be a
 * compile error instead of compiling and silently never completing.
 */
object AsyncPromiseCompileErrorSpec extends ZIOSpecDefault {

  def spec = suite("AsyncPromiseCompileErrorSpec")(
    test("Async.promise rejects an explicit (c: Completer[A]) => ... binder at compile time") {
      typeCheck {
        """
        import zio.blocks.async._
        val fa: Async[String] = Async.promise[String] { (c: Completer[String]) => c.succeed("x") }
        fa
        """
      }.map(result => assert(result)(isLeft))
    },
    test("Async.promise typed binder diagnostic names the discarded function body") {
      val found: List[scala.compiletime.testing.Error] = typeCheckErrors(
        """
        import zio.blocks.async._
        val fa: Async[String] = Async.promise[String] { (c: Completer[String]) => c.succeed("x") }
        fa
        """
      )
      assertTrue(
        found.exists(_.message.contains("discards a function value")),
        found.exists(_.message.contains("never executed"))
      )
    },
    test("Async.promise rejects a typed binder whose lambda returns Unit explicitly") {
      typeCheck {
        """
        import zio.blocks.async._
        val fa: Async[String] = Async.promise[String] { (c: Completer[String]) => { c.succeed("x"); () } }
        fa
        """
      }.map(result => assert(result)(isLeft))
    },
    test("Async.promise rejects a typed binder passed without braces at compile time") {
      typeCheck {
        """
        import zio.blocks.async._
        val fa: Async[String] = Async.promise[String]((c: Completer[String]) => c.succeed("x"))
        fa
        """
      }.map(result => assert(result)(isLeft))
    },
    test("Async.cancellable rejects an explicit (c: Completer[A]) => ... binder at compile time") {
      // The typer rejects the function value before macro expansion because
      // the expected result of a cancellable body is `() => Unit`; the
      // constructor still validates valid bodies through the same macro.
      typeCheck {
        """
        import zio.blocks.async._
        val fa: Async[String] = Async.cancellable[String] { (c: Completer[String]) => () => () }
        fa
        """
      }.map(result => assert(result)(isLeft))
    },
    test("Async.cancellable accepts the documented context-function body") {
      typeCheck {
        """
        import zio.blocks.async._
        val fa: Async[String] = Async.cancellable[String] { c ?=> c.succeed("ok"); () => () }
        fa
        """
      }.map(result => assert(result)(isRight))
    },
    test("Async.promise rejects a typed binder followed by an inline unit expression") {
      typeCheck {
        """
        import zio.blocks.async._
        inline def unit(): Unit = ()
        val fa: Async[String] = Async.promise[String] { (c: Completer[String]) => c.succeed("x"); unit() }
        fa
        """
      }.map(result => assert(result)(isLeft))
    },
    test("Async.promise rejects a typed binder followed by a nested unit block") {
      typeCheck {
        """
        import zio.blocks.async._
        val fa: Async[String] = Async.promise[String] { (c: Completer[String]) => c.succeed("x"); { () } }
        fa
        """
      }.map(result => assert(result)(isLeft))
    }
  )
}
