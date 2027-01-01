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

import zio.blocks.async.internal.{Parker, PlatformAsync}
import zio.test._

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.BiConsumer

import scala.util.Try

/**
 * Contract tests for internal `Async` helpers: trusted-failure folds, driver
 * claims, selector waiters, cancellation handoffs, and JVM interop edge paths.
 */
object AsyncInternalsSpec extends ZIOSpecDefault {

  private val boom = new RuntimeException("internals-boom")

  private class Pending[A] extends Pollable[A] {
    def poll(onComplete: Runnable): Async[A] = this
  }

  private def failureOf(fa: Async[Any]): Option[Throwable] =
    Try(fa.block).failed.toOption

  def spec = suite("AsyncInternalsSpec")(
    test("default trusted failure folds delegate to each primitive failure hook") {
      def observe[A](fa: Async[A]): String =
        Async.foldStep(fa)(new Async.StepFold[A, String] {
          def success(value: A): String           = "success:" + value
          def failure(cause: Throwable): String   = "failure:" + cause.getMessage
          def pending(value: Pollable[A]): String = "pending"
        })

      def observeDouble(fa: Async[Double]): String =
        Async.foldDoubleStep(fa)(new Async.DoubleStepFold[String] {
          def successDouble(value: Double): String           = "success:" + value
          def failureDouble(cause: Throwable): String        = "failure:" + cause.getMessage
          def pendingDouble(value: Pollable[Double]): String = "pending"
        })

      def observeFloat(fa: Async[Float]): String =
        Async.foldFloatStep(fa)(new Async.FloatStepFold[String] {
          def successFloat(value: Float): String           = "success:" + value
          def failureFloat(cause: Throwable): String       = "failure:" + cause.getMessage
          def pendingFloat(value: Pollable[Float]): String = "pending"
        })

      def observeInt(fa: Async[Int]): String =
        Async.foldIntStep(fa)(new Async.IntStepFold[String] {
          def successInt(value: Int): String           = "success:" + value
          def failureInt(cause: Throwable): String     = "failure:" + cause.getMessage
          def pendingInt(value: Pollable[Int]): String = "pending"
        })

      def observeLong(fa: Async[Long]): String =
        Async.foldLongStep(fa)(new Async.LongStepFold[String] {
          def successLong(value: Long): String           = "success:" + value
          def failureLong(cause: Throwable): String      = "failure:" + cause.getMessage
          def pendingLong(value: Pollable[Long]): String = "pending"
        })

      assertTrue(
        observe(Async.failTrusted(boom)) == "failure:internals-boom",
        observeDouble(Async.failTrusted(boom)) == "failure:internals-boom",
        observeFloat(Async.failTrusted(boom)) == "failure:internals-boom",
        observeInt(Async.failTrusted(boom)) == "failure:internals-boom",
        observeLong(Async.failTrusted(boom)) == "failure:internals-boom"
      )
    },
    test("internal step helpers observe ready, failed, trusted and pending steps") {
      val trusted                  = Async.failTrusted(new RuntimeException("trusted-step"))
      val raw                      = Async.fail(new RuntimeException("raw-step"))
      val pending                  = new Pending[Int]
      val pendingAsync: Async[Int] = pending

      assertTrue(
        Async.stepBoolean(Async.succeed(true)),
        Async.stepInt(Async.succeed(7)) == 7,
        Async.stepLong(Async.succeed(8L)) == 8L,
        Async.stepValue(Async.succeed("value")) == "value",
        Async.stepTrusted(trusted),
        !Async.stepTrusted(raw),
        Async.stepKind(Async.succeed(1)) == 0,
        Async.stepKind(trusted) == 1,
        Async.stepKind(pendingAsync) == 2,
        Async.stepCause(trusted).getMessage == "trusted-step"
      )
    },
    test("isExecutionOwner tracks null, current and unrelated owners") {
      val owner = new AnyRef
      val other = new AnyRef
      assertTrue(
        !Async.isExecutionOwner(null),
        !Async.isExecutionOwner(owner),
        Async.withExecutionOwner(owner)(Async.isExecutionOwner(owner)),
        !Async.withExecutionOwner(owner)(Async.isExecutionOwner(other))
      )
    },
    test("deferCancelableWithCleanup runs its thunk without calling cleanup on success") {
      val cancels = new AtomicInteger(0)
      val fa      = Async.deferCancelableWithCleanup[Int](
        () => 11,
        () => {
          cancels.incrementAndGet()
          Async.succeed(())
        }
      )
      assertTrue(fa.block == 11, cancels.get() == 0)
    },
    test("acquireInstallCancelable uses the identity acquisition-failure mapping by default") {
      val released = new AtomicInteger(0)
      val failing  = Async.acquireInstallCancelable[Int, Int](
        () => Async.fail(boom),
        identity,
        _ => {
          released.incrementAndGet()
          Async.succeed(())
        }
      )
      val observed = failureOf(failing.asInstanceOf[Async[Any]])
      assertTrue(observed.exists(_.eq(boom)), released.get() == 0)
    },
    test("completed Running exposes inert driver flags and cancellation hooks") {
      val completed = Async.succeed(42).start
      val reported  = new AtomicInteger(0)
      completed.cancel()
      completed.cancel { _ => reported.incrementAndGet(); () }
      val cleanup = completed.cancelWithCleanup()
      assertTrue(
        !completed.isDriverThread,
        !completed.isDriverAlive,
        reported.get() == 0,
        cleanup.block == ()
      )
    },
    test("Completer failTrusted keeps trusted provenance and Cancelable.noop cancels") {
      val completer = new Completer[Int]
      completer.failTrusted(boom)
      Cancelable.noop.cancel()
      val observed = Try(completer.peek.block).failed.toOption
      assertTrue(
        observed.exists(_.eq(boom)),
        Async.stepTrusted(completer.peek)
      )
    },
    test("Parker default release leaves the parker idle without invoking its hooks") {
      var touched = false
      val wake    = new Runnable {
        def run(): Unit = touched = true
      }
      val parker = new Parker {
        def onComplete: Runnable = wake
        def reset(): Unit        = touched = true
        def park(): Unit         = touched = true
      }
      parker.release()
      assertTrue(!touched, parker.onComplete.eq(wake))
    },
    test("driver claims handle null tokens, inactive claims, and continuation scratch slots") {
      Async.markClaimInactive(null)
      Async.releaseDriver(null, null)
      PlatformAsync.markClaimInactive(null)
      PlatformAsync.releaseDriver(null, null)
      val target = new Pending[Int]
      val first  = Async.claimDriver(target)
      Async.markClaimInactive(first)
      val second = Async.claimDriver(target)
      val third  = {
        Async.releaseDriver(target, second)
        Async.claimDriver(target)
      }
      Async.releaseDriver(target, third)

      var stale = PlatformAsync.takeContinuationScratch()
      while (stale ne null) stale = PlatformAsync.takeContinuationScratch()

      val one   = new AnyRef
      val two   = new AnyRef
      val three = new AnyRef
      PlatformAsync.releaseContinuationScratch(one)
      PlatformAsync.releaseContinuationScratch(two)
      PlatformAsync.releaseContinuationScratch(three)
      val taken1 = PlatformAsync.takeContinuationScratch()
      val taken2 = PlatformAsync.takeContinuationScratch()
      val taken3 = PlatformAsync.takeContinuationScratch()

      assertTrue(
        first != null,
        second != null,
        third != null,
        second ne first,
        third ne second,
        taken1.eq(one),
        taken2.eq(two),
        taken3.eq(null)
      )
    },
    test("start registration failures release claims and wrapped carriers can drive inline") {
      val pending  = new Pending[Int]
      val register = new RuntimeException("register-failed")
      val first    = Try(Async.startRegistered(pending)(_ => throw register)).failed.toOption
      val afterRaw = Async.claimDriver(pending)
      Async.releaseDriver(pending, afterRaw)
      val wrapped   = Async.succeed(pending)
      val second    = Try(Async.startRegistered(wrapped)(_ => throw register)).failed.toOption
      val afterWrap = Async.claimDriver(pending)
      Async.releaseDriver(pending, afterWrap)
      val running = Async.startRegisteredInline(wrapped)(_ => ())
      val alive   = running.isDriverAlive
      running.cancel()
      assertTrue(
        first.exists(_.eq(register)),
        second.exists(_.eq(register)),
        afterRaw != null,
        afterWrap != null,
        alive
      )
    },
    test("AsyncSelector replaceKnown rejects armed and closed slots and wakes registered waiters") {
      val selector = Async.selector(Vector[Async[Int]](Async.succeed(1)))
      val armed    = Try(selector.replaceKnown(0, Async.succeed(2))).failed.toOption
      val selected = selector.select.block
      val waiter   = selector.select.asInstanceOf[Pollable[(Int, Int)]]
      val woke     = new java.util.concurrent.CountDownLatch(1)
      val pending  = waiter.poll(() => woke.countDown())
      selector.replaceKnown(0, Async.succeed(2))
      val wokeOk = woke.await(5, java.util.concurrent.TimeUnit.SECONDS)
      waiter.cancel()
      val closed = Try {
        selector.shutdown.block
        selector.replaceKnown(0, Async.succeed(3))
      }.failed.toOption
      assertTrue(
        armed.exists(_.isInstanceOf[IllegalStateException]),
        selected == ((0, 1)),
        pending.asInstanceOf[AnyRef].eq(waiter),
        wokeOk,
        closed.exists(_.isInstanceOf[IllegalStateException])
      )
    },
    test("AsyncSelector deferred inputs report null and throwing thunks") {
      val selector = Async.selector(Vector[Async[Int]](Async.succeed(1)))
      val selected = selector.select.block
      selector.replace(0, null.asInstanceOf[Async[Int]])
      val nullFailure = failureOf(selector.select.asInstanceOf[Async[Any]])
      selector.replace(0, throw new RuntimeException("selector-thunk"))
      val throwFailure = failureOf(selector.select.asInstanceOf[Async[Any]])
      selector.shutdown.block
      assertTrue(
        selected == ((0, 1)),
        nullFailure.exists(_.isInstanceOf[NullPointerException]),
        throwFailure.exists(_.getMessage == "selector-thunk")
      )
    },
    test("deferCancelableWithCleanup surfaces throwing cleanup and ignores cancellation after completion") {
      val throwing  = Async.deferCancelableWithCleanup[Int](() => 1, () => throw boom)
      val thrown    = Try(throwing.asInstanceOf[Pollable[Int]].cancelWithCleanup().block).failed.toOption
      val done      = Async.deferCancelableWithCleanup[Int](() => 2, () => throw boom)
      val value     = done.block
      val afterDone = done.asInstanceOf[Pollable[Int]].cancelWithCleanup().block
      assertTrue(thrown.exists(_.eq(boom)), value == 2, afterDone == ())
    },
    test("acquireCancelable cancels a fresh acquisition without running it and polls after cancel") {
      val acquires = new AtomicInteger(0)
      val fa       = Async.acquireCancelable[Int](
        () => {
          acquires.incrementAndGet()
          5
        },
        _ => Async.succeed(())
      )
      val pollable = fa.asInstanceOf[Pollable[Int]]
      val cancel   = pollable.cancelWithCleanup()
      val after    = pollable.poll(AsyncTestSupport.noopRunnable)

      val published  = Async.acquireCancelable[Int](() => 6, _ => Async.succeed(()))
      val value      = published.block
      val lateCancel = published.asInstanceOf[Pollable[Int]].cancelWithCleanup()

      assertTrue(
        cancel.block == (),
        acquires.get() == 0,
        after.asInstanceOf[AnyRef].eq(pollable),
        value == 6,
        lateCancel.block == ()
      )
    },
    test("reschedule repeats a pending poll while its scheduled turn is still blocked") {
      val gate = new java.util.concurrent.CountDownLatch(1)
      val fa   = Async.reschedule[Int] { () => gate.await(5, java.util.concurrent.TimeUnit.SECONDS); Async.succeed(7) }
      val p    = fa.asInstanceOf[Pollable[Int]]
      try {
        val first  = p.poll(AsyncTestSupport.noopRunnable)
        val second = p.poll(AsyncTestSupport.noopRunnable)
        gate.countDown()
        val value = fa.block
        assertTrue(first.asInstanceOf[AnyRef].eq(p), second.asInstanceOf[AnyRef].eq(p), value == 7)
      } finally gate.countDown()
    },
    test("reschedule cancels after its scheduled turn and a post-cancel poll stays pending") {
      val started = new java.util.concurrent.CountDownLatch(1)
      val fa      = Async.reschedule[Int](() => Async.succeed(7), () => { started.countDown(); () })
      val p       = fa.asInstanceOf[Pollable[Int]]
      val first   = p.poll(AsyncTestSupport.noopRunnable)
      val began   = started.await(5, java.util.concurrent.TimeUnit.SECONDS)
      val cleanup = p.cancelWithCleanup()
      val after   = p.poll(AsyncTestSupport.noopRunnable)
      assertTrue(
        began,
        first.asInstanceOf[AnyRef].eq(p),
        after.asInstanceOf[AnyRef].eq(p),
        cleanup.block == ()
      )
    },
    test("collectAll and zipWith return themselves when polled after cancellation") {
      val collectPending              = new Pending[Int]
      val collected: Async[List[Int]] = Async.collectAll(List[Async[Int]](collectPending))
      val cp                          = collected.asInstanceOf[Pollable[List[Int]]]
      val firstCollected              = cp.poll(AsyncTestSupport.noopRunnable)
      val collectedCleanup            = cp.cancelWithCleanup()
      val afterCollected              = cp.poll(AsyncTestSupport.noopRunnable)

      val zipPending       = new Pending[Int]
      val left: Async[Int] = zipPending
      val zipped           = left.zipWith(Async.succeed(2))(_ + _)
      val zp               = zipped.asInstanceOf[Pollable[Int]]
      val zippedCleanup    = zp.cancelWithCleanup()
      val afterZipped      = zp.poll(AsyncTestSupport.noopRunnable)

      assertTrue(
        firstCollected.asInstanceOf[AnyRef].eq(cp),
        afterCollected.asInstanceOf[AnyRef].eq(cp),
        collectedCleanup.block == (),
        afterZipped.asInstanceOf[AnyRef].eq(zp),
        zippedCleanup.block == ()
      )
    },
    test("AsyncSelector wake isolates a throwing waiter") {
      val gate      = new Completer[Int]
      val selector  = Async.selector(Vector[Async[Int]](gate.peek))
      val selection = selector.select.asInstanceOf[Pollable[(Int, Int)]]
      val threw     = new java.util.concurrent.CountDownLatch(1)
      val pending   = selection.poll { () => threw.countDown(); throw boom }
      val succeeded = Try(gate.succeed(1)).isSuccess
      val didThrow  = threw.await(5, java.util.concurrent.TimeUnit.SECONDS)
      selection.cancel()
      selector.shutdown.block
      assertTrue(pending.asInstanceOf[AnyRef].eq(selection), succeeded, didThrow)
    },
    test("map, flatMap, catchAll and foldCause stay pending after cancellation") {
      val mapPending: Async[Int]   = new Pending[Int]
      val flatPending: Async[Int]  = new Pending[Int]
      val catchPending: Async[Int] = new Pending[Int]
      val foldPending: Async[Int]  = new Pending[Int]
      val wrappers                 = List(
        mapPending.map(_ + 1).asInstanceOf[Pollable[Int]],
        flatPending.flatMap(x => Async.succeed(x + 1)).asInstanceOf[Pollable[Int]],
        catchPending.catchAll(_ => Async.succeed(0)).asInstanceOf[Pollable[Int]],
        foldPending.foldCause(_ => 0)(x => x).asInstanceOf[Pollable[Int]]
      )
      val polls = wrappers.map { p =>
        val cleanup = p.cancelWithCleanup()
        val after   = p.poll(AsyncTestSupport.noopRunnable)
        (p, after, cleanup)
      }
      val stableIdentity = List(polls(0), polls(1), polls(3)).forall { case (p, after, _) =>
        after.asInstanceOf[AnyRef].eq(p)
      }
      val catchAllObserver = polls(2) match {
        case (p, after, _) => after.isInstanceOf[Pollable[?]] && after.asInstanceOf[AnyRef].ne(p)
      }
      assertTrue(
        polls.forall { case (_, after, _) => after.isInstanceOf[Pollable[?]] },
        stableIdentity,
        catchAllObserver,
        polls.forall { case (_, _, cleanup) => cleanup.block == () }
      )
    },
    test("flatten propagates an outer failure through the slow path") {
      val failed: Async[Async[Int]] = Async.fail(boom)
      val observed                  = failureOf(failed.flatten)
      assertTrue(observed.exists(_.eq(boom)))
    },
    test("replacementNeedsCancellation consults provenance and identity") {
      val replacement = new Pending[Int]
      val seen        = new java.util.concurrent.atomic.AtomicReference[Pollable[?]](null)
      val already     = new Pending[Int] with Async.CancelledReplacementProvenance {
        def wasCancelledReplacement(pollable: Pollable[?]): Boolean = {
          seen.set(pollable)
          true
        }
      }
      val fresh = new Pending[Int] with Async.CancelledReplacementProvenance {
        def wasCancelledReplacement(pollable: Pollable[?]): Boolean = false
      }
      val plain = new Pending[Int]
      assertTrue(
        !Async.replacementNeedsCancellation(already, replacement),
        seen.get().asInstanceOf[AnyRef].eq(replacement),
        Async.replacementNeedsCancellation(fresh, replacement),
        Async.replacementNeedsCancellation(plain, replacement),
        !Async.replacementNeedsCancellation(replacement, replacement)
      )
    },
    test("fromCompletionStage maps whenComplete and get failures on already-done futures") {
      val whenBoom = new RuntimeException("when-complete-failed")
      val throwing = new CompletableFuture[Int] {
        override def whenComplete(
          action: BiConsumer[? >: Int, ? >: Throwable]
        ): CompletableFuture[Int] = throw whenBoom
      }
      throwing.complete(1)
      val whenFailure = failureOf(AsyncInterop.fromCompletionStage(throwing).asInstanceOf[Async[Any]])

      val silent = new CompletableFuture[Int] {
        override def whenComplete(
          action: BiConsumer[? >: Int, ? >: Throwable]
        ): CompletableFuture[Int] = this
      }
      silent.complete(5)
      val getValue = AsyncInterop.fromCompletionStage(silent).block

      val failing = new CompletableFuture[Int] {
        override def whenComplete(
          action: BiConsumer[? >: Int, ? >: Throwable]
        ): CompletableFuture[Int] = this
      }
      failing.completeExceptionally(boom)
      val getFailure = failureOf(AsyncInterop.fromCompletionStage(failing).asInstanceOf[Async[Any]])

      val repeated = new CompletableFuture[Int] {
        override def whenComplete(
          action: BiConsumer[? >: Int, ? >: Throwable]
        ): CompletableFuture[Int] = {
          action.accept(3, null)
          action.accept(4, null)
          this
        }
      }
      repeated.complete(0)
      val repeatedValue = AsyncInterop.fromCompletionStage(repeated).block

      assertTrue(
        whenFailure.exists(_.eq(whenBoom)),
        getValue == 5,
        getFailure.exists(_.eq(boom)),
        repeatedValue == 3
      )
    }
  )
}
