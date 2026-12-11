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

import scala.util.Try
import zio.blocks.html.{dataAttr => _, _}
import zio.blocks.maybe.Maybe
import zio.test._

object PageRuntimeSpec extends ZIOSpecDefault {

  object Note extends Component[String]("note-box") {
    val text = Signal.local[String]("text", "hi")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(text)))
  }

  object RocketNote extends Component[String]("rocket-note") {
    override def requiredRuntime: PageRuntime = PageRuntime.rocket

    val text = Signal.local[String]("text", "hi")

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(text)))
  }

  private val noteNs       = "_c_note_00002dbox_n1"
  private val rocketNoteNs = "_c_rocket_00002dnote_r1"

  private val noteRender =
    s"""<note-box data-signals__ifmissing="{&quot;${noteNs}.text&quot;: &quot;hi&quot;}"><div data-bind:${noteNs}.text></div></note-box>"""

  private val rocketNoteRender =
    s"""<rocket-note data-signals__ifmissing="{&quot;${rocketNoteNs}.text&quot;: &quot;hi&quot;}"><div data-bind:${rocketNoteNs}.text></div></rocket-note>"""

  def spec = suite("PageRuntime")(
    suite("selection")(
      test("ComponentPage defaults to the Datastar core runtime") {
        assertTrue(ComponentPage().runtime == PageRuntime.datastar)
      },
      test("ComponentPage honors an explicitly selected runtime") {
        assertTrue(ComponentPage(PageRuntime.rocket).runtime == PageRuntime.rocket)
      },
      test("core definitions require the core runtime") {
        assertTrue(Note.ref("n1").requiredRuntime == PageRuntime.datastar)
      },
      test("Rocket definitions declare the Rocket requirement on the ref") {
        assertTrue(RocketNote.ref("r1").requiredRuntime == PageRuntime.rocket)
      },
      test("core component renders without Rocket") {
        val result = Note.ref("n1").element("x").render
        assertTrue(result == noteRender) &&
        assertTrue(!result.toLowerCase.contains("rocket")) &&
        assertTrue(!result.contains("<script"))
      },
      test("core pages expose no pinned modules") {
        val page = ComponentPage()
        Note.ref("n1").element("x", page)
        assertTrue(page.scriptTags() == "") &&
        assertTrue(page.scriptTags(Some("nonce-1")) == "")
      },
      test("Rocket component renders on a Rocket page") {
        val page   = ComponentPage(PageRuntime.rocket)
        val result = RocketNote.ref("r1").element("x", page).render
        assertTrue(result == rocketNoteRender) &&
        assertTrue(page.scriptTags() == "")
      }
    ),
    suite("PinnedModule")(
      test("pins a URL with an integrity hash") {
        val module = PinnedModule("https://cdn.example.com/lib@1.2.3/lib.js", Some("sha384-abc"))
        assertTrue(module.url == "https://cdn.example.com/lib@1.2.3/lib.js") &&
        assertTrue(module.integrity.contains("sha384-abc"))
      },
      test("empty URL is rejected") {
        assertTrue(Try(PinnedModule("", None)).isFailure)
      },
      test("empty integrity hash is rejected") {
        val result = Try(PinnedModule("https://cdn.example.com/lib.js", Some("")))
        assertTrue(result.isFailure)
      }
    ),
    suite("validation")(
      test("Rocket-required component on a core page fails with a diagnostic") {
        val result = Try(RocketNote.ref("r1").element("x", ComponentPage()))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("requires the Rocket runtime")) &&
        assertTrue(result.failed.get.getMessage.contains("ComponentPage(PageRuntime.rocket)"))
      },
      test("Rocket-required standalone element fails on the default core page") {
        val result = Try(RocketNote.ref("r1").element("x"))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("requires the Rocket runtime"))
      },
      test("page validation rejects a mismatched ref including SSE fragments") {
        val ref    = RocketNote.ref("r1")
        val core   = Try(ComponentPage().validate(ref))
        val rocket = Try(ComponentPage(PageRuntime.rocket).validate(ref))
        assertTrue(core.isFailure) &&
        assertTrue(core.failed.get.getMessage.contains("cannot silently upgrade")) &&
        assertTrue(rocket.isSuccess)
      },
      test("patchComponent fragments validate against the serving page") {
        val fragment = DatastarEvent.patchComponent(RocketNote.ref("r1"), RocketNote.text := "x")
        val core     = Try(fragment.validateOn(ComponentPage()))
        val rocket   = Try(fragment.validateOn(ComponentPage(PageRuntime.rocket)))
        assertTrue(core.isFailure) &&
        assertTrue(core.failed.get.getMessage.contains("requires the Rocket runtime")) &&
        assertTrue(rocket.isSuccess) &&
        assertTrue(
          fragment.renderSSE ==
            "event: datastar-patch-signals\n" +
            s"data: signals {\"${rocketNoteNs}\":{\"text\":\"x\"}}\n" +
            "\n"
        )
      },
      test("core fragments validate cleanly on core pages") {
        val fragment = DatastarEvent.patchComponent(Note.ref("n1"), Note.text := "x")
        val result   = Try(fragment.validateOn(ComponentPage()))
        assertTrue(result.isSuccess) &&
        assertTrue(
          fragment.renderSSE ==
            "event: datastar-patch-signals\n" +
            s"data: signals {\"${noteNs}\":{\"text\":\"x\"}}\n" +
            "\n"
        )
      },
      test("removeComponent fragments validate against the serving page") {
        val fragment = DatastarEvent.removeComponent(RocketNote.ref("r1"), CssSelector.id("r1"))
        val core     = Try(fragment.validateOn(ComponentPage()))
        val rocket   = Try(fragment.validateOn(ComponentPage(PageRuntime.rocket)))
        assertTrue(core.isFailure) &&
        assertTrue(core.failed.get.getMessage.contains("requires the Rocket runtime")) &&
        assertTrue(rocket.isSuccess)
      }
    ),
    suite("removeComponent")(
      test("renders DOM removal plus owned-state cleanup with core operations only") {
        val result = DatastarEvent.removeComponent(Note.ref("n1"), CssSelector.id("n1")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "data: selector #n1\n" +
            "data: mode remove\n" +
            "data: elements \n" +
            "\n" +
            "event: datastar-patch-signals\n" +
            s"data: signals {\"${noteNs}\":null}\n" +
            "\n"
        ) &&
        assertTrue(!result.toLowerCase.contains("rocket")) &&
        assertTrue(!result.contains("<script"))
      },
      test("exposes the removed instance for diagnostics") {
        val fragment = DatastarEvent.removeComponent(Note.ref("n1"), CssSelector.id("n1"))
        assertTrue(fragment.targetTag == "note-box") &&
        assertTrue(fragment.targetKey == "n1") &&
        assertTrue(fragment.targetNamespace == noteNs)
      },
      test("supports viewTransition, namespace, eventId, and retry") {
        val result = DatastarEvent
          .removeComponent(Note.ref("n1"), CssSelector.id("n1"))
          .copy(
            useViewTransition = true,
            namespace = Maybe.present("ns"),
            eventId = Maybe.present("evt-1"),
            retryMillis = Maybe.present(1000L)
          )
          .renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "id: evt-1\n" +
            "retry: 1000\n" +
            "data: selector #n1\n" +
            "data: mode remove\n" +
            "data: useViewTransition true\n" +
            "data: namespace ns\n" +
            "data: elements \n" +
            "\n" +
            "event: datastar-patch-signals\n" +
            "id: evt-1\n" +
            "retry: 1000\n" +
            s"data: signals {\"${noteNs}\":null}\n" +
            "\n"
        )
      }
    )
  )
}
