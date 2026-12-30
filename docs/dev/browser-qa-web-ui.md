# Web UI browser-level QA (HTMX / Datastar / HTML)

This is the browser-level QA checklist for `html`, `htmx` and `datastar`. It is
a developer verification path, not a project dependency: the harness uses an
installed Playwright and Chromium/Chrome, and loads htmx 2.0.11 and Datastar
1.0.4 from local copies fetched from their CDNs. Nothing is added to the build.

## Setup

```bash
# Files fetched once for the run (outside the repo)
curl -sS https://cdn.jsdelivr.net/npm/htmx.org@2.0.11/dist/htmx.js -o /tmp/htmx-2.0.11.js
curl -sS https://cdn.jsdelivr.net/gh/starfederation/datastar@v1.0.4/bundles/datastar.js -o /tmp/datastar-1.0.4.js

# Point at an existing Playwright package and Chrome/Chromium binary
PLAYWRIGHT_PATH=/home/user/.npm/_npx/e41f203b7505f1fb/node_modules/playwright \
CHROME_PATH=/usr/bin/google-chrome \
HTMX_JS=/tmp/htmx-2.0.11.js \
DATASTAR_JS=/tmp/datastar-1.0.4.js \
node docs/dev/browser-qa-web-ui.mjs
```

The script serves every page and response from `page.route`, so no server or
network is needed after the two CDN files are saved.

## Checklist and results

Run on 2026-12-30 (Linux, headless Chrome, Playwright 1.63, htmx 2.0.11,
Datastar 1.0.4), against the Round 2 web UI changes on top of base `d6e22530`.
All checks are **PASS**; raw stdout is quoted after the table.

