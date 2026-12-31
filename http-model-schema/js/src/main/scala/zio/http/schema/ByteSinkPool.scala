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
 * backing array. JavaScript is single-threaded, so a plain field suffices. A
 * nested borrow gets a fresh, unpooled sink instead of corrupting the in-flight
 * one. A sink whose retained capacity exceeds 128 KiB is dropped on release so
 * an occasional large encode does not pin a large buffer.
 */
private[schema] final class ByteSinkPool(initialCapacity: Int) {
  private var cached: ByteSink.Growing = null
  private var depth: Int               = 0

  def borrow(): ByteSink.Growing =
    if (depth != 0) ByteSink.growing(initialCapacity)
    else {
      var sink = cached
      if (sink eq null) {
        sink = ByteSink.growing(initialCapacity)
        cached = sink
      }
      depth = 1
      sink.reset()
      sink
    }

  def release(sink: ByteSink.Growing): Unit =
    if (sink eq cached) {
      sink.reset()
      depth = 0
      if (sink.limit > 128 * 1024) cached = null
    }
}
