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

/**
 * The render scope for one component instance.
 *
 * A scope binds the owning component's [[LocalSignal]] declarations to ordinary
 * [[Signal]] handles via [[bind]] before any `Dom`/`Js` is constructed:
 * `Dom.Attribute` values erase scope evidence, so binding after lowering would
 * lose instance identity. Bound names are deterministic (`<namespace>.<local>`,
 * where the namespace is derived from the component tag and instance key) and
 * known to the server without any browser round trip.
 *
 * Bound declarations that carry a default value are collected in bind order and
 * rendered by the enclosing `element` call as a single
 * `data-signals__ifmissing` initialization attribute, so slots initialize once
 * without resetting existing input. Each instance serializes its own defaults
 * independently.
 *
 * Nested child components render under their own scope: use [[childKey]] to
 * derive a child key from this instance's key, or [[nest]] to render a child
 * reference directly. Binding a foreign component's declaration in this scope
 * throws [[IllegalArgumentException]]; deliberately passing an already-bound
 * parent handle into a child view is an explicit capability, not accidental
 * rebinding.
 */
final class ComponentScope[Owner] private[datastar] (
  private[datastar] val ownerRef: AnyRef,
  val namespace: String,
  val key: String,
  val page: ComponentPage
) {
  private var boundInitials: Map[String, Option[String]] = Map.empty
  private var initialEntries: List[(String, String)]     = Nil

  /**
   * Binds a local declaration of the owning component to the ordinary typed
   * signal handle for this instance.
   *
   * Binding the same local name twice is idempotent only when both declarations
   * carry the same default; conflicting defaults throw, so two declarations can
   * never silently share one signal slot with ambiguous initialization.
   *
   * @throws IllegalArgumentException
   *   if `local` was declared by a different component, or if this scope
   *   already bound the same local name with a differing default
   */
  def bind[A](local: LocalSignal[A, Owner]): Signal[A] = {
    if (local.ownerRef ne ownerRef)
      throw new IllegalArgumentException(
        s"Local signal '${local.name}' does not belong to the component instance '$key'. " +
          "Nested child components render under their own scope; bind only declarations of the owning component."
      )
    val boundName = namespace + "." + local.name
    boundInitials.get(local.name) match {
      case Some(previous) =>
        if (previous != local.initialJson)
          throw new IllegalArgumentException(
            s"Local signal '${local.name}' was already bound on component instance '$key' with a differing default. " +
              "Two declarations must not share one local name with conflicting initialization."
          )
      case None =>
        boundInitials = boundInitials + (local.name -> local.initialJson)
        local.initialJson.foreach(json => initialEntries = initialEntries :+ (boundName -> json))
    }
    Signal.checkedApply[A](boundName)
  }

  /**
   * Builds a typed core-only submit operation for this instance scope.
   *
   * Use the result directly in `dataOn.submit` positions; the declared `inputs`
   * are the bound fields the submit carries, for the endpoint to decode into a
   * validated typed request (see [[Submission]]). Prevents the default native
   * submission only when the enhanced transport is active; native form fallback
   * needs explicit action/method and successful field names.
   *
   * @throws IllegalArgumentException
   *   if `path` is empty or contains quotes, backslashes, or line breaks
   */
  def submit(path: String, first: Signal[?], rest: Signal[?]*): SubmitOperation =
    SubmitOperation(path, first.name :: rest.toList.map(_.name))

  /**
   * Builds a typed core-only submit operation from local declarations.
   *
   * Sugar for binding each declaration with [[bind]] (so `__ifmissing`
   * registration still happens) and submitting the bound handles; the recorded
   * `inputs` are the bound names. The existing `submit(path, Signal, Signal*)`
   * overload stays for already-bound handles.
   *
   * @throws IllegalArgumentException
   *   if `path` is empty or contains quotes, backslashes, or line breaks
   */
  def submit(path: String, first: LocalSignal[?, Owner], rest: LocalSignal[?, Owner]*): SubmitOperation =
    SubmitOperation(path, bind(first).name :: rest.toList.map(local => bind(local).name))

  /**
   * Derives a nested child key from this instance's key.
   *
   * For example, an instance keyed `edit-reply-17` deriving segment `toolbar`
   * produces `edit-reply-17/toolbar`.
   */
  def childKey(segment: String): String = {
    ComponentKey.requireValid(segment)
    key + "/" + segment
  }

  /**
   * Renders a child component reference nested under this instance.
   *
   * The reference's key is treated as a segment relative to this instance's key
   * (see [[childKey]]) and the child registers into this scope's page, so
   * page-wide key uniqueness covers nested instances.
   */
  def nest[P](child: ComponentRef[P], props: P): Dom =
    child.renderNested(props, page, key)

  private[datastar] def initAttribute: Option[Dom.Attribute] =
    if (initialEntries.isEmpty) None
    else {
      val sb = new java.lang.StringBuilder(64)
      sb.append('{')
      var first = true
      var rest  = initialEntries
      while (rest.nonEmpty) {
        val (name, json) = rest.head
        if (!first) sb.append(", ")
        first = false
        DatastarStringEscape.appendQuotedString(sb, name)
        sb.append(": ").append(json)
        rest = rest.tail
      }
      sb.append('}')
      Some(
        Dom.Attribute.KeyValue(
          "data-signals__ifmissing",
          Dom.AttributeValue.StringValue(sb.toString)
        )
      )
    }
}
