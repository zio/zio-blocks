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
 * Tracks the component instances rendered on one page.
 *
 * A page runs under one [[PageRuntime]]: [[PageRuntime.datastar]] (the default,
 * Datastar core only) or [[PageRuntime.rocket]] (explicit opt-in). Rendering a
 * Rocket-required component on a core page throws [[IllegalArgumentException]]
 * with a diagnostic — a Rocket component can never silently upgrade a running
 * core-only page by injecting the bundle. Re-render a component under the other
 * runtime only through navigation/reinitialization with a freshly selected
 * runtime.
 *
 * A page also rejects duplicate instance keys: rendering two instances under
 * the same raw key (or rendering the same instance twice) throws
 * [[IllegalArgumentException]]. Re-renders intended as SSE patch fragments must
 * use a fresh page (or the standalone `element(props)` call, which creates one
 * internally) with a matching runtime, and validate instance-targeted patches
 * with [[validate]] before sending them.
 *
 * Pure rendering never installs browser assets. Pinned module markup for the
 * page's Rocket-backed components is collected during rendering and exposed
 * through [[scriptTags]] for the application bootstrap to place explicitly
 * (honoring its CSP nonce); on a core-only page it renders the empty string.
 *
 * {{{
 * import zio.blocks.html._
 *
 * case class EditorProps(replyId: String, initialText: String, version: Long)
 *
 * object ReplyEditor extends Component[EditorProps]("reply-editor") {
 *   def view(props: EditorProps)(implicit scope: Scope): Dom = div(props.initialText)
 * }
 *
 * val page     = ComponentPage()
 * val composer = ReplyEditor.ref("compose-thread-8")
 * composer.element(EditorProps("", "", 0L), page) // registers "compose-thread-8"
 * composer.element(EditorProps("", "", 0L), page) // throws: duplicate instance
 * }}}
 *
 * The one-argument `element(props)` overload always builds a fresh page
 * internally (see `ComponentRef.element`); it never registers into an existing
 * page.
 */
final class ComponentPage private (val runtime: PageRuntime) {
  private val namespaces = new java.util.HashSet[String]()
  private val keyOwners  = new java.util.HashMap[String, String]()
  private var modules    = List.empty[PinnedModule]

  private[datastar] def register(
    namespace: String,
    rawKey: String,
    required: PageRuntime,
    assets: List[PinnedModule]
  ): Unit = {
    if (required.includesRocket && !runtime.includesRocket)
      throw new IllegalArgumentException(
        s"Component instance '$rawKey' requires the Rocket runtime, but this page runs under the Datastar core runtime. " +
          s"Render it on a ComponentPage(PageRuntime.rocket) instead; switching runtimes requires navigation/reinitialization, " +
          s"a Rocket component cannot silently upgrade a running core-only page."
      )
    if (!namespaces.add(namespace))
      throw new IllegalArgumentException(
        s"Duplicate component instance '$rawKey'. This instance was already rendered on this page; use a fresh ComponentPage for patch fragments."
      )
    else {
      val owner = keyOwners.get(rawKey)
      if (owner != null && owner != namespace)
        throw new IllegalArgumentException(
          s"Duplicate component key '$rawKey'. Keys must be unique within the page."
        )
      else keyOwners.put(rawKey, namespace)
    }
    var rest = assets
    while (rest.nonEmpty) {
      val module = rest.head
      if (!modules.exists(_.url == module.url)) modules = modules :+ module
      rest = rest.tail
    }
  }

  /**
   * Validates that an instance-targeted patch for `ref` may be sent to a client
   * serving this page.
   *
   * Call this before sending SSE fragments that address one mounted instance
   * (see `DatastarEvent.patchComponent` / `removeComponent`, or their
   * `validateOn` chaining): a Rocket-required reference on a core page throws
   * [[IllegalArgumentException]] with the same diagnostic as rendering, so a
   * mismatched fragment is rejected instead of patching a page that cannot
   * resolve it.
   */
  def validate(ref: ComponentRef[?]): Unit =
    if (ref.requiredRuntime.includesRocket && !runtime.includesRocket)
      throw new IllegalArgumentException(
        s"Component instance '${ref.key}' requires the Rocket runtime, but this page runs under the Datastar core runtime. " +
          s"Render it on a ComponentPage(PageRuntime.rocket) instead; switching runtimes requires navigation/reinitialization, " +
          s"a Rocket component cannot silently upgrade a running core-only page."
      )

  /**
   * Renders the page's pinned browser modules as `<script type="module">` tags,
   * deduplicated by URL.
   *
   * This is bootstrap-owned markup: the application places the result in its
   * page shell explicitly (supplying its CSP `nonce`). Component `view`
   * rendering never emits these tags, so pure render never fetches remote
   * scripts — and on a core-only page this renders the empty string, which is
   * the assertion that core pages fetch no Rocket assets.
   */
  def scriptTags(nonce: Option[String] = None): String = {
    val sb   = new java.lang.StringBuilder(128)
    var rest = modules
    while (rest.nonEmpty) {
      val module = rest.head
      sb.append("""<script type="module" src="""")
      appendEscaped(sb, module.url)
      sb.append('"')
      module.integrity.foreach { hash =>
        sb.append(""" integrity="""")
        appendEscaped(sb, hash)
        sb.append("""" crossorigin="anonymous"""")
      }
      nonce.foreach { value =>
        sb.append(""" nonce="""")
        appendEscaped(sb, value)
        sb.append('"')
      }
      sb.append("></script>")
      rest = rest.tail
    }
    sb.toString
  }

  private def appendEscaped(sb: java.lang.StringBuilder, value: String): Unit = {
    var i = 0
    while (i < value.length) {
      val c = value.charAt(i)
      if (c == '&') sb.append("&amp;")
      else if (c == '<') sb.append("&lt;")
      else if (c == '>') sb.append("&gt;")
      else if (c == '"') sb.append("&quot;")
      else sb.append(c)
      i += 1
    }
  }
}

object ComponentPage {

  /** Creates an empty page render context under the Datastar core runtime. */
  def apply(): ComponentPage = new ComponentPage(PageRuntime.datastar)

  /**
   * Creates an empty page render context under an explicitly selected runtime.
   * Pass [[PageRuntime.rocket]] for pages hosting Rocket-backed components; the
   * Rocket bundle is then installed INSTEAD OF Datastar core, never both.
   */
  def apply(runtime: PageRuntime): ComponentPage = new ComponentPage(runtime)
}
