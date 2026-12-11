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
import zio.blocks.maybe.Maybe
import zio.http.ServerSentEvent

/**
 * A Datastar server-sent event: a message that patches elements or signals in
 * the browser page. Build one in a server endpoint that streams
 * `text/event-stream`, and write the text that `renderSSE` returns to the
 * response body.
 *
 * The companion's constructors, [[DatastarEvent.patchElements]],
 * [[DatastarEvent.patchSignals]], [[DatastarEvent.patchSignalsRaw]],
 * [[DatastarEvent.executeScript]] and [[DatastarEvent.removeElements]], return
 * builders, not `DatastarEvent` values. Each builder option adds one field to
 * the event (`selector`, `mode`, `useViewTransition`, `namespace`, `id`,
 * `retry`, ...), and the builder's `renderSSE` writes the event in the SSE wire
 * format, ending with the blank line that closes it, so the strings of several
 * events can be concatenated into one stream.
 *
 * {{{
 * import zio.blocks.html._
 *
 * val count = Signal[Int]("count")
 *
 * DatastarEvent.patchSignals(count := 42).eventId("evt-1").renderSSE
 * // "event: datastar-patch-signals\nid: evt-1\ndata: signals {\"count\":42}\n\n"
 *
 * DatastarEvent.patchElements(li("Widget")).selector(CssSelector.id("results")).mode(ElementPatchMode.Append).renderSSE
 * // "event: datastar-patch-elements\ndata: selector #results\ndata: mode append\ndata: elements <li>Widget</li>\n\n"
 * }}}
 *
 * @see
 *   [[https://zioblocks.com/reference/datastar/sse/ Server-Sent Events]]
 */
sealed trait DatastarEvent {

  /**
   * Renders this event in the SSE wire format, ending with a blank line.
   *
   * @throws java.lang.IllegalArgumentException
   *   if the event id contains CR or LF, or the retry delay is negative
   */
  def renderSSE: String

  /**
   * Returns the exact UTF-8 bytes of [[renderSSE]]. The built-in
   * implementations build the whole-event string with [[renderSSE]] and then
   * encode it with `String#getBytes` using UTF-8.
   */
  def renderSSEBytes: Array[Byte]
}

/**
 * Constructors for Datastar events. Each returns a builder whose options set
 * the event's fields and whose `renderSSE` renders it.
 */
object DatastarEvent {

  private final case class PatchElements(
    elements: Dom,
    selector: Maybe[CssSelector],
    mode: ElementPatchMode,
    useViewTransition: Boolean,
    namespace: Maybe[String],
    eventId: Maybe[String],
    retryMillis: Maybe[Long]
  ) extends DatastarEvent {

    def renderSSE: String = {
      val sb = new java.lang.StringBuilder(256)
      selector.foreach(s => sb.append("selector ").append(requireSingleLine(s.render, "selector")).append('\n'))
      if (mode != ElementPatchMode.Outer) sb.append("mode ").append(mode.render).append('\n')
      if (useViewTransition) sb.append("useViewTransition true\n")
      namespace.foreach(ns => sb.append("namespace ").append(requireSingleLine(ns, "namespace")).append('\n'))
      sb.append(prefixedLines("elements", elements.renderMinified))
      val data        = sb.toString
      val sse         = ServerSentEvent(data, EventType.PatchElements.render)
      val withEventId = eventId.fold(sse)(sse.id)
      retryMillis.fold(withEventId)(withEventId.retry).render
    }

    def renderSSEBytes: Array[Byte] =
      renderSSE.getBytes(java.nio.charset.StandardCharsets.UTF_8)
  }

  private final case class PatchSignals(
    signalsJson: String,
    onlyIfMissing: Boolean,
    eventId: Maybe[String],
    retryMillis: Maybe[Long]
  ) extends DatastarEvent {

    def renderSSE: String = {
      val sb = new java.lang.StringBuilder(128)
      if (onlyIfMissing) sb.append("onlyIfMissing true\n")
      sb.append(prefixedLines("signals", signalsJson))
      val data        = sb.toString
      val sse         = ServerSentEvent(data, EventType.PatchSignals.render)
      val withEventId = eventId.fold(sse)(sse.id)
      retryMillis.fold(withEventId)(withEventId.retry).render
    }

    def renderSSEBytes: Array[Byte] =
      renderSSE.getBytes(java.nio.charset.StandardCharsets.UTF_8)
  }

