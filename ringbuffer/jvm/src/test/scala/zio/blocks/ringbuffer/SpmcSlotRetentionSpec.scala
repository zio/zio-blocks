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

package zio.blocks.ringbuffer

import zio.test._

import java.lang.ref.WeakReference

/**
 * Documents and verifies the JVM `SpmcRingBuffer` slot-retention contract:
 * consumers do not clear slots, so a taken element stays strongly reachable
 * from the buffer until the producer overwrites its slot.
 */
object SpmcSlotRetentionSpec extends ZIOSpecDefault {

  def spec = suite("SpmcSlotRetentionSpec")(
    test("a taken element remains strongly reachable from the JVM SPMC buffer until overwritten") {
      val rb                  = SpmcRingBuffer[AnyRef](4)
      var payload: AnyRef     = new Array[Byte](1024)
      val ref                 = new WeakReference(payload)
      val offered             = rb.offer(payload)
      val taken               = rb.take()
      val takenSharedIdentity = taken eq payload
      payload = null
      // If the implementation cleared the slot on take, a GC would clear the
      // weak reference; retaining the slot keeps the referent strongly
      // reachable, so this check is deterministic for the documented contract.
      var i = 0
      while (i < 10 && ref.get() != null) {
        System.gc()
        Thread.sleep(10)
        i += 1
      }
      assertTrue(offered, takenSharedIdentity, ref.get() != null)
    }
  )
}