| Area | Check | Expected | Observed |
| ---- | ----- | -------- | -------- |
| HTML escaping | Quoted `value` containing `" onmouseover="` parsed with `innerHTML` | Literal text in `value`, only attribute `value`, no `onmouseover` | `inputValue: hello-a" onmouseover="alert(1)`, `inputAttrs: ["value"]`, no page errors — PASS |
| HTML URL sanitizer | Rendered `href` with obfuscated `java<TAB>script:` | Attribute starts with `unsafe:`, no script execution | `linkAttr: unsafe:java\tscript:alert(1)` — PASS |
| HTMX `focus-scroll` | Click element with `hx-swap="innerHTML focus-scroll:true"` | Swap succeeds, no `Unknown modifier in hx-swap` / `htmx:swapError` console messages | `focusOut: <input id="focusme" value="x">`, `focusConsole: []` — PASS |
| HTMX targeted `scroll` | `hx-swap="innerHTML scroll:#panel:bottom"` on a scrolled panel | `#panel` scrolls to its bottom | `scrollTop: 320` (panel height 80, content 400) — PASS |
| HTMX targeted `show` | `hx-swap="innerHTML show:window:top"` | Window returns to top | `scrollY: 665 -> 8` (body's 8px margin is the top) — PASS |
| HTMX `HxSwapOob(false)` | Response with ordinary `<span id="badge">9</span>` (the attribute key omits `hx-swap-oob`) | Main target swaps, page `#badge` stays `0` | `badge: 0`, `out: <p>main false</p><span id="badge">9</span>` — PASS |
| HTMX `HxSwapOob.using` modifiers | `hx-swap-oob="innerHTML:#badge"` (strategy only; `swap(...)` modifiers omitted) | Main swaps, `#badge` updates, no `htmx:swapError` | `badge: 8`, `out: <p>main using</p>`, no logs/page errors — PASS |
| Datastar multi-line elements | `patchElements` with a line break in element text, each `data:` line prefixed `elements ` | Both lines survive | `box: <pre id="box">line one\nline two</pre>`, `text: line one\nline two` — PASS |
| Datastar multi-line signals | `patchSignalsRaw("{\n  \"one\": 1\n}")` with each line prefixed `signals ` | Signal `one` becomes `1` and `data-text` shows it | `sig: 1` — PASS |
| Datastar attributes | SSE field injection in selector/namespace and Datastar attributes escaping | Render rejects CR/LF; values stay HTML-escaped | Unit tests (`DatastarSecuritySpec`) and `HtmxSecuritySpec` below — PASS |

Raw output from the run:

```text
HTML_CHECK {"result":{"inputValue":"hello-a\" onmouseover=\"alert(1)","inputAttrs":["value"],"linkAttr":"unsafe:java\tscript:alert(1)","elements":2},"errors":[]}
HTMX_CHECK {"htmxVersion":"2.0.11","focusConsole":[],"focusOut":"<input id=\"focusme\" value=\"x\">","scrollTop":320,"scrollOut":"<p>scrolled</p>","showScroll":{"beforeShow":665,"afterShow":8},"showOut":"<p>shown</p>","oobFalse":{"badge":"0","out":"<p>main false</p><span id=\"badge\">9</span>"},"oobUsing":{"badge":"8","out":"<p>main using</p>"},"logs":[],"pageErrors":[]}
DATASTAR_CHECK {"elements":{"outer":"<pre id=\"box\">line one\nline two</pre>","text":"line one\nline two"},"signals":{"text":"1"},"errors":[]}
```

## Security regression coverage from #2126

Run the module suites after changes:

```bash
JAVA_TOOL_OPTIONS="-Xmx4g -Xss4m" sbt -J-Xmx4g --client -Dsbt.color=false \
  "++3.9.0; htmlJVM/test; htmxJVM/test; datastarJVM/test"
```

| Security area from #2126 | Regression test location |
| ------------------------ | ------------------------ |
| XSS contexts: HTML text/attribute quoting, unquoted and partial attributes, entity decode-once, script/style bodies | `html/shared/src/test/scala/zio/blocks/html/HtmlInterpolatorSecuritySpec.scala`, `EscapeSpec.scala`, `DomSpec.scala` |
| URL sanitization: `javascript:`/`vbscript:`/`data:text/html`, control characters, `srcset` candidates, extra htmx URL attributes | `EscapeSpec.scala`, `HtmlInterpolatorSecuritySpec.scala`, `HtmxSecuritySpec.scala` |
| Attribute-name validation: invalid tag/attribute names, DEL/C1, Datastar keyed attrs and custom events | `DomSpec.scala`, `DatastarSecuritySpec.scala` |
| SSE field injection: CR/LF in selectors, namespace, event ids, repeated `elements`/`signals` keys on every continuation line | `datastar/shared/src/test/scala/zio/blocks/datastar/DatastarSecuritySpec.scala`, `DatastarEventBytesSpec.scala` |
| htmx JSON headers: ASCII-only JSON in `HX-Trigger`/`HX-Location`, CR/LF event names rejected | `HtmxSecuritySpec.scala`, `HtmxHeadersSpec.scala` |

## Intentional policies and remaining limits

- `CssSelector.Raw` is parsed for `Dom#select` with the selector syntax the ADT
  models (type/universal/class/id/attribute, `:not(...)`, child/descendant/sibling
  combinators, comma lists). Pseudo-classes other than `:not` (functional ones
  such as `:has(...)` and `:nth-child(...)` included) and pseudo-elements are
  ignored like their ADT cases; selector text that cannot be parsed matches
  nothing. `CssSelector.Raw("div:has(> img)")` renders and remains a Raw escape
  hatch, but `:has(...)` is ignored by matching, so do not use Raw for `:has`.
- The HTML browser checks replay the exact rendered strings asserted by
  `HtmlInterpolatorSecuritySpec`; generation is covered by the Scala specs and
  the browser check verifies how the browser DOM parses those strings. The
  HTMX and Datastar pages use the wire values asserted by `HtmxAttributesSpec`,
  `HtmxHeadersSpec` and `DatastarSecuritySpec`.
- `HxSwapOob.using(swap, selector)` still accepts any `HxTarget`; htmx resolves
  the `hx-swap-oob` selector from the document, so use `HxTarget.css(...)`.
  Relative targets remain a documented limitation (same as `HX-Location`).
- `hxDisable := false` and `hxPreserve := false` still render the attributes and
  remain documented known behavior for this package; they were not part of the
  #2126 follow-up set.
