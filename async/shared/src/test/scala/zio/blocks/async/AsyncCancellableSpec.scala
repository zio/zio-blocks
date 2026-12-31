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

import java.util.concurrent.atomic.AtomicInteger

/**
 * Callback bridge cancellation (`Async.cancellable`).
 */
object AsyncCancellableSpec extends ZIOSpecDefault {

  def spec = suite("AsyncCancellableSpec")(
    test("pending bridge delivers the callback value without cancelling") {
      val cancels                   = new AtomicInteger(0)
      var completer: Completer[Int] = null
      val fa                        = Async.cancellable[Int] { c ?=>
        completer = c
        () => { cancels.incrementAndGet(); () }
      }
      completer.succeed(42)
      assertTrue(fa.block == 42, cancels.get() == 0)
    },
    test("synchronously completed body returns a ready value and never calls the cancel callback") {
      val cancels = new AtomicInteger(0)
      val fa      = Async.cancellable[Int] { c ?=>
        c.succeed(7)
        () => { cancels.incrementAndGet(); () }
      }
      val running = fa.start
      running.cancel()
      assertTrue(!AsyncTestSupport.isPending(fa), fa.block == 7, cancels.get() == 0)
    },
    test("cancelling a started bridge calls the cancel callback once and suppresses late completion") {
      val cancels                   = new AtomicInteger(0)
      var completer: Completer[Int] = null
      val fa                        = Async.cancellable[Int] { c ?=>
        completer = c
        () => { cancels.incrementAndGet(); () }
      }
      val running = fa.start
      running.cancel()
      running.cancel()
      completer.succeed(99)
      assertTrue(
        cancels.get() == 1,
        AsyncTestSupport.isPending(running.poll(AsyncTestSupport.noopRunnable))
      )
    },
    test("cancel propagates through map and flatMap wrappers") {
      val mapCancels                                 = new AtomicInteger(0)
      val flatCancels                                = new AtomicInteger(0)
      def bridge(counter: AtomicInteger): Async[Int] =
        Async.cancellable[Int] { c ?=> () => counter.incrementAndGet(); () }
      val mapped         = bridge(mapCancels).map(_ + 1)
      val flatMapped     = bridge(flatCancels).flatMap(n => Async.succeed(n + 1))
      val runningMapped  = mapped.start
      val runningFlatMap = flatMapped.start
      runningMapped.cancel()
      runningFlatMap.cancel()
      assertTrue(mapCancels.get() == 1, flatCancels.get() == 1)
    },
    test("throwing cancel callback is reported once as cancellation cleanup failure") {
      val cancels  = new AtomicInteger(0)
      val failure  = new RuntimeException("cancel hook failed")
      val fa       = Async.cancellable[Int] { c ?=> () => cancels.incrementAndGet(); throw failure }
      val pollable = fa.asInstanceOf[Pollable[Int]]
      val first    = pollable.cancelWithCleanup().either.block
      val second   = pollable.cancelWithCleanup().either.block
      assertTrue(first == Left(failure), second == Right(()), cancels.get() == 1)
    },
    test("cancel callback is not called when the completer already completed") {
      val cancels                   = new AtomicInteger(0)
      var completer: Completer[Int] = null
      val fa                        = Async.cancellable[Int] { c ?=>
        completer = c
        () => { cancels.incrementAndGet(); () }
      }
      val pollable = fa.asInstanceOf[Pollable[Int]]
      completer.succeed(7)
      val cleanup = pollable.cancelWithCleanup().block
      assertTrue(cleanup == (), cancels.get() == 0, fa.block == 7)
    }
  )
}
