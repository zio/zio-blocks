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

package zio.blocks.telemetry

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-call-site counters and timestamps for the `*Every` and `*AtMost` log
 * methods.
 *
 * State is keyed by the full call-site identity. The macro passes the exact
 * `path:line:column` string key, so distinct call sites do not share a counter
 * or timestamp. The retained `Int` overloads are kept for binary compatibility:
 * they key by the full 32-bit `siteId` (distinct `Int` values do not collide)
 * and box the key for the map lookup.
 */
private[telemetry] object LogRateLimit {
  private val counters   = new ConcurrentHashMap[AnyRef, AtomicLong]()
  private val timestamps = new ConcurrentHashMap[AnyRef, AtomicLong]()

  def shouldLogEvery(siteKey: String, every: Int): Boolean =
    shouldLogEveryKey(siteKey, every)

  def shouldLogEvery(siteId: Int, every: Int): Boolean =
    shouldLogEveryKey(java.lang.Integer.valueOf(siteId), every)

  private def shouldLogEveryKey(siteKey: AnyRef, every: Int): Boolean = {
    if (every <= 0) return false
    counterFor(siteKey).incrementAndGet() % every == 0
  }

  def shouldLogAtMost(siteKey: String, intervalMillis: Long): Boolean =
    shouldLogAtMostKey(siteKey, intervalMillis)

  def shouldLogAtMost(siteId: Int, intervalMillis: Long): Boolean =
    shouldLogAtMostKey(java.lang.Integer.valueOf(siteId), intervalMillis)

  private def shouldLogAtMostKey(siteKey: AnyRef, intervalMillis: Long): Boolean = {
    val lastRef = timestampFor(siteKey)
    val now     = System.currentTimeMillis()
    var last    = lastRef.get()
    while (now - last >= intervalMillis) {
      if (lastRef.compareAndSet(last, now)) return true
      last = lastRef.get()
    }
    false
  }

  private def counterFor(siteKey: AnyRef): AtomicLong =
    stateFor(counters, siteKey)

  private def timestampFor(siteKey: AnyRef): AtomicLong =
    stateFor(timestamps, siteKey)

  private def stateFor(states: ConcurrentHashMap[AnyRef, AtomicLong], siteKey: AnyRef): AtomicLong = {
    val existing = states.get(siteKey)
    if (existing != null) existing
    else {
      val created  = new AtomicLong()
      val previous = states.putIfAbsent(siteKey, created)
      if (previous != null) previous else created
    }
  }
}
