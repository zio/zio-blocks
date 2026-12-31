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

package zio.blocks.scope.internal

import zio.blocks.chunk.{Chunk, ChunkBuilder}
import zio.blocks.scope.{DeferHandle, Finalization, PlatformScope}
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.unused

/**
 * A thread-safe collection of finalizers that run in LIFO order.
 *
 * Uses a lock-free Treiber stack (CAS-based singly-linked list) for O(1)
 * addition, cancellation via volatile flag, and LIFO execution without sorting.
 *
 * Every registration goes into that one list, so the order is the order of
 * registration. A node also remembers the [[Finalizers.acquire]] call it was
 * made in, so that closing can leave it to that call. The monitor guards only
 * the hand-over between the two; no user code runs while it is held.
 */
private[scope] final class Finalizers extends AtomicReference[AnyRef](Finalizers.Empty) {
  import Finalizers._

  /**
   * The acquisitions whose call has not ended, newest first. Written under the
   * monitor.
   */
  @volatile private var pending: List[Acquisition] = Nil

  /**
   * Adds a finalizer to be run when the scope closes.
   *
   * If the scope is already closed, the finalizer is silently ignored and a
   * no-op DeferHandle is returned.
   *
   * @param finalizer
   *   Code to execute on scope close (evaluated by-name)
   * @return
   *   a DeferHandle that can be used to cancel the finalizer
   */
  def add(finalizer: => Unit): DeferHandle = addFn(() => finalizer)

  private[scope] def addFn(thunk: () => Unit): DeferHandle = {
    val node = new Node(thunk)
    if (addNode(node)) new DeferHandle.NodeHandle(node, this)
    else DeferHandle.Noop
  }

  /**
   * Adds a pre-built node. A registration made by a thread that is inside
   * [[acquire]] belongs to that acquisition and is accepted even if the scope
   * has closed meanwhile. Otherwise returns false if the scope is closed.
   * Package-private for use by Scope.open() to avoid extra lambda and
   * DeferHandle allocations.
   */
  private[scope] def addNode(node: Node): Boolean = {
    val acquisition = current()
    node.acquisition = acquisition
    push(node) || ((acquisition ne null) && synchronized {
      acquisition.hold(node)
      true
    })
  }

  private def push(node: Node): Boolean = {
    while (true) {
      val cur = get()
      if (cur eq Closed) return false
      node.next = cur
      if (compareAndSet(cur, node)) return true
    }
    throw new AssertionError("unreachable")
  }

  /**
   * Cancels a node and attempts to physically remove it from the head of the
   * list via CAS. If the node is not at the head, it remains in the list with
   * its cancelled flag set — runAll will skip it. This avoids unsafe non-CAS
   * writes to interior node pointers under concurrent modification.
   */
  private[scope] def remove(target: Node): Unit = {
    target.cancelled = true
    // Only attempt physical removal if the target is at the head.
    // For non-head nodes, the cancelled flag is sufficient: runAll skips them.
    val cur = get()
    if (cur eq target) {
      compareAndSet(cur, target.next) // best-effort; if CAS fails, cancelled flag suffices
    }
  }

  /** The innermost acquisition running on the calling thread, or null. */
  private def current(): Acquisition = {
    var rest = pending
    while (rest ne Nil) {
      val acquisition = rest.head
      if (!acquisition.completed && PlatformScope.isOwner(acquisition.owner)) return acquisition
      rest = rest.tail
    }
    null
  }

  /**
   * Runs `make` so that the finalizers it registers from the calling thread are
   * released exactly once.
   *
   * If the scope closes while `make` runs, [[runAll]] leaves them alone, and
   * they run here when `make` returns or throws. If `make` throws while the
   * scope is open, they stay registered.
   *
   * @throws java.lang.Throwable
   *   whatever `make` throws, or `onClosed` if the scope is closed before
   *   `make` starts or by the time it returns; errors of finalizers run here
   *   are added as suppressed
   */
  private[scope] def acquire[A](make: => A, onClosed: => IllegalStateException): A = {
    val acquisition = synchronized {
      if (isClosed) throw onClosed
      val started = new Acquisition(current(), PlatformScope.captureOwner())
      pending = started :: pending
      started
    }
    var result: A = null.asInstanceOf[A]
    try result = make
    catch {
      case failure: Throwable =>
        val late = finish(acquisition)
        if (late ne null) late.suppress(failure)
        throw failure
    }
    val late = finish(acquisition)
    if (late eq null) result
    else throw late.suppress(onClosed)
  }

  /**
   * Ends an acquisition. Returns null if the scope is still open. Otherwise
   * runs the finalizers held for the acquisition and returns their errors.
   */
  private def finish(acquisition: Acquisition): Finalization = {
    var late: AnyRef = null
    synchronized {
      acquisition.completed = true
      if (isClosed) late = acquisition.release()
    }
    try if (late eq null) null else run(late, None)
    finally
      synchronized {
        // Only now, so that a shutdown waits for the finalizers run above too.
        pending = pending.filterNot(_ eq acquisition)
        acquisition.owner = null // registered nodes must not keep the thread alive
        PlatformScope.signal(this)
      }
  }

  /**
   * Runs all registered finalizers in LIFO order and returns any errors.
   *
   * This method is idempotent - calling it multiple times will only run the
   * finalizers once. Subsequent calls return an empty Finalization.
   *
   * Without a deadline it never waits, and leaves the finalizers of the
   * acquisitions in progress to [[acquire]].
   *
   * @param shutdownDeadline
   *   only for the shutdown hook, a `System.nanoTime` value. Until then, waits
   *   for the acquisitions in progress: first before closing, so that their
   *   finalizers run in their usual order, and again after closing for those
   *   started meanwhile. It does not wait for a thread that is itself exiting
   *   the program. The finalizers of an acquisition that is still unfinished
   *   when the scope closes are run here, as far as they are registered
   * @return
   *   A Finalization containing any exceptions thrown by finalizers
   */
  def runAll(shutdownDeadline: Option[Long] = None): Finalization = {
    shutdownDeadline.foreach(awaitPending)
    var released: AnyRef = Empty
    synchronized {
      val snapshot = getAndSet(Closed)
      if (snapshot ne Closed)
        released = if (shutdownDeadline.isEmpty && pending.nonEmpty) holdPending(snapshot) else snapshot
    }
    val result = run(released, shutdownDeadline)
    shutdownDeadline.foreach(awaitPending)
    result
  }

  private def awaitPending(deadline: Long): Unit = synchronized {
    val awaited = pending
    var left    = deadline - System.nanoTime()
    while (left > 0 && awaited.exists(a => pending.contains(a) && !PlatformScope.isExiting(a.owner))) {
      // Wake up regularly: a thread may call exit while we wait for it.
      PlatformScope.await(this, math.min(left, PollNanos))
      left = deadline - System.nanoTime()
    }
  }

  /**
   * Moves the nodes of unfinished acquisitions out of a closed list into those
   * acquisitions and returns the others, both in their original order.
   */
  private def holdPending(chain: AnyRef): AnyRef = {
    var oldestFirst: List[Node] = Nil
    var cur                     = chain
    while (cur ne Empty) {
      val node = cur.asInstanceOf[Node]
      oldestFirst = node :: oldestFirst
      cur = node.next
    }
    var released: AnyRef = Empty
    oldestFirst.foreach { node =>
      // A completed acquisition's nodes belong to the one it was nested in.
      var holder = node.acquisition
      while ((holder ne null) && holder.completed) holder = holder.parent
      if (holder ne null) holder.hold(node)
      else {
        node.next = released
        released = node
      }
    }
    released
  }

  private def run(chain: AnyRef, shutdownDeadline: Option[Long]): Finalization = {
    var errors: ChunkBuilder[Throwable] = null
    var cur                             = chain
    while ((cur ne Empty) && (cur ne Closed)) {
      val node = cur.asInstanceOf[Node]
      if (!node.cancelled) {
        try node.run(shutdownDeadline)
        catch {
          case t: Throwable =>
            if (errors == null) errors = Chunk.newBuilder[Throwable]
            errors += t
        }
      }
      cur = node.next
      node.next = Empty // help GC
    }
    if (errors == null) Finalization.empty else Finalization(errors.result())
  }

  /**
   * Returns true if this finalizer collection has been closed.
   */
  def isClosed: Boolean = get() eq Closed

  /**
   * Returns the current number of registered (non-cancelled) finalizers.
   *
   * Note: This is mainly useful for testing. The count may change concurrently.
   */
  def size: Int = {
    var count = 0
    var cur   = get()
    while ((cur ne Empty) && (cur ne Closed)) {
      val node = cur.asInstanceOf[Node]
      if (!node.cancelled) count += 1
      cur = node.next
    }
    count
  }
}

