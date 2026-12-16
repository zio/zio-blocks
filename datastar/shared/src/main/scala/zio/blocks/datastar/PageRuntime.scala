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
 * The browser runtime a page runs under.
 *
 * [[PageRuntime.datastar]] is the default: pages serve Datastar core only and
 * never fetch the Rocket bundle. [[PageRuntime.rocket]] is explicit opt-in for
 * pages that host Rocket-backed components: the Rocket bundle (which includes
 * Datastar) is installed INSTEAD OF Datastar core, never both, and never after
 * core has initialized — switching runtimes requires navigation or
 * reinitialization under the explicitly selected runtime.
 *
 * Pure component rendering never installs browser assets and never fetches
 * remote scripts: a component that requires Rocket fails validation on a core
 * page (see [[ComponentPage]]) with a diagnostic instead of silently injecting
 * the bundle. Pinned module markup belongs to page/bootstrap integration via
 * [[ComponentPage.scriptTags]], which the application places explicitly
 * (honoring its CSP nonce).
 *
 * {{{
 * val corePage   = ComponentPage() // PageRuntime.datastar
 * val rocketPage = ComponentPage(PageRuntime.rocket)
 * }}}
 */
sealed abstract class PageRuntime(val name: String, val includesRocket: Boolean) extends Product with Serializable

object PageRuntime {

  /**
   * The default runtime: Datastar core only. Core pages fetch no Rocket assets;
   * [[ComponentPage.scriptTags]] on a core-only page renders the empty string.
   */
  case object datastar extends PageRuntime("datastar", false)

  /**
   * Explicit opt-in runtime for pages hosting Rocket-backed components.
   * Installs the Rocket bundle INSTEAD OF Datastar core, never both.
   */
  case object rocket extends PageRuntime("rocket", true)
}

/**
 * One explicitly pinned browser module owned by page/bootstrap integration.
 *
 * No script dependency is ever inferred (for example from a Rocket manifest):
 * every module URL, its Subresource Integrity hash, and its placement on the
 * page are explicit application metadata. [[ComponentPage.scriptTags]] renders
 * these as `<script type="module">` tags; component `view` rendering never
 * emits them, so pure render never fetches remote scripts.
 *
 * @param url
 *   the fully pinned module URL (including the exact version)
 * @param integrity
 *   the Subresource Integrity hash (for example `sha384-...`); rendered as the
 *   `integrity` attribute with `crossorigin="anonymous"` when present
 */
final class PinnedModule private (val url: String, val integrity: Option[String]) {

  override def equals(other: Any): Boolean = other match {
    case that: PinnedModule => url == that.url && integrity == that.integrity
    case _                  => false
  }

  override def hashCode: Int = 31 * url.hashCode + integrity.hashCode

  override def toString: String =
    s"PinnedModule($url, ${integrity.getOrElse("no-integrity")})"
}

object PinnedModule {

  /**
   * Pins one browser module to an exact URL with an optional integrity hash.
   *
   * @throws IllegalArgumentException
   *   if `url` is empty (dependencies must be explicit) or `integrity` is
   *   present but empty
   */
  def apply(url: String, integrity: Option[String] = None): PinnedModule = {
    if (url == null || url.isEmpty)
      throw new IllegalArgumentException(
        "Invalid pinned module URL ''. Module dependencies must be explicit pinned URLs."
      )
    integrity.foreach { hash =>
      if (hash.isEmpty)
        throw new IllegalArgumentException(
          s"Invalid empty integrity hash for module '$url'. Supply the SRI hash or omit it."
        )
    }
    new PinnedModule(url, integrity)
  }
}
