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
import zio.blocks.chunk.Chunk
import zio.blocks.html.{dataAttr => _, _}
import zio.test._

object ExternalComponentSpec extends ZIOSpecDefault {

  case class ModalProps(title: String, body: String)

  object SbModal extends ExternalComponent[ModalProps]("sb-modal") {
    val assets: List[PinnedModule] =
      List(PinnedModule("https://cdn.example.com/starbase@1.2.3/modal.js", Some("sha384-abc")))

    override val slotNames: Set[String] =
      Set("default", "footer")

    override val eventContracts: Map[String, String] =
      Map("sb-close" -> "empty payload", "sb-change" -> """{"value": string, "rev": number}""")

    val open = Signal.local[Boolean]("open", false)

    override def hostAttributes(
      props: ModalProps
    )(implicit scope: ComponentScope[Owner]): Chunk[Dom.Attribute] =
      Chunk(id := props.title)

    def view(props: ModalProps)(implicit scope: ComponentScope[Owner]): Dom =
      div(dataBind(scope.bind(open)), props.body)
  }

  object BareExternal extends ExternalComponent[String]("bare-ext") {
    def assets: List[PinnedModule] = Nil

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(props)
  }

  object CoreBadge extends ExternalComponent[String]("core-badge") {
    override def requiredRuntime: PageRuntime = PageRuntime.datastar

    override def ownsInternals: Boolean = false

    def assets: List[PinnedModule] = Nil

    def view(props: String)(implicit scope: ComponentScope[Owner]): Dom =
      div(props)
  }

  private val modalNs = "_c_sb_00002dmodal_checkout"

  private val modalRender =
    s"""<sb-modal data-signals__ifmissing="{&quot;${modalNs}.open&quot;: false}" id="Checkout"><div data-bind:${modalNs}.open>Pay now</div></sb-modal>"""

