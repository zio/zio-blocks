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

import zio.test._

object HtmlTargetAndMethodEnumSpec extends ZIOSpecDefault {

  def spec = suite("HtmlTargetAndMethodEnumSpec")(
    suite("Target")(
      test("every keyword renders as the target attribute with its underscore-prefixed value") {
        val rendered = List(
          (Target.Blank, "<a href=\"/x\" target=\"_blank\"></a>"),
          (Target.Self, "<a href=\"/x\" target=\"_self\"></a>"),
          (Target.Parent, "<a href=\"/x\" target=\"_parent\"></a>"),
          (Target.Top, "<a href=\"/x\" target=\"_top\"></a>")
        ).map { case (value, expected) => a(href := "/x", target(value)).render == expected }

        assertTrue(rendered.forall(identity))
      },
      test("the value of each keyword is the HTML keyword itself") {
        assertTrue(
          Target.Blank.value == "_blank",
          Target.Self.value == "_self",
          Target.Parent.value == "_parent",
          Target.Top.value == "_top"
        )
      }
    ),
    suite("Method")(
      test("every method renders as the method attribute with its uppercase name") {
        val rendered = List(
          (Method.Get, "<form method=\"GET\"></form>"),
          (Method.Post, "<form method=\"POST\"></form>"),
          (Method.Put, "<form method=\"PUT\"></form>"),
          (Method.Delete, "<form method=\"DELETE\"></form>"),
          (Method.Patch, "<form method=\"PATCH\"></form>"),
          (Method.Head, "<form method=\"HEAD\"></form>"),
          (Method.Options, "<form method=\"OPTIONS\"></form>"),
          (Method.Trace, "<form method=\"TRACE\"></form>")
        ).map { case (value, expected) => form(method(value)).render == expected }

        assertTrue(rendered.forall(identity))
      },
      test("the value of each method is its uppercase HTTP name") {
        assertTrue(
          Method.Get.value == "GET",
          Method.Post.value == "POST",
          Method.Put.value == "PUT",
          Method.Delete.value == "DELETE",
          Method.Patch.value == "PATCH",
          Method.Head.value == "HEAD",
          Method.Options.value == "OPTIONS",
          Method.Trace.value == "TRACE"
        )
      }
    ),
    suite("string keys")(
      test("the target key still takes a plain string") {
        assertTrue(a(href := "/x", target := "_blank").render == "<a href=\"/x\" target=\"_blank\"></a>")
      },
      test("the method key still takes a plain string") {
        assertTrue(form(method := "POST").render == "<form method=\"POST\"></form>")
      }
    )
  )
}
