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

import scala.collection.mutable

import zio.blocks.maybe.Maybe

private[mux] object PlatformMux {

  def create[Id, In, Out](capacity: Int, streamQueueCapacity: Int = Mux.DefaultStreamQueueCapacity): Mux[Id, In, Out] =
    new JsMux[Id, In, Out](capacity, streamQueueCapacity)

  private final class JsMux[Id, In, Out](capacity: Int, streamQueueCapacity: Int) extends Mux[Id, In, Out] {
    private val streams         = mutable.HashMap.empty[Id, JsMuxStream[Id, In, Out]]
    private var closed: Boolean = false

    /**
     * Single shared instance: the mux capacity never changes, so every
     * over-capacity `open` returns this same error. One eager allocation per
     * mux.
     */
    private val capacityExceededError: MuxError = MuxError.CapacityExceeded(capacity)
    private val nullIdError: MuxError           = MuxError.ProtocolError("null stream id")

    def open(id: Id): MuxStream[Id, In, Out] | MuxError = {
      if (closed) return MuxError.MuxClosed
      if (id == null) return nullIdError
      if (streams.contains(id)) return MuxError.ProtocolError(s"Stream $id already exists")
      if (streams.size >= capacity) return capacityExceededError
      val stream = new JsMuxStream[Id, In, Out](id, this, streamQueueCapacity)
      streams.put(id, stream)
      stream
    }

    def get(id: Id): Maybe[MuxStream[Id, In, Out]] =
      if (id == null) Maybe.absent
      else Maybe.fromOption(streams.get(id))

    def cancel(id: Id, reason: MuxError): Unit =
      if (id != null) {
        val stream = streams.remove(id)
        stream.foreach(_.cancelWith(reason))
      }

    def closeAll(reason: MuxError): Unit = {
      closed = true
      streams.values.foreach(_.cancelWith(reason))
      streams.clear()
    }

    def activeCount: Int = streams.size

    private[mux] def removeStream(id: Id): Unit =
      streams.remove(id)
  }

  private sealed trait StreamState
  private object StreamState {
    case object Open             extends StreamState
    case object HalfClosedLocal  extends StreamState
    case object HalfClosedRemote extends StreamState
    case object Closed           extends StreamState
  }

  private final class JsMuxStream[Id, In, Out](
    streamId: Id,
    mux: JsMux[Id, In, Out],
    streamQueueCapacity: Int
  ) extends MuxStream[Id, In, Out] {
    private var state: StreamState                    = StreamState.Open
    private val inboundQueue: mutable.ArrayDeque[Out] = mutable.ArrayDeque.empty
    private val outboundQueue: mutable.ArrayDeque[In] = mutable.ArrayDeque.empty
    private var cancelError: Maybe[MuxError]          = Maybe.absent

    /**
     * Lazily cached immutable errors. Each instance is created at most once per
     * stream, on the first cold path that needs it; streams that never hit a
     * full/closed signal allocate nothing.
     */
    private lazy val queueFullError: MuxError    = MuxError.QueueFull(streamQueueCapacity)
    private lazy val streamClosedError: MuxError = MuxError.StreamClosed(streamId)

    def id: Id = streamId

    def send(msg: In): Unit | MuxError =
      if (msg.asInstanceOf[AnyRef] eq null)
        MuxError.nullMessage
      else if (state == StreamState.Closed || state == StreamState.HalfClosedLocal)
        streamClosedError
      else if (outboundQueue.size >= streamQueueCapacity)
        queueFullError
      else {
        outboundQueue.append(msg)
        ()
      }

    def receive(): Out | MuxEmpty | MuxError =
      if (inboundQueue.nonEmpty) inboundQueue.removeHead()
      else if (state == StreamState.Closed)
        cancelError.getOrElse(streamClosedError)
      else MuxEmpty

    def offerInbound(msg: Out): Unit | MuxError =
      if (msg.asInstanceOf[AnyRef] eq null)
        MuxError.nullMessage
      else if (state == StreamState.Closed || state == StreamState.HalfClosedRemote)
        streamClosedError
      else if (inboundQueue.size >= streamQueueCapacity)
        queueFullError
      else {
        inboundQueue.append(msg)
        ()
      }

    def takeOutbound(): In | MuxEmpty | MuxError =
      if (outboundQueue.nonEmpty) outboundQueue.removeHead()
      else if (state == StreamState.Closed) streamClosedError
      else MuxEmpty

    def halfClose(): Unit =
      state match {
        case StreamState.Open =>
          state = StreamState.HalfClosedLocal
        case StreamState.HalfClosedRemote =>
          state = StreamState.Closed
          setTerminalErrorIfAbsent(streamClosedError)
          mux.removeStream(streamId)
        case StreamState.HalfClosedLocal | StreamState.Closed =>
          ()
      }

    def signalRemoteClose(): Unit =
      state match {
        case StreamState.Open =>
          state = StreamState.HalfClosedRemote
        case StreamState.HalfClosedLocal =>
          state = StreamState.Closed
          setTerminalErrorIfAbsent(streamClosedError)
          mux.removeStream(streamId)
        case StreamState.HalfClosedRemote | StreamState.Closed =>
          ()
      }

    def isClosed: Boolean = state == StreamState.Closed

    def isHalfClosed: Boolean =
      state == StreamState.HalfClosedLocal || state == StreamState.HalfClosedRemote

    def close(): Unit = {
      state = StreamState.Closed
      setTerminalErrorIfAbsent(streamClosedError)
      mux.removeStream(streamId)
    }

    private[mux] def cancelWith(reason: MuxError): Unit = {
      state = StreamState.Closed
      setTerminalErrorIfAbsent(reason)
    }

    private def setTerminalErrorIfAbsent(reason: MuxError): Unit =
      if (cancelError.isEmpty) cancelError = Maybe.present(reason)
  }
}
