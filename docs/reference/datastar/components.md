---
id: components
title: "Components"
sidebar_label: "Components"
---

`Component[P]` is the server-side authoring model for reusable Datastar UI: a definition declares its local state, renders ordinary `Dom` for given props, and addresses mounted instances through `ComponentRef[P]`. First-party rendering is Datastar-core capable by default; Rocket and third-party custom elements are explicit opt-in. Related pages: [Signals](./signals.md), [Attributes](./attributes.md), [Event Handlers](./events.md), [Server-Sent Events](./sse.md).

## Authoring

Declare local state with `Signal.local` inside the definition body and bind it in `view` before constructing any `Dom`:

```scala
import zio.http.datastar._
import zio.blocks.html._

case class EditorProps(replyId: String, initialText: String, version: Long)

object ReplyEditor extends Component[EditorProps]("reply-editor") {
  val draft    = Signal.local[String]("draft", "")
  val expanded = Signal.local[Boolean]("expanded", false)

  def view(props: EditorProps)(implicit scope: Scope): Dom =
    form(
      textarea(dataBind(draft)),
      button(`type` := "button", dataOn.click := expanded.toggle, "Details"),
      div(dataShow := expanded, "Editor details")
    )
}

val edit17 = ReplyEditor.ref("edit-reply-17")
edit17.element(EditorProps("17", "Original reply", 4L))
```

`view` returns ordinary `Dom`, and rendering never installs browser assets. `ref(key)` fixes the application-owned instance key; keys identify a rendered surface (two editors for the same reply need distinct keys) and must be unique within the page.

## Scoping

`scope.bind` turns a declaration into the ordinary typed `Signal` handle for that instance; it is the low-level primitive. In practice locals resolve automatically wherever the render scope is implicit: `dataBind(draft)`, `dataIndicator(flag)`, `dataComputed(draft)`, and expression positions such as `dataShow := expanded` all route through `scope.bind` (so `__ifmissing` registration still runs), as do the `local.bind` / `local.set` / `local.toggle` sugars. `Component.Scope` aliases `ComponentScope[Owner]` so views read `def view(props: P)(implicit scope: Scope): Dom`. Bound names are deterministic (`<namespace>.<local>`, where the namespace derives from the component tag and instance key, e.g. `_c_reply_00002deditor_edit_00002dreply_00002d17.draft`) and known to the server without any browser round trip. Bind before lowering expressions into `Dom`/`Js`: attribute values erase scope evidence, so binding after lowering loses instance identity. `scope.submit(path, local, locals*)` binds each declaration the same way and records the bound names as inputs; `scope.submit(path, signal, signals*)` stays for already-bound handles.

Ownership is enforced twice: the `Owner` brand rejects cross-component binding at compile time, and a runtime owner check guards erased or generic boundaries. Nested children render under their own scope via `scope.nest(childRef, props)` (or `scope.childKey(segment)` for key derivation); deliberately passing an already-bound parent handle into a child view is an explicit capability, not accidental rebinding.

Bound declarations with defaults render one `data-signals__ifmissing` initialization attribute per instance, so slots initialize once without resetting existing input. Each instance serializes its own defaults independently; arrays and objects are per-instance values, not shared references.

## Updates

Three updates share one instance model:

1. **Render or update content/props.** `ref.element(props)` produces `Dom`; `DatastarEvent.patchElements` renders or updates it. Normal rendering preserves existing local slots and does not mirror every prop change into drafts.
2. **Patch the current instance's locals.** `DatastarEvent.patchComponent(ref, ReplyEditor.expanded := true)` resolves each update to its deterministic bound path server-side, so only the mounted instance is patched — sibling instances are never touched (broadcast isolation). The payload renders bound paths as nested objects (`{"<namespace>": {"expanded": true}}`) because Datastar's `datastar-patch-signals` merge does not expand dotted keys.
3. **Acknowledge one submit.** `Submission` binds the attempt to its tab (`mountToken`), request (`requestId`), and client edit generation; `submission.accept(...)` / `submission.reject(...)` patch only the supplied status paths, never the draft, so newer typing survives. Resolve against a `SubmissionLedger` for the generation guard: duplicates replay the identical patch, older generations arriving after a newer applied one drop as stale, and unknown mounts drop without writing.

```scala
DatastarEvent.patchElements(edit17.element(updatedProps)).renderSSE
DatastarEvent.patchComponent(edit17, ReplyEditor.expanded := true).renderSSE

val submission = Submission("tab-1", "req-9", 5L)
val ack        = submission.accept(edit17.patch(ReplyEditor.savedRev := 6L)).resolve(ledger)
```

Register each serving tab with `ledger.mount(token)` when its page renders, and `record` every submission whose acknowledgement was applied.

## Removal

Remove instances through the supported removal API, which produces DOM removal plus owned-state cleanup with core operations only — no hidden JS lifecycle shim:

```scala
DatastarEvent.removeComponent(edit17, CssSelector.id("edit-17")).renderSSE
```

This renders two SSE events: a `datastar-patch-elements` removal for the host element, and a `datastar-patch-signals` cleanup that nulls the instance namespace root, releasing the owned slots. Datastar core has no signal-deletion primitive, so cleanup nulls the namespace root rather than deleting names; full tab state is released on navigation. Removing the host element by any other means (arbitrary external DOM removal) carries no automatic cleanup guarantee: the owned signals stay in place.

## Rocket opt-in

