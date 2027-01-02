/*
 * "If ... then" conditions of a script replay. Loaded together with automation_executor.js (same document-start script), in every frame.
 *
 *   window.__ruleWatch.poll([{id, kind, phrases, baseline}])  ->  JSON {id: {now, fresh, err}}
 *       now   = the condition is on screen at this moment
 *       fresh = it APPEARED since the watch was started (stays true even when it is gone again: toasts)
 *       baseline: what is on screen when the watch starts is old (used after a retry: the last try's message is still there)
 *   window.__ruleWatch.click({text, watch, waitMs})  ->  Promise<JSON {ok, native?, host?, err?}>
 *   window.__ruleWatch.stop()
 *
 * kind: "text" (words on screen), "element" (a button / link / box with that name), "css" (a selector).
 * Only what a person can see counts. Open shadow roots, closed ones kept by the executor, and frames are searched.
 */
(function () {
  var g = globalThis;
  if (g.__ruleWatch) return;

  var SCAN_MS = 200, IDLE_STOP_MS = 20000, CHILD_REPLY_MS = 700, NEAR_TIE_PX = 24;
  var watches = {};      // id -> {spec, old:Set, fresh, now, err, rect, observers}
  var timer = null, lastPolled = 0;
  var childStates = [];  // {win, at, states} of frames this script cannot read directly
  var IS_TOP = true;
  try { IS_TOP = window.top === window; } catch (_) { IS_TOP = false; }

  function J(o) { try { return JSON.stringify(o); } catch (_) { return "{}"; } }
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function norm(s) {
    var t = String(s == null ? "" : s);
    try { t = t.normalize("NFKC"); } catch (_) {}
    return t.replace(/[\u2018\u2019\u02BC\u2032]/g, "'").replace(/[\u201C\u201D]/g, '"').replace(/[\u200B-\u200F\u2060\uFEFF\u00AD]/g, "")
      .toLowerCase().replace(/[\s\u00A0]+/g, " ").trim();
  }

  // ---------------------------------------------------------------- where to look
  var SKIP = /^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|SELECT|TEXTAREA|HEAD|IFRAME|FRAME|OBJECT)$/;
  function shadowOf(el) { try { return el.shadowRoot || (g.__ddgShadow && g.__ddgShadow.map.get(el)) || null; } catch (_) { return null; } }

  // every tree that can be read: the document, its shadow roots, same-origin frames (ox/oy: where that frame sits in this window)
  function trees() {
    var out = [], foreign = [];
    function visit(root, ox, oy, frameEl, depth) {
      out.push({ root: root, ox: ox, oy: oy, frameEl: frameEl });
      if (depth > 6) return;
      var all; try { all = root.querySelectorAll("*"); } catch (_) { return; }
      for (var i = 0; i < all.length && i < 20000; i++) {
        var el = all[i], sr = shadowOf(el);
        if (sr) visit(sr, ox, oy, frameEl, depth + 1);
        if (el.tagName !== "IFRAME" && el.tagName !== "FRAME") continue;
        if (!shown(el, frameEl)) continue;
        var doc = null; try { doc = el.contentDocument; } catch (_) {}
        if (doc && doc.documentElement) {
          var r = el.getBoundingClientRect();
          visit(doc, ox + r.left + el.clientLeft, oy + r.top + el.clientTop, el, depth + 1);
        } else if (el.contentWindow) foreign.push({ win: el.contentWindow, el: el, ox: ox, oy: oy });
      }
    }
    visit(document, 0, 0, null, 0);
    return { list: out, foreign: foreign };
  }

  function up(n) {
    if (n.parentElement) return n.parentElement;
    var r = n.getRootNode ? n.getRootNode() : null;
    return r && r.host ? r.host : null;
  }

  // can a person see it? (display, visibility, opacity of any ancestor, clipped to nothing, pushed off the page)
  function shown(el, frameEl) {
    if (!el || el.nodeType !== 1 || !el.isConnected) return false;
    try {
      var w = el.ownerDocument.defaultView, cs = w.getComputedStyle(el);
      if (cs.visibility === "hidden" || cs.visibility === "collapse") return false;
      var r = el.getBoundingClientRect();
      if (cs.display === "contents") { var rg = el.ownerDocument.createRange(); rg.selectNodeContents(el); r = rg.getBoundingClientRect(); }
      if (r.width <= 2 || r.height <= 2) return false;
      if (r.right + w.scrollX <= 0 || r.bottom + w.scrollY <= 0) return false;
      var op = 1, fixedChain = cs.position === "fixed" || cs.position === "absolute";
      for (var n = el; n; n = up(n)) {
        var s = n === el ? cs : w.getComputedStyle(n);
        if (s.display === "none") return false;
        op *= Number(s.opacity);
        if (op < 0.1) return false;
        if (n !== el && !fixedChain && n !== n.ownerDocument.body && n !== n.ownerDocument.documentElement && /(hidden|clip)/.test(s.overflow + s.overflowX + s.overflowY)) {
          var p = n.getBoundingClientRect();
          if (p.width <= 2 || p.height <= 2) return false;   // a collapsed panel
        }
        if (n !== el && (s.position === "fixed" || s.position === "absolute")) fixedChain = true;
      }
      return frameEl ? shown(frameEl, null) : true;
    } catch (_) { return false; }
  }

  // ---------------------------------------------------------------- matching
  // the smallest elements whose text holds the phrase
  function holders(node, ph, out, depth) {
    var deeper = false, kids = node.children || [];
    for (var i = 0; i < kids.length; i++) {
      var k = kids[i];
      if (SKIP.test(k.tagName) || (k.hasAttribute && k.hasAttribute("data-automation-hud"))) continue;
      if (norm(k.textContent).indexOf(ph) >= 0) { deeper = true; if (depth < 60) holders(k, ph, out, depth + 1); }
    }
    if (!deeper) out.push(node);
  }

  function textMatches(tree, ph) {
    var found = [], root = tree.root.body || tree.root;
    if (norm(root.textContent).indexOf(ph) < 0) return found;
    var c = [];
    holders(root, ph, c, 0);
    for (var i = 0; i < c.length; i++) {
      var el = c[i].nodeType === 1 ? c[i] : c[i].host;
      if (!el || !shown(el, tree.frameEl)) continue;
      // textContent also holds hidden pieces; innerText is what is drawn
      var drawn = el.innerText === undefined ? el.textContent : el.innerText;
      if (norm(drawn).indexOf(ph) >= 0) found.push(el);
    }
    return found;
  }

  var CONTROLS = "button,a,input:not([type=hidden]),select,textarea,summary,label,[role=button],[role=link],[role=menuitem],[role=tab],[role=checkbox],[role=radio],[role=switch],[role=option],[role=dialog],[role=alert],[role=alertdialog],[onclick],[aria-label]";
  function namesOf(el) {
    var t = (el.tagName || "").toUpperCase(), type = String(el.type || "").toLowerCase(), out = [];
    if (t !== "INPUT" && t !== "SELECT" && t !== "TEXTAREA") out.push(el.innerText === undefined ? el.textContent : el.innerText);
    if (t === "INPUT" && /^(button|submit|reset)$/.test(type)) out.push(el.value);
    ["aria-label", "title", "placeholder", "alt", "name", "id"].forEach(function (a) { out.push(el.getAttribute(a)); });
    try { var im = el.querySelector("img[alt]"); if (im) out.push(im.getAttribute("alt")); } catch (_) {}
    try { if (el.labels) for (var i = 0; i < el.labels.length; i++) out.push(el.labels[i].textContent); } catch (_) {}
    return out.map(norm).filter(Boolean);
  }
  // the same name with only arrows, crosses or dots around it ("Continue →"). Never extra WORDS: "Close" is not "Close account"
  function bare(s) { return s.replace(/^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$/gu, ""); }

  // elements named `ph` in one tree: exact names, and (apart) names with only punctuation around it
  function namedIn(tree, ph) {
    var exact = [], loose = [], list = [];
    try { list = Array.prototype.slice.call(tree.root.querySelectorAll(CONTROLS)); } catch (_) {}
    // a "button" that is only a styled div / span: found by its text
    var t = textMatches(tree, ph);
    for (var k = 0; k < t.length; k++) if (list.indexOf(t[k]) < 0 && clickableOf(t[k])) list.push(t[k]);
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (el.closest && el.closest("[data-automation-hud]")) continue;
      var names = namesOf(el);
      var isExact = names.indexOf(ph) >= 0;
      var isLoose = !isExact && bare(ph) !== "" && names.some(function (n) { return bare(n) === bare(ph); });
      if ((isExact || isLoose) && shown(el, tree.frameEl)) (isExact ? exact : loose).push(el);
    }
    return { exact: exact, loose: loose };
  }

  function clickableOf(el) {
    for (var n = el, d = 0; n && d < 5; n = up(n), d++) {
      if (n === n.ownerDocument.body || n === n.ownerDocument.documentElement) break;
      if (n.matches("button,a[href],input,summary,label,select,[role=button],[role=link],[role=menuitem],[role=tab],[role=checkbox],[role=radio],[role=switch],[role=option],[onclick]")) return n;
      try { if (n.ownerDocument.defaultView.getComputedStyle(n).cursor === "pointer") {
        // the outermost element that still shows the hand is the control itself
        var o = n, p = up(n);
        while (p && p !== p.ownerDocument.body && p.ownerDocument.defaultView.getComputedStyle(p).cursor === "pointer") { o = p; p = up(p); }
        return o;
      } } catch (_) {}
    }
    return null;
  }

  // page coordinates: they stay comparable when the page is scrolled
  function rectIn(tree, el) {
    var r = el.getBoundingClientRect();
    return { l: r.left + tree.ox + window.scrollX, t: r.top + tree.oy + window.scrollY, w: r.width, h: r.height };
  }

  function matchesOf(spec, t) {
    var out = [], err = "";
    var phrases = (spec.phrases || []).map(spec.kind === "css" ? function (s) { return String(s).trim(); } : norm).filter(Boolean);
    for (var i = 0; i < t.list.length; i++) {
      var tree = t.list[i];
      for (var p = 0; p < phrases.length; p++) {
        var els = [];
        if (spec.kind === "css") {
          try { els = Array.prototype.filter.call(tree.root.querySelectorAll(phrases[p]), function (e) { return shown(e, tree.frameEl); }); }
          catch (_) { err = "not a valid selector: " + phrases[p]; }
        } else if (spec.kind === "element") {
          var n = namedIn(tree, phrases[p]);
          els = n.exact.length ? n.exact : n.loose;
        } else els = textMatches(tree, phrases[p]);
        for (var e = 0; e < els.length; e++) out.push({ el: els[e], tree: tree });
      }
    }
    return { found: out, err: err };
  }

  // ---------------------------------------------------------------- watching
  function scanOne(w, t, first) {
    var m = matchesOf(w.spec, t);
    var els = m.found.map(function (x) { return x.el; });
    w.err = m.err;
    w.now = els.length > 0;
    // what is on screen when a watch is armed is not "new" (on a page loaded later everything is)
    if (first && w.spec.baseline) { els.forEach(function (e) { w.old.add(e); }); }
    // an old one that was hidden or removed meanwhile counts as new when it shows again
    w.old.forEach(function (e) { if (els.indexOf(e) < 0) w.old.delete(e); });
    var news = els.filter(function (e) { return !w.old.has(e); });
    if (news.length) w.fresh = true;
    var pick = news.length ? news[0] : els[0];
    if (pick) { var x = m.found[els.indexOf(pick)]; w.rect = rectIn(x.tree, pick); }
  }

  function scanAll() {
    var ids = Object.keys(watches);
    if (!ids.length) return;
    var t = trees();
    ids.forEach(function (id) { try { scanOne(watches[id], t, false); } catch (_) {} });
  }

  var queued = false;
  function onMutations(list) {
    // a message the page wrote again (same box, same words) is a new message
    var ids = Object.keys(watches);
    for (var i = 0; i < list.length; i++) {
      var node = list[i].target;
      if (node && node.nodeType !== 1) node = node.parentElement;
      if (!node || list[i].type === "attributes") continue;
      for (var k = 0; k < ids.length; k++) {
        var w = watches[ids[k]];
        w.old.forEach(function (e) { if (e === node || e.contains(node)) w.old.delete(e); });
      }
    }
    if (!queued) { queued = true; setTimeout(function () { queued = false; scanAll(); }, 100); }
  }
  var observer = null;

  function stop() {
    watches = {};
    childStates = [];
    if (timer) { clearInterval(timer); timer = null; }
    if (observer) { observer.disconnect(); observer = null; }
  }

  function tick() {
    if (Date.now() - lastPolled > IDLE_STOP_MS) { stop(); return; }
    scanAll();
  }

  // starts the watches that are new, drops the ones no longer asked for, and returns what is known
  function update(specs) {
    lastPolled = Date.now();
    var t = null, wanted = {};
    specs.forEach(function (s) {
      wanted[s.id] = true;
      if (watches[s.id]) return;
      var w = { spec: s, old: new Set(), fresh: false, now: false, err: "", rect: null };
      watches[s.id] = w;
      t = t || trees();
      try { scanOne(w, t, true); } catch (e) { w.err = String((e && e.message) || e); }
    });
    Object.keys(watches).forEach(function (id) { if (!wanted[id]) delete watches[id]; });
    if (!timer) timer = setInterval(tick, SCAN_MS);
    if (!observer) {
      try {
        observer = new MutationObserver(onMutations);
        observer.observe(document.documentElement, { subtree: true, childList: true, characterData: true, attributes: true });
      } catch (_) {}
    }
    scanAll();
    var foreign = trees().foreign;
    foreign.forEach(function (f) { try { f.win.postMessage({ __ruleWatch: "poll", specs: specs }, "*"); } catch (_) {} });
    var out = {};
    specs.forEach(function (s) {
      var w = watches[s.id];
      out[s.id] = { now: w.now, fresh: w.fresh, err: w.err };
    });
    childStates = childStates.filter(function (c) { return Date.now() - c.at < 2000; });
    childStates.forEach(function (c) {
      if (!foreign.some(function (f) { return f.win === c.win; })) return;
      Object.keys(out).forEach(function (id) {
        var s = c.states[id];
        if (s) { out[id].now = out[id].now || !!s.now; out[id].fresh = out[id].fresh || !!s.fresh; }
      });
    });
    return out;
  }

  // ---------------------------------------------------------------- clicking
  function disabled(el) {
    for (var n = el; n; n = up(n)) {
      if (n.getAttribute("aria-disabled") === "true" || n.hasAttribute("inert")) return true;
    }
    try { return el.matches(":disabled"); } catch (_) { return !!el.disabled; }
  }
  function covered(el) {
    var doc = el.ownerDocument, w = doc.defaultView, r = el.getBoundingClientRect();
    if (r.bottom <= 0 || r.right <= 0 || r.top >= w.innerHeight || r.left >= w.innerWidth) return false;   // judged after scrolling to it
    var x = (Math.max(0, r.left) + Math.min(w.innerWidth, r.right)) / 2, y = (Math.max(0, r.top) + Math.min(w.innerHeight, r.bottom)) / 2;
    var hit = doc.elementFromPoint(x, y);
    while (hit) {
      var sr = shadowOf(hit), inner = sr && sr.elementFromPoint ? sr.elementFromPoint(x, y) : null;
      if (!inner || inner === hit) break;
      hit = inner;
    }
    if (!hit) return true;
    for (var n = hit; n; n = up(n)) if (n === el || (el.labels && Array.prototype.indexOf.call(el.labels, n) >= 0)) return false;
    for (var m = el; m; m = up(m)) if (m === hit) return false;
    return true;
  }
  function gap(a, b) {
    var dx = Math.max(0, a.l - (b.l + b.w), b.l - (a.l + a.w)), dy = Math.max(0, a.t - (b.t + b.h), b.t - (a.t + a.h));
    return Math.sqrt(dx * dx + dy * dy);
  }

  // the controls named `text` that can be seen here (this window and its same-origin frames)
  function localCandidates(text, watchId) {
    var ph = norm(text), t = trees(), exact = [], loose = [], seen = [];
    var msg = watches[watchId] && watches[watchId].rect;
    t.list.forEach(function (tree) {
      var n = namedIn(tree, ph);
      [[n.exact, exact], [n.loose, loose]].forEach(function (pair) {
        pair[0].forEach(function (el) {
          var c = clickableOf(el) || el;
          if (seen.indexOf(c) >= 0 || !shown(c, tree.frameEl)) return;
          seen.push(c);
          pair[1].push({ el: c, tree: tree, dist: msg ? gap(msg, rectIn(tree, c)) : null, off: disabled(c), under: covered(c) });
        });
      });
    });
    // a plain box that listens for taps without looking like a button: only when nothing better carries the name
    if (!exact.length && !loose.length) {
      t.list.forEach(function (tree) {
        textMatches(tree, ph).forEach(function (el) {
          if (seen.indexOf(el) >= 0 || norm(el.innerText) !== ph) return;
          seen.push(el);
          exact.push({ el: el, tree: tree, dist: msg ? gap(msg, rectIn(tree, el)) : null, off: disabled(el), under: covered(el) });
        });
      });
    }
    return { exact: exact, loose: loose, foreign: t.foreign };
  }

  function offscreen(el) {
    var w = el.ownerDocument.defaultView, r = el.getBoundingClientRect();
    return r.bottom <= 0 || r.right <= 0 || r.top >= w.innerHeight || r.left >= w.innerWidth;
  }

  function pressLocal(item) {
    var el = item.el;
    var w = el.ownerDocument.defaultView, r = el.getBoundingClientRect();
    if (el.tagName === "A" && el.target === "_blank") el.target = "_self";
    // the engine's "clickcheck" reads this: a page that ignores the dispatched click gets a real tap
    var chk = { el: el, href: location.href, muts: 0, mo: null };
    try {
      chk.mo = new MutationObserver(function (l) { chk.muts += l.length; });
      chk.mo.observe(el.ownerDocument.documentElement, { subtree: true, childList: true, attributes: true, characterData: true });
    } catch (_) {}
    g.__ddgClickCheck = chk;
    window.__ddgNavMark = true;
    var base = { bubbles: true, cancelable: true, composed: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0, view: w };
    try {
      el.dispatchEvent(new w.PointerEvent("pointerdown", Object.assign({ pointerId: 1, pointerType: "mouse", isPrimary: true, buttons: 1 }, base)));
      el.dispatchEvent(new w.MouseEvent("mousedown", Object.assign({ buttons: 1 }, base)));
      el.dispatchEvent(new w.PointerEvent("pointerup", Object.assign({ pointerId: 1, pointerType: "mouse", isPrimary: true }, base)));
      el.dispatchEvent(new w.MouseEvent("mouseup", base));
    } catch (_) {}
    // answer first, click after: a click that loads another page must not take the answer with it
    setTimeout(function () { try { el.click(); } catch (_) {} }, 30);
    return { ok: true, host: IS_TOP ? "" : location.hostname };
  }

  // one look for the button, in this window and every frame below it
  function survey(text, watchId) {
    var mine = localCandidates(text, watchId);
    var asks = mine.foreign.map(function (f) {
      return ask(f.win, { __ruleWatch: "survey", text: text, watch: watchId }).then(function (a) { return { f: f, a: a }; });
    });
    return Promise.all(asks).then(function (answers) {
      var items = [];
      function add(list, loose) {
        list.forEach(function (c) { items.push({ local: c, dist: c.dist, off: c.off, under: c.under, loose: loose, key: signature(c) }); });
      }
      add(mine.exact, false); add(mine.loose, true);
      answers.forEach(function (x) {
        ((x.a && x.a.items) || []).forEach(function (it, i) {
          items.push({ win: x.f.win, frame: x.f, index: i, dist: it.dist, off: it.off, under: it.under, loose: it.loose, key: "f" + i + it.key });
        });
      });
      var ex = items.filter(function (i) { return !i.loose; });
      return ex.length ? ex : items;
    });
  }
  function signature(c) { var r = c.el.getBoundingClientRect(); return Math.round(r.left) + "," + Math.round(r.top) + "," + Math.round(r.width); }

  var seq = 0;
  function ask(win, message) {
    return new Promise(function (resolve) {
      var id = "w" + (++seq) + Math.random().toString(36).slice(2);
      var done = false;
      function finish(v) { if (done) return; done = true; window.removeEventListener("message", on); resolve(v); }
      function on(ev) { var d = ev.data; if (ev.source === win && d && d.__ruleWatch === "reply" && d.id === id) finish(d.value); }
      window.addEventListener("message", on);
      setTimeout(function () { finish(null); }, CHILD_REPLY_MS);
      try { win.postMessage(Object.assign({}, message, { id: id }), "*"); } catch (_) { finish(null); }
    });
  }

  function offsetNative(res, frame) {
    if (res && res.native) {
      var r = frame.el.getBoundingClientRect();
      res.native.x += r.left + frame.el.clientLeft + frame.ox;
      res.native.y += r.top + frame.el.clientTop + frame.oy;
    }
    return res;
  }

  // where a real finger would tap it (same shape as the executor's)
  function nativeOf(item) {
    var el = item.el, r = el.getBoundingClientRect(), vv = window.visualViewport;
    return { x: r.left + r.width / 2 + item.tree.ox, y: r.top + r.height / 2 + item.tree.oy, dpr: window.devicePixelRatio || 1,
      vs: vv ? vv.scale : 1, vx: vv ? vv.offsetLeft : 0, vy: vv ? vv.offsetTop : 0 };
  }

  async function click(p) {
    var until = Date.now() + (p.waitMs || 10000), why = "no button or link named \"" + p.text + "\" showed up", last = "";
    while (true) {
      var items = await survey(p.text, p.watch);
      if (items.length) {
        var usable = items.filter(function (i) { return !i.off && !i.under; });
        if (!usable.length) {
          why = "\"" + p.text + "\" is " + (items.some(function (i) { return i.off; }) ? "disabled" : "covered by something else");
          // covered may only mean it is under a sticky bar: bring it to the middle and look again
          items.forEach(function (i) { if (i.under && i.local) try { i.local.el.scrollIntoView({ block: "center" }); } catch (_) {} });
          last = "";
        } else {
          usable.sort(function (a, b) { return (a.dist == null ? 1e9 : a.dist) - (b.dist == null ? 1e9 : b.dist); });
          var best = usable[0], next = usable[1];
          var tie = next && ((best.dist == null) || (next.dist != null && next.dist - best.dist < NEAR_TIE_PX));
          if (tie) { why = usable.length + " buttons are named \"" + p.text + "\" and none is clearly the right one"; last = ""; }
          else if (best.local && offscreen(best.local.el)) { best.local.el.scrollIntoView({ block: "center", inline: "nearest" }); last = ""; await sleep(250); if (Date.now() < until) continue; why = "\"" + p.text + "\" could not be brought on screen"; }
          else if (last !== best.key) { last = best.key; await sleep(250); continue; }   // still sliding in: wait until it holds still
          else if (best.local) {
            var res = pressLocal(best.local);
            res.native = nativeOf(best.local);
            return J(res);
          } else {
            var got = await ask(best.win, { __ruleWatch: "press", text: p.text, watch: p.watch, index: best.index });
            if (got && got.ok) return J(offsetNative(got, best.frame));
            why = "the button in the frame did not answer"; last = "";
          }
        }
      }
      if (Date.now() >= until) return J({ ok: false, err: why });
      await sleep(250);
    }
  }

  // ---------------------------------------------------------------- frames
  window.addEventListener("message", function (ev) {
    var d = ev.data;
    if (!d || typeof d !== "object" || !d.__ruleWatch) return;
    var src = ev.source;
    function reply(msg) { try { src.postMessage(msg, "*"); } catch (_) {} }
    if (d.__ruleWatch === "state") {
      childStates = childStates.filter(function (c) { return c.win !== src; });
      childStates.push({ win: src, at: Date.now(), states: d.states || {} });
      return;
    }
    if (IS_TOP || src !== window.parent) return;   // only the page around a frame may direct it
    if (d.__ruleWatch === "poll") reply({ __ruleWatch: "state", states: update(d.specs || []) });
    else if (d.__ruleWatch === "survey") {
      survey(d.text, d.watch).then(function (items) {
        reply({ __ruleWatch: "reply", id: d.id, value: { items: items.map(function (i) { return { dist: i.dist, off: i.off, under: i.under, loose: i.loose, key: i.key }; }) } });
      });
    } else if (d.__ruleWatch === "press") {
      survey(d.text, d.watch).then(async function (items) {
        var it = items[d.index], res = null;
        if (it && !it.off && !it.under) {
          if (it.local) { res = pressLocal(it.local); res.native = nativeOf(it.local); }
          else { res = await ask(it.win, { __ruleWatch: "press", text: d.text, watch: d.watch, index: it.index }); if (res) res = offsetNative(res, it.frame); }
        }
        reply({ __ruleWatch: "reply", id: d.id, value: res });
      });
    }
  }, false);

  g.__ruleWatch = {
    poll: function (specs) { return J(update(specs || [])); },
    click: click,
    stop: stop,
  };
})();