  /**
   * Builds a `datastar-patch-elements` event, which inserts, replaces or
   * removes elements in the page. Each option returns a new builder; calling an
   * option again replaces its earlier value. `renderSSE` renders the event.
   */
  final class PatchElementsBuilder private[DatastarEvent] (
    private val elements: Dom,
    private val selector: Maybe[CssSelector],
    private val mode: ElementPatchMode,
    private val useViewTransition: Boolean,
    private val namespace: Maybe[String],
    private val eventId: Maybe[String],
    private val retryMillis: Maybe[Long]
  ) {

    /**
     * Sets the CSS selector of the target element and adds a `selector` line.
     * Without a selector, Datastar matches each patched element to the page
     * element with the same `id`; that works only in the `Outer` and `Replace`
     * modes, and Datastar rejects a patch in any other mode that has no
     * selector. The selector is written as `s.render` returns it; `renderSSE`
     * throws `java.lang.IllegalArgumentException` if it contains CR or LF. Use
     * selectors from your own code.
     */
    def selector(s: CssSelector): PatchElementsBuilder = {
      ServerSentEvent.validateSingleLineField(s.render, "selector")
      new PatchElementsBuilder(elements, Maybe.present(s), mode, useViewTransition, namespace, eventId, retryMillis)
    }

    /**
     * Sets where the elements go relative to the target and adds a `mode` line.
     * `ElementPatchMode.Outer` is the default and writes no `mode` line.
     */
    def mode(m: ElementPatchMode): PatchElementsBuilder =
      new PatchElementsBuilder(elements, selector, m, useViewTransition, namespace, eventId, retryMillis)

    /**
     * Adds `useViewTransition true`, so Datastar applies the patch inside a
     * view transition where the browser supports the View Transition API.
     */
    def viewTransition: PatchElementsBuilder =
      new PatchElementsBuilder(elements, selector, mode, true, namespace, eventId, retryMillis)

    /**
     * Adds a `namespace` line, `svg` or `mathml` (Datastar's default is `html`,
     * and it rejects other values), for elements that belong to that XML
     * namespace. The value is written as given; `renderSSE` throws
     * `java.lang.IllegalArgumentException` if it contains CR or LF.
     */
    def namespace(ns: String): PatchElementsBuilder =
      new PatchElementsBuilder(
        elements,
        selector,
        mode,
        useViewTransition,
        Maybe.present(ServerSentEvent.validateSingleLineField(ns, "namespace")),
        eventId,
        retryMillis
      )

    /**
     * Sets the SSE `id:` field, which a reconnecting browser sends back in the
     * `Last-Event-ID` header. `renderSSE` throws if the id contains CR or LF.
     */
    def eventId(id: String): PatchElementsBuilder =
      new PatchElementsBuilder(elements, selector, mode, useViewTransition, namespace, Maybe.present(id), retryMillis)

    /**
     * Sets the SSE `retry:` field, the delay in milliseconds before the browser
     * reconnects. `renderSSE` throws if it is negative.
     */
    def retry(millis: Long): PatchElementsBuilder =
      new PatchElementsBuilder(elements, selector, mode, useViewTransition, namespace, eventId, Maybe.present(millis))

    /**
     * Renders the event: the `event:`, `id:` and `retry:` lines, then one
     * `data:` line each for the selector, mode, view transition and namespace
     * that are set, then `data: elements <html>` with the minified HTML, then a
     * blank line. When the HTML spans several lines, each line is sent on its
     * own `data: elements` line, which the browser client joins back together.
     *
     * @throws java.lang.IllegalArgumentException
     *   if the event id, selector or namespace contains CR or LF, or the retry
     *   delay is negative
     */
    def renderSSE: String =
      PatchElements(elements, selector, mode, useViewTransition, namespace, eventId, retryMillis).renderSSE

    /**
     * Returns the UTF-8 bytes of `renderSSE`. It throws the same exceptions as
     * `renderSSE`.
     */
    def renderSSEBytes: Array[Byte] =
      PatchElements(elements, selector, mode, useViewTransition, namespace, eventId, retryMillis).renderSSEBytes
  }

  /**
   * Builds a `datastar-patch-signals` event, which sets signal values in the
   * browser. Each option returns a new builder. `renderSSE` renders the event.
   */
  final class PatchSignalsBuilder private[DatastarEvent] (
    private val signalsJson: String,
    private val emitOnlyIfMissing: Boolean,
    private val eventId: Maybe[String],
    private val retryMillis: Maybe[Long]
  ) {

    /**
     * Adds `onlyIfMissing true`, so Datastar sets only the signals that the
     * page does not have yet, which supplies defaults without overwriting the
     * browser's values.
     */
    def onlyIfMissing: PatchSignalsBuilder =
      new PatchSignalsBuilder(signalsJson, true, eventId, retryMillis)

    /**
     * Sets the SSE `id:` field, which a reconnecting browser sends back in the
     * `Last-Event-ID` header. `renderSSE` throws if the id contains CR or LF.
     */
    def eventId(id: String): PatchSignalsBuilder =
      new PatchSignalsBuilder(signalsJson, emitOnlyIfMissing, Maybe.present(id), retryMillis)

    /**
     * Sets the SSE `retry:` field, the delay in milliseconds before the browser
     * reconnects. `renderSSE` throws if it is negative.
     */
    def retry(millis: Long): PatchSignalsBuilder =
      new PatchSignalsBuilder(signalsJson, emitOnlyIfMissing, eventId, Maybe.present(millis))

    /**
     * Renders the event: the `event:`, `id:` and `retry:` lines, then
     * `data: onlyIfMissing true` when set, then `data: signals <json>`, then a
     * blank line.
     *
     * @throws java.lang.IllegalArgumentException
     *   if the event id contains CR or LF, or the retry delay is negative
     */
    def renderSSE: String =
      PatchSignals(signalsJson, emitOnlyIfMissing, eventId, retryMillis).renderSSE

    /**
     * Returns the UTF-8 bytes of `renderSSE`. It throws the same exceptions as
     * `renderSSE`.
     */
    def renderSSEBytes: Array[Byte] =
      PatchSignals(signalsJson, emitOnlyIfMissing, eventId, retryMillis).renderSSEBytes
  }

