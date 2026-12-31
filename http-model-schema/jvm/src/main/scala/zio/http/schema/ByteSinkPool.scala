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

package zio.http.schema

import zio.blocks.bytes.ByteSink

/**
 * Per-thread pool of growing byte sinks: one instance is borrowed for an encode
 * and released in a `finally`, so repeated encodes avoid allocating a new
 * backing array. A nested borrow on the same thread gets a fresh, unpooled sink
 * instead of corrupting the in-flight one. A sink whose retained capacity
 * exceeds 128 KiB is dropped on release so an occasional large encode does not
 * pin a large buffer for the lifetime of the thread.
 */
private[schema] final class ByteSinkPool(initialCapacity: Int) {
  private val local: ThreadLocal[Slot] = new ThreadLocal[Slot]()

  def borrow(): ByteSink.Growing = {
    var slot = local.get()
    if (slot eq null) {
      slot = new Slot(ByteSink.growing(initialCapacity))
      local.set(slot)
    }
    if (slot.depth != 0) ByteSink.growing(initialCapacity)
    else {
      slot.depth = 1
      slot.sink.reset()
      slot.sink
    }
  }

  def release(sink: ByteSink.Growing): Unit = {
    val slot = local.get()
    if ((slot ne null) && (sink eq slot.sink)) {
      sink.reset()
      slot.depth = 0
      if (sink.limit > 128 * 1024) local.remove()
    }
  }

  private final class Slot(val sink: ByteSink.Growing, var depth: Int) {
    def this(sink: ByteSink.Growing) = this(sink, 0)
  }
}
