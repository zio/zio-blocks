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

import java.util.concurrent.atomic.AtomicReference

/**
 * Proves the Scala 3 `Async.async { ... .await ... }` rewrite is real — i.e.
 * dotty-cps-async turns `.await` into a non-blocking `flatMap`/`map` chain
 * rather than the blocking [[Async.block]] escape hatch.
 *
 * The lexical restriction (`.await` outside `Async.async` is a compile error)
 * is checked separately in `AsyncAwaitCompileErrorSpec` (under `scala-3.4+`,
 * because `scala.compiletime.testing.typeChecks` is unavailable on 3.3.x).
 *
 * JVM-only because the "pending await did not block construction" assertion
 * needs threads. (On JS the rewrite is identical, but it cannot be probed this
 * way.)
 */
object AsyncRewriteSpec extends ZIOSpecDefault {

  /**
   * A user API that happens to have a method named `await` — the rewrite must
   * only touch the `zio.blocks.async` `.await` extension, never a same-named
   * user method (the Scala 2 macro rejects the latter with a diagnostic).
   */
  private object legacyClient {
    var calls: Int                = 0
    def await[T](fa: Async[T]): T = { calls += 1; fa.block }
  }

  /**
   * A user higher-order function with no `AsyncShift`, so DCA uses the
   * runtime-await fallback.
   */
  private def twice(f: Int => Int): Int = f(1) + f(2)

  /**
   * A user EXTENSION named `await` on `Async` itself: invoked in explicit
   * application form (`userAwaitOps.await(fa)`) it elaborates to the same tree
   * shape as our rewritten extension, differing only by symbol owner.
   */
  private object userAwaitOps {
    var hits: Int                            = 0
    extension [A](fa: Async[A]) def await: A = { hits += 1; fa.block }
  }

