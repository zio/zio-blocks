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
 * A reusable server rendering definition plus declared state.
 *
 * Declare local state with [[Signal.local]] inside the definition body; the
 * declaration context guarantees each `LocalSignal` belongs to exactly one
 * component. Implement [[view]] with an instance [[ComponentScope]] to bind
 * those declarations to ordinary [[Signal]] handles before constructing `Dom`.
 *
 * {{{
 * import zio.blocks.html._
 *
 * case class EditorProps(replyId: String, initialText: String, version: Long)
 *
 * object ReplyEditor extends Component[EditorProps]("reply-editor") {
 *   val draft    = Signal.local[String]("draft", "")
 *   val expanded = Signal.local[Boolean]("expanded", false)
 *
 *   def view(props: EditorProps)(implicit scope: Scope): Dom =
 *     div(dataBind(draft), dataShow := expanded)
 * }
 *
 * val edit17 = ReplyEditor.ref("edit-reply-17")
 * edit17.element(EditorProps("17", "Original reply", 4L))
 * }}}
 *
 * Rendering never installs browser assets. Instance namespaces
 * (`_c_<tag>_<key>`) are underscore-rooted, deterministic from the component
 * tag and instance key, and known to the server; the core-only path involves no
 * additional runtime.
 *
 * A definition declares the browser runtime it requires through
 * [[requiredRuntime]]: [[PageRuntime.datastar]] (the default, Datastar core
 * only) keeps first-party SSR core-capable, while Rocket-backed or imported
 * definitions require [[PageRuntime.rocket]] explicitly. Rendering on a page
 * whose runtime does not satisfy the requirement fails validation with a
 * diagnostic (see [[ComponentPage]]) instead of silently injecting the bundle.
 *
 * @param tag
 *   the host element tag rendered around the component content
 */
abstract class Component[P](val tag: String) {
  if (tag == null || tag.isEmpty)
    throw new IllegalArgumentException(s"Invalid component tag '$tag'. Tags must be non-empty.")

  /** Brand tying this definition's declarations to its render scopes. */
  type Owner

  /**
   * Ergonomic alias for this definition's render scope, so views read
   * `def view(props: P)(implicit scope: Scope): Dom`.
   */
  type Scope = ComponentScope[Owner]

  /**
   * The browser runtime this definition requires.
   *
   * Defaults to [[PageRuntime.datastar]] so first-party SSR stays core-capable
   * unless the author explicitly requests Rocket behavior. Rocket-backed and
   * imported definitions (see [[ExternalComponent]]) override this to
   * [[PageRuntime.rocket]].
   */
  def requiredRuntime: PageRuntime = PageRuntime.datastar

  /**
   * Pinned browser modules contributed to the page; core components add none.
   */
  protected def componentAssets: List[PinnedModule] = Nil

  /** Declaration context for [[Signal.local]]; available only in subclasses. */
  protected implicit def componentOwner: ComponentOwner { type O = Owner } =
    new ComponentOwner {
      type O = Owner
      private[datastar] def ownerRef: AnyRef = Component.this
    }

  /**
   * Renders the component content for `props`.
   *
   * Local declarations resolve automatically in `Dom` positions (through the
   * implicit scope) and may also be bound explicitly with `scope.bind` (or the
   * `local.bind` sugar) beforehand; `Dom.Attribute` values erase scope
   * evidence, so binding after lowering would lose instance identity.
   */
  def view(props: P)(implicit scope: ComponentScope[Owner]): Dom

  /**
   * Creates an instance reference for `key`.
   *
   * Keys identify a surface, not just a domain entity: two editors for the same
   * reply require distinct keys. Keys must be unique within the rendered page
   * (see [[ComponentPage]]).
   */
  def ref(key: String): ComponentRef[P] = {
    val validated = ComponentKey(key).raw
    val self      = this
    new ComponentRef[P](
      tag,
      validated,
      this,
      requiredRuntime,
      (props: P, page: ComponentPage, parentKey: Option[String]) =>
        self.renderInstance(props, validated, page, parentKey)
    )
  }

  private[datastar] def renderInstance(
    props: P,
    segment: String,
    page: ComponentPage,
    parentKey: Option[String]
  ): Dom = {
    val rawKey    = parentKey.fold(segment)(parent => parent + "/" + segment)
    val namespace = ComponentKey.namespaceFor(tag, rawKey)
    page.register(namespace, rawKey, requiredRuntime, componentAssets)
    val scope   = new ComponentScope[Owner](this, namespace, rawKey, page)
    val content = view(props)(using scope)
    val attrs   = scope.initAttribute.fold(Chunk.empty[Dom.Attribute])(attr => Chunk(attr))
    Dom.Element.Generic(tag, attrs, Chunk(content))
  }
}

/**
 * Factories for component definitions.
 */
object Component {