  /**
   * Starts a `datastar-patch-elements` event that sends `elements` to the page.
   * With no selector, Datastar morphs each top-level patched element into the
   * page element with the same `id`.
   *
   * The HTML is rendered minified and each line of it is sent on its own
   * `data: elements` line, so line breaks in a text node such as `pre("a\nb")`
   * are preserved by the browser client.
   *
   * {{{
   * import zio.blocks.html._
   *
   * DatastarEvent.patchElements(div(id := "cart", "3 items")).renderSSE
   * // "event: datastar-patch-elements\ndata: elements <div id=\"cart\">3 items</div>\n\n"
   * }}}
   */
  def patchElements(elements: Dom): PatchElementsBuilder =
    new PatchElementsBuilder(
      elements,
      Maybe.absent,
      ElementPatchMode.Outer,
      false,
      Maybe.absent,
      Maybe.absent,
      Maybe.absent
    )

  /**
   * Starts a `datastar-patch-signals` event that sets the given signals. The
   * updates become one JSON object, in argument order, whose values are the
   * JSON that each update's schema produced.
   *
   * {{{
   * import zio.blocks.html._
   *
   * val price    = Signal[Double]("price")
   * val quantity = Signal[Int]("quantity")
   *
   * DatastarEvent.patchSignals(price := 19.99, quantity := 3).renderSSE
   * // "event: datastar-patch-signals\ndata: signals {\"price\":19.99,\"quantity\":3}\n\n"
   * }}}
   */
  def patchSignals(first: SignalUpdate[?], rest: SignalUpdate[?]*): PatchSignalsBuilder =
    new PatchSignalsBuilder(signalsJson(first +: rest), false, Maybe.absent, Maybe.absent)

  /**
   * Starts a `datastar-patch-signals` event whose `signals` value is `json`,
   * written as given and not validated, so validate any value that comes from
   * users. When `json` contains a line break, each line is sent on its own
   * `data: signals` line, which the browser client joins back together before
   * parsing the JSON.
   */
  def patchSignalsRaw(json: String): PatchSignalsBuilder =
    new PatchSignalsBuilder(json, false, Maybe.absent, Maybe.absent)

  /**
   * Patches local signals of one mounted component instance.
   *
   * Each [[LocalSignalUpdate]] is resolved against `ref` to its deterministic
   * bound path (`<namespace>.<local>`), so the emitted `datastar-patch-signals`
   * event targets only that instance; sibling instances are never patched
   * (broadcast isolation). Bound paths are computed server-side from the
   * component tag and instance key — no browser namespace discovery. The
   * payload renders bound paths as nested objects (`{"<namespace>": {"<local>":
   * v}}`) because Datastar's patch-signals merge does not expand dotted keys; a
   * flat dotted key would land as a literal property the bound expressions
   * never read.
   *
   * For nested instances address the full derived key (see
   * [[ComponentScope.childKey]]) when creating the reference.
   *
   * {{{
   * import zio.blocks.html._
   *
   * object ReplyEditor extends Component[String]("reply-editor") {
   *   val draft = Signal.local[String]("draft", "")
   *   def view(props: String)(implicit scope: Scope): Dom = div(dataBind(draft))
   * }
   *
   * DatastarEvent.patchComponent(ReplyEditor.ref("edit-reply-17"), ReplyEditor.draft := "x").renderSSE
   * }}}
   *
   * @throws IllegalArgumentException
   *   if any update was declared by a different component
   */
  def patchComponent[P](
    ref: ComponentRef[P],
    first: LocalSignalUpdate[?, ?],
    rest: LocalSignalUpdate[?, ?]*
  ): PatchComponentBuilder = {
    val resolved: Seq[SignalUpdate[?]] = ref.patch(first) +: rest.map(update => ref.patch(update))
    new PatchComponentBuilder(
      ref.tag,
      ref.key,
      ref.namespace,
      ref.requiredRuntime.includesRocket,
      signalsJson(resolved),
      false,
      Maybe.absent,
      Maybe.absent
    )
  }

