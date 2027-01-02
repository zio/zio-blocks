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
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

object ScopeAllocationConcurrencySpec extends ZIOSpecDefault {

  private def await(latch: CountDownLatch): Boolean = latch.await(30, TimeUnit.SECONDS)

  private def start(body: => Unit): Thread = {
    val thread = new Thread(() => body)
    thread.setDaemon(true)
    thread.start()
    thread
  }

  def spec = suite("Scope allocation concurrency")(
    test("close during an acquisition does not wait; the resource is released once and allocate throws") {
      val acquiring = new CountDownLatch(1)
      val resume    = new CountDownLatch(1)
      val closed    = new CountDownLatch(1)
      val events    = new ConcurrentLinkedQueue[String]()
      val failure   = new AtomicReference[Throwable]()
      val handle    = Scope.global.open()
      handle.scope.defer { events.add("earlier"); () }

      val allocator = start {
        try {
          val _ = handle.scope.allocate(Resource.unique[String] { s =>
            s.defer { events.add("first"); () }
            acquiring.countDown()
            await(resume)
            s.defer { events.add("second"); () }
            "value"
          })
        } catch {
          case t: Throwable => failure.set(t)
        }
      }
      val started = await(acquiring)
      val closer  = start {
        val _ = handle.close()
        closed.countDown()
      }
      val closedDuringAcquire = closed.await(10, TimeUnit.SECONDS)
      val releasedAtClose     = events.toArray.toList
      resume.countDown()
      allocator.join(30000)
      closer.join(30000)

      assertTrue(
        started,
        closedDuringAcquire,
        !allocator.isAlive,
        releasedAtClose == List[AnyRef]("earlier"),
        events.toArray.toList == List[AnyRef]("earlier", "second", "first"),
        failure.get.isInstanceOf[IllegalStateException]
      )
    },
    test("allocations in one scope run concurrently and each registers its finalizer") {
      val bothAcquiring = new CountDownLatch(2)
      val released      = new AtomicInteger(0)
      val overlapped    = new AtomicInteger(0)
      val handle        = Scope.global.open()

      def allocator() = start {
        val _ = handle.scope.allocate(Resource.acquireRelease {
          bothAcquiring.countDown()
          if (await(bothAcquiring)) overlapped.incrementAndGet()
          "value"
        } { _ => released.incrementAndGet(); () })
      }

      val first  = allocator()
      val second = allocator()
      first.join(60000)
      second.join(60000)
      val releasedWhileOpen = released.get
      val result            = handle.close()

      assertTrue(overlapped.get == 2, releasedWhileOpen == 0, released.get == 2, result.isEmpty)
    },
    test("a defer from another thread during an acquisition is registered with the scope") {
      val events = new ConcurrentLinkedQueue[String]()
      val handle = Scope.global.open()
      val _      = handle.scope.allocate(Resource.unique[String] { s =>
        s.defer { events.add("resource"); () }
        val other = start { val _ = handle.scope.defer { events.add("other"); () } }
        other.join(30000)
        "value"
      })
      val _ = handle.close()
      assertTrue(events.toArray.toList == List[AnyRef]("other", "resource"))
    },
    test("a resource allocated from another thread during an acquisition is released first") {
      val events = new ConcurrentLinkedQueue[String]()
      val handle = Scope.global.open()
      val scope  = handle.scope
      val _      = scope.allocate(Resource.unique[String] { s =>
        s.defer { events.add("connection"); () }
        val other = start {
          val _ = scope.allocate(Resource.acquireRelease("statement") { v => events.add(v); () })
        }
        other.join(30000)
        "value"
      })
      val _ = handle.close()
      assertTrue(events.toArray.toList == List[AnyRef]("statement", "connection"))
    },
    test("registrations from two threads keep their registration order") {
      val events = new ConcurrentLinkedQueue[String]()
      val handle = Scope.global.open()
      val _      = handle.scope.allocate(Resource.unique[String] { s =>
        s.defer { events.add("first"); () }
        val other = start { val _ = s.defer { events.add("pool"); () } }
        other.join(30000)
        s.defer { events.add("service using pool"); () }
        "value"
      })
      val _ = handle.close()
      assertTrue(events.toArray.toList == List[AnyRef]("service using pool", "pool", "first"))
    },
    test("close during an acquisition keeps other threads' registrations and releases nested ones with it") {
      val acquiring = new CountDownLatch(1)
      val resume    = new CountDownLatch(1)
      val events    = new ConcurrentLinkedQueue[String]()
      val failure   = new AtomicReference[Throwable]()
      val handle    = Scope.global.open()
      val scope     = handle.scope

      val allocator = start {
        try {
          val _ = scope.allocate(Resource.unique[String] { s =>
            val _     = scope.allocate(Resource.acquireRelease("nested") { v => events.add(v); () })
            val other = start { val _ = s.defer { events.add("other"); () } }
            other.join(30000)
            s.defer { events.add("own"); () }
            acquiring.countDown()
            await(resume)
            "value"
          })
        } catch {
          case t: Throwable => failure.set(t)
        }
      }
      val started         = await(acquiring)
      val _               = handle.close()
      val releasedAtClose = events.toArray.toList
      resume.countDown()
      allocator.join(30000)

      assertTrue(
        started,
        releasedAtClose == List[AnyRef]("other"),
        events.toArray.toList == List[AnyRef]("other", "own", "nested"),
        failure.get.isInstanceOf[IllegalStateException]
      )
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
