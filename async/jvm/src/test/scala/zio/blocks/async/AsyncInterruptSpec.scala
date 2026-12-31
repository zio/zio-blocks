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

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

/**
 * Interruption contract of the blocking driver, modeled on the OpenJDK
 * `CompletableFuture` tests `LostInterrupt` and
 * `SwallowedInterruptedException`: a blocking await either returns with the
 * interrupt flag preserved or throws `InterruptedException` with the flag
 * cleared, never swallowing the interrupt.
 */
object AsyncInterruptSpec extends ZIOSpecDefault {

  def spec = suite("AsyncInterruptSpec")(
    test("block on an already-ready value preserves a pending interrupt flag") {
      val value     = new AtomicReference[Any](null)
      val flagAfter = new AtomicBoolean(false)
      val done      = new CountDownLatch(1)
      val thread    = new Thread(() => {
        Thread.currentThread().interrupt()
        try {
          value.set(Async.succeed(42).block)
          flagAfter.set(Thread.currentThread().isInterrupted)
        } catch {
          case t: Throwable => value.set(t)
        } finally {
          Thread.interrupted()
          done.countDown()
        }
      })
      thread.setDaemon(true)
      thread.start()
      val finished = done.await(5, TimeUnit.SECONDS)
      assertTrue(
        finished,
        value.get == java.lang.Integer.valueOf(42),
        flagAfter.get
      )
    },
    test("block on a pending pollable interrupted while waiting throws InterruptedException and clears the flag") {
      val polled    = new CountDownLatch(1)
      val done      = new CountDownLatch(1)
      val waker     = new AtomicReference[Runnable](null)
      val threwIE   = new AtomicBoolean(false)
      val flagAfter = new AtomicBoolean(true)
      val pollable  = new Pollable[Int] {
        def poll(onComplete: Runnable): Async[Int] = {
          waker.set(onComplete)
          polled.countDown()
          this
        }
      }
      val fa: Async[Int] = pollable
      val thread         = new Thread(() => {
        try {
          fa.block
          ()
        } catch {
          case _: InterruptedException =>
            threwIE.set(true)
            flagAfter.set(Thread.currentThread().isInterrupted)
          case _: Throwable => ()
        } finally {
          Thread.interrupted()
          done.countDown()
        }
      })
      thread.setDaemon(true)
      thread.start()
      val entered = polled.await(5, TimeUnit.SECONDS)
      thread.interrupt()
      var finished = done.await(5, TimeUnit.SECONDS)
      if (!finished) {
        val w = waker.get()
        if (w ne null) w.run()
        thread.join(1000)
        finished = !thread.isAlive
      }
      assertTrue(entered, finished, threwIE.get(), !flagAfter.get())
    },
    test("block on a pending Completer with an interrupt already pending throws InterruptedException and clears it") {
      val completer      = new Completer[Int]
      val fa: Async[Int] = completer.peek
      val threwIE        = new AtomicBoolean(false)
      val flagAfter      = new AtomicBoolean(true)
      val done           = new CountDownLatch(1)
      val thread         = new Thread(() => {
        Thread.currentThread().interrupt()
        try {
          fa.block
          ()
        } catch {
          case _: InterruptedException =>
            threwIE.set(true)
            flagAfter.set(Thread.currentThread().isInterrupted)
          case _: Throwable => ()
        } finally {
          Thread.interrupted()
          done.countDown()
        }
      })
      thread.setDaemon(true)
      thread.start()
      var finished = done.await(5, TimeUnit.SECONDS)
      if (!finished) {
        completer.succeed(0)
        thread.join(1000)
        finished = !thread.isAlive
      }
      assertTrue(finished, threwIE.get(), !flagAfter.get())
    },
    test("a later block on the same thread works after an interrupted block and a stale wakeup") {
      val first                = new Completer[Int]
      val second               = new Completer[Int]
      val firstFa: Async[Int]  = first.peek
      val secondFa: Async[Int] = second.peek
      val threwIE              = new AtomicBoolean(false)
      val result               = new AtomicReference[Any](null)
      val startedSecond        = new CountDownLatch(1)
      val done                 = new CountDownLatch(1)
      val thread               = new Thread(() => {
        Thread.currentThread().interrupt()
        try firstFa.block
        catch { case _: InterruptedException => threwIE.set(true) }
        startedSecond.countDown()
        try result.set(secondFa.block)
        catch { case t: Throwable => result.set(t) }
        finally {
          Thread.interrupted()
          done.countDown()
        }
      })
      thread.setDaemon(true)
      thread.start()
      val secondStarted = startedSecond.await(5, TimeUnit.SECONDS)
      first.succeed(1) // stale completion for the pooled parker of the first block
      second.succeed(7)
      val finished = done.await(5, TimeUnit.SECONDS)
      if (!finished) {
        second.succeed(7)
        thread.join(1000)
      }
      assertTrue(
        secondStarted,
        finished,
        threwIE.get(),
        result.get == java.lang.Integer.valueOf(7)
      )
    }
  )
}