  /**
   * An instance-targeted signal patch for one mounted component.
   *
   * Renders the same `datastar-patch-signals` wire format as
   * [[PatchSignalsBuilder]]; the payload paths are the deterministic bound
   * paths resolved by [[patchComponent]]. [[targetTag]], [[targetKey]], and
   * [[targetNamespace]] identify the addressed instance for diagnostics.
   *
   * Fragments that cross a runtime boundary must be validated with
   * [[validateOn]] (or [[ComponentPage.validate]]) before sending: patching a
   * Rocket-required instance on a core page throws with a diagnostic instead of
   * patching a page that cannot resolve the target.
   */
  final class PatchComponentBuilder private[datastar] (
    val targetTag: String,
    val targetKey: String,
    val targetNamespace: String,
    private val targetsRocket: Boolean,
    private val signalsJson: String,
    private val emitOnlyIfMissing: Boolean,
    private val eventId: Maybe[String],
    private val retryMillis: Maybe[Long]
  ) {

    def onlyIfMissing: PatchComponentBuilder =
      new PatchComponentBuilder(
        targetTag,
        targetKey,
        targetNamespace,
        targetsRocket,
        signalsJson,
        true,
        eventId,
        retryMillis
      )

    def eventId(id: String): PatchComponentBuilder =
      new PatchComponentBuilder(
        targetTag,
        targetKey,
        targetNamespace,
        targetsRocket,
        signalsJson,
        emitOnlyIfMissing,
        Maybe.present(id),
        retryMillis
      )

    def retry(millis: Long): PatchComponentBuilder =
      new PatchComponentBuilder(
        targetTag,
        targetKey,
        targetNamespace,
        targetsRocket,
        signalsJson,
        emitOnlyIfMissing,
        eventId,
        Maybe.present(millis)
      )

    /**
     * Validates this fragment against the page the receiving client serves.
     *
     * @throws IllegalArgumentException
     *   if the addressed instance requires the Rocket runtime but `page` runs
     *   under Datastar core
     */
    def validateOn(page: ComponentPage): PatchComponentBuilder = {
      if (targetsRocket && !page.runtime.includesRocket)
        throw new IllegalArgumentException(
          s"Component instance '$targetKey' requires the Rocket runtime, but this page runs under the Datastar core runtime. " +
            s"Render it on a ComponentPage(PageRuntime.rocket) instead; switching runtimes requires navigation/reinitialization, " +
            s"a Rocket component cannot silently upgrade a running core-only page."
        )
      this
    }

    def renderSSE: String =
      PatchSignals(signalsJson, emitOnlyIfMissing, eventId, retryMillis).renderSSE

    /**
     * Returns the UTF-8 bytes of `renderSSE`. It throws the same exceptions as
     * `renderSSE`.
     */
    def renderSSEBytes: Array[Byte] = renderSSE.getBytes(java.nio.charset.StandardCharsets.UTF_8)
  }

  /**
   * A submit confirmation builder.
   *
   * [[renderSSE]] is the unconditional wire form (the status patch);
   * [[resolve]] applies the generation guard against the server's
   * [[SubmissionLedger]].
   */
  final class AcceptBuilder private[datastar] (
    private val submission: Submission,
    private val updates: Seq[SignalUpdate[?]],
    private val eventId: Maybe[String],
    private val retryMillis: Maybe[Long]
  ) {

    def eventId(id: String): AcceptBuilder =
      new AcceptBuilder(submission, updates, Maybe.present(id), retryMillis)

    def retry(millis: Long): AcceptBuilder =
      new AcceptBuilder(submission, updates, eventId, Maybe.present(millis))

    def renderSSE: String =
      PatchSignals(signalsJson(updates), false, eventId, retryMillis).renderSSE

    /**
     * Returns the UTF-8 bytes of `renderSSE`. It throws the same exceptions as
     * `renderSSE`.
     */
    def renderSSEBytes: Array[Byte] = renderSSE.getBytes(java.nio.charset.StandardCharsets.UTF_8)

    /**
     * Guards the confirmation: duplicate requests replay the identical patch,
     * unknown mounts drop without writing, and generations older than the
     * mount's applied high-water mark drop as stale so newer drafts survive.
     */
    def resolve(ledger: SubmissionLedger): SubmissionAck =
      resolveSubmission(submission, accepted = true, signalsJson(updates), eventId, retryMillis, ledger)
  }

  /**
   * A submit rejection builder.
   *
   * [[renderSSE]] is the unconditional wire form (the status patch, typically
   * carrying an error message); [[resolve]] applies the generation guard
   * against the server's [[SubmissionLedger]].
   */
  final class RejectBuilder private[datastar] (
    private val submission: Submission,
    private val updates: Seq[SignalUpdate[?]],
    private val eventId: Maybe[String],
    private val retryMillis: Maybe[Long]
  ) {

    def eventId(id: String): RejectBuilder =
      new RejectBuilder(submission, updates, Maybe.present(id), retryMillis)

    def retry(millis: Long): RejectBuilder =
      new RejectBuilder(submission, updates, eventId, Maybe.present(millis))

    def renderSSE: String =
      PatchSignals(signalsJson(updates), false, eventId, retryMillis).renderSSE

    /**
     * Returns the UTF-8 bytes of `renderSSE`. It throws the same exceptions as
     * `renderSSE`.
     */
    def renderSSEBytes: Array[Byte] = renderSSE.getBytes(java.nio.charset.StandardCharsets.UTF_8)

    /**
     * Guards the rejection: duplicate requests replay the identical patch,
     * unknown mounts drop without writing, and generations older than the
     * mount's applied high-water mark drop as stale so newer drafts survive.
     */
    def resolve(ledger: SubmissionLedger): SubmissionAck =
      resolveSubmission(submission, accepted = false, signalsJson(updates), eventId, retryMillis, ledger)
  }

