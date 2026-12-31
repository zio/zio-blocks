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

object MpscRingBufferSpec extends ZIOSpecDefault {

  def spec = suite("MpscRingBuffer")(
    suite("constructor")(
      test("capacity 0 throws") {
        assertTrue(throws(new MpscRingBuffer[String](0)))
      },
      test("capacity 3 (non-power-of-2) throws") {
        assertTrue(throws(new MpscRingBuffer[String](3)))
      },
      test("negative capacity throws") {
        assertTrue(throws(new MpscRingBuffer[String](-1)))
      },
      test("capacity 1 succeeds") {
        val rb = new MpscRingBuffer[String](1)
        assertTrue(rb.capacity == 1)
      },
      test("capacity 2 succeeds") {
        val rb = new MpscRingBuffer[String](2)
        assertTrue(rb.capacity == 2)
      },
      test("capacity 1024 succeeds") {
        val rb = new MpscRingBuffer[String](1024)
        assertTrue(rb.capacity == 1024)
      }
    ),
    suite("single-element offer/take")(
      test("offer then take returns the same element") {
        val rb      = new MpscRingBuffer[String](4)
        val offered = rb.offer("hello")
        val taken   = rb.take()
        assertTrue(offered, taken == "hello")
      },
      test("offer returns true on non-full buffer") {
        val rb = new MpscRingBuffer[String](4)
        assertTrue(rb.offer("a"))
      },
      test("take returns null on empty buffer") {
        val rb = new MpscRingBuffer[String](4)
        assertTrue(rb.take() == null)
      }
    ),
    suite("null rejection")(
      test("offer(null) throws NullPointerException") {
        val rb = new MpscRingBuffer[String](4)
        assertTrue(throwsNPE(rb.offer(null)))
      }
    ),
    suite("FIFO ordering")(
      test("elements are taken in offer order") {
        val rb    = new MpscRingBuffer[String](8)
        val items = (0 until 8).map(i => s"item-$i")
        items.foreach(rb.offer)
        val polled = (0 until 8).map(_ => rb.take())
        assertTrue(polled == items)
      },
      test("partial fill and drain preserves order") {
        val rb    = new MpscRingBuffer[String](16)
        val items = (0 until 5).map(i => s"elem-$i")
        items.foreach(rb.offer)
        val polled = (0 until 5).map(_ => rb.take())
        assertTrue(polled == items)
      }
    ),
    suite("full buffer")(
      test("offer returns false when buffer is full") {
        val rb = new MpscRingBuffer[String](4)
        (0 until 4).foreach(i => rb.offer(s"v$i"))
        assertTrue(!rb.offer("overflow"))
      },
      test("no element is lost when offer fails on full buffer") {
        val rb = new MpscRingBuffer[String](2)
        rb.offer("a")
        rb.offer("b")
        rb.offer("c") // should fail
        assertTrue(rb.take() == "a", rb.take() == "b", rb.take() == null)
      }
    ),
    suite("empty buffer")(
      test("take returns null on fresh buffer") {
        val rb = new MpscRingBuffer[String](4)
        assertTrue(rb.take() == null)
      },
      test("take returns null after draining all elements") {
        val rb = new MpscRingBuffer[String](4)
        rb.offer("x")
        rb.take()
        assertTrue(rb.take() == null)
      }
    ),
    suite("wrap-around")(
      test("fill and drain multiple cycles") {
        val rb         = new MpscRingBuffer[String](4)
        var allCorrect = true
        (0 until 10).foreach { cycle =>
          val items = (0 until 4).map(i => s"cycle$cycle-item$i")
          items.foreach(rb.offer)
          val polled = (0 until 4).map(_ => rb.take())
          if (polled != items) allCorrect = false
        }
        assertTrue(allCorrect)
      },
      test("partial fill and drain across wrap boundary") {
        val rb         = new MpscRingBuffer[String](4)
        var allCorrect = true
        (0 until 20).foreach { cycle =>
          val items = (0 until 3).map(i => s"c$cycle-$i")
          items.foreach(rb.offer)
          val polled = (0 until 3).map(_ => rb.take())
          if (polled != items) allCorrect = false
        }
        assertTrue(allCorrect)
      }
    ),
    suite("size, isEmpty, isFull")(
      test("fresh buffer: size=0, isEmpty=true, isFull=false") {
        val rb = new MpscRingBuffer[String](4)
        assertTrue(rb.size == 0, rb.isEmpty, !rb.isFull)
      },
      test("after one offer: size=1, isEmpty=false, isFull=false") {
        val rb = new MpscRingBuffer[String](4)
        rb.offer("a")
        assertTrue(rb.size == 1, !rb.isEmpty, !rb.isFull)
      },
      test("full buffer: size=capacity, isEmpty=false, isFull=true") {
        val rb = new MpscRingBuffer[String](4)
        (0 until 4).foreach(i => rb.offer(s"v$i"))
        assertTrue(rb.size == 4, !rb.isEmpty, rb.isFull)
      },
      test("after drain: size=0, isEmpty=true, isFull=false") {
        val rb = new MpscRingBuffer[String](4)
        (0 until 4).foreach(i => rb.offer(s"v$i"))
        (0 until 4).foreach(_ => rb.take())
        assertTrue(rb.size == 0, rb.isEmpty, !rb.isFull)
      },
      test("size tracks each offer and take") {
        val rb = new MpscRingBuffer[String](8)
        rb.offer("a")
        rb.offer("b")
        rb.offer("c")
        val s1 = rb.size
        rb.take()
        val s2 = rb.size
        rb.take()
        val s3 = rb.size
        assertTrue(s1 == 3, s2 == 2, s3 == 1)
      }
    ),
    suite("capacity=1 edge case")(
      test("offer and take with capacity 1") {
        val rb       = new MpscRingBuffer[String](1)
        val offered  = rb.offer("only")
        val full     = rb.isFull
        val rejected = !rb.offer("overflow")
        val v        = rb.take()
        val empty    = rb.isEmpty
        assertTrue(offered, full, rejected, v == "only", empty)
      },
      test("repeated offer/take cycles with capacity 1") {
        val rb         = new MpscRingBuffer[String](1)
        var allCorrect = true
        (0 until 100).foreach { i =>
          val item = s"item-$i"
          if (!rb.offer(item)) allCorrect = false
          val polled = rb.take()
          if (polled != item) allCorrect = false
        }
        assertTrue(allCorrect)
      }
    ),
    suite("companion object")(
      test("MpscRingBuffer.apply creates a buffer") {
        val rb = MpscRingBuffer[String](8)
        assertTrue(rb.capacity == 8, rb.isEmpty)
      }
    ),
    suite("drain")(
      test("drain from empty returns 0") {
        val rb = new MpscRingBuffer[String](4)
        val n  = rb.drain(_ => (), 10)
        assertTrue(n == 0)
      },
      test("drain returns correct elements in FIFO order") {
        val rb = new MpscRingBuffer[String](8)
        rb.offer("a")
        rb.offer("b")
        rb.offer("c")
        val result = scala.collection.mutable.ArrayBuffer.empty[String]
        val n      = rb.drain(e => result += e, 10)
        assertTrue(n == 3, result.toVector == Vector("a", "b", "c"))
      },
      test("drain negative limit throws") {
        val rb = new MpscRingBuffer[String](4)
        assertTrue(throws(rb.drain(_ => (), -1)))
      },
      test("drain with limit=0 returns 0 without consuming") {
        val rb = new MpscRingBuffer[String](4)
        rb.offer("a")
        val n = rb.drain(_ => (), 0)
        assertTrue(n == 0, rb.size == 1)
      },
      test("drain with null consumer throws without removing any element") {
        val rb = new MpscRingBuffer[String](4)
        rb.offer("a")
        val limitRejected  = throwsNPE(rb.drain(null, 10))
        val sizeAfterLimit = rb.size
        val zeroRejected   = throwsNPE(rb.drain(null, 0))
        val sizeAfterZero  = rb.size
        val taken          = rb.take()
        assertTrue(limitRejected, zeroRejected, sizeAfterLimit == 1, sizeAfterZero == 1, taken == "a")
      },
      test("drain stops at the limit and advances the consumer index exactly") {
        val rb = new MpscRingBuffer[String](8)
        List("a", "b", "c", "d").foreach(rb.offer)
        val first   = scala.collection.mutable.ArrayBuffer.empty[String]
        val n1      = rb.drain(e => { first += e; () }, 2)
        val midSize = rb.size
        val second  = scala.collection.mutable.ArrayBuffer.empty[String]
        val n2      = rb.drain(e => { second += e; () }, 10)
        assertTrue(
          n1 == 2,
          first.toVector == Vector("a", "b"),
          midSize == 2,
          n2 == 2,
          second.toVector == Vector("c", "d"),
          rb.isEmpty
        )
      },
      test("drain publishes the consumer index when the consumer throws") {
        val rb = new MpscRingBuffer[String](8)
        List("a", "b", "c").foreach(rb.offer)
        val boom              = new RuntimeException("boom")
        val seen              = scala.collection.mutable.ArrayBuffer.empty[String]
        var caught: Throwable = null
        try {
          rb.drain(
            e => {
              if (e == "b") throw boom
              seen += e
              ()
            },
            10
          )
          ()
        } catch {
          case t: Throwable => caught = t
        }
        // Discriminating instant: the failing element's slot is already freed and
        // the consumer index published before the callback, so exactly the two
        // consumed slots are gone even though the exception propagated.
        val sizeImmediatelyAfterThrow = rb.size
        val rest                      = scala.collection.mutable.ArrayBuffer.empty[String]
        val n                         = rb.drain(e => { rest += e; () }, 10)
        val resumed                   = rb.offer("d") && rb.offer("e")
        val tail                      = scala.collection.mutable.ArrayBuffer.empty[String]
        val m                         = rb.drain(e => { tail += e; () }, 10)
        assertTrue(
          caught eq boom,
          seen.toVector == Vector("a"),
          sizeImmediatelyAfterThrow == 1,
          n == 1,
          rest.toVector == Vector("c"),
          resumed,
          m == 2,
          tail.toVector == Vector("d", "e"),
          rb.isEmpty
        )
      },
      test("drain callback offering to the same full capacity-1 queue succeeds") {
        val rb       = new MpscRingBuffer[String](1)
        val offeredA = rb.offer("a")
        val wasFull  = rb.isFull
        var offered  = false
        val seen     = scala.collection.mutable.ArrayBuffer.empty[String]
        // Single deterministic offer inside the callback: with per-element
        // publication the just-freed slot is visible, so this succeeds. With
        // batched publication the index is still stale mid-drain and this
        // returns false. No retry loop, so the test cannot hang.
        val n = rb.drain(
          e => {
            seen += e
            if (e == "a") offered = rb.offer("b")
            ()
          },
          1
        )
        val sizeAfter = rb.size
        val tail      = rb.take()
        assertTrue(
          offeredA,
          wasFull,
          offered,
          n == 1,
          seen.toVector == Vector("a"),
          sizeAfter == 1,
          tail == "b",
          rb.isEmpty
        )
      },
      test("drain across wrap boundary with refill preserves FIFO and honors limit") {
        val rb = new MpscRingBuffer[String](4)
        List("a", "b", "c", "d").foreach(rb.offer)
        val wasFull  = rb.isFull
        val first    = scala.collection.mutable.ArrayBuffer.empty[String]
        val n1       = rb.drain(e => { first += e; () }, 2)
        val midSize  = rb.size
        val refilled = rb.offer("e") && rb.offer("f")
        val second   = scala.collection.mutable.ArrayBuffer.empty[String]
        val n2       = rb.drain(e => { second += e; () }, 10)
        assertTrue(
          wasFull,
          n1 == 2,
          first.toVector == Vector("a", "b"),
          midSize == 2,
          refilled,
          n2 == 4,
          second.toVector == Vector("c", "d", "e", "f"),
          rb.isEmpty
        )
      }
    )
  )

  private def throws(thunk: => Any): Boolean =
    try {
      thunk
      false
    } catch {
      case _: IllegalArgumentException => true
      case _: Throwable                => false
    }

  private def throwsNPE(thunk: => Any): Boolean =
    try {
      thunk
      false
    } catch {
      case _: NullPointerException => true
      case _: Throwable            => false
    }
}