  /**
   * Describes an imported (third-party custom element) component.
   *
   * The descriptor carries explicit metadata only — tag, pinned module assets,
   * slot/event contracts, and the runtime requirement — and renders through the
   * same `ref`/`element`/update interface as first-party definitions. No
   * structured event payload or script dependency is ever inferred;
   * `hostAttributes`/`view` encode the public props surface explicitly, so
   * props stay the default public surface for updates.
   *
   * Definitions that declare local update bindings or richer host rendering
   * should subclass [[ExternalComponent]] directly instead.
   *
   * Limitation: factory wrappers cannot declare [[LocalSignal]]s (the
   * definition brand is fixed with no declaration context), so `ref.patch` on a
   * factory wrapper reference always throws [[IllegalArgumentException]];
   * update factory-built instances through re-rendered props instead.
   */
  def external[P](
    tag: String,
    assets: List[PinnedModule],
    slotNames: Set[String] = Set.empty,
    eventContracts: Map[String, String] = Map.empty,
    requiredRuntime: PageRuntime = PageRuntime.rocket,
    ownsInternals: Boolean = true,
    hostAttributes: P => Chunk[Dom.Attribute] = (_: P) => Chunk.empty[Dom.Attribute],
    view: P => Dom = (_: P) => Dom.Empty
  ): ExternalComponent[P] = {
    val capturedAssets    = assets
    val capturedSlots     = slotNames
    val capturedEvents    = eventContracts
    val capturedRuntime   = requiredRuntime
    val capturedOwns      = ownsInternals
    val capturedHostAttrs = hostAttributes
    val capturedView      = view
    new ExternalComponent[P](tag) {
      type Owner = Any

      def assets: List[PinnedModule]                   = capturedAssets
      override def slotNames: Set[String]              = capturedSlots
      override def eventContracts: Map[String, String] = capturedEvents
      override def requiredRuntime: PageRuntime        = capturedRuntime
      override def ownsInternals: Boolean              = capturedOwns

      override def hostAttributes(
        props: P
      )(implicit scope: ComponentScope[Any]): Chunk[Dom.Attribute] = {
        val _ = scope
        capturedHostAttrs(props)
      }

      def view(props: P)(implicit scope: ComponentScope[Any]): Dom = {
        val _ = scope
        capturedView(props)
      }
    }
  }
}

/**
 * A component definition plus an application-owned validated instance key.
 *
 * Build an instance's element with [[ComponentRef.element]]; addressing public
 * inputs and binding declared locals happens through the owning definition and
 * its render scope.
 */
final class ComponentRef[P] private[datastar] (
  val tag: String,
  val key: String,
  private[datastar] val ownerRef: AnyRef,
  val requiredRuntime: PageRuntime,
  private[datastar] val render: (P, ComponentPage, Option[String]) => Dom
) {

  /**
   * The deterministic bound-signal namespace for this instance
   * (`_c_<tag>_<key>`).
   *
   * For nested instances address the full derived key (see
   * [[ComponentScope.childKey]]); the namespace encodes the whole path, so it
   * stays unique per mounted instance.
   */
  val namespace: String = ComponentKey.namespaceFor(tag, key)

  /**
   * Resolves a local declaration update to the page signal update for this
   * instance.
   *
   * The bound path (`<namespace>.<local>`) is computed server-side from the
   * component tag and instance key — no browser namespace discovery — so the
   * resulting [[SignalUpdate]] targets only this mounted instance. Sibling
   * instances keep distinct paths and are never patched (broadcast isolation).
   *
   * {{{
   * import zio.blocks.html._
   *
   * object ReplyEditor extends Component[String]("reply-editor") {
   *   val draft = Signal.local[String]("draft", "")
   *   def view(props: String)(implicit scope: Scope): Dom = div(dataBind(draft))
   * }
   *
   * val update = ReplyEditor.ref("edit-reply-17").patch(ReplyEditor.draft := "x")
   * DatastarEvent.patchSignals(update).renderSSE
   * }}}
   *
   * @throws IllegalArgumentException
   *   if `update` was declared by a different component
   */
  def patch[A, O](update: LocalSignalUpdate[A, O]): SignalUpdate[A] = {
    if (update.local.ownerRef ne ownerRef)
      throw new IllegalArgumentException(
        s"Local signal '${update.local.name}' does not belong to component '$tag' instance '$key'. " +
          "Patch only declarations of the component that created this reference."
      )
    new SignalUpdate[A](namespace + "." + update.local.name, update.serialized)
  }

  /**
   * Renders this instance standalone with a fresh page context.
   *
   * Nested children rendered through the instance scope share that fresh
   * context, so duplicate keys within one element tree are still rejected.
   */
  def element(props: P): Dom =
    render(props, ComponentPage(), None)

  /**
   * Renders this instance into `page`, registering its key for page-wide
   * uniqueness validation.
   */
  def element(props: P, page: ComponentPage): Dom =
    render(props, page, None)

  private[datastar] def renderNested(props: P, page: ComponentPage, parentKey: String): Dom =
    render(props, page, Some(parentKey))
}