  private def resolveSubmission(
    submission: Submission,
    accepted: Boolean,
    payload: String,
    eventId: Maybe[String],
    retryMillis: Maybe[Long],
    ledger: SubmissionLedger
  ): SubmissionAck = {
    val verb = if (accepted) "Accepted" else "Rejected"
    // Unknown-mount membership comes first: a recorded `(mountToken, requestId)`
    // pair must never replay into a write for a mount the server never
    // registered, so unregistered mounts always drop before any replay branch.
    if (!ledger.generations.contains(submission.mountToken))
      new SubmissionAck.Dropped(
        s"$verb request '${submission.requestId}' targets unknown mount '${submission.mountToken}'; no signals written."
      )
    else if (ledger.requests.contains((submission.mountToken, submission.requestId)))
      new SubmissionAck.Applied(
        s"$verb duplicate request '${submission.requestId}' for mount '${submission.mountToken}'; replayed identical patch.",
        PatchSignals(payload, false, eventId, retryMillis).renderSSE
      )
    else {
      val applied = ledger.generations(submission.mountToken)
      if (submission.generation < applied)
        new SubmissionAck.Dropped(
          s"$verb request '${submission.requestId}' is stale (generation ${submission.generation} older than applied generation $applied for mount '${submission.mountToken}'); no signals written."
        )
      else
        new SubmissionAck.Applied(
          s"$verb request '${submission.requestId}' for mount '${submission.mountToken}' at generation ${submission.generation}.",
          PatchSignals(payload, false, eventId, retryMillis).renderSSE
        )
    }
  }

  /**
   * Builds a `datastar-patch-elements` event in `remove` mode, which removes
   * the elements that a selector matches. It offers only the options that apply
   * to a removal; each returns a new builder.
   */
  final class RemoveElementsBuilder private[DatastarEvent] (
    private val inner: PatchElementsBuilder
  ) {

    /** Adds `useViewTransition true` to the removal. */
    def viewTransition: RemoveElementsBuilder = new RemoveElementsBuilder(inner.viewTransition)

    /**
     * Adds a `namespace` line. The value is written as given; `renderSSE`
     * throws `java.lang.IllegalArgumentException` if it contains CR or LF.
     */
    def namespace(ns: String): RemoveElementsBuilder = new RemoveElementsBuilder(inner.namespace(ns))

    /**
     * Sets the SSE `id:` field; `renderSSE` throws if it contains CR or LF.
     */
    def eventId(id: String): RemoveElementsBuilder = new RemoveElementsBuilder(inner.eventId(id))

    /**
     * Sets the SSE `retry:` field in milliseconds; `renderSSE` throws if it is
     * negative.
     */
    def retry(millis: Long): RemoveElementsBuilder = new RemoveElementsBuilder(inner.retry(millis))

    /**
     * Renders the event: the `event:`, `id:` and `retry:` lines, then
     * `data: selector ...`, `data: mode remove`, the view transition and
     * namespace lines that are set, an empty `data: elements ` line and a blank
     * line.
     *
     * @throws java.lang.IllegalArgumentException
     *   if the event id, selector or namespace contains CR or LF, or the retry
     *   delay is negative
     */
    def renderSSE: String = inner.renderSSE

    /**
     * Returns the UTF-8 bytes of `renderSSE`. It throws the same exceptions as
     * `renderSSE`.
     */
    def renderSSEBytes: Array[Byte] = inner.renderSSEBytes
  }

  /**
   * Starts an event that removes the elements matching `selector`. The selector
   * is written as `selector.render` returns it; `renderSSE` throws
   * `java.lang.IllegalArgumentException` if it contains CR or LF. Use selectors
   * from your own code.
   *
   * {{{
   * import zio.blocks.html._
   *
   * DatastarEvent.removeElements(CssSelector.id("banner")).renderSSE
   * // "event: datastar-patch-elements\ndata: selector #banner\ndata: mode remove\ndata: elements \n\n"
   * }}}
   */
  def removeElements(selector: CssSelector): RemoveElementsBuilder = {
    ServerSentEvent.validateSingleLineField(selector.render, "selector")
    new RemoveElementsBuilder(
      new PatchElementsBuilder(
        Dom.Empty,
        Maybe.present(selector),
        ElementPatchMode.Remove,
        false,
        Maybe.absent,
        Maybe.absent,
        Maybe.absent
      )
    )
  }

