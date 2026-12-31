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

package zio.blocks.html

import scala.compiletime.testing.typeChecks

import zio.test._

object FormMethodAttributeSpec extends ZIOSpecDefault {

  def spec = suite("FormMethod renders the method attribute")(
    test("FormMethod.Get renders method=get") {
      assertTrue(form(method := FormMethod.Get).render == """<form method="get"></form>""")
    },
    test("FormMethod.Post renders method=post") {
      assertTrue(form(method := FormMethod.Post).render == """<form method="post"></form>""")
    },
    test("FormMethod.Dialog renders method=dialog") {
      assertTrue(form(method := FormMethod.Dialog).render == """<form method="dialog"></form>""")
    },
    test("the string form still renders method=post") {
      assertTrue(form(method := "post").render == """<form method="post"></form>""")
    },
    test("a form renders the FormMethod attribute alongside its other attributes and children") {
      val result =
        form(id := "search", method := FormMethod.Post, action := "/search")(input(name := "q"))
      assertTrue(
        result.render == """<form id="search" method="post" action="/search"><input name="q"/></form>"""
      )
    },
    test("HTTP methods are not representable as FormMethod values") {
      assertTrue(!typeChecks("FormMethod.Put"), !typeChecks("FormMethod.Delete"), !typeChecks("FormMethod.Head"))
    }
  )
}
