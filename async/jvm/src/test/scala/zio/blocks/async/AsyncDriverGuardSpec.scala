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

import zio._
import zio.test._

import zio.blocks.async.internal.PlatformAsync

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration._
import scala.util.Try

/**
 * One raw pending `Async` may be driven by one consumer at a time. A second
 * concurrent driver fails fast with `IllegalStateException` instead of racing
 * the pollable and hanging. A shared `Async.Running` and a raw `Completer`
 * remain fan-out safe; sequential drivers after settlement are allowed.
 */
object AsyncDriverGuardSpec extends ZIOSpecDefault {

  private implicit val ec: ExecutionContext = ExecutionContext.global

  private final class ManualPending[A](value: A) extends Pollable[A] {
    private val lock             = new AnyRef
    private var waiter: Runnable = null
    private var done             = false
    private val started          = new CountDownLatch(1)

    def awaitStarted(timeoutMillis: Long = 5000L): Boolean = started.await(timeoutMillis, TimeUnit.MILLISECONDS)

    def complete(): Unit = lock.synchronized {
      done = true
      val w = waiter
      waiter = null
      if (w ne null) w.run()
    }

    def poll(onComplete: Runnable): Async[A] = {
      val immediate = lock.synchronized {
        if (done) true
        else {
          waiter = onComplete
          false
        }
      }
      started.countDown()
      if (immediate) Async.succeed(value) else this
    }
  }

  private final class BlockRunner[A](fa: Async[A]) {
    private val out = new java.util.concurrent.atomic.AtomicReference[Any]()
    private val t   = new Thread(() => {
      out.set(
        try Right(fa.block)
        catch { case e: Throwable => Left(e) }
      )
    })
    t.setDaemon(true)
    t.start()

    def join(timeoutMillis: Long = 5000L): Unit = t.join(timeoutMillis)

    def result: Either[Throwable, A] = out.get().asInstanceOf[Either[Throwable, A]]
  }

  private def alreadyDriven(error: Option[Throwable]): Boolean = error match {
    case Some(e: IllegalStateException) =>
      e.getMessage.contains("already being driven") && e.getMessage.contains("Async.start")
    case _ => false
  }

  /**
   * `cancel()` does not wait for a poll in progress; the claim is released when
   * that poll returns.
   */
  private def startAfterCancel[A](pending: Pollable[A]): Try[Async.Running[A]] = {
    val deadline = java.lang.System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    var next     = Try(pending.start)
    while (alreadyDriven(next.failed.toOption) && java.lang.System.nanoTime() < deadline) {
      Thread.sleep(1L)
      next = Try(pending.start)
    }
    next
  }

  private final class ThrowingPoll extends Pollable[Int] {
    def poll(onComplete: Runnable): Async[Int] = throw new RuntimeException("poll-boom")
  }

  private final class CancelGate extends Pollable[Int] {
    private val firstCancel = new java.util.concurrent.atomic.AtomicBoolean(true)
    val cancelEntered       = new CountDownLatch(1)
    val cancelGate          = new CountDownLatch(1)

    def poll(onComplete: Runnable): Async[Int] = this

    override private[async] def cancelWithCleanup(): Async[Unit] = {
      if (firstCancel.getAndSet(false)) {
        cancelEntered.countDown()
        cancelGate.await(5, TimeUnit.SECONDS)
      }
      Async.succeed(())
    }
  }

