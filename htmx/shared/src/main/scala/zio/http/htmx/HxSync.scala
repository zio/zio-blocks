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

package zio.http.htmx

/**
 * What `hx-sync` does with a new request while another request on the
 * synchronized element is in flight.
 */
sealed trait HxSyncStrategy extends Product with Serializable {

  /** The strategy as written after the `:` of `hx-sync`. */
  def render: String
}

/** The [[HxSyncStrategy]] values and their parser. */
object HxSyncStrategy {

  /**
   * `abort`: drops the new request if one is in flight; if none is in flight,
   * marks this request abortable, so a later request aborts it.
   */
  case object Abort extends HxSyncStrategy { def render: String = "abort" }

  /** `replace`: aborts the request in flight and sends the new one. */
  case object Replace extends HxSyncStrategy { def render: String = "replace" }

  /** `drop`: ignores the new request while one is in flight. */
  case object Drop extends HxSyncStrategy { def render: String = "drop" }

  /**
   * `queue`: queues the new request until the one in flight finishes. htmx
   * reads a bare `queue` as `queue last`; see [[QueueFirst]], [[QueueLast]] and
   * [[QueueAll]] for the explicit queue modes.
   */
  case object Queue extends HxSyncStrategy { def render: String = "queue" }

  /**
   * `queue first`: queues the first request that arrives while one is in
   * flight.
   */
  case object QueueFirst extends HxSyncStrategy { def render: String = "queue first" }

  /**
   * `queue last`: queues the last request that arrives while one is in flight.
   */
  case object QueueLast extends HxSyncStrategy { def render: String = "queue last" }

  /**
   * `queue all`: queues every request that arrives while one is in flight and
   * sends them in order.
   */
  case object QueueAll extends HxSyncStrategy { def render: String = "queue all" }

  /**
   * Parses a strategy name, after trimming it. The match is case-sensitive:
   * `ABORT` gives `Left("Unknown HTMX sync strategy: ABORT")`. A bare `queue`
   * gives [[Queue]], which htmx reads as `queue last`.
   */
  def parse(value: String): Either[String, HxSyncStrategy] = value.trim match {
    case "abort"       => Right(Abort)
    case "replace"     => Right(Replace)
    case "drop"        => Right(Drop)
    case "queue"       => Right(Queue)
    case "queue first" => Right(QueueFirst)
    case "queue last"  => Right(QueueLast)
    case "queue all"   => Right(QueueAll)
    case other         => Left("Unknown HTMX sync strategy: " + other)
  }
}

/**
 * An `hx-sync` value: the element whose requests are synchronized, and what to
 * do when a new request starts while another one on that element is in flight.
 *
 * It renders as `<target>:<strategy>`. htmx 2 splits the value on `:` and uses
 * the first part as the target and the second as the strategy, so the target's
 * selector must not contain a `:` of its own (as in `li:first-child`).
 *
 * {{{
 * import zio.blocks.html._
 *
 * val email = input(
 *   name := "email",
 *   hxPost := "/signup/check-email",
 *   hxTrigger := HxTrigger.change,
 *   hxSync := HxSync(HxTarget.closest("form"), HxSyncStrategy.Abort)
 * ).render
 * // <input name="email" hx-post="/signup/check-email" hx-trigger="change" hx-sync="closest form:abort"/>
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/htmx/hx-sync/ HxSync]]
 */
final case class HxSync(target: HxTarget, strategy: HxSyncStrategy) {

  /** Renders the target, a `:` and the strategy, such as `this:drop`. */
  def render: String = target.render + ":" + strategy.render
}

/** The [[HxSync]] parser and its [[ToHtmxValue]] instance. */
object HxSync {

  /**
   * Parses `<target>:<strategy>`, after trimming it. htmx separates the target
   * from the strategy at the first `:`, so the target cannot contain a `:`
   * itself and any extra colons leave an unknown strategy, which gives
   * `Left("Invalid HTMX sync value: ...")`. The strategy is required: `this`
   * alone, which htmx reads as `this:drop`, gives `Left("Invalid HTMX sync
   * value: ...")` as well.
   */
  def parse(value: String): Either[String, HxSync] = {
    val trimmed = value.trim
    val colon   = trimmed.indexOf(':')
    if (colon <= 0 || colon == trimmed.length - 1) Left("Invalid HTMX sync value: " + value)
    else {
      val targetPart   = trimmed.substring(0, colon)
      val strategyPart = trimmed.substring(colon + 1)
      HxSyncStrategy.parse(strategyPart) match {
        case Right(strategy) => HxTarget.parse(targetPart).map(HxSync(_, strategy))
        case Left(_)         => Left("Invalid HTMX sync value: " + value)
      }
    }
  }

  /** Renders an [[HxSync]] with [[HxSync#render]]. */
  implicit val toHtmxValue: ToHtmxValue[HxSync] = new ToHtmxValue[HxSync] {
    def toHtmxValue(value: HxSync): String = value.render
  }
}
