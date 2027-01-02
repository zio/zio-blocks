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
  def registerShutdownHook(cleanup: () => Unit): Unit = ()

  // There is no shutdown hook, so nothing ever waits.
  def await(monitor: AnyRef, nanos: Long): Unit = ()

  def signal(monitor: AnyRef): Unit = ()

  def isExiting(owner: AnyRef): Boolean = false

  def threadYield(): Unit = ()

  def captureOwner(): AnyRef = null

  def isOwner(owner: AnyRef): Boolean = true

  def ownerName(owner: AnyRef): String = "main"

  def currentThreadName(): String = "main"
}
