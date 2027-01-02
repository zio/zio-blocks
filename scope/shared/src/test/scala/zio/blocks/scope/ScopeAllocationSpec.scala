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
import scala.collection.mutable.ListBuffer

/**
 * Allocation semantics that need no threads: here the acquisition itself closes
 * the scope, so these run on Scala.js too.
 */
object ScopeAllocationSpec extends ZIOSpecDefault {

  private def failureOf(body: => Any): Option[Throwable] =
    try {
      body
      None
    } catch {
      case t: Throwable => Some(t)
    }

  def spec = suite("Scope allocation")(
    test("finalizers keep LIFO order across defer, nested and multi-finalizer allocations") {
      val events = ListBuffer.empty[String]
      val handle = Scope.global.open()
      val scope  = handle.scope
      scope.defer { events += "before"; () }
      val _ = scope.allocate(Resource.unique[String] { s =>
        s.defer { events += "outer-1"; () }
        val _ = scope.allocate(Resource.acquireRelease("inner") { v => events += v; () })
        s.defer { events += "outer-2"; () }
        "outer"
      })
      scope.defer { events += "after"; () }
      val open   = events.toList
      val result = handle.close()
      assertTrue(
        open.isEmpty,
        result.isEmpty,
        events.toList == List("after", "outer-2", "inner", "outer-1", "before")
      )
    },
    test("a finalizer registered during an allocation can be cancelled") {
      val events = ListBuffer.empty[String]
      val handle = Scope.global.open()
      var early  = DeferHandle.Noop: DeferHandle
      var late   = DeferHandle.Noop: DeferHandle
      val _      = handle.scope.allocate(Resource.unique[Unit] { s =>
        early = s.defer { events += "cancelled-early"; () }
        late = s.defer { events += "cancelled-late"; () }
        s.defer { events += "kept"; () }
        early.cancel()
      })
      late.cancel()
      val _ = handle.close()
      assertTrue(events.toList == List("kept"))
    },
    test("a failed acquisition leaves its finalizers to the scope") {
      val events = ListBuffer.empty[String]
      val handle = Scope.global.open()
      val boom   = new RuntimeException("boom")
      val thrown = failureOf(handle.scope.allocate(Resource.unique[String] { s =>
        s.defer { events += "partial"; () }
        throw boom
      }))
      val open = events.toList
      val _    = handle.close()
      assertTrue(thrown.contains(boom), open.isEmpty, events.toList == List("partial"))
    },
    test("closing during an acquisition releases the resource once, in LIFO order, and throws") {
      val events = ListBuffer.empty[String]
      val handle = Scope.global.open()
      handle.scope.defer { events += "earlier"; () }
      val thrown = failureOf(handle.scope.allocate(Resource.unique[String] { s =>
        s.defer { events += "first"; () }
        val _ = handle.close()
        events += "closed"
        s.defer { events += "second"; () }
        "value"
      }))
      val again = handle.close()
      assertTrue(
        thrown.exists(_.isInstanceOf[IllegalStateException]),
        events.toList == List("earlier", "closed", "second", "first"),
        again.isEmpty
      )
    },
    test("closing during a nested acquisition releases inner before outer and throws") {
      val events = ListBuffer.empty[String]
      val handle = Scope.global.open()
      val scope  = handle.scope
      val thrown = failureOf(scope.allocate(Resource.unique[String] { s =>
        s.defer { events += "outer"; () }
        val _ = scope.allocate(Resource.acquireRelease {
          val _ = handle.close()
          "inner"
        } { v => events += v; () })
        events += "unreachable"
        "outer"
      }))
      assertTrue(
        thrown.exists(_.isInstanceOf[IllegalStateException]),
        events.toList == List("inner", "outer")
      )
    },
    test("an acquisition that fails after the scope closed throws its own error and releases once") {
      val events  = ListBuffer.empty[String]
      val handle  = Scope.global.open()
      val boom    = new RuntimeException("boom")
      val cleanup = new RuntimeException("cleanup")
      val thrown  = failureOf(handle.scope.allocate(Resource.unique[String] { s =>
        s.defer { events += "partial"; () }
        s.defer(throw cleanup)
        val _ = handle.close()
        throw boom
      }))
      assertTrue(
        thrown.contains(boom),
        boom.getSuppressed.toList == List(cleanup),
        events.toList == List("partial")
      )
    },
    test("finalizer errors of a late release are suppressed on the closed-scope error") {
      val handle  = Scope.global.open()
      val cleanup = new RuntimeException("cleanup")
      val thrown  = failureOf(handle.scope.allocate(Resource.unique[String] { s =>
        s.defer(throw cleanup)
        val _ = handle.close()
        "value"
      }))
      assertTrue(
        thrown.exists(_.isInstanceOf[IllegalStateException]),
        thrown.toList.flatMap(_.getSuppressed.toList) == List(cleanup)
      )
    },
    test("a shared resource acquired while the scope closes is released once") {
      var released = 0
      val shared   = Resource.shared[String] { s =>
        s.defer(released += 1)
        "shared"
      }
      val handle = Scope.global.open()
      val thrown = failureOf(
        handle.scope.allocate(
          Resource
            .unique[String] { s =>
              val _ = handle.close()
              val _ = s
              "value"
            }
            .zip(shared)
        )
      )
      assertTrue(thrown.exists(_.isInstanceOf[IllegalStateException]), released == 1)
    }
  )
}