  def spec = suite("AsyncDriverGuardSpec")(
    test("two concurrent block calls on one raw Async fail fast instead of hanging") {
      val pending = new ManualPending(42)
      val first   = new BlockRunner(pending)
      val started = pending.awaitStarted()
      val second  = Try(pending.block).failed.toOption
      pending.complete()
      first.join()
      assertTrue(
        started,
        alreadyDriven(second),
        first.result == Right(42)
      )
    },
    test("toFuture and block on one raw Async fail fast; the first driver still completes") {
      val pending = new ManualPending(42)
      val future  = pending.toFuture
      val started = pending.awaitStarted()
      val second  = Try(pending.block).failed.toOption
      pending.complete()
      val value = Await.result(future, 5.seconds)
      assertTrue(started, alreadyDriven(second), value == 42)
    },
    test("block then toFuture on one raw Async fails fast; the blocked consumer still completes") {
      val pending = new ManualPending(42)
      val first   = new BlockRunner(pending)
      val started = pending.awaitStarted()
      val second  = Try(pending.toFuture).failed.toOption
      pending.complete()
      first.join()
      assertTrue(started, alreadyDriven(second), first.result == Right(42))
    },
    test("two start calls on one raw Async fail fast; the shared Running handle completes") {
      val pending = new ManualPending(42)
      val running = pending.start
      val started = pending.awaitStarted()
      val second  = Try(pending.start).failed.toOption
      pending.complete()
      assertTrue(started, alreadyDriven(second), running.block == 42)
    },
    test("toCompletableFuture while toFuture drives one raw Async fails fast") {
      val pending = new ManualPending(42)
      val future  = pending.toFuture
      val started = pending.awaitStarted()
      val second  = Try(pending.toCompletableFuture).failed.toOption
      pending.complete()
      assertTrue(started, alreadyDriven(second), Await.result(future, 5.seconds) == 42)
    },
    test("block, toFuture and start all fail fast while toCompletableFuture drives one raw Async") {
      val pending     = new ManualPending(42)
      val completable = pending.toCompletableFuture
      val started     = pending.awaitStarted()
      val blockErr    = Try(pending.block).failed.toOption
      val futureErr   = Try(pending.toFuture).failed.toOption
      val startErr    = Try(pending.start).failed.toOption
      pending.complete()
      assertTrue(
        started,
        alreadyDriven(blockErr),
        alreadyDriven(futureErr),
        alreadyDriven(startErr),
        completable.get(5, TimeUnit.SECONDS) == 42
      )
    },
    test("shared Running supports concurrent toFuture and block consumers") {
      val gate    = new Completer[Int]
      val running = gate.peek.map(_ + 1).start
      val future  = running.toFuture
      gate.succeed(41)
      val blocked = running.block
      val value   = Await.result(future, 5.seconds)
      assertTrue(blocked == 42, value == 42)
    },
    test("raw Completer fan-out keeps supporting two concurrent block calls") {
      val completer = new Completer[Int]
      val first     = new BlockRunner(completer.peek)
      val second    = new BlockRunner(completer.peek)
      Thread.sleep(20L)
      completer.succeed(7)
      first.join()
      second.join()
      assertTrue(first.result == Right(7), second.result == Right(7))
    },
    test("sequential drivers after the first settles are allowed") {
      val gate = new Completer[Int]
      val fa   = gate.peek.map(_ + 1)
      val fut  = fa.toFuture
      gate.succeed(41)
      val first   = Await.result(fut, 5.seconds)
      val blocked = fa.block
      val third   = Await.result(fa.toFuture, 5.seconds)
      assertTrue(first == 42, blocked == 42, third == 42)
    },
    test("rapid sequential start/block calls on one pollable never race the claim release") {
      val fa                 = AsyncTestSupport.succeedAfter(1, 0)
      var i                  = 0
      var failure: Throwable = null
      while (i < 2000 && (failure eq null)) {
        try {
          val running = fa.start
          if (running.block != 1) failure = new AssertionError("unexpected value")
        } catch { case t: Throwable => failure = t }
        i += 1
      }
      assertTrue(failure == null)
    },
    test("repeated block calls on a memoizing pollable are allowed") {
      val fa = AsyncTestSupport.succeedAfter(7, 1)
      assertTrue(fa.block == 7, fa.block == 7)
    },
    test("cancelling a run releases the driver claim for the next consumer") {
      val pending = new ManualPending(9)
      val running = pending.start
      val started = pending.awaitStarted()
      running.cancel()
      val next = startAfterCancel(pending)
      pending.complete()
      val value = next.map(run => Await.result(run.toFuture, 5.seconds))
      assertTrue(started, value == scala.util.Success(9))
    },
    test("a driver claim stays held while cancellation signals the leaf") {
      val gate     = new CancelGate
      val running  = gate.start
      val canceler = new Thread(() => running.cancel())
      canceler.setDaemon(true)
      canceler.start()
      val entered = gate.cancelEntered.await(5, TimeUnit.SECONDS)
      val second  = Try(gate.start).failed.toOption
      gate.cancelGate.countDown()
      canceler.join(5000L)
      val rerun = startAfterCancel(gate)
      rerun.foreach(_.cancel())
      assertTrue(entered, alreadyDriven(second), rerun.isSuccess)
    },
    test("a poll exception releases the driver claim") {
      val throwing = new ThrowingPoll
      val first    = Await.result(throwing.toFuture.failed, 5.seconds)
      val second   = Await.result(throwing.toFuture.failed, 5.seconds)
      assertTrue(first.getMessage == "poll-boom", second.getMessage == "poll-boom")
    },
    test("depth-1 pollable-as-value carriers claim their wrapped pollable") {
      val inner   = new ManualPending(42)
      val wrapped = Async.succeed(inner)
      val running = wrapped.start
      val started = inner.awaitStarted()
      val second  = Try(wrapped.start).failed.toOption
      inner.complete()
      val value = running.block
      assertTrue(started, alreadyDriven(second), value eq inner)
    },
    test("Async.reschedule is guarded as a single-driver raw Async") {
      val pending = new ManualPending(42)
      val fa      = Async.reschedule[Int](() => pending)
      val first   = fa.toFuture
      val started = pending.awaitStarted()
      val second  = Try(fa.toFuture).failed.toOption
      pending.complete()
      val value = Await.result(first, 5.seconds)
      assertTrue(started, alreadyDriven(second), value == 42)
    },
    test("continuation scratch pools two scratch slots per thread") {
      var drained = PlatformAsync.takeContinuationScratch()
      while (drained ne null) drained = PlatformAsync.takeContinuationScratch()
      val first  = new Object
      val second = new Object
      val extra  = new Object
      PlatformAsync.releaseContinuationScratch(first)
      PlatformAsync.releaseContinuationScratch(second)
      PlatformAsync.releaseContinuationScratch(extra)
      val taken1 = PlatformAsync.takeContinuationScratch()
      val taken2 = PlatformAsync.takeContinuationScratch()
      val taken3 = PlatformAsync.takeContinuationScratch()
      assertTrue(taken1 eq first, taken2 eq second, taken3 eq null)
    },
    test("driver claim tokens are owner checked and can be reclaimed after inactivation") {
      val pending  = new ManualPending(1)
      val first    = PlatformAsync.tryClaimDriver(pending)
      val rejected = PlatformAsync.tryClaimDriver(pending)
      PlatformAsync.markClaimInactive(first)
      val successor = PlatformAsync.tryClaimDriver(pending)
      PlatformAsync.releaseDriver(pending, first) // stale release must not erase successor
      val stillClaimed = PlatformAsync.tryClaimDriver(pending)
      PlatformAsync.releaseDriver(pending, successor)
      val fresh = PlatformAsync.tryClaimDriver(pending)
      PlatformAsync.releaseDriver(pending, fresh)
      assertTrue(
        first ne null,
        rejected == null,
        successor ne null,
        successor ne first,
        stillClaimed == null,
        fresh ne null
      )
    },
    test("start registration failure releases the driver claim") {
      val pending = new ManualPending(1)
      val boom    = new RuntimeException("register-failed")
      val failed  = Try(Async.startRegistered[Int](pending)(_ => throw boom)).failed.toOption
      val running = pending.start
      pending.complete()
      assertTrue(failed.contains(boom), running.block == 1)
    },
    test("startRegisteredInline registers the running handle and drives a wrapped pollable inline") {
      val pending    = new ManualPending(7)
      val wrapped    = Async.succeed(pending)
      val started    = new AtomicReference[Async.Running[Pollable[Int]]](null)
      val running    = Async.startRegisteredInline[Pollable[Int]](wrapped)(r => started.set(r))
      val ready      = pending.awaitStarted()
      val registered = started.get()
      pending.complete()
      assertTrue(ready, registered eq running, running.block eq pending)
    },
    test("wrapped-carrier registration failure releases the driver claim") {
      val pending = new ManualPending(2)
      val wrapped = Async.succeed(pending)
      val boom    = new RuntimeException("wrapped-register-failed")
      val failed  = Try(Async.startRegistered[Pollable[Int]](wrapped)(_ => throw boom)).failed.toOption
      val running = pending.start
      pending.complete()
      assertTrue(failed.contains(boom), running.block == 2)
    }
  ) @@ TestAspect.timeout(30.seconds)
}