  def spec = suite("ExternalComponent")(
    suite("descriptor")(
      test("imported components require Rocket by default") {
        assertTrue(SbModal.requiredRuntime == PageRuntime.rocket) &&
        assertTrue(SbModal.ref("checkout-modal").requiredRuntime == PageRuntime.rocket)
      },
      test("declares pinned assets, slots, events, and ownership explicitly") {
        assertTrue(
          SbModal.assets == List(
            PinnedModule("https://cdn.example.com/starbase@1.2.3/modal.js", Some("sha384-abc"))
          )
        ) &&
        assertTrue(SbModal.slotNames == Set("default", "footer")) &&
        assertTrue(SbModal.eventContracts("sb-close") == "empty payload") &&
        assertTrue(SbModal.ownsInternals)
      },
      test("Rocket-less wrappers may opt back into the core runtime") {
        assertTrue(CoreBadge.requiredRuntime == PageRuntime.datastar) &&
        assertTrue(!CoreBadge.ownsInternals)
      }
    ),
    suite("rendering")(
      test("sb-modal wrapper renders host attributes and slot content") {
        val result =
          SbModal.ref("checkout").element(ModalProps("Checkout", "Pay now"), ComponentPage(PageRuntime.rocket)).render
        assertTrue(result == modalRender)
      },
      test("same ref and element interface as first-party components") {
        val ref = SbModal.ref("checkout")
        assertTrue(ref.tag == "sb-modal") &&
        assertTrue(ref.key == "checkout") &&
        assertTrue(ref.namespace == modalNs)
      },
      test("declared public update bindings patch through the same interface") {
        val ref    = SbModal.ref("m1")
        val update = ref.patch(SbModal.open := true)
        assertTrue(update.name == "_c_sb_00002dmodal_m1.open") &&
        assertTrue(update.serialized == "true") &&
        assertTrue(
          DatastarEvent.patchComponent(ref, SbModal.open := true).renderSSE ==
            "event: datastar-patch-signals\n" +
            "data: signals {\"_c_sb_00002dmodal_m1\":{\"open\":true}}\n" +
            "\n"
        )
      },
      test("Rocket-required wrapper on a core page fails with a diagnostic") {
        val result = Try(SbModal.ref("m1").element(ModalProps("T", "B"), ComponentPage()))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("requires the Rocket runtime"))
      },
      test("Rocket-required wrapper without pinned assets fails explicitly") {
        val result = Try(BareExternal.ref("b1").element("x", ComponentPage(PageRuntime.rocket)))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("no pinned module assets"))
      },
      test("core-compatible wrapper renders on a core page") {
        val result = CoreBadge.ref("b1").element("x", ComponentPage()).render
        assertTrue(result == """<core-badge><div>x</div></core-badge>""") &&
        assertTrue(!result.toLowerCase.contains("rocket"))
      }
    ),
    suite("Component.external factory")(
      test("builds a wrapper with the same ref and element interface") {
        val badge = Component.external[String](
          "fact-badge",
          assets = List(PinnedModule("https://cdn.example.com/badge@2.0.0/badge.js", None)),
          slotNames = Set("default"),
          eventContracts = Map("badge-click" -> "empty payload"),
          hostAttributes = title => Chunk(id := title),
          view = body => div(body)
        )
        val ref    = badge.ref("f1")
        val result = ref.element("Hello", ComponentPage(PageRuntime.rocket)).render
        assertTrue(ref.tag == "fact-badge") &&
        assertTrue(ref.key == "f1") &&
        assertTrue(ref.namespace == "_c_fact_00002dbadge_f1") &&
        assertTrue(ref.requiredRuntime == PageRuntime.rocket) &&
        assertTrue(badge.slotNames == Set("default")) &&
        assertTrue(badge.eventContracts("badge-click") == "empty payload") &&
        assertTrue(badge.ownsInternals) &&
        assertTrue(result == """<fact-badge id="Hello"><div>Hello</div></fact-badge>""")
      },
      test("factory wrapper on a core page fails with a diagnostic") {
        val badge = Component.external[String](
          "fact-badge",
          assets = List(PinnedModule("https://cdn.example.com/badge@2.0.0/badge.js", None)),
          view = body => div(body)
        )
        val result = Try(badge.ref("f1").element("Hello", ComponentPage()))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.getMessage.contains("requires the Rocket runtime"))
      },
      test("factory wrappers declare no locals so ref.patch throws") {
        val badge = Component.external[String](
          "fact-badge",
          assets = List(PinnedModule("https://cdn.example.com/badge@2.0.0/badge.js", None)),
          view = body => div(body)
        )
        val result = Try(badge.ref("f1").patch(SbModal.open := true))
        assertTrue(result.isFailure) &&
        assertTrue(result.failed.get.isInstanceOf[IllegalArgumentException]) &&
        assertTrue(result.failed.get.getMessage.contains("does not belong"))
      },
      test("factory wrapper contributes its pinned modules to the Rocket page") {
        val badge = Component.external[String](
          "fact-badge",
          assets = List(PinnedModule("https://cdn.example.com/badge@2.0.0/badge.js", None)),
          view = body => div(body)
        )
        val page = ComponentPage(PageRuntime.rocket)
        badge.ref("f1").element("Hello", page)
        badge.ref("f2").element("World", page)
        assertTrue(
          page.scriptTags() ==
            """<script type="module" src="https://cdn.example.com/badge@2.0.0/badge.js"></script>"""
        ) &&
        assertTrue(
          page.scriptTags(Some("nonce-1")) ==
            """<script type="module" src="https://cdn.example.com/badge@2.0.0/badge.js" nonce="nonce-1"></script>"""
        )
      }
    ),
    suite("page assets")(
      test("Rocket page collects pinned modules with integrity and nonce") {
        val page = ComponentPage(PageRuntime.rocket)
        SbModal.ref("checkout").element(ModalProps("Checkout", "Pay now"), page)
        assertTrue(
          page.scriptTags() ==
            """<script type="module" src="https://cdn.example.com/starbase@1.2.3/modal.js" integrity="sha384-abc" crossorigin="anonymous"></script>"""
        ) &&
        assertTrue(
          page.scriptTags(Some("nonce-9")) ==
            """<script type="module" src="https://cdn.example.com/starbase@1.2.3/modal.js" integrity="sha384-abc" crossorigin="anonymous" nonce="nonce-9"></script>"""
        )
      },
      test("external removal renders DOM removal plus namespace cleanup") {
        val result =
          DatastarEvent.removeComponent(SbModal.ref("m1"), CssSelector.id("m1")).renderSSE
        assertTrue(
          result ==
            "event: datastar-patch-elements\n" +
            "data: selector #m1\n" +
            "data: mode remove\n" +
            "data: elements \n" +
            "\n" +
            "event: datastar-patch-signals\n" +
            "data: signals {\"_c_sb_00002dmodal_m1\":null}\n" +
            "\n"
        )
      }
    )
  )
}