`PageRuntime.datastar` is the default; `PageRuntime.rocket` is explicit. Pages select one runtime:

```scala
val corePage   = ComponentPage() // PageRuntime.datastar
val rocketPage = ComponentPage(PageRuntime.rocket)
```

The upstream Rocket bundle includes Datastar, so a Rocket page installs the Rocket bundle INSTEAD OF Datastar core — never both, and never after core has initialized. Switching runtimes requires navigation or reinitialization under the explicitly selected runtime.

Definitions declare their requirement via `requiredRuntime` (core by default; Rocket-backed definitions override it). Rendering — and instance-targeted SSE fragments — on a page whose runtime does not satisfy the requirement fails validation with a diagnostic instead of silently injecting the bundle:

```scala
RocketNote.ref("r1").element("x", corePage) // throws: requires the Rocket runtime
ComponentPage().validate(ref)               // same check for fragment senders
DatastarEvent.patchComponent(ref, update).validateOn(page) // throws when the page cannot serve it
DatastarEvent.removeComponent(ref, selector).validateOn(page)
```

Pure render never fetches remote scripts. Pinned module markup is bootstrap-owned: the page collects the `PinnedModule` assets of the components rendered into it, and the application places `page.scriptTags(nonce)` explicitly in its shell (supplying its CSP nonce, with Subresource Integrity hashes rendered as `integrity` + `crossorigin="anonymous"`). On a core-only page `scriptTags()` renders the empty string — that emptiness is the assertion that core pages fetch no Rocket assets.

## External components

Existing JS components are imported through `ExternalComponent[P]` (or the `Component.external` factory for prop/codec-simple wrappers). The descriptor is explicit metadata only — tag, pinned module assets, slot/event contracts, runtime requirement — and consumers use the same `ref`/`element`/update interface:

```scala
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

val modal = SbModal.ref("checkout-modal")
modal.element(ModalProps("Checkout", "Pay now"), ComponentPage(PageRuntime.rocket))
modal.patch(SbModal.open := true) // declared public update bindings only
```

No structured event payload or script dependency is ever inferred (for example from a Rocket manifest): authors declare `assets`, `slotNames`, and `eventContracts`, and encode the public props surface explicitly in `hostAttributes`/`view`, so props stay the default public surface. Rocket-required wrappers must declare non-empty pinned assets; rendering one on a core page fails validation with the same diagnostic as first-party Rocket definitions.

An imported component may own its internal DOM: with `ownsInternals = true` (the default), Scala owns the host attributes and the provided slot content while the component owns everything inside its boundary. This ownership is explicit metadata, not a mode that silently lets two renderers manage the same subtree — element patches target the host and its slots, never the owned internals. Direct local patch of an imported component is available only for declared public update bindings, never for assumed private fields.

## External acknowledgement: the Starbase value+rev pattern

Third-party controlled inputs do not inherit first-party draft-preservation rules; each component's contract governs what a changed public prop does to a local edit. The community Starbase pattern pairs a controlled `value` with a revision counter: the server acknowledges a submit by advancing `rev`, and the element replaces its local edit only when the incoming `rev` is newer than the one it rendered from.

Map it onto the same primitives: bind page-level signals to the public props, and acknowledge through `Submission` so out-of-order deliveries cannot clobber newer input:

```scala
val sbValue = Signal[String]("sbValue")
val sbRev   = Signal[Long]("sbRev")

// Host props bound to page signals; the element owns the in-progress edit.
div(
  dataAttr("value") := sbValue, // illustration: exact binding shape follows the element's contract
  dataAttr("rev")   := sbRev
)()

// Acknowledge: duplicates replay, stale generations drop, unknown mounts drop.
val ack = Submission(mountToken, requestId, generation)
  .accept(sbValue := canonical, sbRev := canonicalRev)
  .resolve(ledger)
```

Changed public props may replace the local edit per that component's contract — do not promise first-party draft preservation for third-party components.

## Full-string specs

Component rendering and update serialization are pinned by full-string specs, not substring checks: `PageRuntimeSpec` covers runtime selection, the mismatch diagnostic (render, standalone fragments, and `validateOn` for patch and removal fragments), removal rendering, and the no-Rocket assertion on core pages; `ExternalComponentSpec` covers the `sb-modal` wrapper rendering, the shared `ref`/`element`/patch interface, the factory, asset validation, and page asset collection. Behavioral guarantees (upgrade timing, morph preservation, reconnect replay, two-tab isolation) need a real browser and are tracked by the QA checklist below.

## Browser QA checklist

Not necessarily executed without a browser harness; required before release claims:

- Core page fetches no Rocket bundle and no extra state-isolation runtime (network panel).
- Three editors on one page keep independent drafts; duplicate keys throw; nested and root bindings stay isolated; two editors for the same domain entity do not share state.
- Locals initialize once (`__ifmissing` semantics): inner/outer morph preserves input; native form fallback submits with explicit action/method.
- Submit then type: the acknowledgement preserves newer input; response reversal and same-id replacement behave; replay/reconnect is idempotent; two tabs stay isolated.
- Removal via `removeComponent` drops the host and nulls the namespace; arbitrary external removal leaves owned signals (documented, no auto-cleanup).
- Script injection and CSP negative cases fail closed (no silent bundle injection; nonce/integrity enforced).
- Optional pinned Rocket page: Starbase props/slots/event controls work with upgrade timing handled (bounded wait, missing/obsolete target is a diagnostic no-write).
