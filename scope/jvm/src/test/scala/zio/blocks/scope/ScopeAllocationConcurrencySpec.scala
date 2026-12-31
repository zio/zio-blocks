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
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

object ScopeAllocationConcurrencySpec extends ZIOSpecDefault {

  def spec = suite("Scope allocation concurrency")(
    test("close waits for an in-flight allocation and runs its finalizer") {
      val acquireStarted = new CountDownLatch(1)
      val allowAcquire   = new CountDownLatch(1)
      val closeEntered   = new CountDownLatch(1)
      val closeReturned  = new CountDownLatch(1)
      val released       = new AtomicInteger(0)
      val scope          = new Scope.Child[Scope.global.type](
        Scope.global,
        new zio.blocks.scope.internal.Finalizers,
        owner = null,
        unowned = true
      )

      val allocator = new Thread(() => {
        try {
          val _ = scope.allocate(
            Resource.acquireRelease {
              acquireStarted.countDown()
              allowAcquire.await(30, TimeUnit.SECONDS)
              "value"
            } { _ =>
              released.incrementAndGet()
              ()
            }
          )
          ()
        } catch {
          case _: Throwable => ()
        }
      })

      val closer = new Thread(() => {
        closeEntered.countDown()
        scope.close()
        closeReturned.countDown()
        ()
      })

      allocator.start()
      val acquireReady = acquireStarted.await(30, TimeUnit.SECONDS)
      if (!acquireReady) assertTrue(acquireReady)
      else {
        closer.start()
        val closeReady = closeEntered.await(30, TimeUnit.SECONDS)

        // Wait until the closer has either finished (if close raced past the
        // allocation) or blocked on the scope's close lock.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (
          closeReturned.getCount > 0 &&
          closer.getState != Thread.State.BLOCKED &&
          System.nanoTime() < deadline
        ) Thread.`yield`()

        allowAcquire.countDown()
        allocator.join(30000)
        closer.join(30000)

        assertTrue(
          closeReady,
          !allocator.isAlive,
          !closer.isAlive,
          released.get() == 1,
          scope.isClosed
        )
      }
    },
    test("allocate on a closed scope does not acquire or leak the resource") {
      val acquired = new AtomicInteger(0)
      val scope    = new Scope.Child[Scope.global.type](
        Scope.global,
        new zio.blocks.scope.internal.Finalizers,
        owner = null,
        unowned = true
      )
      scope.close()
      val failed = try {
        scope.allocate(Resource.acquireRelease {
          acquired.incrementAndGet()
          "value"
        }(_ => ()))
        false
      } catch {
        case _: IllegalStateException => true
      }
      assertTrue(failed, acquired.get() == 0)
    }
  )
}
