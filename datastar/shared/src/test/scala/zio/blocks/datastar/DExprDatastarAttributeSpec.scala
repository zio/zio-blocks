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

object DExprDatastarAttributeSpec extends ZIOSpecDefault {

  private val connected = Signal[Boolean]("connected")
  private val loaded    = Signal[Boolean]("loaded")

  def spec = suite("DExprDatastarAttributeSpec")(
    test("a negated signal in data-show renders the negation as the attribute value") {
      assertTrue(div(dataShow := !connected).render == "<div data-show=\"!$connected\"></div>")
    },
    test("a negated signal in data-class renders the negation for the class condition") {
      assertTrue(
        div(dataClass("disconnected") := !connected).render ==
          "<div data-class:disconnected=\"!$connected\"></div>"
      )
    },
    test("two signals joined with && render the conjunction, escaping the ampersands in the HTML") {
      assertTrue(
        div(dataShow := connected && loaded).render ==
          "<div data-show=\"($connected &amp;&amp; $loaded)\"></div>"
      )
    },
    test("two signals joined with || render the disjunction") {
      assertTrue(
        div(dataShow := connected || loaded).render ==
          "<div data-show=\"($connected || $loaded)\"></div>"
      )
    },
    test("a single boolean signal in data-show still renders through its ToJs instance") {
      assertTrue(div(dataShow := connected).render == "<div data-show=\"$connected\"></div>")
    },
    test("a single non-boolean signal in data-text still renders through its ToJs instance") {
      val name = Signal[String]("name")
      assertTrue(span(dataText := name).render == "<span data-text=\"$name\"></span>")
    },
    test("a negated signal in an event handler renders the negation as the handler expression") {
      assertTrue(
        button(dataOn.click := !connected).render ==
          "<button data-on:click=\"!$connected\"></button>"
      )
    }
  )
}
