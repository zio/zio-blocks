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

import zio.blocks.chunk.Chunk
import zio.blocks.html._

/**
 * An imported (third-party custom element) component descriptor.
 *
 * Existing JS components are imported through this descriptor (or the
 * [[Component.external]] factory for prop/codec-simple wrappers): tag, pinned
 * module assets, slot/event contracts, and the runtime requirement are all
 * explicit metadata. No structured event payload and no script dependency is
 * ever inferred (for example from a Rocket manifest); authors declare them.
 *
 * Consumers call the same `ref`/`element`/update interface as for first-party
 * definitions: `ref(key).element(props)` renders the host custom element with
 * its public props surface, and `ref.patch` / `DatastarEvent.patchComponent`
 * address ONLY declared public update bindings (locals bound in [[view]]).
 * Props stay the default public surface; arbitrary assumed private fields are
 * never patched.
 *
 * An imported component may own its internal DOM: when [[ownsInternals]] is
 * true, Scala owns the host attributes and the provided slot content while the
 * component owns everything inside its shadow boundary. This ownership is
 * explicit metadata, not a mode that silently lets two renderers manage the
 * same subtree — element patches target the host and its slots, never the owned
 * internals.
 *
 * Rendering never installs browser assets: [[assets]] are contributed to the
 * page for the application bootstrap to place via [[ComponentPage.scriptTags]],
 * and rendering on a page whose runtime does not satisfy [[requiredRuntime]]
 * fails validation with a diagnostic.
 *
 * {{{
 * import zio.blocks.chunk.Chunk
 * import zio.blocks.html._
 *
 * case class ModalProps(title: String, body: Dom)
 *
 * object SbModal extends ExternalComponent[ModalProps]("sb-modal") {
 *   val assets: List[PinnedModule] =
 *     List(PinnedModule("https://cdn.example.com/starbase@1.2.3/modal.js", Some("sha384-...")))
 *
 *   override val slotNames: Set[String] =
 *     Set("default", "footer")
 *
 *   override val eventContracts: Map[String, String] =
 *     Map("sb-close" -> "empty payload", "sb-change" -> """{"value": string, "rev": number}""")
 *
 *   val open = Signal.local[Boolean]("open", false)
 *
 *   override def hostAttributes(props: ModalProps)(implicit scope: ComponentScope[Owner]): Chunk[Dom.Attribute] =
 *     Chunk(id := props.title)
 *
 *   def view(props: ModalProps)(implicit scope: ComponentScope[Owner]): Dom =
 *     div(dataBind(scope.bind(open)), props.body)
 * }
 *
 * val modal = SbModal.ref("checkout-modal")
 * modal.element(ModalProps("Checkout", div("Pay now")), ComponentPage(PageRuntime.rocket))
 * }}}
 *
 * @param tag
 *   the custom element tag rendered as the host element
 */
abstract class ExternalComponent[P](tag: String) extends Component[P](tag) {

  /**
   * The browser runtime this imported component requires. Defaults to
   * [[PageRuntime.rocket]]; override to [[PageRuntime.datastar]] only for
   * wrappers whose custom element genuinely upgrades without Rocket.
   */
  override def requiredRuntime: PageRuntime = PageRuntime.rocket

  /**
   * The pinned browser modules that provide this custom element.
   *
   * Required (non-empty) whenever [[requiredRuntime]] includes Rocket: the
   * modules are contributed to the page for bootstrap placement and never
   * fetched by pure render. URLs must be fully pinned (exact version) and
   * should carry Subresource Integrity hashes.
   */
  def assets: List[PinnedModule]

  /**
   * Whether the imported component owns its internal DOM. When true, Scala owns
   * the host attributes and the provided slot content only; element patches
   * must target the host and its slots, never the owned internals, so the two
   * renderers never manage the same subtree.
   */
  def ownsInternals: Boolean = true

  /** The named slots this component accepts slot content for. */
  def slotNames: Set[String] = Set.empty

  /**
   * The DOM events this component emits, mapped to their documented payload
   * shape. Payloads are explicit contract strings (for example a JSON sketch);
   * they are never inferred from manifests.
   */
  def eventContracts: Map[String, String] = Map.empty

  /**
   * Encodes the public props surface onto host attributes explicitly. Authors
   * serialize each public prop here; nothing is derived automatically, so prop
   * codecs stay visible at the call site.
   */
  def hostAttributes(props: P)(implicit scope: ComponentScope[Owner]): Chunk[Dom.Attribute] = {
    val _ = (props, scope)
    Chunk.empty[Dom.Attribute]
  }

  override protected def componentAssets: List[PinnedModule] = assets

  override private[datastar] def renderInstance(
    props: P,
    segment: String,
    page: ComponentPage,
    parentKey: Option[String]
  ): Dom = {
    if (requiredRuntime.includesRocket && assets.isEmpty)
      throw new IllegalArgumentException(
        s"External component '$tag' requires the Rocket runtime but declares no pinned module assets. " +
          s"Declare the exact module URLs (with integrity hashes) in `assets`; script dependencies are never inferred."
      )
    val rawKey    = parentKey.fold(segment)(parent => parent + "/" + segment)
    val namespace = ComponentKey.namespaceFor(tag, rawKey)
    page.register(namespace, rawKey, requiredRuntime, componentAssets)
    implicit val scope: ComponentScope[Owner] = new ComponentScope[Owner](this, namespace, rawKey, page)
    val content                               = view(props)(using scope)
    // Read host attributes before the init snapshot: hostAttributes may bind
    // further public update bindings, and every bound default must initialize once.
    val host = hostAttributes(props)
    val init = scope.initAttribute.fold(Chunk.empty[Dom.Attribute])(attr => Chunk(attr))
    Dom.Element.Generic(tag, init ++ host, Chunk(content))
  }
}
