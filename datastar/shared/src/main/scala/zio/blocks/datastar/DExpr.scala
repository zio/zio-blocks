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

package zio.http.datastar

/**
 * A boolean Datastar expression over signals, such as `!$connected`,
 * `$connected && $loaded` or `$loading || !$connected`. Write the operators on
 * a `Signal[Boolean]`; this type is only what they return, so there is nothing
 * to import, construct or match on by hand.
 *
 * A `DExpr` has a [[ToDatastarExpr]] instance, so it can be the right-hand side
 * of every Datastar attribute that takes an expression. Use a `js"..."` string
 * for expressions the three operators do not cover.
 *
 * {{{
 * // no-check: Scala 3.10 users can't summon ToDatastarExpr (a known bug)
 * import zio.blocks.html._
 *
 * val connected = Signal[Boolean]("connected")
 * val loaded    = Signal[Boolean]("loaded")
 *
 * div(dataShow := !connected).render         // <div data-show="!$connected"></div>
 * div(dataClass("off") := !connected).render // <div data-class:off="!$connected"></div>
 * li(dataShow := connected && loaded).render // <li data-show="($connected &amp;&amp; $loaded)"></li>
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/datastar/attributes/ Datastar Attributes]]
 */
sealed trait DExpr {
  import DExpr._

  /**
   * Returns the negation of this expression, `!<expression>`.
   *
   * {{{
   * // no-check: Scala 3.10 users can't summon ToDatastarExpr (a known bug)
   * import zio.blocks.html._
   *
   * val connected = Signal[Boolean]("connected")
   *
   * div(dataShow := !(!connected)).render // <div data-show="!!$connected"></div>
   * }}}
   */
  def unary_! : DExpr = Not(this)

  /**
   * Returns this expression and `other` joined with `&&`, rendered as
   * `(<expression> && <other>)`.
   */
  def &&(other: DExpr): DExpr = And(this, other)

  /** Returns this expression and the signal `other` joined with `&&`. */
  def &&(other: Signal[Boolean]): DExpr = And(this, Ref(other))

  /**
   * Returns this expression and `other` joined with `||`, rendered as
   * `(<expression> || <other>)`.
   */
  def ||(other: DExpr): DExpr = Or(this, other)

  /** Returns this expression and the signal `other` joined with `||`. */
  def ||(other: Signal[Boolean]): DExpr = Or(this, Ref(other))
}

/** Renders [[DExpr]] values and holds their expression cases. */
object DExpr {

  /** A reference to `signal`, rendered as `$name`. */
  private[datastar] final case class Ref(signal: Signal[?]) extends DExpr

  /** The negation of `inner`, rendered as `!<inner>`. */
  private[datastar] final case class Not(inner: DExpr) extends DExpr

  /** `left` and `right` joined with `&&`, rendered as `(<left> && <right>)`. */
  private[datastar] final case class And(left: DExpr, right: DExpr) extends DExpr

  /** `left` and `right` joined with `||`, rendered as `(<left> || <right>)`. */
  private[datastar] final case class Or(left: DExpr, right: DExpr) extends DExpr

  /**
   * Renders a `DExpr` as the Datastar expression text of the attribute that
   * uses it. Every binary case renders inside parentheses, so a negation of one
   * needs no further parentheses.
   */
  implicit val toDatastarExpr: ToDatastarExpr[DExpr] = new ToDatastarExpr[DExpr] {
    def toDatastarExpr(expr: DExpr): String = render(expr)
  }

  private def render(expr: DExpr): String = expr match {
    case Ref(signal)      => signal.ref.value
    case Not(inner)       => "!" + render(inner)
    case And(left, right) => "(" + render(left) + " && " + render(right) + ")"
    case Or(left, right)  => "(" + render(left) + " || " + render(right) + ")"
  }
}

/**
 * The boolean operators of [[DExpr]] on a `Signal[Boolean]`: `!$connected`,
 * `$connected && $loaded` and `$loading || !$connected`. Applying them to a
 * signal of any other type does not compile.
 */
extension (signal: Signal[Boolean]) {

  /** Returns the negation of the signal's value, `!$name`. */
  def unary_! : DExpr = DExpr.Not(DExpr.Ref(signal))

  /** Returns the signal's value and `other` joined with `&&`. */
  def &&(other: DExpr): DExpr = DExpr.And(DExpr.Ref(signal), other)

  /** Returns the signal's value and the signal `other` joined with `&&`. */
  def &&(other: Signal[Boolean]): DExpr = DExpr.And(DExpr.Ref(signal), DExpr.Ref(other))

  /** Returns the signal's value and `other` joined with `||`. */
  def ||(other: DExpr): DExpr = DExpr.Or(DExpr.Ref(signal), other)

  /** Returns the signal's value and the signal `other` joined with `||`. */
  def ||(other: Signal[Boolean]): DExpr = DExpr.Or(DExpr.Ref(signal), DExpr.Ref(other))
}