  /**
   * Removes one mounted component instance through the supported removal API.
   *
   * Renders two core-only SSE events and nothing else (no hidden JS lifecycle
   * shim): a `datastar-patch-elements` removal for `selector` (the host element
   * the caller mounted), plus a `datastar-patch-signals` cleanup that nulls the
   * instance namespace root, releasing the owned signal slots. Datastar core
   * has no signal-deletion primitive, so cleanup nulls the namespace root
   * rather than deleting names; full tab state is released on navigation.
   *
   * Removing the host element by any other means (arbitrary external DOM
   * removal) carries no automatic cleanup guarantee: the owned signals stay in
   * place. Fragments that cross a runtime boundary must be validated with
   * [[RemoveComponentBuilder.validateOn]] (or [[ComponentPage.validate]])
   * before sending.
   *
   * {{{
   * import zio.blocks.html._
   *
   * object ReplyEditor extends Component[String]("reply-editor") {
   *   val draft = Signal.local[String]("draft", "")
   *   def view(props: String)(implicit scope: Scope): Dom = div(dataBind(draft))
   * }
   *
   * DatastarEvent.removeComponent(ReplyEditor.ref("edit-reply-17"), CssSelector.id("edit-17")).renderSSE
   * }}}
   */
  def removeComponent(ref: ComponentRef[?], selector: CssSelector): RemoveComponentBuilder = {
    ServerSentEvent.validateSingleLineField(selector.render, "selector")
    new RemoveComponentBuilder(
      ref.tag,
      ref.key,
      ref.namespace,
      ref.requiredRuntime.includesRocket,
      selector,
      false,
      Maybe.absent,
      Maybe.absent,
      Maybe.absent
    )
  }

  /**
   * The supported component removal: DOM removal plus owned-state cleanup,
   * rendered with core operations only.
   *
   * [[renderSSE]] concatenates the removal event and the namespace cleanup
   * event as two blocks of one SSE stream. [[targetTag]], [[targetKey]], and
   * [[targetNamespace]] identify the removed instance for diagnostics.
   */
  final class RemoveComponentBuilder private[datastar] (
    val targetTag: String,
    val targetKey: String,
    val targetNamespace: String,
    private val targetsRocket: Boolean,
    private val selector: CssSelector,
    private val useViewTransition: Boolean,
    private val namespace: Maybe[String],
    private val eventId: Maybe[String],
    private val retryMillis: Maybe[Long]
  ) {

    def viewTransition: RemoveComponentBuilder =
      new RemoveComponentBuilder(
        targetTag,
        targetKey,
        targetNamespace,
        targetsRocket,
        selector,
        true,
        namespace,
        eventId,
        retryMillis
      )

    def namespace(ns: String): RemoveComponentBuilder =
      new RemoveComponentBuilder(
        targetTag,
        targetKey,
        targetNamespace,
        targetsRocket,
        selector,
        useViewTransition,
        Maybe.present(ServerSentEvent.validateSingleLineField(ns, "namespace")),
        eventId,
        retryMillis
      )

    def eventId(id: String): RemoveComponentBuilder =
      new RemoveComponentBuilder(
        targetTag,
        targetKey,
        targetNamespace,
        targetsRocket,
        selector,
        useViewTransition,
        namespace,
        Maybe.present(id),
        retryMillis
      )

    def retry(millis: Long): RemoveComponentBuilder =
      new RemoveComponentBuilder(
        targetTag,
        targetKey,
        targetNamespace,
        targetsRocket,
        selector,
        useViewTransition,
        namespace,
        eventId,
        Maybe.present(millis)
      )

    /**
     * Validates this fragment against the page the receiving client serves.
     *
     * @throws IllegalArgumentException
     *   if the removed instance requires the Rocket runtime but `page` runs
     *   under Datastar core
     */
    def validateOn(page: ComponentPage): RemoveComponentBuilder = {
      if (targetsRocket && !page.runtime.includesRocket)
        throw new IllegalArgumentException(
          s"Component instance '$targetKey' requires the Rocket runtime, but this page runs under the Datastar core runtime. " +
            s"Render it on a ComponentPage(PageRuntime.rocket) instead; switching runtimes requires navigation/reinitialization, " +
            s"a Rocket component cannot silently upgrade a running core-only page."
        )
      this
    }

    def renderSSE: String = {
      val removal = PatchElements(
        Dom.Empty,
        Maybe.present(selector),
        ElementPatchMode.Remove,
        useViewTransition,
        namespace,
        eventId,
        retryMillis
      ).renderSSE
      val cleanupJson = {
        val sb = new java.lang.StringBuilder(targetNamespace.length + 8)
        sb.append('{')
        DatastarStringEscape.appendQuotedString(sb, targetNamespace)
        sb.append(":null}")
        sb.toString
      }
      removal + PatchSignals(cleanupJson, false, eventId, retryMillis).renderSSE
    }

    /**
     * Returns the UTF-8 bytes of `renderSSE`. It throws the same exceptions as
     * `renderSSE`.
     */
    def renderSSEBytes: Array[Byte] = renderSSE.getBytes(java.nio.charset.StandardCharsets.UTF_8)
  }

