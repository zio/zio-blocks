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

object SpscRingBufferSpec extends ZIOSpecDefault {

  def spec = suite("SpscRingBuffer")(
    suite("constructor")(
      test("capacity 0 throws") {
        assertTrue(throws(new SpscRingBuffer[String](0)))
      },
      test("capacity 3 (non-power-of-2) throws") {
        assertTrue(throws(new SpscRingBuffer[String](3)))
      },
      test("negative capacity throws") {
        assertTrue(throws(new SpscRingBuffer[String](-1)))
      },
      test("capacity 1 succeeds") {
        val rb = new SpscRingBuffer[String](1)
        assertTrue(rb.capacity == 1)
      },
      test("capacity 2 succeeds") {
        val rb = new SpscRingBuffer[String](2)
        assertTrue(rb.capacity == 2)
      },
      test("capacity 1024 succeeds") {
        val rb = new SpscRingBuffer[String](1024)
        assertTrue(rb.capacity == 1024)
      }
    ),
    suite("single-element offer/take")(
      test("offer then take returns the same element") {
        val rb      = new SpscRingBuffer[String](4)
        val offered = rb.offer("hello")
        val taken   = rb.take()
        assertTrue(offered, taken == "hello")
      },
      test("offer returns true on non-full buffer") {
        val rb = new SpscRingBuffer[String](4)
        assertTrue(rb.offer("a"))
      },
      test("take returns null on empty buffer") {
        val rb = new SpscRingBuffer[String](4)
        assertTrue(rb.take() == null)
      }
    ),
    suite("null rejection")(
      test("offer(null) throws NullPointerException") {
        val rb = new SpscRingBuffer[String](4)
        assertTrue(throwsNPE(rb.offer(null)))
      }
    ),
    suite("FIFO ordering")(
      test("elements are taken in offer order") {
        val rb    = new SpscRingBuffer[String](8)
        val items = (0 until 8).map(i => s"item-$i")
        items.foreach(rb.offer)
        val polled = (0 until 8).map(_ => rb.take())
        assertTrue(polled == items)
      },
      test("partial fill and drain preserves order") {
        val rb    = new SpscRingBuffer[String](16)
        val items = (0 until 5).map(i => s"elem-$i")
        items.foreach(rb.offer)
        val polled = (0 until 5).map(_ => rb.take())
        assertTrue(polled == items)
      }
    ),
    suite("full buffer")(
      test("offer returns false when buffer is full") {
        val rb = new SpscRingBuffer[String](4)
        (0 until 4).foreach(i => rb.offer(s"v$i"))
        assertTrue(!rb.offer("overflow"))
      },
      test("no element is lost when offer fails on full buffer") {
        val rb = new SpscRingBuffer[String](2)
        rb.offer("a")
        rb.offer("b")
        rb.offer("c") // should fail
        assertTrue(rb.take() == "a", rb.take() == "b", rb.take() == null)
      }
    ),
    suite("empty buffer")(
      test("take returns null on fresh buffer") {
        val rb = new SpscRingBuffer[String](4)
        assertTrue(rb.take() == null)
      },
      test("take returns null after draining all elements") {
        val rb = new SpscRingBuffer[String](4)
        rb.offer("x")
        rb.take()
        assertTrue(rb.take() == null)
      }
    ),
    suite("wrap-around")(
      test("fill and drain multiple cycles") {
        val rb         = new SpscRingBuffer[String](4)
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
        val rb = new SpscRingBuffer[String](4)
        // Fill 3, drain 3, repeat — forces wrap-around at different offsets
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
        val rb = new SpscRingBuffer[String](4)
        assertTrue(rb.size == 0, rb.isEmpty, !rb.isFull)
      },
      test("after one offer: size=1, isEmpty=false, isFull=false") {
        val rb = new SpscRingBuffer[String](4)
        rb.offer("a")
        assertTrue(rb.size == 1, !rb.isEmpty, !rb.isFull)
      },
      test("full buffer: size=capacity, isEmpty=false, isFull=true") {
        val rb = new SpscRingBuffer[String](4)
        (0 until 4).foreach(i => rb.offer(s"v$i"))
        assertTrue(rb.size == 4, !rb.isEmpty, rb.isFull)
      },
      test("after drain: size=0, isEmpty=true, isFull=false") {
        val rb = new SpscRingBuffer[String](4)
        (0 until 4).foreach(i => rb.offer(s"v$i"))
        (0 until 4).foreach(_ => rb.take())
        assertTrue(rb.size == 0, rb.isEmpty, !rb.isFull)
      },
      test("size tracks each offer and take") {
        val rb = new SpscRingBuffer[String](8)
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
        val rb       = new SpscRingBuffer[String](1)
        val offered  = rb.offer("only")
        val full     = rb.isFull
        val rejected = !rb.offer("overflow")
        val v        = rb.take()
        val empty    = rb.isEmpty
        assertTrue(offered, full, rejected, v == "only", empty)
      },
      test("repeated offer/take cycles with capacity 1") {
        val rb         = new SpscRingBuffer[String](1)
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
      test("SpscRingBuffer.apply creates a buffer") {
        val rb = SpscRingBuffer[String](8)
        assertTrue(rb.capacity == 8, rb.isEmpty)
      }
    ),
    suite("drain")(
      test("drain from empty returns 0") {
        val rb = new SpscRingBuffer[String](4)
        val n  = rb.drain(_ => (), 10)
        assertTrue(n == 0)
      },
      test("drain returns correct elements in FIFO order") {
        val rb = new SpscRingBuffer[String](8)
        rb.offer("a")
        rb.offer("b")
        rb.offer("c")
        val result = scala.collection.mutable.ArrayBuffer.empty[String]
        val n      = rb.drain(e => result += e, 10)
        assertTrue(n == 3, result.toVector == Vector("a", "b", "c"))
      },
      test("drain negative limit throws") {
        val rb = new SpscRingBuffer[String](4)
        assertTrue(throws(rb.drain(_ => (), -1)))
      },
      test("drain with limit=0 returns 0 without consuming") {
        val rb = new SpscRingBuffer[String](4)
        rb.offer("a")
        val n = rb.drain(_ => (), 0)
        assertTrue(n == 0, rb.size == 1)
      },
      test("drain with null consumer throws without removing any element") {
        val rb = new SpscRingBuffer[String](4)
        rb.offer("a")
        val limitRejected  = throwsNPE(rb.drain(null, 10))
        val sizeAfterLimit = rb.size
        val zeroRejected   = throwsNPE(rb.drain(null, 0))
        val sizeAfterZero  = rb.size
        val taken          = rb.take()
        assertTrue(limitRejected, zeroRejected, sizeAfterLimit == 1, sizeAfterZero == 1, taken == "a")
      },
      test("drain callback throwing leaves later elements in FIFO order") {
        val rb = new SpscRingBuffer[String](4)
        List("a", "b", "c").foreach(rb.offer)
        val boom              = new RuntimeException("boom")
        var caught: Throwable = null
        val seen              = scala.collection.mutable.ArrayBuffer.empty[String]
        try
          rb.drain(
            e => {
              if (e == "b") throw boom
              seen += e
            },
            10
          )
        catch { case t: Throwable => caught = t }
        val sizeAfter = rb.size
        val rest      = scala.collection.mutable.ArrayBuffer.empty[String]
        val n         = rb.drain(e => { rest += e; () }, 10)
        assertTrue(
          caught eq boom,
          seen.toVector == Vector("a"),
          sizeAfter == 1,
          n == 1,
          rest.toVector == Vector("c"),
          rb.isEmpty
        )
      }
    ),
    suite("fill")(
      test("fill fills up to limit") {
        val rb                     = new SpscRingBuffer[String](8)
        var counter                = 0
        val supplier: () => String = () => { val v = s"v$counter"; counter += 1; v }
        val n                      = rb.fill(supplier, 3)
        assertTrue(n == 3, rb.size == 3, rb.take() == "v0", rb.take() == "v1", rb.take() == "v2")
      },
      test("fill stops when buffer is full") {
        val rb                     = new SpscRingBuffer[String](4)
        var counter                = 0
        val supplier: () => String = () => { val v = s"v$counter"; counter += 1; v }
        val n                      = rb.fill(supplier, 100)
        assertTrue(n == 4, rb.isFull)
      },
      test("fill negative limit throws") {
        val rb = new SpscRingBuffer[String](4)
        assertTrue(throws(rb.fill(() => "x", -1)))
      },
      test("fill with limit=0 returns 0 without inserting") {
        val rb = new SpscRingBuffer[String](4)
        val n  = rb.fill(() => "x", 0)
        assertTrue(n == 0, rb.isEmpty)
      },
      test("fill rejects null from supplier") {
        val rb = new SpscRingBuffer[String](4)
        assertTrue(throwsNPE(rb.fill(() => null, 1)))
      },
      test("fill with null supplier throws without appending any element") {
        val rb           = new SpscRingBuffer[String](4)
        val oneRejected  = throwsNPE(rb.fill(null, 1))
        val zeroRejected = throwsNPE(rb.fill(null, 0))
        assertTrue(oneRejected, zeroRejected, rb.isEmpty, rb.size == 0)
      },
      test("fill after supplier throws keeps the appended elements and stays usable") {
        val rb                     = new SpscRingBuffer[String](4)
        val boom                   = new RuntimeException("supplier boom")
        var calls                  = 0
        val supplier: () => String = () => {
          calls += 1
          if (calls == 3) throw boom else s"v$calls"
        }
        var caught: Throwable = null
        try rb.fill(supplier, 5)
        catch { case t: Throwable => caught = t }
        val sizeAfter = rb.size
        val appended  = List(rb.take(), rb.take())
        val offered   = rb.offer("after")
        val taken     = rb.take()
        assertTrue(
          caught eq boom,
          calls == 3,
          sizeAfter == 2,
          appended == List("v1", "v2"),
          offered,
          taken == "after",
          rb.isEmpty
        )
      },
      test("fill does not call the supplier once the buffer is full") {
        val rb                     = new SpscRingBuffer[String](4)
        var calls                  = 0
        val supplier: () => String = () => { calls += 1; s"v$calls" }
        val filled                 = rb.fill(supplier, 100)
        val callsAtFull            = calls
        val secondFill             = rb.fill(supplier, 1)
        assertTrue(filled == 4, callsAtFull == 4, secondFill == 0, calls == 4, rb.isFull)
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
