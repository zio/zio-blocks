// Browser-level QA harness for the HTML, HTMX and Datastar web modules.
//
// This script is a developer QA tool, not a project dependency: it uses an
// existing Playwright installation and Chromium/Chrome binary, serves every
// page from page.route (no server), and loads htmx 2.0.11 and Datastar 1.0.4
// from local files fetched from their CDNs. See browser-qa-web-ui.md.
//
// Environment:
//   PLAYWRIGHT_PATH  directory containing the playwright package (required)
//   CHROME_PATH      Chromium/Chrome executable (default /usr/bin/google-chrome)
//   HTMX_JS          path to htmx 2.0.11 unminified/minified js
//   DATASTAR_JS      path to Datastar 1.0.4 ESM bundle
import { createRequire } from 'module';

const require = createRequire(import.meta.url);
const playwrightPath = process.env.PLAYWRIGHT_PATH;
if (!playwrightPath) throw new Error('Set PLAYWRIGHT_PATH to a directory containing the playwright package');
const { chromium } = require(playwrightPath);
const chromePath = process.env.CHROME_PATH || '/usr/bin/google-chrome';
const htmxPath = process.env.HTMX_JS || '/tmp/htmx-2.0.11.js';
const datastarPath = process.env.DATASTAR_JS || '/tmp/datastar-1.0.4.js';

const browser = await chromium.launch({ executablePath: chromePath, args: ['--no-sandbox'] });

async function runHtmlChecks() {
  const page = await browser.newPage();
  const errors = [];
  page.on('pageerror', e => errors.push(String(e)));
  await page.setContent('<html><body><div id="c"></div></body></html>');
  // Replays the exact rendered strings and DOM checks covered by
  // HtmlInterpolatorSecuritySpec: html"""<input value="hello-$name"/>"""
  // with name = "a\" onmouseover=\"alert(1)" and a dangerous href from the
  // URL sanitizer. Unit tests cover how the library generates them; this
  // browser check covers how the browser parses them.
  const inputHtml = '<input value="hello-a&quot; onmouseover=&quot;alert(1)"/>';
  const linkHtml = '<a href="unsafe:java\tscript:alert(1)">x</a>';
  const result = await page.evaluate(({ inputHtml, linkHtml }) => {
    const c = document.getElementById('c');
    c.innerHTML = inputHtml + linkHtml;
    const input = c.querySelector('input');
    const link = c.querySelector('a[href^="unsafe:"]');
    return {
      inputValue: input.value,
      inputAttrs: Array.from(input.attributes).map(a => a.name),
      linkAttr: link ? link.getAttribute('href') : null,
      elements: c.children.length
    };
  }, { inputHtml, linkHtml });
  console.log('HTML_CHECK', JSON.stringify({ result, errors }));
  await page.close();
}

