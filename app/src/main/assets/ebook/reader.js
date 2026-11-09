// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

// The ebook screen's script, injected into every chapter the WebView
// shows (EbookScreen.kt serves it as /__wns/reader.js).
//
// Pages: the body is laid out in CSS columns one screen wide (or, for
// vertical text, one screen tall), and a page turn scrolls by one
// screen. Vertical-rl columns stack downward, so a vertical book pages
// by scrollTop and a horizontal one by scrollLeft.
//
// Text: every text node outside <rt>/<rp> is grouped by the paragraph
// (block element) it's in; the paragraphs' text goes to Kotlin, which
// splits it into sentences with gw-yomi. Offsets cross in codepoints
// both ways, so a tap maps to (paragraph, codepoint) and a sentence or a
// study token maps back to a DOM Range. Highlights use the CSS Custom
// Highlight API, which draws over the text without touching the DOM.
(function () {
  "use strict";
  const bridge = window.WnsBridge;
  if (!bridge) return;
  window.addEventListener("error", (e) => console.error("reader.js: " + e.message + " at " + e.lineno));

  const BLOCKS = "p,div,h1,h2,h3,h4,h5,h6,li,blockquote,dt,dd,td,th,pre,figcaption,section,article,header,footer,aside,nav,tr,body";
  const SKIP = "rt,rp,script,style,head";

  let config = { mode: "auto", rtl: false, margin: 24, target: { kind: "start" } };
  // Decided once, on the book's own styles: after the first layout the
  // computed writing mode is the one set here, so asking again on a
  // resize would only read back our own choice.
  let vertical = null;
  let page = 0;
  let pages = 1;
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

  // ---- layout ---------------------------------------------------------

  function scroller() { return document.scrollingElement || document.documentElement; }

  function viewW() { return window.innerWidth; }
  function viewH() { return window.innerHeight; }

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

  function layout() {
    const de = document.documentElement;
    de.classList.add("wns");
    if (vertical === null) vertical = decideVertical();
    de.classList.toggle("wns-v", vertical);
    de.classList.toggle("wns-h", !vertical);
    // Both the root and the body, so the columns are in the same mode
    // as the text whichever element the book styled.
    const mode = vertical ? "vertical-rl" : "horizontal-tb";
    de.style.setProperty("writing-mode", mode, "important");
    document.body.style.setProperty("writing-mode", mode, "important");
    de.style.setProperty("--wns-m", config.margin + "px");
    de.style.setProperty("--wns-w", viewW() + "px");
    de.style.setProperty("--wns-h", viewH() + "px");
    const s = scroller();
    pages = vertical
      ? Math.max(1, Math.round(s.scrollHeight / viewH()))
      : Math.max(1, Math.round(s.scrollWidth / viewW()));
    computeBlockPages();
  }

  function pageOfRect(r) {
    const s = scroller();
    const p = vertical
      ? Math.floor((r.top + s.scrollTop + 1) / viewH())
      : Math.floor((r.left + s.scrollLeft + 1) / viewW());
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

  function show(p, report) {
    page = Math.min(Math.max(p, 0), pages - 1);
    const s = scroller();
    if (vertical) {
      s.scrollTop = page * viewH();
      s.scrollLeft = 0;
    } else {
      s.scrollLeft = page * viewW();
      s.scrollTop = 0;
    }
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

  // The (paragraph, codepoint) under a point, or null when it isn't on a
  // character: caretRangeFromPoint answers the nearest caret even far
  // from any text, so the character's box is checked.
  function hit(x, y) {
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

  const highlights = window.CSS && CSS.highlights;

  function setHighlight(name, ranges) {
    if (!highlights) return;
    if (!ranges.length) highlights.delete(name);
    else highlights.set(name, new Highlight(...ranges));
  }

  // ---- gestures -------------------------------------------------------

  let touch = null;

  document.addEventListener("touchstart", (e) => {
    if (e.touches.length !== 1) { touch = null; return; }
    const t = e.touches[0];
    touch = { x: t.clientX, y: t.clientY, time: Date.now() };
  }, { passive: true });

  document.addEventListener("touchend", (e) => {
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
    const link = e.target.closest && e.target.closest("a[href]");
    const x = e.clientX;
    const y = e.clientY;
    const fx = x / viewW();
    const fy = y / viewH();
    if (link && fx > 0.2 && fx < 0.8) {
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
      if (!r) { setHighlight("wns-sel", []); return; }
      setHighlight("wns-sel", [r]);
      const rects = r.getClientRects();
      if (rects.length) {
        const p = pageOfRect(rects[0]);
        if (p !== page) show(p);
      }
    },
    clearSelection() { setHighlight("wns-sel", []); },
    // marks: [[block, start, length, status]], status "u" or "l".
    marks(list) {
      const unknown = [];
      const learning = [];
      for (const [block, start, length, status] of list) {
        const r = rangeFor(block, start, start + length);
        if (!r) continue;
        (status === "u" ? unknown : learning).push(r);
      }
      setHighlight("wns-unknown", unknown);
      setHighlight("wns-learning", learning);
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
        show(target({ kind: "block", block: keep }));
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