  def spec = suite("AsyncRewriteSpec")(
    test("a user method named `await` is not hijacked by the rewrite") {
      legacyClient.calls = 0
      val r = Async.async {
        legacyClient.await(Async.succeed(21)) * 2
      }.block
      assertTrue(r == 42, legacyClient.calls == 1)
    },
    test("a nested Async.async block awaited by the outer one composes") {
      val r = Async.async {
        val inner = Async.async(Async.succeed(20).await + 1)
        inner.await * 2
      }.block
      assertTrue(r == 42)
    },
    test("a user extension method named `await` is not hijacked by the rewrite") {
      // Elaborates to the exact `Apply(TypeApply(await, [T]), List(qual))`
      // shape our extension produces — only the SYMBOL (owner) differs, so a
      // shape- or name-based matcher would hijack it.
      userAwaitOps.hits = 0
      val r = Async.async {
        userAwaitOps.await(Async.succeed(20)) * 2 + Async.succeed(2).await
      }.block
      assertTrue(r == 42, userAwaitOps.hits == 1)
    },
    test("a lazy val whose initializer is a nested Async.async block is not rejected") {
      // The inner block expands before the outer macro runs (inline arguments
      // are typed first), so the inner's awaits are its own: the outer
      // lazy-val rejection must not fire on the expanded, opaque Async value.
      val r = Async.async {
        lazy val inner = Async.async(Async.succeed(20).await + 1)
        inner.await * 2
      }.block
      assertTrue(r == 42)
    },
    test("`.await` imported under a rename is still rewritten") {
      // The renamed-extension import below IS used by the next line (postfix
      // `.waitFor`). Import-cleanup tools mis-flag it as unused — do not
      // remove it; the explicit application form keeps the usage visible.
      import zio.blocks.async.{await => waitFor}
      val r = Async.async(waitFor(Async.succeed(21)) * 2).block
      assertTrue(r == 42)
    },
    test("a local (non-awaiting) lazy val alongside an await compiles and runs") {
      // Only a lazy val whose INITIALIZER awaits is rejected; an ordinary lazy
      // val sharing the block with awaits must pass through (parity with the
      // Scala 2 macro probe of the same shape).
      val r = Async.async {
        lazy val k = 21
        Async.succeed(k).await * 2
      }.block
      assertTrue(r == 42)
    },
    test("a lazy val initializer containing await is rejected with a named diagnostic") {
      // Suspending lazy initialization is unsupported; silently forcing the
      // initializer eagerly would be a miscompile, so the macro rejects the
      // construct (parity with the Scala 2 macro's diagnostic).
      typeCheck {
        """
        import zio.blocks.async._
        val a = Async.async {
          lazy val x = Async.succeed(5).await
          Async.succeed(1).await
        }
        a
        """
      }.map(result => assert(result)(Assertion.isLeft))
    },
    test("a pending `.await` is rewritten to a non-blocking chain (construction does not block)") {
      val cRef        = new AtomicReference[Completer[Int]]()
      val pending     = Async.promiseInternal[Int](c => cRef.set(c))
      val constructed = new AtomicReference[Async[Int]]()

      val builder = new Thread(() => constructed.set(Async.async(pending.await + 1)))
      builder.setDaemon(true)
      builder.start()
      builder.join(2000)

      val finishedWithoutBlocking = !builder.isAlive
      // If the rewrite had instead blocked, the builder thread would still be
      // parked here; complete the completer so the test can never hang.
      if (builder.isAlive) cRef.get().succeed(-1)

      val fa = constructed.get()
      assertTrue(
        finishedWithoutBlocking,
        fa != null,
        fa.asInstanceOf[Any].isInstanceOf[Pollable[?]]
      )
    },
    test("the rewritten pending await yields the correct value when driven") {
      val cRef    = new AtomicReference[Completer[Int]]()
      val pending = Async.promiseInternal[Int](c => cRef.set(c))
      val fa      = Async.async(pending.await + 1)

      val worker = new Thread(() => {
        Thread.sleep(25)
        cRef.get().succeed(41)
      })
      worker.setDaemon(true)
      worker.start()

      assertTrue(fa.block == 42)
    },
    test("try/catch over a failed await is routed through CpsTryMonad") {
      val boom = new RuntimeException("boom")
      val fa   = Async.async {
        try Async.fail(boom).await
        catch { case _: RuntimeException => 42 }
      }
      assertTrue(fa.block == 42)
    },
    test("try/catch over a ready pollable-as-value await preserves pollable identity") {
      val inner: Pollable[Int] = new Pollable[Int] {
        def poll(onComplete: Runnable): Async[Int] = Async.succeed(99)
      }
      val fa = Async.async {
        try Async.succeed(inner).await
        catch { case _: Throwable => null }
      }
      assertTrue(fa.block.asInstanceOf[AnyRef] eq inner.asInstanceOf[AnyRef])
    },
    test("try/catch over a pending await drives CpsTryMonad's suspended success path") {
      // A genuinely-pending await inside try/catch routes through
      // AsyncCpsMonad.flatMapTry's Pollable branch (map/catchAll reification),
      // not the ready-Failure fast path the previous test exercises.
      val cRef    = new AtomicReference[Completer[Int]]()
      val pending = Async.promiseInternal[Int](c => cRef.set(c))
      val fa      = Async.async {
        try pending.await + 1
        catch { case _: RuntimeException => -1 }
      }
      val worker = new Thread(() => { Thread.sleep(25); cRef.get().succeed(41) })
      worker.setDaemon(true)
      worker.start()
      assertTrue(fa.block == 42)
    },
    test("try/catch over a pending await that fails recovers via the handler") {
      val boom    = new RuntimeException("late")
      val cRef    = new AtomicReference[Completer[Int]]()
      val pending = Async.promiseInternal[Int](c => cRef.set(c))
      val fa      = Async.async {
        try pending.await
        catch { case _: RuntimeException => 7 }
      }
      val worker = new Thread(() => { Thread.sleep(25); cRef.get().fail(boom) })
      worker.setDaemon(true)
      worker.start()
      assertTrue(fa.block == 7)
    },
    test("a throwing catch handler over a failed await surfaces as a monadic failure") {
      // The continuation `f` applied by AsyncCpsMonad.flatMapTry throws (the
      // handler re-raises), so flatMapTry's `try f(ta) catch { case t =>
      // Async.fail(t) }` converts it into an Async failure rather than letting
      // it escape — proving the DCA try/catch rewrite treats it monadically.
      val boom1 = new RuntimeException("boom1")
      val boom2 = new RuntimeException("boom2")
      val fa    = Async.async {
        try Async.fail(boom1).await
        catch { case _: RuntimeException => throw boom2 }
      }
      assertTrue(scala.util.Try(fa.block).failed.toOption.contains(boom2))
    },
    test("a throwing finalizer attaches the in-flight awaited failure as suppressed") {
      // Plain-Scala replacement semantics PLUS error-graph preservation on the
      // DCA arm: the finalizer's throw wins, and the original failure stays
      // reachable via getSuppressed (legal here: non-null, distinct). This is
      // AsyncCpsMonad.withAction (an await-free finalizer).
      val primary            = new RuntimeException("primary")
      val finBoom            = new RuntimeException("fin")
      def finThrow(): Unit   = throw finBoom
      def failed: Async[Int] = Async.fail(primary)
      val fa                 = Async.async[Int] {
        try failed.await
        finally finThrow()
      }
      val thrown = scala.util.Try(fa.block).failed.toOption
      assertTrue(thrown.contains(finBoom), finBoom.getSuppressed.toList.contains(primary))
    },
    test("a finalizer that awaits and then fails attaches the in-flight failure as suppressed") {
      // The awaiting finalizer routes through AsyncCpsMonad.withAsyncAction;
      // its suppression contract must match the synchronous withAction arm.
      val primary              = new RuntimeException("primary")
      val finBoom              = new RuntimeException("fin")
      def failFin: Async[Unit] = Async.fail(finBoom)
      def failed: Async[Int]   = Async.fail(primary)
      val fa                   = Async.async[Int] {
        try failed.await
        finally {
          val _ = Async.succeed(1).await
          failFin.await
        }
      }
      val thrown = scala.util.Try(fa.block).failed.toOption
      assertTrue(thrown.contains(finBoom), finBoom.getSuppressed.toList.contains(primary))
    },
    test("a failing async finalizer after a successful awaited body attaches nothing as suppressed") {
      // Success-side withAsyncAction: the finalizer's failure is the block's
      // failure and there is no in-flight failure to attach.
      val finBoom              = new RuntimeException("fin")
      def failFin: Async[Unit] = Async.fail(finBoom)
      val fa                   = Async.async[Int] {
        try Async.succeed(5).await
        finally {
          val _ = Async.succeed(1).await
          failFin.await
        }
      }
      val thrown = scala.util.Try(fa.block).failed.toOption
      assertTrue(thrown.contains(finBoom), finBoom.getSuppressed.isEmpty)
    },
    test("a raw exception thrown by the post-await continuation inside try is recovered by the surrounding catch") {
      // After the await, `require` throws a raw IllegalArgumentException in the
      // post-await continuation. DCA's try-block machinery captures it and
      // routes it to the surrounding `catch`, which recovers with 99.
      val fa = Async.async {
        try {
          val a = Async.succeed(1).await
          require(a == 2, "nope")
          a
        } catch { case _: IllegalArgumentException => 99 }
      }
      assertTrue(fa.block == 99)
    },
    test("two positional awaited arguments evaluate left-to-right") {
      val log                    = new scala.collection.mutable.ListBuffer[String]
      def f(a: Int, b: Int): Int = a + b
      val r                      = Async.async {
        f(
          { val v = Async.succeed(1).await; log += "a"; v },
          { val v = Async.succeed(2).await; log += "b"; v }
        )
      }
      assertTrue(r.block == 3, log.toList == List("a", "b"))
    },
    test("reordered named awaited arguments evaluate in textual order") {
      val log                    = new scala.collection.mutable.ListBuffer[String]
      def f(a: Int, b: Int): Int = a * 10 + b
      val r                      = Async.async {
        f(
          b = { val v = Async.succeed(2).await; log += "b"; v },
          a = { val v = Async.succeed(1).await; log += "a"; v }
        )
      }
      assertTrue(r.block == 12, log.toList == List("b", "a"))
    },
    test("await inside a user higher-order-function lambda uses the runtime-await fallback") {
      def price(sku: Int): Async[Int] = Async.succeed(sku * 10)
      val total                       = Async.async(twice(sku => price(sku).await))
      assertTrue(total.block == 30)
    },
    test("for-comprehension over a pattern-binding generator awaits each yield") {
      val r = Async.async {
        for {
          (x, y) <- List((1, 2), (3, 4))
        } yield Async.succeed(x + y).await
      }
      assertTrue(r.block == List(3, 7))
    }
  )
}