  /**
   * Starts an event that runs `code` in the browser. It is an element patch
   * that appends `<script data-effect="el.remove()">code</script>` to `body`,
   * so the script removes itself after it runs. The returned builder accepts
   * every element-patch option; `selector` and `mode` replace the `body` and
   * `append` targeting.
   *
   * {{{
   * import zio.blocks.html._
   *
   * DatastarEvent.executeScript(js"console.log('done')").renderSSE
   * // "event: datastar-patch-elements\ndata: selector body\ndata: mode append\ndata: elements <script data-effect=\"el.remove()\">console.log('done')</script>\n\n"
   * }}}
   */
  def executeScript(code: Js): PatchElementsBuilder = {
    // Route through inlineJs so `</` is neutralized to `<\/` before render:
    // building the Script children directly would let `</script>` in `code`
    // break out of the script element. (Render escapes again idempotently.)
    val scriptElement = Dom.Element
      .Script(
        Chunk(Dom.Attribute.KeyValue("data-effect", Dom.AttributeValue.StringValue("el.remove()"))),
        Chunk.empty[Dom]
      )
      .inlineJs(code)
    new PatchElementsBuilder(
      scriptElement,
      Maybe.present(CssSelector.element("body")),
      ElementPatchMode.Append,
      false,
      Maybe.absent,
      Maybe.absent,
      Maybe.absent
    )
  }

  private def appendJsonString(sb: java.lang.StringBuilder, s: String): Unit =
    DatastarStringEscape.appendQuotedString(sb, s)

  /**
   * Prefixes every line of `value` with `key + " "`, normalizing CRLF and CR to
   * LF, so SSE line splitting keeps the key on every data line.
   */
  private def prefixedLines(key: String, value: String): String = {
    val sb    = new java.lang.StringBuilder(value.length + key.length + 16)
    var start = 0
    var i     = 0
    val len   = value.length
    while (i <= len) {
      val lineBreak = i == len || value.charAt(i) == '\n' || value.charAt(i) == '\r'
      if (lineBreak) {
        sb.append(key)
        if (i > start) {
          sb.append(' ')
          sb.append(value, start, i)
        } else sb.append(' ')
        if (i == len) return sb.toString
        if (value.charAt(i) == '\r' && i + 1 < len && value.charAt(i + 1) == '\n') i += 1
        sb.append('\n')
        start = i + 1
      }
      i += 1
    }
    sb.toString
  }

  /** Rejects CR or LF in a value written as a single Datastar data line. */
  private def requireSingleLine(value: String, label: String): String =
    if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0)
      throw new IllegalArgumentException(s"$label must not contain CR or LF")
    else value

  private def signalsJson(updates: Seq[SignalUpdate[?]]): String = {
    // Datastar's datastar-patch-signals merge does NOT expand dotted keys
    // (its attribute init path does, via path expansion): a flat
    // {"ns.local": v} payload would land as a literal property and never
    // update the nested slot that data-bind/data-text/data-on expressions
    // read. Render nested objects ({"ns": {"local": v}}) instead, merging
    // shared prefixes in first-seen order; conflicting shapes resolve
    // last-write-wins. Names without dots render exactly as before.
    val roots = new scala.collection.mutable.LinkedHashMap[String, SignalsNode]()
    var i     = 0
    while (i < updates.length) {
      val u = updates(i)
      insertSignalPath(roots, u.name.split('.'), u.serialized)
      i += 1
    }
    val sb = new java.lang.StringBuilder(64)
    appendSignalsNodeMap(sb, roots)
    sb.toString
  }

  private sealed trait SignalsNode

  private final class SignalsLeaf(var serialized: String) extends SignalsNode

  private final class SignalsBranch(val children: scala.collection.mutable.LinkedHashMap[String, SignalsNode])
      extends SignalsNode

  private def insertSignalPath(
    roots: scala.collection.mutable.LinkedHashMap[String, SignalsNode],
    segments: Array[String],
    serialized: String
  ): Unit = {
    var map = roots
    var k   = 0
    while (k < segments.length - 1) {
      map.get(segments(k)) match {
        case Some(branch: SignalsBranch) =>
          map = branch.children
        case _ =>
          val branch =
            new SignalsBranch(new scala.collection.mutable.LinkedHashMap[String, SignalsNode]())
          map.put(segments(k), branch)
          map = branch.children
      }
      k += 1
    }
    map.put(segments(segments.length - 1), new SignalsLeaf(serialized))
  }

  private def appendSignalsNodeMap(
    sb: java.lang.StringBuilder,
    map: scala.collection.mutable.LinkedHashMap[String, SignalsNode]
  ): Unit = {
    sb.append('{')
    var first = true
    val it    = map.iterator
    while (it.hasNext) {
      val (key, node) = it.next()
      if (!first) sb.append(',')
      first = false
      appendJsonString(sb, key)
      sb.append(':')
      node match {
        case leaf: SignalsLeaf     => sb.append(leaf.serialized)
        case branch: SignalsBranch => appendSignalsNodeMap(sb, branch.children)
      }
    }
    sb.append('}')
  }
}

