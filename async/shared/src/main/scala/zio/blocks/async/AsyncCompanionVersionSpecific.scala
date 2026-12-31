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

package zio.blocks.async

/**
 * The Scala 3 part of the [[Async]] companion: `promise`, `attempt` and
 * `async`. The `promise` body is a context function, so the `succeed` and
 * `fail` helpers find the [[Completer]] without a binder:
 *
 * {{{
 * Async.promise[Int] { succeed(42) }.block // 42
 * }}}
 */
private[async] trait AsyncCompanionVersionSpecific {

  /**
   * Creates an [[Async]] that a [[Completer]] completes: `body` receives the
   * completer and calls `succeed` or `fail` on it, at once or later from a
   * callback. `body` runs at once, on the calling thread. If it completes the
   * completer before returning, the result is ready; otherwise it stays pending
   * until the completer completes. A throw from `body` escapes at the call
   * site.
   *
   * The body's shape differs by Scala version. On Scala 2 it is a plain
   * function: call the completer (`c => c.succeed(v)`), or mark it implicit to
   * use the `succeed` and `fail` helpers (`implicit c => succeed(v)`); the bare
   * helpers do not compile on Scala 2 without that implicit binding, because a
   * plain function parameter is not implicit. On Scala 3 it is a context
   * function: call `succeed(v)` and `fail(t)` directly, or bind the completer
   * with `c ?=>`. A body written `(c: Completer[A]) => ...` is rejected at
   * compile time with a clear error: the explicit binder is a function value
   * that would never run, not a context-function body.
   *
   * Cancelling a run of the result stops the driver but does not reach the
   * callback source, because the `Completer` ignores cancellation. When the
   * callback API returns a cancel handle, use [[cancellable]] instead so
   * cancelling the run can call it.
   *
   * {{{
   * // scala-2-only
   * def lookupUser(id: Int)(callback: Either[Throwable, String] => Unit): Unit =
   *   callback(Right("user-" + id))
   *
   * val user: Async[String] = Async.promise[String] { implicit c =>
   *   lookupUser(7) {
   *     case Right(name) => succeed(name)
   *     case Left(error) => fail(error)
   *   }
   * }
   * user.block // user-7
   * }}}
   *
   * {{{
   * // scala-3-only
   * def lookupUser(id: Int)(callback: Either[Throwable, String] => Unit): Unit =
   *   callback(Right("user-" + id))
   *
   * val user: Async[String] = Async.promise[String] {
   *   lookupUser(7) {
   *     case Right(name) => succeed(name)
   *     case Left(error) => fail(error)
   *   }
   * }
   * user.block // user-7
   * }}}
   *
   * @see
   *   [[https://zioblocks.com/reference/async/#callback-bridge Callback Bridge]]
   */
  inline def promise[A](inline body: Completer[A] ?=> Unit): Async[A] =
    ${ zio.blocks.async.internal.AsyncPromiseMacro.promiseImpl[A]('body) }

  /**
   * Creates a cancellable [[Async]] from a callback API. Like [[promise]], the
   * body receives a [[Completer]] and runs at once, on the calling thread; it
   * also returns a function that stops the underlying call. Like [[promise]],
   * its body is a context function: write `{ c ?=> ... }` (or use `summon` /
   * `succeed` / `fail`), not a function-valued `(c: Completer[A]) => ...`,
   * which is rejected at compile time. If the body completes the completer
   * before returning, the result is ready and the cancel function is never
   * called; a throw from the body escapes at the call site.
   *
   * Cancelling a run of the result signals the active leaf. If the bridge still
   * observes the completer as pending when cancellation reaches it, the
   * returned function runs at most once; the request is not interrupted for you
   * beyond whatever the function does. Completion and cancellation can race, so
   * the function may run for a source that completed concurrently, or a
   * cancellation that races completion may skip it; it must tolerate being
   * called once on an already-completed or already-cancelled source. A late
   * callback that completes the completer after cancellation is not delivered
   * to the cancelled run (the completer itself still records its one-shot
   * outcome for any other observer). Per [[Pollable.cancel]], the cancel
   * function should be idempotent, non-blocking and thread-safe; if it throws,
   * the failure is reported as the run's cancellation-cleanup failure (see
   * `Async.Running#cancel`).
   *
   * {{{
   * def watch(onPrice: BigDecimal => Unit): () => Unit = { () => () } // returns cancel
   *
   * val price: Async[BigDecimal] = Async.cancellable[BigDecimal] { c ?=>
   *   watch(p => c.succeed(p))
   * }
   * }}}
   *
   * @see
   *   [[https://zioblocks.com/reference/async/#callback-bridge Callback Bridge]]
   */
  inline def cancellable[A](inline body: Completer[A] ?=> (() => Unit)): Async[A] =
    ${ zio.blocks.async.internal.AsyncPromiseMacro.cancellableImpl[A]('body) }

  /**
   * Runs `body` at once, on the calling thread, and returns its value as a
   * ready [[Async]], or a failed one if it throws. It catches every
   * `Throwable`, fatal errors included. Use it to bring code that throws into a
   * chain that `catchAll` can recover. On Scala 3 it is an `inline def`, so no
   * function object is allocated for `body`.
   *
   * {{{
   * val port: Async[Int] = Async.attempt("8080".toInt)
   * port.block // 8080
   *
   * Async.attempt("80a".toInt).either.block
   * // Left(java.lang.NumberFormatException: For input string: "80a")
   * }}}
   */
  inline def attempt[A](inline body: A): Async[A] =
    try Async.succeed(body)
    // Not `case t: Throwable`: from Scala 3.10.1 that warns in the caller's inlined code.
    catch { case t => Async.fail(t) }

  /**
   * Writes asynchronous code in direct style: inside `body`, `fa.await` waits
   * for an `Async` and returns its value, and the value of `body` becomes the
   * result. Awaits run in source order and no thread blocks: the block is
   * rewritten at compile time into continuations, like the `flatMap` chain you
   * would write by hand. A throw in `body`, or an `await` on a failed `Async`,
   * fails the result. `await` also works inside closures passed to collection
   * methods such as `map`, `foreach` and `filter`. `List.map` and `Array.map`
   * call the closure on every element first and then wait for the results in
   * order; on other collections, such as `Vector`, and for methods such as
   * `foreach` and `filter`, the closures run one element at a time.
   *
   * Like every `Async`, the block runs at once up to its first `await` on a
   * pending value; awaits on ready values do not stop it. What happens after a
   * pending `await` depends on the platform. On the JVM, the rest of the block
   * runs only when a driver (`block`, `start`, `toFuture`, ...) settles the
   * result. On Scala.js, awaits in direct position compile to a JavaScript
   * async function, so the rest runs by itself once the awaited value completes
   * (awaits inside closures use the compile-time rewrite); linking it needs
   * ES2017 output. The value delivered is the same everywhere.
   *
   * {{{
   * def fetchOrderTotal(orderId: Int): Async[Int] = Async.succeed(orderId * 100)
   * def fetchDiscount(userId: Int): Async[Int] = Async.succeed(userId % 10)
   *
   * val toPay: Async[Int] = Async.async {
   *   val total = fetchOrderTotal(12).await
   *   val discount = fetchDiscount(7).await
   *   total - discount
   * }
   * toPay.block // 1193
   * }}}
   *
   * @see
   *   [[https://zioblocks.com/reference/async/#direct-style Direct Style]]
   */
  transparent inline def async[A](inline body: A): Async[A] =
    ${ zio.blocks.async.internal.AsyncDirect.asyncImpl[A]('body) }
}