async function runHtmxChecks() {
  const page = await browser.newPage();
  const logs = [];
  const pageErrors = [];
  page.on('console', m => logs.push(m.type() + ': ' + m.text()));
  page.on('pageerror', e => pageErrors.push(String(e)));
  await page.route('http://htmx.test/**', async route => {
    const p = new URL(route.request().url()).pathname;
    if (p === '/') {
      await route.fulfill({ contentType: 'text/html', body: `<html><head><script src="http://htmx.test/htmx.js"></script></head><body>
        <div id="tall" style="height:1200px"></div>
        <section><div id="badge">0</div>
          <button id="focus" hx-get="/focus" hx-target="#out" hx-swap="innerHTML focus-scroll:true">focus</button>
          <button id="scroll" hx-get="/scroll" hx-target="#out" hx-swap="innerHTML scroll:#panel:bottom">scroll</button>
          <button id="show" hx-get="/show" hx-target="#out" hx-swap="innerHTML show:window:top">show</button>
          <button id="oobFalse" hx-get="/oobfalse" hx-target="#out">oobFalse</button>
          <button id="oobUsing" hx-get="/oobusing" hx-target="#out">oobUsing</button>
        </section>
        <div id="out"><button id="focusTarget">target</button></div>
        <div id="panel" style="height:80px;overflow:auto"><div style="height:400px">panel content</div></div>
      </body></html>` });
    } else if (p === '/htmx.js') {
      await route.fulfill({ contentType: 'application/javascript', path: htmxPath });
    } else if (p === '/focus') {
      await route.fulfill({ contentType: 'text/html', body: '<input id="focusme" value="x">' });
    } else if (p === '/scroll') {
      await route.fulfill({ contentType: 'text/html', body: '<p>scrolled</p>' });
    } else if (p === '/show') {
      await route.fulfill({ contentType: 'text/html', body: '<p>shown</p>' });
    } else if (p === '/oobfalse') {
      // HxSwapOob(false) renders no hx-swap-oob attribute; the badge span is
      // ordinary main-response content and must not update the page badge.
      await route.fulfill({ contentType: 'text/html', body: '<p>main false</p><span id="badge">9</span>' });
    } else if (p === '/oobusing') {
      // HxSwapOob.using(HxSwap.InnerHTML.swap(...), HxTarget.css("#badge"))
      // renders innerHTML:#badge (modifiers omitted).
      await route.fulfill({ contentType: 'text/html', body: '<p>main using</p><span hx-swap-oob="innerHTML:#badge">8</span>' });
    } else {
      await route.fulfill({ contentType: 'text/html', body: '<p>other</p>' });
    }
  });
  await page.goto('http://htmx.test/');
  const results = {};
  results.htmxVersion = await page.evaluate(() => htmx.version);

  await page.click('#focus');
  await page.waitForTimeout(300);
  results.focusConsole = logs.filter(l => l.includes('Unknown modifier') || l.includes('swapError'));
  results.focusOut = await page.evaluate(() => document.getElementById('out').innerHTML);

  await page.evaluate(() => { document.getElementById('panel').scrollTop = 0; });
  await page.click('#scroll');
  await page.waitForTimeout(300);
  results.scrollTop = await page.evaluate(() => document.getElementById('panel').scrollTop);
  results.scrollOut = await page.evaluate(() => document.getElementById('out').innerHTML);

  await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight));
  const beforeShow = await page.evaluate(() => window.scrollY);
  await page.click('#show');
  await page.waitForTimeout(300);
  const afterShow = await page.evaluate(() => window.scrollY);
  results.showScroll = { beforeShow, afterShow };
  results.showOut = await page.evaluate(() => document.getElementById('out').innerHTML);

  await page.evaluate(() => { document.getElementById('badge').textContent = '0'; });
  await page.click('#oobFalse');
  await page.waitForTimeout(300);
  results.oobFalse = await page.evaluate(() => ({
    badge: document.getElementById('badge').textContent,
    out: document.getElementById('out').innerHTML
  }));

  await page.click('#oobUsing');
  await page.waitForTimeout(300);
  results.oobUsing = await page.evaluate(() => ({
    badge: document.getElementById('badge').textContent,
    out: document.getElementById('out').innerHTML
  }));
  results.logs = logs;
  results.pageErrors = pageErrors;
  console.log('HTMX_CHECK', JSON.stringify(results));
  await page.close();
}

async function runDatastarChecks() {
  const page = await browser.newPage();
  const errors = [];
  page.on('pageerror', e => errors.push(String(e)));
  await page.route('http://ds.test/**', async route => {
    const p = new URL(route.request().url()).pathname;
    if (p === '/') {
      await route.fulfill({ contentType: 'text/html', body: `<html><head><script type="module" src="http://ds.test/datastar.js"></script></head><body>
        <div id="box" data-init="@get('/elements')">before</div>
        <div id="sig" data-signals:one="0" data-text="$one"></div>
        <button id="go" data-on:click="@get('/signals')">go</button>
      </body></html>` });
    } else if (p === '/datastar.js') {
      await route.fulfill({ contentType: 'application/javascript', path: datastarPath });
    } else if (p === '/elements') {
      // DatastarEvent.patchElements(pre(id := "box", "line one\nline two")).renderSSE
      await route.fulfill({ contentType: 'text/event-stream', body:
        'event: datastar-patch-elements\n' +
        'data: elements <pre id="box">line one\n' +
        'data: elements line two</pre>\n\n' });
    } else if (p === '/signals') {
      // DatastarEvent.patchSignalsRaw("{\n  \"one\": 1\n}").renderSSE
      await route.fulfill({ contentType: 'text/event-stream', body:
        'event: datastar-patch-signals\n' +
        'data: signals {\n' +
        'data: signals   "one": 1\n' +
        'data: signals }\n\n' });
    } else {
      await route.fulfill({ contentType: 'text/html', body: '<p>other</p>' });
    }
  });
  await page.goto('http://ds.test/');
  await page.waitForTimeout(800);
  const elements = await page.evaluate(() => {
    const box = document.getElementById('box');
    return { outer: box.outerHTML, text: box.textContent };
  });
  await page.click('#go');
  await page.waitForTimeout(800);
  const signals = await page.evaluate(() => ({
    text: document.getElementById('sig').textContent
  }));
  console.log('DATASTAR_CHECK', JSON.stringify({ elements, signals, errors }));
  await page.close();
}

await runHtmlChecks();
await runHtmxChecks();
await runDatastarChecks();
await browser.close();
