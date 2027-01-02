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

import zio.blocks.maybe.Maybe
import zio.test._
import scala.compiletime.testing.typeCheckErrors

object RawTextInterpolationSpec extends ZIOSpecDefault {

  // The vals holding these need the explicit type: with an inferred one, Scala 3.10 reports
  // "Recursive value ... needs type" from inside `typeCheckErrors` instead of the macro's message.
  private type Errors = List[scala.compiletime.testing.Error]

  private def rejected(errors: Errors, tag: String, alternative: String) =
    assertTrue(
      errors.length == 1,
      errors.head.message.startsWith("Cannot interpolate "),
      errors.head.message.contains(s"into <$tag> content. Use $alternative")
    )

  def spec = suite("interpolation into <script> and <style>")(
    suite("plain strings do not compile")(
      test("quoted and unquoted in a script") {
        val quoted: Errors   = typeCheckErrors("""{ val s = "x"; html"<script>var u = '$s';</script>" }""")
        val unquoted: Errors = typeCheckErrors("""{ val s = "x"; html"<script>var u = $s;</script>" }""")
        rejected(quoted, "script", "js\"...\"") && rejected(unquoted, "script", "js\"...\"")
      },
      test("after a < in the script") {
        rejected(typeCheckErrors("""{ val s = "x"; html"<script>if (a<b) u = $s;</script>" }"""), "script", "js\"...\"")
      },
      test("in any tag case, with attributes, nested and unclosed") {
        val upper: Errors = typeCheckErrors("""{ val s = "x"; html"<SCRIPT>$s</ScRiPt>" }""")
        val attrs: Errors =
          typeCheckErrors("""{ val s = "x"; html"<div><script type='module' data-a='>' defer>$s</script></div>" }""")
        val open: Errors   = typeCheckErrors("""{ val s = "x"; html"<script>$s" }""")
        val second: Errors = typeCheckErrors("""{ val s = "x"; html"<script>${js"a"};$s</script>" }""")
        rejected(upper, "script", "js\"...\"") && rejected(attrs, "script", "js\"...\"") &&
        rejected(open, "script", "js\"...\"") && rejected(second, "script", "js\"...\"")
      },
      test("in a style") {
        val plain: Errors  = typeCheckErrors("""{ val s = "x"; html"<style>a { color: $s }</style>" }""")
        val upper: Errors  = typeCheckErrors("""{ val s = "x"; html"<STYLE media='print'>$s</STYLE>" }""")
        val option: Errors = typeCheckErrors("""{ val s = Option("x"); html"<style>$s</style>" }""")
        rejected(plain, "style", "css\"...\"") && rejected(upper, "style", "css\"...\"") &&
        rejected(option, "style", "css\"...\"")
      },
      test("other unsafe types, and the wrong safe type") {
        val dom: Errors     = typeCheckErrors("""html"<script>${div("a")}</script>"""")
        val char: Errors    = typeCheckErrors("""{ val c = '\''; html"<script>'$c'</script>" }""")
        val cssInJs: Errors = typeCheckErrors("""html"<script>${css"a"}</script>"""")
        val jsInCss: Errors = typeCheckErrors("""html"<style>${js"a"}</style>"""")
        rejected(dom, "script", "js\"...\"") && rejected(char, "script", "js\"...\"") &&
        rejected(cssInJs, "script", "js\"...\"") && rejected(jsInCss, "style", "css\"...\"")
      },
      test("Maybe of a String") {
        val script: Errors =
          typeCheckErrors("""{ val s = zio.blocks.maybe.Maybe.present("x"); html"<script>$s</script>" }""")
        val style: Errors =
          typeCheckErrors("""{ val s = zio.blocks.maybe.Maybe.present("x"); html"<style>$s</style>" }""")
        rejected(script, "script", "js\"...\"") && rejected(style, "style", "css\"...\"")
      },
      test("a template whose parts are not literals is rejected") {
        val errors: Errors = typeCheckErrors("""{ val p = "<script>"; StringContext(p, "</script>").html("x") }""")
        assertTrue(errors.map(_.message) == List("html requires a literal template"))
      }
    ),
    suite("safe values")(
      test("Js renders as code, without HTML escaping") {
        val name = "Ann \"A\" <b> & co"
        val n    = 2
        val dom  = html"<script>var u = ${js"$name"}, n = ${js"$n"} && 1 < 2;</script>"
        val and  = html"<script>${js"a && b"}</script>"
        assertTrue(
          dom.render == """<script>var u = "Ann \"A\" \u003cb\u003e \u0026 co", n = 2 && 1 < 2;</script>""",
          and.render == "<script>a && b</script>"
        )
      },
      test("the unquoted form with a hostile string stays a string literal") {
        val s   = "';alert(1);//</script>"
        val dom = html"<script>var u = ${js"$s"};</script>"
        assertTrue(dom.render == """<script>var u = "\u0027;alert(1);//\u003c/script\u003e";</script>""")
      },
      test("several values make one text node, and render(indent) does not split the code") {
        val a   = js"1"
        val dom = html"<script>var x = $a + ${2}${Option(js";")}${Option.empty[Js]}${None}</script>"
        assertTrue(
          dom == script(Js("var x = 1 + 2;")),
          dom.render(2) == "<script>var x = 1 + 2;</script>"
        )
      },
      test("numbers and booleans") {
        val dom = html"<script>f(${1}, ${2L}, ${1.5}, ${true})</script>"
        assertTrue(dom.render == "<script>f(1, 2, 1.5, true)</script>")
      },
      test("Css, CssLength, CssColor and numbers in a style") {
        val rule  = css"a > b { margin: 0 }"
        val width = CssLength(2.0, "px")
        val color = CssColor.Rgb(1, 2, 3)
        val dom   = html"<style>$rule p { width: $width; color: $color; z-index: ${3}; }${Option(rule)}</style>"
        assertTrue(
          dom.render == "<style>a > b { margin: 0 } p { width: 2px; color: rgb(1,2,3); z-index: 3; }a > b { margin: 0 }</style>"
        )
      },
      test("Maybe of an allowed type, present or absent") {
        val code: Maybe[Js]   = Maybe.present(Js("a();"))
        val noCode: Maybe[Js] = Maybe.absent
        val count: Maybe[Int] = Maybe.present(2)
        val rule: Maybe[Css]  = Maybe.present(css"a{}")
        val width             = Maybe.present(CssLength(2.0, "px"))
        val color             = Maybe.present(CssColor.Rgb(1, 2, 3))
        val script            = html"<script>$code${noCode}f($count)</script>"
        val style             = html"<style>$rule p{width:$width;color:$color}</style>"
        assertTrue(
          script.render == "<script>a();f(2)</script>",
          style.render == "<style>a{} p{width:2px;color:rgb(1,2,3)}</style>"
        )
      },
      test("attributes of the script tag and event handlers are attribute values") {
        val id    = "a\"b"
        val click = js"go($id)"
        val dom   = html"""<div onclick="$click"><script data-id=$id src="/x/$id">${js"1"}</script></div>"""
        assertTrue(
          dom.render == """<div onclick="go(&quot;a\&quot;b&quot;)"><script data-id="a&quot;b" src="/x/a&quot;b">1</script></div>"""
        )
      }
    ),
    suite("values after the closing tag")(
      test("are content and attribute values again") {
        val s   = "<x>"
        val dom = html"""<div><script>if (a<b) t = '<p title="';</script ><p title=$s>$s</p><style></STYLE>$s</div>"""
        assertTrue(
          dom.render ==
            """<div><script>if (a<b) t = '<p title="';</script><p title="&lt;x&gt;">&lt;x&gt;</p><style></style>&lt;x&gt;</div>"""
        )
      },
      test("a commented-out script does not change the position") {
        val s   = "<x>"
        val dom = html"<p><!-- <script> -->$s</p>"
        assertTrue(dom.render == "<p>&lt;x&gt;</p>")
      }
    ),
    suite("a closing tag cannot end the element")(
      test("from a value, in any case") {
        val dom = html"<script>${Js("</ScRiPt><img>")}</script>"
        val css = html"<style>${Css.Raw("</STYLE><img>")}</style>"
        assertTrue(
          dom.render == """<script><\/ScRiPt><img></script>""",
          css.render == """<style><\/STYLE><img></style>"""
        )
      },
      test("split between the template and a value") {
        val dom = html"<script>a<${Js("/script><img>")}</script>"
        assertTrue(dom.render == """<script>a<\/script><img></script>""")
      },
      test("split between two children built with the DSL") {
        val js  = script(Js("a<"), Js(""), Js("/script><img>"))
        val css = style(Css.Raw("a<"), Css.Raw("/style><img>"))
        assertTrue(
          js.render == """<script>a<\/script><img></script>""",
          css.render == """<style>a<\/style><img></style>"""
        )
      }
    )
  )
}
