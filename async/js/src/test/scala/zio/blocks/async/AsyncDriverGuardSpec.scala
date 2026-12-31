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

import scala.concurrent.ExecutionContext
import scala.scalajs.concurrent.JSExecutionContext
import scala.util.Try

/**
 * Scala.js driver guard: a second driver of one raw pending `Async` fails fast
 * with `IllegalStateException` while the first is active; the shared
 * `Async.Running` handle stays fan-out safe and sequential drivers work.
 */
object AsyncDriverGuardSpec extends ZIOSpecDefault {

  private implicit val ec: ExecutionContext = JSExecutionContext.queue

  private final class ManualPending[A](value: A) extends Pollable[A] {
    private var waiter: Runnable = null
    private var done             = false

    def complete(): Unit = {
      done = true
      val w = waiter
      waiter = null
      if (w ne null) w.run()
    }

    def poll(onComplete: Runnable): Async[A] =
      if (done) Async.succeed(value)
      else {
        waiter = onComplete
        this
      }
  }

  private def alreadyDriven(error: Option[Throwable]): Boolean = error match {
    case Some(e: IllegalStateException) =>
      e.getMessage.contains("already being driven") && e.getMessage.contains("Async.start")
    case _ => false
  }

  private final class ThrowingPoll extends Pollable[Int] {
    def poll(onComplete: Runnable): Async[Int] = throw new RuntimeException("poll-boom")
  }

  private final class CancelInPoll extends Pollable[Int] {
    var fa: Async[Int]              = this
    var running: Async.Running[Int] = null
    var second: Try[Any]            = null
    private var polled              = false

    def poll(onComplete: Runnable): Async[Int] =
      if (!polled) {
        polled = true
        running.cancel()
        second = Try(fa.toFuture)
        this
      } else Async.succeed(42)
  }

  def spec = suite("AsyncDriverGuardSpec (Scala.js)")(
    test("toFuture active: block, toFuture, toJsPromise and start fail fast; first future completes") {
      val pending  = new ManualPending(42)
      val future   = pending.toFuture
      val blockErr = Try(pending.block).failed.toOption
      val future2  = Try(pending.toFuture).failed.toOption
      val jsErr    = Try(pending.toJsPromise).failed.toOption
      val startErr = Try(pending.start).failed.toOption
      pending.complete()
      ZIO.fromFuture(_ => future).map { value =>
        assertTrue(
          value == 42,
          alreadyDriven(blockErr),
          alreadyDriven(future2),
          alreadyDriven(jsErr),
          alreadyDriven(startErr)
        )
      }
    },
    test("toJsPromise active: toFuture, block and start fail fast; promise resolves") {
      val pending   = new ManualPending(42)
      val promise   = pending.toJsPromise
      val futureErr = Try(pending.toFuture).failed.toOption
      val blockErr  = Try(pending.block).failed.toOption
      val startErr  = Try(pending.start).failed.toOption
      pending.complete()
      ZIO.fromFuture(_ => promise.toFuture).map { value =>
        assertTrue(
          value == 42,
          alreadyDriven(futureErr),
          alreadyDriven(blockErr),
          alreadyDriven(startErr)
        )
      }
    },
    test("start active: block, toFuture and second start fail fast; Running completes") {
      val pending   = new ManualPending(42)
      val running   = pending.start
      val blockErr  = Try(pending.block).failed.toOption
      val futureErr = Try(pending.toFuture).failed.toOption
      val startErr  = Try(pending.start).failed.toOption
      val observed  = running.toFuture
      pending.complete()
      ZIO.fromFuture(_ => observed).map { value =>
        assertTrue(
          value == 42,
          alreadyDriven(blockErr),
          alreadyDriven(futureErr),
          alreadyDriven(startErr)
        )
      }
    },
    test("shared Running handle supports two concurrent toFuture consumers") {
      val pending = new ManualPending(42)
      val running = pending.start
      val first   = running.toFuture
      val second  = running.toFuture
      pending.complete()
      for {
        a <- ZIO.fromFuture(_ => first)
        b <- ZIO.fromFuture(_ => second)
      } yield assertTrue(a == 42, b == 42)
    },
    test("sequential drivers after the first settles are allowed") {
      val pending = new ManualPending(7)
      val first   = pending.toFuture
      pending.complete()
      for {
        a <- ZIO.fromFuture(_ => first)
        b <- ZIO.fromFuture(_ => pending.toFuture)
      } yield assertTrue(a == 7, b == 7)
    },
    test("cancelling a run releases the driver claim for the next consumer") {
      val pending = new ManualPending(9)
      val running = pending.start
      running.cancel()
      val next = pending.toFuture
      pending.complete()
      ZIO.fromFuture(_ => next).map(value => assertTrue(value == 9))
    },
    test("a poll exception releases the driver claim") {
      val throwing = new ThrowingPoll
      val first    = throwing.toFuture
      val second   = Try(throwing.toFuture).toOption
      val pair     = second match {
        case Some(secondFuture) =>
          for {
            e1 <- ZIO.fromFuture(_ => first.failed)
            e2 <- ZIO.fromFuture(_ => secondFuture.failed)
          } yield (e1.getMessage, e2.getMessage)
        case None => ZIO.succeed(("second threw", ""))
      }
      pair.map { case (m1, m2) => assertTrue(m1 == "poll-boom", m2 == "poll-boom") }
    },
    test("depth-1 pollable-as-value carriers claim their wrapped pollable") {
      val inner   = new ManualPending(42)
      val wrapped = Async.succeed(inner)
      val running = wrapped.start
      val second  = Try(wrapped.start).failed.toOption
      val future  = running.toFuture
      inner.complete()
      ZIO.fromFuture(_ => future).map(value => assertTrue(alreadyDriven(second), value.asInstanceOf[AnyRef] eq inner))
    },
    test("Async.reschedule is guarded as a single-driver raw Async") {
      val pending = new ManualPending(42)
      val fa      = Async.reschedule[Int](() => pending)
      val first   = fa.toFuture
      val second  = Try(fa.toFuture).failed.toOption
      pending.complete()
      ZIO.fromFuture(_ => first).map(value => assertTrue(alreadyDriven(second), value == 42))
    },
    test("reentrant cancel during poll keeps the claim until poll returns") {
      val pending   = new CancelInPoll
      val started   = Async.startRegistered(pending)(running => pending.running = running)
      val secondErr = Try(pending.second.get).failed.toOption
      val after     = pending.toFuture
      ZIO.fromFuture(_ => after).map { value =>
        assertTrue(started ne null, alreadyDriven(secondErr), value == 42)
      }
    }
  ) @@ TestAspect.timeout(30.seconds)
}
