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

import java.util.concurrent.CountDownLatch

/**
 * Forked by [[ScopeShutdownHookSpec]]: the JVM exits while a resource is being
 * acquired. The argument picks the scenario; every release prints one line.
 */
object ShutdownDuringAcquireTestMain {

  private def release(name: String): Unit = println("released " + name)

  private def resource(name: String): Resource[String] =
    Resource.acquireRelease(name)(release)

  /**
   * Registers one finalizer, completes a nested allocation, then runs `end`.
   */
  private def interrupted(scope: Scope, end: () => Nothing): Resource[String] =
    Resource.unique[String] { s =>
      s.defer(release("partial"))
      val _ = scope.allocate(resource("nested"))
      end()
    }

  private def shutdownHookIsWaiting: Boolean = {
    val threads = Thread.getAllStackTraces.keySet.iterator
    var waiting = false
    while (threads.hasNext) {
      val thread = threads.next()
      if (thread.getName == "zio-blocks-scope-shutdown" && thread.getState == Thread.State.TIMED_WAITING)
        waiting = true
    }
    waiting
  }

  /**
   * Exits while another thread acquires in `scope`, and lets that acquisition
   * return only once shutdown is under way.
   */
  private def exitDuringSlowAcquire(scope: Scope): Unit = {
    val acquiring = new CountDownLatch(1)
    val exiting   = new CountDownLatch(1)
    Runtime.getRuntime.addShutdownHook(new Thread(() => exiting.countDown()))
    val slow = new Thread(() => {
      val _ = scope.allocate(Resource.acquireRelease {
        acquiring.countDown()
        exiting.await()
        while (!shutdownHookIsWaiting && !scope.isClosed) Thread.`yield`()
        "lease"
      }(release))
    })
    slow.start()
    acquiring.await()
    sys.exit(1)
  }

  def main(args: Array[String]): Unit =
    args(0) match {
      case "exit-before-acquire-returns" =>
        val _ = Scope.global.allocate(resource("earlier"))
        exitDuringSlowAcquire(Scope.global)
      case "exit-before-acquire-returns-in-open-scope" =>
        val handle = Scope.global.open()
        val _      = handle.scope.allocate(resource("earlier"))
        exitDuringSlowAcquire(handle.scope)
      case "exit-in-acquire-does-not-wait" =>
        var exitAt = 0L
        Scope.global.defer {
          if (System.nanoTime() - exitAt < 5000000000L) println("prompt") else println("delayed")
        }
        val _ = Scope.global.allocate(Resource.acquireRelease[String] {
          exitAt = System.nanoTime()
          sys.exit(1)
        }(_ => ()))
      case "exit-in-acquire" =>
        val _ = Scope.global.allocate(Resource.acquireRelease[String](sys.exit(1))(_ => ()))
      case "exit-in-nested-acquire" =>
        val _ = Scope.global.allocate(resource("earlier"))
        val _ = Scope.global.allocate(interrupted(Scope.global, () => sys.exit(1)))
      case "exit-in-open-scope-acquire" =>
        val handle = Scope.global.open()
        val _      = handle.scope.allocate(resource("earlier"))
        val _      = handle.scope.allocate(interrupted(handle.scope, () => sys.exit(1)))
      case "exit-while-another-thread-acquires" =>
        val _         = Scope.global.allocate(resource("earlier"))
        val acquiring = new CountDownLatch(1)
        val never     = new CountDownLatch(1)
        val stuck     = new Thread(() => {
          val _ = Scope.global.allocate(
            interrupted(
              Scope.global,
              () => {
                acquiring.countDown()
                never.await()
                throw new AssertionError("unreachable")
              }
            )
          )
        })
        stuck.start()
        acquiring.await()
        sys.exit(1)
      case other => sys.error("unknown scenario " + other)
    }
}
