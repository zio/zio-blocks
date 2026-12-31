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

package zio.blocks.mux

import zio._
import zio.test._

object MuxRobustnessSpec extends ZIOSpecDefault {

  private def openStream[Id](mux: Mux[Id, String, String], id: Id): MuxStream[Id, String, String] =
    mux.open(id) match {
      case stream: MuxStream[?, ?, ?] =>
        stream.asInstanceOf[MuxStream[Id, String, String]]
      case error: MuxError =>
        throw new RuntimeException(s"Failed to open stream: $error")
    }

  private def isStreamClosed(result: Any): Boolean =
    result match {
      case MuxError.StreamClosed(_) => true
      case _                        => false
    }

  def spec: Spec[Any, Any] = suite("Mux robustness")(
    terminalReasonSuite,
    lifecycleRegistrySuite,
    flowControlSuite,
    streamIdSuite
  )

  private val terminalReasonSuite = suite("terminal reason stability")(
    test("close after cancel preserves the cancel reason on every platform") {
      val mux    = Mux[Int, String, String](4)
      val stream = openStream(mux, 1)
      val reason = MuxError.Cancelled(1, "abort")
      mux.cancel(1, reason)
      stream.close()
      val result = stream.receive()
      assertTrue(
        result == reason,
        result.asInstanceOf[AnyRef] eq reason.asInstanceOf[AnyRef]
      )
    },
    test("close after closeAll preserves the closeAll reason on every platform") {
      val mux    = Mux[Int, String, String](4)
      val stream = openStream(mux, 1)
      val reason = MuxError.Cancelled(1, "shutdown")
      mux.closeAll(reason)
      stream.close()
      val result = stream.receive()
      assertTrue(
        result == reason,
        result.asInstanceOf[AnyRef] eq reason.asInstanceOf[AnyRef]
      )
    },
    test("repeated close keeps the first terminal error instance") {
      val mux    = Mux[Int, String, String](4)
      val stream = openStream(mux, 1)
      stream.close()
      val first = stream.receive()
      stream.close()
      val second = stream.receive()
      assertTrue(
        first == MuxError.StreamClosed(1),
        second == MuxError.StreamClosed(1),
        first.asInstanceOf[AnyRef] eq second.asInstanceOf[AnyRef]
      )
    }
  )

  private val lifecycleRegistrySuite = suite("lifecycle registry and capacity")(
    test("graceful close from either half-closed state releases capacity") {
      val mux = Mux[Int, String, String](2)
      val s1  = openStream(mux, 1)
      val s2  = openStream(mux, 2)
      s1.halfClose()
      s1.signalRemoteClose()
      val afterLocalFirst = (mux.get(1).isEmpty, mux.activeCount)
      val s3              = mux.open(3)
      s2.signalRemoteClose()
      s2.halfClose()
      val afterRemoteFirst = (mux.get(2).isEmpty, mux.activeCount)
      val s4               = mux.open(4)
      assertTrue(
        afterLocalFirst == ((true, 1)),
        s3.isInstanceOf[MuxStream[?, ?, ?]],
        afterRemoteFirst == ((true, 1)),
        s4.isInstanceOf[MuxStream[?, ?, ?]],
        mux.activeCount == 2
      )
    },
    test("graceful close drains both buffered queues before reporting StreamClosed") {
      val mux    = Mux[Int, String, String](4)
      val stream = openStream(mux, 1)
      stream.offerInbound("in-1")
      stream.offerInbound("in-2")
      stream.send("out-1")
      stream.send("out-2")
      stream.halfClose()
      stream.signalRemoteClose()
      val in1  = stream.receive()
      val in2  = stream.receive()
      val in3  = stream.receive()
      val out1 = stream.takeOutbound()
      val out2 = stream.takeOutbound()
      val out3 = stream.takeOutbound()
      assertTrue(
        in1 == "in-1",
        in2 == "in-2",
        in3 == MuxError.StreamClosed(1),
        out1 == "out-1",
        out2 == "out-2",
        out3 == MuxError.StreamClosed(1)
      )
    },
    test("reopening an ID after graceful close starts with empty queues") {
      val mux   = Mux[Int, String, String](4)
      val first = openStream(mux, 1)
      first.offerInbound("old-in")
      first.send("old-out")
      first.halfClose()
      first.signalRemoteClose()
      val reopened = openStream(mux, 1)
      assertTrue(
        reopened ne first,
        reopened.receive() == MuxEmpty,
        reopened.takeOutbound() == MuxEmpty,
        first.receive() == "old-in",
        first.takeOutbound() == "old-out",
        mux.activeCount == 1
      )
    },
    test("half-close gates only the local outbound direction") {
      val mux    = Mux[Int, String, String](4)
      val stream = openStream(mux, 1)
      stream.send("before-close")
      stream.halfClose()
      val sendResult  = stream.send("after-close")
      val offerResult = stream.offerInbound("still-open")
      val outbound    = stream.takeOutbound()
      val inbound     = stream.receive()
      assertTrue(
        isStreamClosed(sendResult),
        offerResult == (),
        outbound == "before-close",
        inbound == "still-open",
        stream.isHalfClosed,
        !stream.isClosed
      )
    },
    test("remote close gates only the inbound direction") {
      val mux    = Mux[Int, String, String](4)
      val stream = openStream(mux, 1)
      stream.offerInbound("before-close")
      stream.signalRemoteClose()
      val offerResult = stream.offerInbound("after-close")
      val sendResult  = stream.send("still-open")
      val inbound     = stream.receive()
      val outbound    = stream.takeOutbound()
      assertTrue(
        isStreamClosed(offerResult),
        sendResult == (),
        inbound == "before-close",
        outbound == "still-open",
        stream.isHalfClosed,
        !stream.isClosed
      )
    },
    test("closeAll drains buffered inbound messages before the terminal reason") {
      val mux    = Mux[Int, String, String](4)
      val stream = openStream(mux, 1)
      val reason = MuxError.Cancelled(1, "shutdown")
      stream.offerInbound("last")
      mux.closeAll(reason)
      val first  = stream.receive()
      val second = stream.receive()
      assertTrue(
        first == "last",
        second == reason,
        second.asInstanceOf[AnyRef] eq reason.asInstanceOf[AnyRef],
        mux.activeCount == 0
      )
    },
    test("rapid open/cancel cycles keep registry and active count consistent") {
      val mux        = Mux[Int, String, String](2, 4)
      var iterations = 0
      var ok         = true
      while (iterations < 1000 && ok) {
        val id = iterations % 2
        mux.open(id) match {
          case stream: MuxStream[?, ?, ?] =>
            if (mux.activeCount != 1 || mux.get(id).isEmpty) ok = false
            mux.cancel(id, MuxError.Cancelled(id, "cycle"))
            if (mux.get(id).isDefined || mux.activeCount != 0) ok = false
            if (stream.receive() != MuxError.Cancelled(id, "cycle")) ok = false
          case _: MuxError => ok = false
        }
        iterations += 1
      }
      assertTrue(ok, iterations == 1000, mux.activeCount == 0)
    }
  )

