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

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/**
 * JVM cancellation propagation through direct-style (`Async.async`) chains.
 */
object AsyncCancellableJvmSpec extends ZIOSpecDefault {

  def spec = suite("AsyncCancellableJvmSpec")(
    test("cancel propagates through an Async.async await block to a cancellable bridge") {
      val cancels = new AtomicInteger(0)
      val awaited = Async.async {
        Async.cancellable[Int] { c ?=> () => cancels.incrementAndGet(); () }.await
      }
      val running = awaited.start
      running.cancel()
      assertTrue(cancels.get() == 1)
    },
    test("cancel propagates through an Async.async await block to a CompletionStage") {
      val stage   = new CompletableFuture[Int]()
      val awaited = Async.async {
        Async.fromCompletionStage(stage).await
      }
      val running = awaited.start
      running.cancel()
      assertTrue(stage.isCancelled)
    }
  )
}