/**
 * A request-bound submission envelope for acknowledging one client submit.
 *
 * The envelope binds the submit to the tab/session that sent it (`mountToken`),
 * the individual submit attempt (`requestId`), and the client edit generation
 * observed at submit time (`generation`, bumped per keystroke). Use [[accept]]
 * to confirm with the canonical values and [[reject]] to report a failure; both
 * only ever patch the supplied status paths, never the draft itself, so newer
 * typing is preserved structurally.
 *
 * Guards are evaluated with [[DatastarEvent.AcceptBuilder.resolve]] /
 * [[DatastarEvent.RejectBuilder.resolve]] against a [[SubmissionLedger]]:
 * duplicate deliveries replay the identical patch (idempotent), an older
 * generation arriving after a newer one was applied is dropped (stale ack), and
 * an unknown mount token is dropped without writing (missing target). Keys are
 * `(mountToken, requestId)` pairs, so tabs stay isolated from each other.
 *
 * {{{
 * import zio.blocks.html._
 *
 * object ReplyEditor extends Component[String]("reply-editor") {
 *   val savedRev = Signal.local[Long]("savedRev", 1L)
 *   def view(props: String)(implicit scope: Scope): Dom = div(props)
 * }
 *
 * val ledger     = SubmissionLedger.empty.mount("tab-1")
 * val submission = Submission("tab-1", "req-9", 5L)
 * val ack        = submission.accept(ReplyEditor.ref("edit-17").patch(ReplyEditor.savedRev := 6L)).resolve(ledger)
 * }}}
 */
final class Submission private[datastar] (
  val mountToken: String,
  val requestId: String,
  val generation: Long
) {

  /**
   * Confirms the submit, patching the supplied status updates on success.
   */
  def accept(first: SignalUpdate[?], rest: SignalUpdate[?]*): DatastarEvent.AcceptBuilder =
    new DatastarEvent.AcceptBuilder(this, first +: rest, Maybe.absent, Maybe.absent)

  /**
   * Rejects the submit, patching the supplied status updates (for example an
   * error message) on failure.
   */
  def reject(first: SignalUpdate[?], rest: SignalUpdate[?]*): DatastarEvent.RejectBuilder =
    new DatastarEvent.RejectBuilder(this, first +: rest, Maybe.absent, Maybe.absent)
}

object Submission {

  /**
   * Binds one submit attempt to its originating tab, request, and edit
   * generation.
   *
   * @throws IllegalArgumentException
   *   if either token is empty or `generation` is negative
   */
  def apply(mountToken: String, requestId: String, generation: Long): Submission = {
    if (mountToken == null || mountToken.isEmpty)
      throw new IllegalArgumentException("Invalid mount token ''. Mount tokens must be non-empty.")
    if (requestId == null || requestId.isEmpty)
      throw new IllegalArgumentException("Invalid request ID ''. Request IDs must be non-empty.")
    if (generation < 0L)
      throw new IllegalArgumentException(
        s"Invalid submission generation $generation. Generations must be non-negative."
      )
    new Submission(mountToken, requestId, generation)
  }
}

/**
 * Immutable view of what the server has already applied per mount.
 *
 * Register each serving tab with [[mount]] when its page renders, then
 * [[record]] every submission whose acknowledgement was applied. Guards in
 * [[DatastarEvent.AcceptBuilder.resolve]] /
 * [[DatastarEvent.RejectBuilder.resolve]] consult this view: unknown mounts
 * drop without writing, older generations arriving after a newer applied one
 * drop as stale, and already-recorded requests replay their identical patch.
 */
final class SubmissionLedger private[datastar] (
  val generations: Map[String, Long],
  val requests: Set[(String, String)]
) {

  /**
   * Registers a serving tab; unknown mounts resolve to a missing-target
   * no-write until registered.
   */
  def mount(mountToken: String): SubmissionLedger = {
    if (mountToken == null || mountToken.isEmpty)
      throw new IllegalArgumentException("Invalid mount token ''. Mount tokens must be non-empty.")
    if (generations.contains(mountToken)) this
    else new SubmissionLedger(generations + (mountToken -> -1L), requests)
  }

  /**
   * Records an applied submission: advances the mount's generation high-water
   * mark and marks the `(mountToken, requestId)` pair as processed for
   * idempotent replay.
   */
  def record(submission: Submission): SubmissionLedger = {
    val last = generations.getOrElse(submission.mountToken, -1L)
    val next =
      if (submission.generation > last) submission.generation else last
    new SubmissionLedger(
      generations + (submission.mountToken -> next),
      requests + ((submission.mountToken, submission.requestId))
    )
  }
}

object SubmissionLedger {

  /** An empty ledger with no registered mounts. */
  val empty: SubmissionLedger = new SubmissionLedger(Map.empty, Set.empty)
}

/**
 * The guarded outcome of acknowledging one submission.
 *
 * [[applied]] is true when the acknowledgement writes signals; [[renderSSE]] is
 * the patch event then, and the empty string (no-write) when the
 * acknowledgement was dropped. [[diagnostic]] always explains the outcome.
 */
sealed trait SubmissionAck {
  def applied: Boolean
  def diagnostic: String
  def renderSSE: String
}

object SubmissionAck {

  final class Applied private[datastar] (
    val diagnostic: String,
    val renderSSE: String
  ) extends SubmissionAck {
    def applied: Boolean = true
  }

  final class Dropped private[datastar] (val diagnostic: String) extends SubmissionAck {
    def applied: Boolean  = false
    def renderSSE: String = ""
  }

}