  private val flowControlSuite = suite("per-stream flow control")(
    test("interleaved inbound and outbound queues preserve capacity and ordering") {
      val mux = Mux[Int, String, String](2, 4)
      val s1  = openStream(mux, 1)
      val s2  = openStream(mux, 2)
      (0 until 4).foreach(i => s1.offerInbound(s"s1-in-$i"))
      (0 until 4).foreach(i => s2.offerInbound(s"s2-in-$i"))
      (0 until 4).foreach(i => s1.send(s"s1-out-$i"))
      (0 until 4).foreach(i => s2.send(s"s2-out-$i"))
      val s1InFull  = s1.offerInbound("overflow")
      val s2InFull  = s2.offerInbound("overflow")
      val s1OutFull = s1.send("overflow")
      val s2OutFull = s2.send("overflow")
      val s1In0     = s1.receive()
      val refill1   = s1.offerInbound("s1-in-4")
      val s2In0     = s2.receive()
      val refill2   = s2.offerInbound("s2-in-4")
      val s1InRest  = (1 to 4).map(_ => s1.receive())
      val s2InRest  = (1 to 4).map(_ => s2.receive())
      val s1Out     = (0 until 4).map(_ => s1.takeOutbound())
      val s2Out     = (0 until 4).map(_ => s2.takeOutbound())
      assertTrue(
        s1InFull == MuxError.QueueFull(4),
        s2InFull == MuxError.QueueFull(4),
        s1OutFull == MuxError.QueueFull(4),
        s2OutFull == MuxError.QueueFull(4),
        s1In0 == "s1-in-0",
        refill1 == (),
        s2In0 == "s2-in-0",
        refill2 == (),
        (s1InRest :+ s1.receive()) == ((1 to 4).map(i => s"s1-in-$i") :+ MuxEmpty),
        (s2InRest :+ s2.receive()) == ((1 to 4).map(i => s"s2-in-$i") :+ MuxEmpty),
        s1Out == (0 until 4).map(i => s"s1-out-$i"),
        s2Out == (0 until 4).map(i => s"s2-out-$i"),
        s1.takeOutbound() == MuxEmpty,
        s2.takeOutbound() == MuxEmpty
      )
    }
  )

  private val streamIdSuite = suite("stream ID validation and reuse")(
    test("null stream ID is rejected as a typed ProtocolError") {
      val mux    = Mux[String, String, String](4)
      val result = mux.open(null)
      assertTrue(
        result == MuxError.ProtocolError("null stream id"),
        mux.activeCount == 0
      )
    },
    test("get and cancel treat a null stream ID as absent and harmless") {
      val mux    = Mux[String, String, String](4)
      val got    = mux.get(null)
      val cancel = mux.cancel(null, MuxError.Cancelled(null, "ignored"))
      val open   = mux.open("ok")
      assertTrue(
        got.isEmpty,
        cancel == (),
        mux.activeCount == 1,
        open.isInstanceOf[MuxStream[?, ?, ?]]
      )
    },
    test("closed mux reports MuxClosed before validating a null stream ID") {
      val mux = Mux[String, String, String](4)
      mux.closeAll(MuxError.MuxClosed)
      assertTrue(mux.open(null) == MuxError.MuxClosed)
    },
    test("negative, zero, and extreme IDs remain distinct registry keys") {
      val mux = Mux[Long, String, String](8)
      val ids = List(Long.MinValue, -1L, 0L, 1L, Long.MaxValue)
      ids.foreach(id => openStream(mux, id))
      val reopened   = mux.open(1L)
      val allPresent = ids.forall(id => mux.get(id).isDefined)
      mux.cancel(Long.MinValue, MuxError.Cancelled(Long.MinValue, "done"))
      val stillPresent = ids.filterNot(_ == Long.MinValue).forall(id => mux.get(id).isDefined)
      assertTrue(
        reopened == MuxError.ProtocolError("Stream 1 already exists"),
        allPresent,
        mux.activeCount == 4,
        stillPresent,
        mux.get(Long.MinValue).isEmpty
      )
    }
  )
}
