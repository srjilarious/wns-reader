// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

// The ebook screen's script, injected into every chapter the WebView
// shows (EbookScreen.kt serves it as /__wns/reader.js).
//
// It has to work on old WebViews: the Daylight DC-1 ships Chrome 101,
// whose legacy multi-column layout loses text in vertical writing and
// which has no CSS Custom Highlight API. So it uses neither for vertical
// text, and draws highlights itself.
//
// Pages, horizontal text: the body is laid out in CSS columns one screen
// wide and a page turn scrolls one screen to the left. Columns work in
// horizontal text on every WebView.
//
// Pages, vertical text: the chapter is one long strip of vertical lines
// running leftward. After layout every line's position is measured, and
// the lines are cut into pages that each hold as many whole lines as fit
// (`stops`). A page turn scrolls so its first line sits at the right
// margin, and page-coloured masks hide whatever of the neighbouring pages shows
// in the margins, so no line is ever cut in half, whatever the text size,
// ruby or headings do to the line pitch.
//
// Text: every text node outside <rt>/<rp> is grouped by the paragraph
// (block element) it's in; the paragraphs' text goes to Kotlin, which
// splits it into sentences with gw-yomi. Offsets cross in codepoints
// both ways, so a tap maps to (paragraph, codepoint) and a sentence or a
// study token maps back to a DOM Range.
//
// Highlights (the selected sentence, study mode's word marks) are boxes
// in a fixed layer over the page, redrawn from their Ranges on every
// page turn. The DOM of the book is never changed.
(function () {
  "use strict";
  const bridge = window.WnsBridge;
  if (!bridge) return;
  window.addEventListener("error", (e) => console.error("reader.js: " + e.message + " at " + e.lineno));

  const BLOCKS = "p,div,h1,h2,h3,h4,h5,h6,li,blockquote,dt,dd,td,th,pre,figcaption,section,article,header,footer,aside,nav,tr,body";
  const SKIP = "rt,rp,script,style,head";

  let config = { mode: "auto", rtl: false, margin: 24, target: { kind: "start" } };
  // The page's colours: "light", "dark" or "sepia" (reader.css
  // `wns-dark`, `wns-sepia`), from the app's theme and settings. Read
  // from the bridge rather than the config: the theme can change while a
  // chapter is open (wns.setTone).
  let tone = "light";

  function applyTone() {
    const de = document.documentElement;
    de.classList.toggle("wns-dark", tone === "dark");
    de.classList.toggle("wns-sepia", tone === "sepia");
  }
  // Decided once, on the book's own styles: after the first layout the
  // computed writing mode is the one set here, so asking again on a
  // resize would only read back our own choice.
  let vertical = null;
  let page = 0;
  let pages = 1;
  // Vertical pages: [start, end] depths, in px leftward from the
  // document's right edge, where vertical-rl text begins.
  let stops = [];
  // blocks[i] = { nodes: [{ node, cp0, cps }], text }
  let blocks = [];
  const nodeIndex = new Map(); // text node -> { block, entry }
  let blockPage = []; // page each paragraph starts on

  // ---- codepoints -----------------------------------------------------

  function isHigh(c) { return c >= 0xd800 && c <= 0xdbff; }

  function cpLen(s) {
    let n = 0;
    for (let i = 0; i < s.length; i++) {
      if (isHigh(s.charCodeAt(i)) && i + 1 < s.length) i++;
      n++;
    }
    return n;
  }

  function cpToUtf16(s, cp) {
    let i = 0;
    let n = 0;
    while (i < s.length && n < cp) {
      i += isHigh(s.charCodeAt(i)) && i + 1 < s.length ? 2 : 1;
      n++;
    }
    return i;
  }

  // ---- layers ---------------------------------------------------------

  // Elements of ours, outside <body> so the book's styles and our text
  // walk never see them.
  function layer(id) {
    let el = document.getElementById(id);
    if (!el) {
      el = document.createElementNS("http://www.w3.org/1999/xhtml", "div");
      el.id = id;
      el.className = "wns-layer";
      document.documentElement.appendChild(el);
    }
    return el;
  }

  function place(el, left, top, width, height) {
    el.style.left = left + "px";
    el.style.top = top + "px";
    el.style.width = Math.max(0, width) + "px";
    el.style.height = Math.max(0, height) + "px";
  }

  // ---- layout ---------------------------------------------------------

  function scroller() { return document.scrollingElement || document.documentElement; }

  function viewW() { return window.innerWidth; }
  function viewH() { return window.innerHeight; }
  // The side margin is the reader's setting; top and bottom keep this.
  const marginY = 28;
  function margin() { return config.margin; }

  function decideVertical() {
    const de = document.documentElement;
    if (config.mode === "vertical") return true;
    if (config.mode === "horizontal") return false;
    const body = getComputedStyle(document.body).writingMode || "";
    const root = getComputedStyle(de).writingMode || "";
    if (body.startsWith("vertical") || root.startsWith("vertical")) return true;
    // Books that only set -epub-writing-mode, which Chrome ignores: a
    // right-to-left spine in Japanese means vertical text.
    return config.rtl;
  }

  // Depth (px leftward from the document's right edge) of viewport x.
  // In vertical-rl, scrollLeft is 0 at the start and negative leftward.
  function depthOf(x) { return viewW() - x - scroller().scrollLeft; }

  // The [start, end] depth spans of every line (and picture) in the
  // chapter, merged where they touch: ruby merges with its line.
  function lineSpans() {
    const spans = [];
    const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
      acceptNode(n) {
        const el = n.parentElement;
        if (!el || el.closest("script,style,head")) return NodeFilter.FILTER_REJECT;
        return n.data.trim() ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_REJECT;
      },
    });
    const r = document.createRange();
    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
      r.selectNodeContents(n);
      for (const b of r.getClientRects()) {
        if (b.width > 0 && b.height > 0) spans.push([depthOf(b.right), depthOf(b.left)]);
      }
    }
    for (const el of document.body.querySelectorAll("img,svg,video,hr,table")) {
      const b = el.getBoundingClientRect();
      if (b.width > 0 && b.height > 0) spans.push([depthOf(b.right), depthOf(b.left)]);
    }
    spans.sort((a, b) => a[0] - b[0]);
    const merged = [];
    for (const s of spans) {
      const last = merged[merged.length - 1];
      if (last && s[0] <= last[1] + 1) last[1] = Math.max(last[1], s[1]);
      else merged.push([s[0], s[1]]);
    }
    return merged;
  }

  // Cuts the lines into pages of whole lines.
  function paginateVertical() {
    const room = viewW() - 2 * margin();
    const lines = lineSpans();
    stops = [];
    let i = 0;
    while (i < lines.length) {
      const start = lines[i][0];
      let end = start;
      while (i < lines.length && lines[i][1] <= start + room + 0.5) {
        end = Math.max(end, lines[i][1]);
        i++;
      }
      // A line (or picture) wider than a page gets one to itself.
      if (end === start) {
        end = lines[i][1];
        i++;
      }
      stops.push([start, end]);
    }
    if (!stops.length) stops.push([margin(), margin() + room]);
    pages = stops.length;
  }

  function layout() {
    const de = document.documentElement;
    de.classList.add("wns");
    applyTone();
    if (vertical === null) vertical = decideVertical();
    de.classList.toggle("wns-v", vertical);
    de.classList.toggle("wns-h", !vertical);
    // Both the root and the body, so the pages are in the same mode as
    // the text whichever element the book styled.
    const mode = vertical ? "vertical-rl" : "horizontal-tb";
    de.style.setProperty("writing-mode", mode, "important");
    document.body.style.setProperty("writing-mode", mode, "important");
    de.style.setProperty("--wns-m", margin() + "px");
    de.style.setProperty("--wns-my", marginY + "px");
    de.style.setProperty("--wns-w", viewW() + "px");
    de.style.setProperty("--wns-h", viewH() + "px");
    const s = scroller();
    if (vertical) {
      s.scrollTop = 0;
      s.scrollLeft = 0;
      paginateVertical();
    } else {
      pages = Math.max(1, Math.round(s.scrollWidth / viewW()));
    }
    computeBlockPages();
  }

  function pageOfRect(r) {
    if (vertical) {
      const d = depthOf(r.right) + 1;
      let p = 0;
      for (let i = 0; i < stops.length; i++) if (stops[i][0] <= d) p = i;
      return p;
    }
    const p = Math.floor((r.left + scroller().scrollLeft + 1) / viewW());
    return Math.min(Math.max(p, 0), pages - 1);
  }

  function computeBlockPages() {
    blockPage = blocks.map((b) => {
      for (const e of b.nodes) {
        if (!e.node.data.trim()) continue;
        const r = document.createRange();
        r.selectNodeContents(e.node);
        const rects = r.getClientRects();
        if (rects.length) return pageOfRect(rects[0]);
      }
      return -1;
    });
    // Paragraphs with nothing visible take the page of the one before.
    let last = 0;
    for (let i = 0; i < blockPage.length; i++) {
      if (blockPage[i] < 0) blockPage[i] = last;
      else last = blockPage[i];
    }
  }

  function firstBlockOn(p) {
    let found = 0;
    for (let i = 0; i < blockPage.length; i++) {
      if (blockPage[i] <= p) found = i;
      if (blockPage[i] >= p && blocks[i].text.trim()) return i;
    }
    return found;
  }

  // The viewport x range the current page's lines occupy (vertical), so
  // the masks cover the rest. Horizontal pages need no masks.
  let visible = null;

  function show(p, report) {
    page = Math.min(Math.max(p, 0), pages - 1);
    const s = scroller();
    const left = layer("wns-mask-left");
    const right = layer("wns-mask-right");
    if (vertical) {
      const [start, end] = stops[page];
      s.scrollTop = 0;
      s.scrollLeft = -(start - margin());
      const x1 = viewW() - margin();
      const x0 = x1 - (end - start);
      visible = [x0, x1];
      place(left, 0, 0, Math.floor(x0), viewH());
      place(right, Math.ceil(x1), 0, viewW() - Math.ceil(x1), viewH());
    } else {
      s.scrollLeft = page * viewW();
      s.scrollTop = 0;
      visible = null;
      place(left, 0, 0, 0, 0);
      place(right, 0, 0, 0, 0);
    }
    drawHighlights();
    if (report !== false) bridge.onPage(page, pages, firstBlockOn(page));
  }

  // ---- text -----------------------------------------------------------

  function collectBlocks() {
    blocks = [];
    nodeIndex.clear();
    const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
      acceptNode(n) {
        const el = n.parentElement;
        if (!el || el.closest(SKIP)) return NodeFilter.FILTER_REJECT;
        return NodeFilter.FILTER_ACCEPT;
      },
    });
    let current = null;
    let currentEl = null;
    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
      const el = n.parentElement.closest(BLOCKS) || document.body;
      if (el !== currentEl) {
        current = { nodes: [], text: "" };
        blocks.push(current);
        currentEl = el;
      }
      const entry = { node: n, cp0: cpLen(current.text), cps: cpLen(n.data) };
      current.nodes.push(entry);
      current.text += n.data;
      nodeIndex.set(n, { block: blocks.length - 1, entry });
    }
  }

  function position(block, cp) {
    const b = blocks[block];
    if (!b || !b.nodes.length) return null;
    for (const e of b.nodes) {
      if (cp < e.cp0 + e.cps) return { node: e.node, offset: cpToUtf16(e.node.data, Math.max(0, cp - e.cp0)) };
    }
    const lastEntry = b.nodes[b.nodes.length - 1];
    return { node: lastEntry.node, offset: lastEntry.node.data.length };
  }

  function rangeFor(block, start, end) {
    const a = position(block, start);
    const z = position(block, end);
    if (!a || !z) return null;
    const r = document.createRange();
    r.setStart(a.node, a.offset);
    r.setEnd(z.node, z.offset);
    return r;
  }

  function onPage(x) {
    if (x < 0 || x > viewW()) return false;
    return !visible || (x >= visible[0] - 1 && x <= visible[1] + 1);
  }

  // The (paragraph, codepoint) under a point, or null when it isn't on a
  // character of this page: caretRangeFromPoint answers the nearest
  // caret even far from any text, so the character's box is checked.
  function hit(x, y) {
    if (!onPage(x)) return null;
    const caret = document.caretRangeFromPoint(x, y);
    if (!caret || caret.startContainer.nodeType !== Node.TEXT_NODE) return null;
    const node = caret.startContainer;
    const info = nodeIndex.get(node);
    if (!info) return null;
    const slack = 2;
    for (const u of [caret.startOffset, caret.startOffset - 1]) {
      if (u < 0 || u >= node.data.length) continue;
      const len = isHigh(node.data.charCodeAt(u)) ? 2 : 1;
      const r = document.createRange();
      r.setStart(node, u);
      r.setEnd(node, Math.min(u + len, node.data.length));
      for (const box of r.getClientRects()) {
        if (x >= box.left - slack && x <= box.right + slack && y >= box.top - slack && y <= box.bottom + slack) {
          return { block: info.block, cp: info.entry.cp0 + cpLen(node.data.slice(0, u)) };
        }
      }
    }
    return null;
  }

  // ---- highlights -----------------------------------------------------

  // name -> Ranges; drawn as boxes in the fixed highlight layer.
  const highlights = { sel: [], unknown: [], learning: [] };

  function drawHighlights() {
    const host = layer("wns-highlights");
    while (host.firstChild) host.removeChild(host.firstChild);
    const w = viewW();
    const h = viewH();
    for (const name of ["learning", "unknown", "sel"]) {
      for (const range of highlights[name]) {
        for (const b of range.getClientRects()) {
          if (b.right < 0 || b.left > w || b.bottom < 0 || b.top > h || !b.width || !b.height) continue;
          const box = document.createElementNS("http://www.w3.org/1999/xhtml", "div");
          box.className = "wns-hl wns-hl-" + name;
          if (name === "unknown") {
            // An underline: beside a vertical line (on its left, away
            // from the ruby), under a horizontal one.
            if (vertical) place(box, b.left - 1, b.top, 2, b.height);
            else place(box, b.left, b.bottom - 1, b.width, 2);
          } else {
            place(box, b.left, b.top, b.width, b.height);
          }
          host.appendChild(box);
        }
      }
    }
  }

  function setHighlight(name, ranges) {
    highlights[name] = ranges;
    drawHighlights();
  }

  // ---- gestures -------------------------------------------------------

  let touch = null;

  // Press and hold on a character, then drag, to choose exactly what to
  // look up: part of a long German compound, or a phrase. The span stays
  // in the paragraph the press started in, and is drawn as it grows;
  // letting go sends it (bridge.onSelect) instead of a tap.
  const holdMs = 450;
  const holdSlop = 10;
  let holdTimer = null;
  let picking = null; // { block, anchor, focus }
  // preventDefault on the touchend should stop the click that follows; a
  // click arriving anyway within this window is the same gesture's.
  let swallowUntil = 0;

  function showPick() {
    const a = Math.min(picking.anchor, picking.focus);
    const b = Math.max(picking.anchor, picking.focus) + 1;
    const r = rangeFor(picking.block, a, b);
    setHighlight("sel", r ? [r] : []);
  }

  document.addEventListener("touchstart", (e) => {
    clearTimeout(holdTimer);
    picking = null;
    if (e.touches.length !== 1) { touch = null; return; }
    const t = e.touches[0];
    touch = { x: t.clientX, y: t.clientY, time: Date.now() };
    holdTimer = setTimeout(() => {
      if (!touch) return;
      const h = hit(touch.x, touch.y);
      if (!h) return;
      picking = { block: h.block, anchor: h.cp, focus: h.cp };
      showPick();
    }, holdMs);
  }, { passive: true });

  document.addEventListener("touchmove", (e) => {
    const t = e.touches[0];
    if (!picking) {
      if (touch && t && (Math.abs(t.clientX - touch.x) > holdSlop || Math.abs(t.clientY - touch.y) > holdSlop)) clearTimeout(holdTimer);
      return;
    }
    e.preventDefault();
    const h = t && hit(t.clientX, t.clientY);
    if (h && h.block === picking.block && h.cp !== picking.focus) {
      picking.focus = h.cp;
      showPick();
    }
  }, { passive: false });

  document.addEventListener("touchcancel", () => {
    clearTimeout(holdTimer);
    picking = null;
    touch = null;
  });

  document.addEventListener("touchend", (e) => {
    clearTimeout(holdTimer);
    if (picking) {
      e.preventDefault();
      swallowUntil = Date.now() + 600;
      const p = picking;
      picking = null;
      touch = null;
      bridge.onSelect(p.block, Math.min(p.anchor, p.focus), Math.max(p.anchor, p.focus) + 1);
      return;
    }
    if (!touch) return;
    const t = e.changedTouches[0];
    const dx = t.clientX - touch.x;
    const dy = t.clientY - touch.y;
    touch = null;
    if (Math.abs(dx) > 80 && Math.abs(dx) > Math.abs(dy)) {
      e.preventDefault();
      // A swipe pulls the next page in from the side it comes from: from
      // the left in a right-to-left book.
      const forward = config.rtl ? dx > 0 : dx < 0;
      turn(forward ? 1 : -1);
    }
  });

  document.addEventListener("click", (e) => {
    e.preventDefault();
    if (Date.now() < swallowUntil) return;
    const link = e.target.closest && e.target.closest("a[href]");
    const x = e.clientX;
    const y = e.clientY;
    const fx = x / viewW();
    const fy = y / viewH();
    if (link && onPage(x)) {
      bridge.onLink(link.href);
      return;
    }
    const h = hit(x, y);
    bridge.onTap(h ? h.block : -1, h ? h.cp : -1, fx, fy);
  }, true);

  document.addEventListener("contextmenu", (e) => e.preventDefault());

  function turn(dir) {
    const next = page + dir;
    if (next < 0) bridge.onEdge(-1);
    else if (next >= pages) bridge.onEdge(1);
    else show(next);
  }

  // ---- what Kotlin calls ------------------------------------------------

  window.wns = {
    turn,
    goPage(p) { show(p); },
    select(block, start, end) {
      const r = rangeFor(block, start, end);
      if (!r) { setHighlight("sel", []); return; }
      const rects = r.getClientRects();
      if (rects.length) {
        const p = pageOfRect(rects[0]);
        if (p !== page) show(p);
      }
      setHighlight("sel", [r]);
    },
    clearSelection() { setHighlight("sel", []); },
    // The app's theme changed: recolour in place, nothing moves.
    setTone(t) {
      tone = t;
      applyTone();
    },
    // marks: [[block, start, length, status]], status "u" or "l".
    marks(list) {
      const unknown = [];
      const learning = [];
      for (const [block, start, length, status] of list) {
        const r = rangeFor(block, start, start + length);
        if (!r) continue;
        (status === "u" ? unknown : learning).push(r);
      }
      highlights.unknown = unknown;
      highlights.learning = learning;
      drawHighlights();
    },
  };

  // ---- start --------------------------------------------------------------

  function target(t) {
    if (!t) return 0;
    if (t.kind === "end") return pages - 1;
    if (t.kind === "block" && blockPage.length) {
      const r = rangeFor(t.block, t.offset || 0, (t.offset || 0) + 1);
      const rects = r ? r.getClientRects() : [];
      if (rects.length) return pageOfRect(rects[0]);
      return blockPage[Math.min(t.block, blockPage.length - 1)] || 0;
    }
    if (t.kind === "fragment" && t.fragment) {
      const el = document.getElementById(t.fragment);
      if (el) {
        const rects = el.getClientRects();
        if (rects.length) return pageOfRect(rects[0]);
      }
    }
    if (t.kind === "page") return t.page || 0;
    return 0;
  }

  function start() {
    try { config = Object.assign(config, JSON.parse(bridge.config())); } catch (e) {}
    try { tone = String(bridge.tone()); } catch (e) {}
    console.info("reader.js start " + location.pathname + " " + viewW() + "x" + viewH() + " rtl=" + config.rtl + " mode=" + config.mode);
    collectBlocks();
    layout();
    show(target(config.target), false);
    bridge.onChapter(JSON.stringify({ path: decodeURIComponent(location.pathname), blocks: blocks.map((b) => b.text), page, pages, vertical }));
    bridge.onPage(page, pages, firstBlockOn(page));
    console.info("reader.js laid out vertical=" + vertical + " pages=" + pages + " blocks=" + blocks.length);

    let resizeTimer = null;
    window.addEventListener("resize", () => {
      clearTimeout(resizeTimer);
      resizeTimer = setTimeout(() => {
        const keep = firstBlockOn(page);
        layout();
        // The page shrinks to make room for the lookup panel and grows
        // back when it closes: keep the selection in view if there is
        // one, else the paragraph that was at the top.
        const sel = highlights.sel[0];
        const rects = sel ? sel.getClientRects() : [];
        if (rects.length) show(pageOfRect(rects[0]));
        else show(target({ kind: "block", block: keep }));
        drawHighlights();
      }, 150);
    });
  }

  function whenReady() {
    const fonts = document.fonts ? document.fonts.ready : Promise.resolve();
    fonts.then(() => requestAnimationFrame(start));
  }

  if (document.readyState === "complete") whenReady();
  else window.addEventListener("load", whenReady);
})();