private[scope] object Finalizers {
  private val Empty: AnyRef  = new AnyRef
  private val Closed: AnyRef = new AnyRef
  private val PollNanos      = 50000000L

  private[scope] class Node(private val thunk: () => Unit) {
    @volatile var cancelled: Boolean = false
    @volatile var next: AnyRef       = Empty

    /** The acquisition that registered this node, or null. */
    var acquisition: Acquisition = null

    def run(@unused shutdownDeadline: Option[Long]): Unit = thunk()
  }

  /**
   * One [[Finalizers.acquire]] call.
   *
   * @param parent
   *   the acquisition of the same thread that this one is nested in, or null
   * @param owner
   *   the thread that runs it; cleared when the call ends
   */
  private[scope] final class Acquisition(val parent: Acquisition, var owner: AnyRef) {
    @volatile var completed: Boolean = false

    /** What a closed scope left to this acquisition, newest first. */
    private var held: AnyRef = Empty

    def hold(node: Node): Unit = {
      node.next = held
      held = node
    }

    def release(): AnyRef = {
      val chain = held
      held = Empty
      chain
    }
  }

  /**
   * Creates a Finalizers instance that starts in the closed state.
   *
   * All operations on a closed Finalizers are no-ops: add() returns
   * DeferHandle.Noop, runAll() returns Finalization.empty, isClosed returns
   * true.
   */
  def closed: Finalizers = {
    val f = new Finalizers
    f.runAll()
    f
  }
}
