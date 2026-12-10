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

import zio.blocks.html._
import zio.test._

object DExprRenderSpec extends ZIOSpecDefault {

  private val connected = Signal[Boolean]("connected")
  private val loaded    = Signal[Boolean]("loaded")
  private val loading   = Signal[Boolean]("loading")

  def spec = suite("DExprRenderSpec")(
    suite("render")(
      test("a signal reference renders as its dollar-prefixed name") {
        assertTrue(ToDatastarExpr[DExpr].toDatastarExpr(DExpr.Ref(connected)) == "$connected")
      },
      test("negating a signal renders the exclamation mark before its reference") {
        assertTrue(ToDatastarExpr[DExpr].toDatastarExpr(!connected) == "!$connected")
      },
      test("negating a negation renders both exclamation marks in order") {
        assertTrue(ToDatastarExpr[DExpr].toDatastarExpr(!(!connected)) == "!!$connected")
      },
      test("joining two signals with && renders both in parentheses") {
        assertTrue(ToDatastarExpr[DExpr].toDatastarExpr(connected && loaded) == "($connected && $loaded)")
      },
      test("joining two signals with || renders both in parentheses") {
        assertTrue(ToDatastarExpr[DExpr].toDatastarExpr(loading || connected) == "($loading || $connected)")
      },
      test("joining a signal with a negated signal renders the negation as the right operand") {
        assertTrue(ToDatastarExpr[DExpr].toDatastarExpr(connected && !loaded) == "($connected && !$loaded)")
      },
      test("negating a conjunction keeps the conjunction's parentheses after the exclamation mark") {
        assertTrue(ToDatastarExpr[DExpr].toDatastarExpr(!(connected && loaded)) == "!($connected && $loaded)")
      },
      test("joining a conjunction with a signal keeps both operand groups distinct") {
        assertTrue(
          ToDatastarExpr[DExpr].toDatastarExpr((connected && loaded) || loading) ==
            "(($connected && $loaded) || $loading)"
        )
      },
      test("negating the right operand of a disjunction keeps it as the last operand") {
        assertTrue(
          ToDatastarExpr[DExpr].toDatastarExpr(loading || !connected) == "($loading || !$connected)"
        )
      }
    ),
    suite("signal operators")(
      test("negating a non-boolean signal does not compile") {
        typeCheck("""
          import zio.http.datastar._
          val name = Signal[String]("name")
          !name
        """).map(result => assertTrue(result.isLeft))
      }
    ),
    suite("js interpolator")(
      test("an explicit js expression over a signal still renders as written") {
        assertTrue(js"!${connected}".value == "!$connected")
      }
    )
  )
}
