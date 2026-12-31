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

package zio.blocks.mux

import java.util.concurrent.{CountDownLatch, CyclicBarrier, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import zio._
import zio.test._

object MuxConcurrencySpec extends ZIOSpecDefault {

  private def joinAll(threads: Seq[Thread], timeoutMillis: Long): Int = {
    val deadline = java.lang.System.nanoTime() + timeoutMillis * 1000000L
    threads.foreach { thread =>
      val remaining = math.max(1L, (deadline - java.lang.System.nanoTime()) / 1000000L)
      thread.join(remaining)
    }
    threads.count(_.isAlive)
  }

  private def runConcurrently(threads: Seq[Thread], timeoutMillis: Long = 10000L): Int = {
    threads.foreach(_.start())
    joinAll(threads, timeoutMillis)
  }

  private def thread(body: => Unit): Thread = {
    val result = new Thread(new Runnable { def run(): Unit = body })
    result.setDaemon(true)
    result
  }

  def spec: Spec[Any, Any] = suite("Mux concurrency")(
    test("concurrent open/cancel cycles preserve capacity invariants without deadlock") {
      ZIO.attempt {
        val mux      = Mux[Int, String, String](8, 4)
        val workers  = 8
        val ops      = 150
        val failures = new AtomicInteger(0)
        val start    = new CyclicBarrier(workers)
        val threads  = (0 until workers).map { worker =>
          thread {
            try {
              start.await()
              var i = 0
              while (i < ops) {
                val id = worker * ops + i
                mux.open(id) match {
                  case _: MuxStream[?, ?, ?] =>
                    mux.cancel(id, MuxError.Cancelled(id, "cycle"))
                  case _: MuxError.CapacityExceeded => ()
                  case _: MuxError                  => failures.incrementAndGet()
                }
                i += 1
              }
            } catch { case _: Throwable => failures.incrementAndGet() }
          }
        }
        val alive            = runConcurrently(threads)
        val activeBeforeOpen = mux.activeCount
        val reopened         = mux.open(1_000_000)
        (alive, failures.get(), activeBeforeOpen, reopened)
      }.map { case (alive, failures, active, reopened) =>
        assertTrue(
          alive == 0,
          failures == 0,
          active == 0,
          reopened.isInstanceOf[MuxStream[?, ?, ?]]
        )
      }
    },
    test("concurrent open racing closeAll never exposes a stream after close") {
      ZIO.attempt {
        val mux       = Mux[Int, String, String](32, 4)
        val workers   = 4
        val ops       = 200
        val failures  = new AtomicInteger(0)
        val opened    = new AtomicInteger(0)
        val firstOpen = new CountDownLatch(1)
        val start     = new CyclicBarrier(workers)
        val threads   = (0 until workers).map { worker =>
          thread {
            try {
              start.await()
              var i = 0
              while (i < ops) {
                val id = worker * ops + i
                mux.open(id) match {
                  case stream: MuxStream[?, ?, ?] =>
                    if (opened.incrementAndGet() == 1) firstOpen.countDown()
                    if ((i & 1) == 0) mux.cancel(id, MuxError.Cancelled(id, "race"))
                    else stream.close()
                  case MuxError.MuxClosed => i = ops
                  case _: MuxError        => ()
                }
                i += 1
              }
            } catch { case _: Throwable => failures.incrementAndGet() }
          }
        }
        threads.foreach(_.start())
        val sawOpen = firstOpen.await(5, TimeUnit.SECONDS)
        mux.closeAll(MuxError.MuxClosed)
        val alive            = joinAll(threads, 10000L)
        val rejectAfterClose = mux.open(777_777)
        (sawOpen, alive, failures.get(), opened.get() > 0, mux.activeCount, rejectAfterClose)
      }.map { case (sawOpen, alive, failures, didOpen, active, rejectAfterClose) =>
        assertTrue(
          sawOpen,
          alive == 0,
          failures == 0,
          didOpen,
          active == 0,
          rejectAfterClose == MuxError.MuxClosed
        )
      }
    },
    test("concurrent send/offer racing cancel and close leaves no hang or lost terminal error") {
      ZIO.attempt {
        val mux    = Mux[Int, String, String](4, 4)
        val stream = mux.open(1) match {
          case s: MuxStream[?, ?, ?] => s.asInstanceOf[MuxStream[Int, String, String]]
          case e: MuxError           => throw new RuntimeException(s"open failed: $e")
        }
        val failures = new AtomicInteger(0)
        val start    = new CyclicBarrier(6)
        val senders  = (0 until 4).map { worker =>
          thread {
            try {
              start.await()
              var i = 0
              while (i < 500) {
                val result =
                  if (((i + worker) & 1) == 0) stream.send(s"s-$worker-$i")
                  else stream.offerInbound(s"i-$worker-$i")
                result match {
                  case ()          => ()
                  case _: MuxError => ()
                }
                i += 1
              }
            } catch { case _: Throwable => failures.incrementAndGet() }
          }
        }
        val canceller = thread {
          try {
            start.await()
            mux.cancel(1, MuxError.Cancelled(1, "cancel"))
            stream.close()
          } catch { case _: Throwable => failures.incrementAndGet() }
        }
        val closer = thread {
          try {
            start.await()
            mux.closeAll(MuxError.MuxClosed)
          } catch { case _: Throwable => failures.incrementAndGet() }
        }
        val alive            = runConcurrently(senders :+ canceller :+ closer)
        var drained          = 0
        var terminal         = Option.empty[MuxError]
        var emptyAfterClosed = false
        while (terminal.isEmpty && !emptyAfterClosed && drained < 1000) {
          stream.receive() match {
            case e: MuxError => terminal = Some(e)
            case MuxEmpty    => emptyAfterClosed = true
            case _           => drained += 1
          }
        }
        val terminalError = terminal.exists {
          case _: MuxError.StreamClosed | _: MuxError.Cancelled | MuxError.MuxClosed => true
          case _                                                                     => false
        }
        (alive, failures.get(), stream.isClosed, terminalError, emptyAfterClosed, mux.activeCount, drained)
      }.map { case (alive, failures, closed, terminalError, emptyAfterClosed, active, drained) =>
        assertTrue(
          alive == 0,
          failures == 0,
          closed,
          terminalError,
          !emptyAfterClosed,
          active == 0,
          drained <= 16
        )
      }
    }
  )
}
