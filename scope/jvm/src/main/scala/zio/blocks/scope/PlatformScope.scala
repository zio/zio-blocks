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

private[scope] object PlatformScope {
  def registerShutdownHook(cleanup: () => Unit): Unit =
    Runtime.getRuntime.addShutdownHook(new Thread(() => cleanup(), "zio-blocks-scope-shutdown"))

  /** Waits on `monitor`, which the caller holds, for at most `nanos`. */
  def await(monitor: AnyRef, nanos: Long): Unit =
    monitor.wait(math.max(1L, nanos / 1000000L))

  /** Wakes the threads in [[await]]. The caller holds `monitor`. */
  def signal(monitor: AnyRef): Unit = monitor.notifyAll()

  /** Whether `owner` is inside `System.exit` or `Runtime.exit`. */
  def isExiting(owner: AnyRef): Boolean =
    owner.asInstanceOf[Thread].getStackTrace.exists(_.getClassName == "java.lang.Shutdown")

  def threadYield(): Unit = Thread.`yield`()

  def captureOwner(): AnyRef = Thread.currentThread()

  def isOwner(owner: AnyRef): Boolean = Thread.currentThread() eq owner

  def ownerName(owner: AnyRef): String = owner.asInstanceOf[Thread].getName

  def currentThreadName(): String = Thread.currentThread().getName
}
