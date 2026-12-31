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

import zio._
import zio.test._

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}

/**
 * Under contention `size` must stay within `[0, capacity]` (JCTools
 * `IndexedQueueSizeUtil` sanitizes the snapshot the same way). The observer
 * only asserts the invariant, so a correct implementation passes
 * deterministically regardless of scheduling.
 */
object SizeBoundsConcurrencySpec extends ZIOSpecDefault {

  private val total    = 100_000
  private val capacity = 4

  def spec = suite("SizeBoundsConcurrencySpec")(
    test("SpscRingBuffer size stays within [0, capacity] under concurrent offer/take") {
      val rb = new SpscRingBuffer[java.lang.Integer](capacity)
      checkSizeBounds("SpscRingBuffer", capacity, producers = 1, consumers = 1)(
        i => rb.offer(java.lang.Integer.valueOf(i)),
        () => rb.take(),
        () => rb.size
      )
    } @@ TestAspect.timeout(30.seconds),
    test("MpscRingBuffer size stays within [0, capacity] under concurrent offer/take") {
      val rb = new MpscRingBuffer[java.lang.Integer](capacity)
      checkSizeBounds("MpscRingBuffer", capacity, producers = 2, consumers = 1)(
        i => rb.offer(java.lang.Integer.valueOf(i)),
        () => rb.take(),
        () => rb.size
      )
    } @@ TestAspect.timeout(30.seconds),
    test("SpmcRingBuffer size stays within [0, capacity] under concurrent offer/take") {
      val rb = new SpmcRingBuffer[java.lang.Integer](capacity)
      checkSizeBounds("SpmcRingBuffer", capacity, producers = 1, consumers = 2)(
        i => rb.offer(java.lang.Integer.valueOf(i)),
        () => rb.take(),
        () => rb.size
      )
    } @@ TestAspect.timeout(30.seconds),
    test("MpmcRingBuffer size stays within [0, capacity] under concurrent offer/take") {
      val rb = new MpmcRingBuffer[java.lang.Integer](capacity)
      checkSizeBounds("MpmcRingBuffer", capacity, producers = 2, consumers = 2)(
        i => rb.offer(java.lang.Integer.valueOf(i)),
        () => rb.take(),
        () => rb.size
      )
    } @@ TestAspect.timeout(30.seconds),
    test("IntSpscRingBuffer size stays within [0, capacity] under concurrent offer/take") {
      val rb = IntSpscRingBuffer(capacity)
      checkSizeBounds("IntSpscRingBuffer", capacity, producers = 1, consumers = 1)(
        i => rb.offer(i),
        () => if (rb.peek()) java.lang.Integer.valueOf(rb.take()) else null,
        () => rb.size
      )
    } @@ TestAspect.timeout(30.seconds),
    test("LongSpscRingBuffer size stays within [0, capacity] under concurrent offer/take") {
      val rb = LongSpscRingBuffer(capacity)
      checkSizeBounds("LongSpscRingBuffer", capacity, producers = 1, consumers = 1)(
        i => rb.offer(i.toLong),
        () => if (rb.peek()) java.lang.Long.valueOf(rb.take()) else null,
        () => rb.size
      )
    } @@ TestAspect.timeout(30.seconds),
    test("FloatSpscRingBuffer size stays within [0, capacity] under concurrent offer/take") {
      val rb = FloatSpscRingBuffer(capacity)
      checkSizeBounds("FloatSpscRingBuffer", capacity, producers = 1, consumers = 1)(
        i => rb.offer(i.toFloat),
        () => if (rb.peek()) java.lang.Float.valueOf(rb.take()) else null,
        () => rb.size
      )
    } @@ TestAspect.timeout(30.seconds),
    test("DoubleSpscRingBuffer size stays within [0, capacity] under concurrent offer/take") {
      val rb = DoubleSpscRingBuffer(capacity)
      checkSizeBounds("DoubleSpscRingBuffer", capacity, producers = 1, consumers = 1)(
        i => rb.offer(i.toDouble),
        () => if (rb.peek()) java.lang.Double.valueOf(rb.take()) else null,
        () => rb.size
      )
    } @@ TestAspect.timeout(30.seconds)
  )

  private def checkSizeBounds(
    name: String,
    cap: Int,
    producers: Int,
    consumers: Int
  )(
    offer: Int => Boolean,
    take: () => AnyRef,
    size: () => Int
  ): TestResult = {
    val start          = new CountDownLatch(1)
    val observersDone  = new CountDownLatch(1)
    val consumersDone  = new CountDownLatch(consumers)
    val producersDone  = new CountDownLatch(producers)
    val consumed       = new AtomicLong(0L)
    val stopObserver   = new AtomicBoolean(false)
    val violation      = new AtomicReference[String](null)
    val itemsPerThread = total / producers

    val producerThreads = (0 until producers).map { p =>
      val startIndex = p * itemsPerThread
      val endIndex   = if (p == producers - 1) total else startIndex + itemsPerThread
      new Thread(
        () => {
          start.await()
          var i = startIndex
          while (i < endIndex) {
            if (offer(i)) i += 1
            else Thread.onSpinWait()
          }
          producersDone.countDown()
        },
        s"$name-producer-$p"
      )
    }
    val consumerThreads = (0 until consumers).map { c =>
      new Thread(
        () => {
          start.await()
          while (consumed.get() < total.toLong) {
            val v = take()
            if (v != null) consumed.incrementAndGet()
            else Thread.onSpinWait()
          }
          consumersDone.countDown()
        },
        s"$name-consumer-$c"
      )
    }
    val observer = new Thread(
      () => {
        start.await()
        while (!stopObserver.get()) {
          val s = size()
          if (s < 0 || s > cap) violation.compareAndSet(null, s"$name observed size $s for capacity $cap")
        }
        observersDone.countDown()
      },
      s"$name-observer"
    )

    observer.start()
    producerThreads.foreach(_.start())
    consumerThreads.foreach(_.start())
    start.countDown()
    producersDone.await()
    consumersDone.await()
    stopObserver.set(true)
    observersDone.await()
    assertTrue(violation.get() == null, consumed.get() == total.toLong)
  }
}
