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

package zio.blocks.async.internal

import java.util.concurrent.{ForkJoinPool, ForkJoinWorkerThread}
import java.util.concurrent.locks.LockSupport

/**
 * JVM hooks for the async runtime: the execution owner and cancellation batch
 * in thread-locals, scheduling on `ForkJoinPool.commonPool()`, and the parker
 * behind `block`.
 *
 * The parker uses [[LockSupport]] `park`/`unpark` rather than
 * `Object.synchronized` / `Object.wait` so that virtual threads (Project Loom,
 * JDK 21+) unmount their carrier while parked instead of pinning it, and,
 * unlike a `ReentrantLock` `Condition`, `LockSupport` allocates no wait-queue
 * node per park.
 */
private[async] object PlatformAsync {

  private val executionOwner           = new ThreadLocal[AnyRef]
  private val cancellationBatch        = new ThreadLocal[AnyRef]
  private val continuationScratch1     = new ThreadLocal[AnyRef]
  private val continuationScratch2     = new ThreadLocal[AnyRef]
  private val bracketCancellationDepth = new ThreadLocal[BracketCancellationDepth]
  private val bracketPollDepth         = new ThreadLocal[BracketPollDepth]

  private val activeDriverQueue = new java.lang.ref.ReferenceQueue[AnyRef]

  /**
   * Weak key compared by referent identity, so a public pollable that overrides
   * `equals`/`hashCode` cannot collide with another pollable in the
   * active-driver map, and an abandoned pending pollable can still be
   * reclaimed. Dead keys are drained through the reference queue instead of
   * scanning the map per driver.
   */
  private final class IdentityKey(pollable: AnyRef)
      extends java.lang.ref.WeakReference[AnyRef](pollable, activeDriverQueue) {
    private val hash = java.lang.System.identityHashCode(pollable)

    override def hashCode(): Int = hash

    override def equals(other: Any): Boolean = other match {
      case that: IdentityKey =>
        (this eq that) || {
          val a = get()
          (a ne null) && (a eq that.get())
        }
      case _ => false
    }
  }

  private final class DriverClaim(val key: IdentityKey) {
    @volatile var active: Boolean = true
  }

  private val activeDrivers = new java.util.concurrent.ConcurrentHashMap[IdentityKey, DriverClaim]

  private def cleanupDeadKeys(): Unit = {
    var dead = activeDriverQueue.poll()
    while (dead ne null) {
      dead match {
        case key: IdentityKey => activeDrivers.remove(key); ()
        case _                => ()
      }
      dead = activeDriverQueue.poll()
    }
  }

  /**
   * Atomically claims `pollable` for one driver. Returns a fresh owner token,
   * or null when another live driver currently owns it.
   */
  def tryClaimDriver(pollable: AnyRef): AnyRef = {
    cleanupDeadKeys()
    val lookup         = new IdentityKey(pollable)
    var result: AnyRef = null
    var done           = false
    while (!done) {
      val existing = activeDrivers.get(lookup)
      if ((existing ne null) && existing.active) done = true
      else if (existing eq null) {
        val claim = new DriverClaim(lookup)
        if (activeDrivers.putIfAbsent(lookup, claim) eq null) {
          result = claim
          done = true
        }
      } else {
        val claim = new DriverClaim(existing.key)
        if (activeDrivers.replace(existing.key, existing, claim)) {
          result = claim
          done = true
        }
      }
    }
    result
  }

  /**
   * Marks a claim as no longer owning the raw pollable; a successor may claim
   * it.
   */
  def markClaimInactive(claim: AnyRef): Unit =
    if (claim ne null) claim.asInstanceOf[DriverClaim].active = false

  /** Releases `claim` (owner-checked), never removing a successor's claim. */
  def releaseDriver(pollable: AnyRef, claim: AnyRef): Unit = {
    val _ = pollable
    cleanupDeadKeys()
    if (claim ne null) {
      val driverClaim = claim.asInstanceOf[DriverClaim]
      activeDrivers.remove(driverClaim.key, driverClaim)
      ()
    }
  }

  def currentExecutionOwner: AnyRef    = executionOwner.get()
  def currentCancellationBatch: AnyRef = cancellationBatch.get()

  def enterBracketCancellation(): Int = {
    var depth = bracketCancellationDepth.get()
    if (depth eq null) {
      depth = new BracketCancellationDepth
      bracketCancellationDepth.set(depth)
    }
    depth.value += 1
    depth.value
  }

  def enterBracketPoll(): Int = {
    var depth = bracketPollDepth.get()
    if (depth eq null) {
      depth = new BracketPollDepth
      bracketPollDepth.set(depth)
    }
    depth.value += 1
    depth.value
  }

  def exitBracketCancellation(): Unit = bracketCancellationDepth.get().value -= 1

  def exitBracketPoll(): Unit = bracketPollDepth.get().value -= 1

  def takeContinuationScratch(): AnyRef = {
    val first = continuationScratch1.get()
    if (first ne null) {
      continuationScratch1.set(null)
      first
    } else {
      val second = continuationScratch2.get()
      if (second ne null) continuationScratch2.set(null)
      second
    }
  }

  def releaseContinuationScratch(scratch: AnyRef): Unit =
    if (continuationScratch1.get() eq null) continuationScratch1.set(scratch)
    else if (continuationScratch2.get() eq null) continuationScratch2.set(scratch)

  def withCancellationBatch[A](batch: AnyRef)(body: => A): A = {
    val previous = cancellationBatch.get()
    cancellationBatch.set(batch)
    try body
    finally cancellationBatch.set(previous)
  }

  def withExecutionOwner[A](owner: AnyRef)(body: => A): A = {
    val previous = executionOwner.get()
    executionOwner.set(owner)
    try body
    finally executionOwner.set(previous)
  }

  /**
   * Runs `runnable` on `ForkJoinPool.commonPool()` with the caller's execution
   * owner and cancellation batch; `forceMacrotask` matters only on Scala.js.
   */
  def schedule(runnable: Runnable, forceMacrotask: Boolean): Unit = {
    val _     = forceMacrotask
    val owner = currentExecutionOwner
    val batch = currentCancellationBatch
    ForkJoinPool
      .commonPool()
      .execute(
        if ((owner eq null) && (batch eq null)) runnable
        else
          new Runnable {
            def run(): Unit = withExecutionOwner(owner)(withCancellationBatch(batch)(runnable.run()))
          }
      )
  }

  /** True on a worker thread of `ForkJoinPool.commonPool()`. */
  def isSchedulerThread: Boolean = Thread.currentThread() match {
    case worker: ForkJoinWorkerThread => worker.getPool eq ForkJoinPool.commonPool()
    case _                            => false
  }

  /** Schedule runtime-owned work without inheriting the caller's contexts. */
  def scheduleRaw(runnable: Runnable): Unit = ForkJoinPool.commonPool().execute(runnable)

  // One parker is cached per awaiting thread and reused across `await` calls,
  // so a steady stream of (non-nested) `.block` calls on the same thread
  // allocates no parker at all — only the very first await on a thread does.
  // The slot holds a parker that is either idle (reusable) or `null`.
  private val pooled = new ThreadLocal[JvmParker]

  // Acquire a parker for the current thread:
  //   - reuse the thread-local one if it is idle (the common case: a `.block`
  //     always parks on its own thread, one at a time);
  //   - otherwise (first await on this thread, OR a NESTED await whose outer
  //     frame still owns the pooled parker — e.g. a `flatMap` continuation that
  //     itself calls `.block`) allocate a fresh, un-pooled parker.
  // A parker records its creating thread as the one to unpark; a pooled
  // parker is only handed back out on that same thread.
  def newParker(): Parker = {
    val p = pooled.get()
    if ((p ne null) && !p.busy) {
      p.busy = true
      p
    } else {
      val fresh = new JvmParker
      fresh.busy = true
      if (p eq null) pooled.set(fresh) // pool only the FIRST parker per thread
      fresh
    }
  }

  private final class BracketCancellationDepth {
    var value: Int = 0
  }

  private final class BracketPollDepth {
    var value: Int = 0
  }

  // One object that IS the parker AND its own waker (`onComplete = this`). The
  // waker just flips a flag and unparks the owner; no lock, no condition, no
  // per-park allocation.
  private final class JvmParker extends Parker with Runnable {
    // The awaiting thread. A parker (pooled or fresh) is always created AND
    // parked on the same thread, so capturing the current thread here is
    // correct for the life of this parker.
    private val owner           = Thread.currentThread()
    @volatile private var ready = false

    // True while this parker is in use by an `await` frame. Guards the
    // thread-local slot against re-entrant (nested) awaits reusing it mid-park.
    var busy = false

    def onComplete: Runnable = this

    def run(): Unit = {
      ready = true
      LockSupport.unpark(owner)
    }

    def reset(): Unit = ready = false

    // Return to the pool: only the thread's first (pooled) parker is retained;
    // fresh parkers allocated for nested awaits are simply dropped.
    override def release(): Unit = busy = false

    def park(): Unit =
      // `while (!ready)` + unpark-permit semantics are lost-wakeup-free: a
      // synchronous wakeup sets `ready` so we never block; a leftover permit
      // from a prior round causes at most one spurious return the loop absorbs.
      while (!ready) {
        LockSupport.park()
        // An interrupt of the parked thread (from user code; the async runtime
        // interrupts no thread) makes `LockSupport.park` return with the flag
        // set, so `block` ends with `InterruptedException`. Checked before
        // `ready`, so an interrupt racing a completion still surfaces as
        // interruption.
        if (Thread.interrupted()) throw new InterruptedException()
      }
  }
}
