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

/**
 * Documents and verifies the JVM `SpmcRingBuffer` slot-retention contract:
 * consumers do not clear slots, so a taken element stays strongly reachable
 * from the buffer until the producer overwrites its slot.
 */
object SpmcSlotRetentionSpec extends ZIOSpecDefault {

  def spec = suite("SpmcSlotRetentionSpec")(
    test("a taken element is retained in its slot until the producer overwrites it") {
      val rb      = SpmcRingBuffer[AnyRef](4)
      val payload = new Array[Byte](1024)
      val field   = rb.getClass.getDeclaredField("buffer")
      field.setAccessible(true)
      val slots   = field.get(rb).asInstanceOf[Array[AnyRef]]
      val offered = rb.offer(payload)
      val taken   = rb.take()
      // The JVM SPMC consumer deliberately leaves the slot intact, so the
      // taken payload remains strongly reachable from the backing array.
      val retainedAfterTake = slots.exists(_ eq payload)
      val filler            = new AnyRef
      var offeredAfter      = 0
      var i                 = 0
      while (i < 4) {
        if (rb.offer(filler)) offeredAfter += 1
        i += 1
      }
      // One full lap of offers wraps back to slot 0 and overwrites the stale
      // reference, releasing it.
      val retainedAfterOverwrite = slots.exists(_ eq payload)
      val overwritten            = slots.forall(_ eq filler)
      assertTrue(
        offered,
        taken eq payload,
        retainedAfterTake,
        offeredAfter == 4,
        rb.isFull,
        !retainedAfterOverwrite,
        overwritten
      )
    }
  )
}
