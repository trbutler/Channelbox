"use strict";
/*
 * Cablebox bridge content script.
 *
 * Runs on https://watch.spectrum.net/*. Inert unless the page URL carries
 * cbharvest=1; then it harvests the Spectrum lineup (channel number, name,
 * tmsGuideId) from inside the signed-in web app:
 *
 *   1. Replay the app's own guide-grid request (found in the performance
 *      resource timeline — right host, right params). The grid payload
 *      carries every channel with its tmsGuideId.
 *   2. Failing that, call the guide channels API directly, probing the
 *      access-token candidates found in the app's web storage (the API
 *      requires an Authorization header; cookies alone get a 400).
 *
 * All fetching uses the PAGE's own fetch (wrappedJSObject), so requests
 * are first-class page requests with the app's session. Token values are
 * never logged and never leave the page except as an Authorization header
 * to Spectrum's own API. Results stream back to the native side in ~24KB
 * chunks via native messaging (enabled by the manifest's geckoViewAddons +
 * nativeMessagingFromContent permissions).
 */
(function () {
  if (window.__cbBridgeStarted) return;
  window.__cbBridgeStarted = true;
  var DVR = location.search.indexOf("cbdvr=1") !== -1;
  var HARVEST = location.search.indexOf("cbharvest=1") !== -1;

  // Persistent native messaging port for low-latency in-page SPA tuning and
  // background <video> pause/resume. Always active on watch.spectrum.net.
  // Root the port and its listeners on window.__cbControl so SpiderMonkey's
  // cycle collector cannot reclaim an isolated port <-> listener cycle ~1 s
  // after page load.
  var unloading = false;
  var reconnectAttempts = 0;
  var reconnectTimer = null;
  window.addEventListener("pagehide", function () {
    unloading = true;
    if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
  });

  function startControlPort() {
    if (unloading) return;
    if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
    var port;
    try {
      port = browser.runtime.connectNative("browser");
    } catch (e) {
      return;
    }
    var connectedAt = Date.now();
    var activeTuneCleanup = null;

    function setVideoPaused(paused) {
      var w = window.wrappedJSObject;
      var videos = w.document.querySelectorAll("video");
      var count = 0;
      for (var i = 0; i < videos.length; i++) {
        var v = videos[i];
        try {
          if (paused) {
            v.muted = true;
            v.pause();
          } else {
            v.muted = false;
            var p = v.play();
            if (p && typeof p.catch === "function") p.catch(function () {});
          }
          count++;
        } catch (e) {}
      }
      try {
        port.postMessage({ type: paused ? "paused" : "resumed", count: count });
      } catch (e) {}
    }

    function spaTune(tmsid, seq) {
      if (activeTuneCleanup) {
        activeTuneCleanup();
        activeTuneCleanup = null;
      }
      var w = window.wrappedJSObject;
      var idStr = String(tmsid);
      var prevUrl = location.pathname + location.search + location.hash;
      var targetUrl = "/livetv?tmsid=" + encodeURIComponent(idStr);
      var done = false;
      var t0 = Date.now();
      var prevResCount = 0;
      try { prevResCount = performance.getEntriesByType("resource").length; } catch (e) {}
      var videos = w.document.querySelectorAll("video");
      var prevSrcs = [];
      for (var i = 0; i < videos.length; i++) {
        try { prevSrcs.push(videos[i].currentSrc || videos[i].src || ""); } catch (e) { prevSrcs.push(""); }
      }

      var listeners = [];
      var poll = null;
      var stopTimer = null;

      function cleanup() {
        if (poll) { clearInterval(poll); poll = null; }
        if (stopTimer) { clearTimeout(stopTimer); stopTimer = null; }
        for (var idx = 0; idx < listeners.length; idx++) {
          try { listeners[idx][0].removeEventListener(listeners[idx][1], onVideoSignal); } catch (err) {}
        }
        listeners = [];
        activeTuneCleanup = null;
      }

      function confirm(via) {
        if (done) return;
        done = true;
        cleanup();
        setVideoPaused(false);
        try {
          port.postMessage({ type: "tune-ack", seq: seq, tmsid: tmsid, via: via, ms: Date.now() - t0 });
        } catch (e) {}
      }

      function onVideoSignal(ev) {
        confirm("video-" + ev.type);
      }

      for (var j = 0; j < videos.length; j++) {
        var evs = ["emptied", "loadstart", "loadedmetadata"];
        for (var e = 0; e < evs.length; e++) {
          try {
            videos[j].addEventListener(evs[e], onVideoSignal, { once: true });
            listeners.push([videos[j], evs[e]]);
          } catch (err) {}
        }
      }

      poll = setInterval(function () {
        if (done) return;
        try {
          var curVideos = w.document.querySelectorAll("video");
          for (var k = 0; k < curVideos.length; k++) {
            var cs = curVideos[k].currentSrc || curVideos[k].src || "";
            if (cs && cs !== (prevSrcs[k] || "")) {
              confirm("video-src");
              return;
            }
          }
          var entries = performance.getEntriesByType("resource");
          for (var r = prevResCount; r < entries.length; r++) {
            var name = entries[r].name || "";
            if (name.indexOf(idStr) !== -1) {
              confirm("net-tmsid");
              return;
            }
          }
        } catch (err) {}
      }, 60);

      // If the SPA did not react within 650 ms, restore the URL so the native
      // 750 ms fallback loadUri always sees a clean navigation.
      stopTimer = setTimeout(function () {
        if (!done) {
          var curResCount = 0;
          var curVidCount = 0;
          try { curResCount = performance.getEntriesByType("resource").length - prevResCount; } catch (err) {}
          try { curVidCount = w.document.querySelectorAll("video").length; } catch (err) {}
          try { w.history.replaceState(w.history.state, "", prevUrl); } catch (err) {}
          try {
            port.postMessage({
              type: "log",
              msg: "spa timeout seq=" + seq + " tmsid=" + idStr + " videos=" + curVidCount + " newRes=" + curResCount
            });
          } catch (err) {}
        }
        cleanup();
      }, 650);

      activeTuneCleanup = cleanup;

      try {
        w.history.pushState(w.history.state, "", targetUrl);
        w.dispatchEvent(new w.PopStateEvent("popstate", cloneInto({ state: w.history.state }, w)));
      } catch (err) {
        try { port.postMessage({ type: "log", msg: "spa pushState error: " + (err && err.message ? err.message : err) }); } catch (e) {}
      }
    }

    function onMessage(msg) {
      if (!msg || typeof msg !== "object") return;
      if (msg.cmd === "tune" && msg.tmsid) {
        spaTune(msg.tmsid, msg.seq || 0);
      } else if (msg.cmd === "pause") {
        setVideoPaused(true);
      } else if (msg.cmd === "resume") {
        setVideoPaused(false);
      }
    }

    function onDisconnect(p) {
      if (activeTuneCleanup) activeTuneCleanup();
      if (window.__cbPort === port) {
        window.__cbPort = null;
        window.__cbControl = null;
      }
      var errMsg = (p && p.error && p.error.message) ? p.error.message
        : (port && port.error && port.error.message) ? port.error.message : "none";
      var aliveMs = Date.now() - connectedAt;
      try {
        browser.runtime.sendNativeMessage("browser", {
          type: "log",
          msg: "control port onDisconnect aliveMs=" + aliveMs + " err=" + errMsg + " unloading=" + unloading
        }).catch(function () {});
      } catch (e) {}
      if (unloading) return;
      if (aliveMs >= 10000) reconnectAttempts = 0;
      if (reconnectAttempts < 3) {
        var delays = [500, 1500, 3000];
        var wait = delays[reconnectAttempts++];
        reconnectTimer = setTimeout(startControlPort, wait);
      }
    }

    port.onMessage.addListener(onMessage);
    port.onDisconnect.addListener(onDisconnect);
    window.__cbPort = port;
    window.__cbControl = { port: port, onMessage: onMessage, onDisconnect: onDisconnect };

    try {
      port.postMessage({ type: "ready", path: location.pathname });
    } catch (e) {}
  }

  startControlPort();
  if (!DVR && !HARVEST) return;
  console.log("CBridge: content script injected, " + (DVR ? "dvr probe" : "harvest") + " mode");

  var PATH = "/ipvs/api/smarttv/nmdepgs/v1/guide/channels";
  var CHUNK = 24 * 1024;

  function send(msg) {
    try {
      return browser.runtime.sendNativeMessage("browser", msg);
    } catch (e) {
      return Promise.reject(e);
    }
  }
  function log(msg) {
    console.log("CBridge: " + msg);
    send({ type: "log", msg: String(msg) }).catch(function () {});
  }
  function fail(msg) {
    send({ type: "error", msg: String(msg) }).catch(function () {});
  }
  function sleep(ms) {
    return new Promise(function (res) { setTimeout(res, ms); });
  }
  function originPath(u) {
    try {
      var p = new URL(u);
      return p.origin + p.pathname;
    } catch (e) {
      return "(unparseable url)";
    }
  }

  // The page's own fetch, so requests carry the page principal/session.
  // The init object must be cloned into the page compartment first —
  // otherwise Xray denies the page's fetch access to its properties.
  async function fetchText(url, token) {
    var w = window.wrappedJSObject;
    var headers = { "Accept": "application/json" };
    if (token) headers["Authorization"] = "Bearer " + token;
    var init = cloneInto({ credentials: "include", headers: headers }, w);
    var r = await w.fetch(url, init);
    return { status: r.status, ok: r.ok, text: await r.text() };
  }

  function isJsonWithChannels(text) {
    if (!text || text.charAt(0) === "<") return false;
    try {
      JSON.parse(text);
    } catch (e) {
      return false;
    }
    return text.indexOf("tmsGuideId") !== -1;
  }

  // URLs the app itself used, harvested from the performance timeline.
  function discover() {
    var gridUrls = [];
    var channelUrls = [];
    var lineupUrls = [];
    var apiOrigin = null;
    try {
      var entries = performance.getEntriesByType("resource");
      var seen = {};
      for (var i = 0; i < entries.length; i++) {
        var name = entries[i].name;
        if (name.indexOf("/guide/") !== -1 && name.indexOf("grid") !== -1 &&
            gridUrls.indexOf(name) === -1) {
          gridUrls.push(name);
        }
        if (name.indexOf("/lineup/") !== -1 && lineupUrls.indexOf(name) === -1) {
          lineupUrls.push(name);
        }
        if (name.indexOf("/guide/channels") !== -1 && channelUrls.indexOf(name) === -1) {
          channelUrls.push(name);
        }
        if (name.indexOf("ipvs") !== -1 || name.indexOf("/api/") !== -1) {
          var op = originPath(name);
          if (!seen[op]) {
            seen[op] = true;
            if (Object.keys(seen).length <= 12) log("app call: " + op);
          }
          try { apiOrigin = apiOrigin || new URL(name).origin; } catch (e) {}
        }
      }
    } catch (e) {
      log("performance scan failed: " + e);
    }
    if (gridUrls.length) log("discovered grid URL: " + originPath(gridUrls[gridUrls.length - 1]));
    if (lineupUrls.length) log("discovered lineup URL: " + originPath(lineupUrls[lineupUrls.length - 1]));
    return { gridUrls: gridUrls, channelUrls: channelUrls, lineupUrls: lineupUrls, apiOrigin: apiOrigin };
  }

  // Every plausible token in web storage: JWT-shaped strings anywhere
  // (including inside JSON blobs) and values of token-named keys/fields.
  // Values are never logged — only where found, length, and the HTTP
  // status they produced.
  function collectTokens() {
    var out = [];
    var seenTok = {};
    function add(where, token, prio) {
      if (!token || token.length < 20 || token.length > 8000) return;
      if (seenTok[token]) return;
      seenTok[token] = true;
      out.push({ where: where, token: token, prio: prio });
    }
    function scanValue(where, v, depth) {
      if (typeof v !== "string") return;
      var re = /eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+/g;
      var m;
      while ((m = re.exec(v)) !== null) add(where, m[0], depth);
      if (v.charAt(0) === "{" && depth < 2) {
        try { scanObj(where, JSON.parse(v), depth + 1); } catch (e) {}
      }
    }
    function scanObj(where, o, depth) {
      if (!o || typeof o !== "object" || depth > 4) return;
      for (var k in o) {
        var v = o[k];
        if (typeof v === "string") {
          if (/token/i.test(k)) add(where + "." + k, v.replace(/^Bearer\s+/i, ""), 0);
          scanValue(where + "." + k, v, depth);
        } else if (v && typeof v === "object") {
          scanObj(where + "." + k, v, depth + 1);
        }
      }
    }
    var w = window.wrappedJSObject;
    var stores = [];
    try { stores.push(["local", w.localStorage]); } catch (e) {}
    try { stores.push(["session", w.sessionStorage]); } catch (e) {}
    for (var s = 0; s < stores.length; s++) {
      var store = stores[s][1];
      if (!store) continue;
      var n = 0;
      try { n = store.length; } catch (e) { continue; }
      for (var i = 0; i < n; i++) {
        var k, v;
        try { k = store.key(i); v = store.getItem(k); } catch (e) { continue; }
        if (!k || !v) continue;
        if (/token/i.test(k) && v.charAt(0) !== "{") {
          add(stores[s][0] + ":" + k, v.replace(/^Bearer\s+/i, ""), 0);
        }
        scanValue(stores[s][0] + ":" + k, v, 0);
      }
    }
    out.sort(function (a, b) { return a.prio - b.prio; });
    return out;
  }

  async function tryFetch(found, tokens) {
    log(tokens.length + " token candidates in storage");
    var attempts = [null].concat(tokens);
    var lastErr = "no attempt made";

    // Phase 1: replay the app's own grid request(s).
    for (var g = 0; g < found.gridUrls.length; g++) {
      var gurl = found.gridUrls[found.gridUrls.length - 1 - g];
      for (var a = 0; a < attempts.length; a++) {
        var cand = attempts[a];
        try {
          var res = await fetchText(gurl, cand ? cand.token : null);
          log("grid probe " + (cand ? cand.where : "no token") +
              " -> HTTP " + res.status + ", " + res.text.length + " chars");
          if (res.ok && isJsonWithChannels(res.text)) return res.text;
          if (res.status !== 400 && res.status !== 401) break;
          lastErr = "grid HTTP " + res.status + " " + res.text.slice(0, 120);
        } catch (e) {
          lastErr = String(e && e.message ? e.message : e);
          log("grid probe failed: " + lastErr);
          break;
        }
      }
    }

    // Phase 2: the channels API on each plausible host, probing tokens
    // against the real API host first.
    var urls = found.channelUrls.slice();
    if (found.apiOrigin) urls.push(found.apiOrigin + PATH);
    if (found.gridUrls.length) {
      // The EPGS host served the grid with no token; its channels
      // endpoint (same path family) is worth trying too.
      try {
        var go = new URL(found.gridUrls[0]).origin;
        urls.push(go + "/epgs" + PATH);
        urls.push(go + PATH);
      } catch (e) {}
    }
    urls.push(location.origin + PATH);
    urls.push("https://api.spectrum.net" + PATH);
    urls.push("https://apis.spectrum.net" + PATH);
    var probeUrl = null;
    for (var i = 0; i < urls.length; i++) {
      if (urls[i].indexOf("apis-vid") !== -1) { probeUrl = urls[i]; break; }
    }
    if (!probeUrl) probeUrl = urls[0];
    var winToken = null;
    for (var b = 0; b < attempts.length; b++) {
      var c2 = attempts[b];
      try {
        var r2 = await fetchText(probeUrl, c2 ? c2.token : null);
        log("channels probe " + (c2 ? c2.where + " (" + c2.token.length + " chars)" : "no token") +
            " -> HTTP " + r2.status + ", " + r2.text.length + " chars");
        if (r2.status === 400 || r2.status === 401) {
          lastErr = "HTTP " + r2.status + " " + r2.text.slice(0, 120);
          continue;
        }
        if (r2.ok && isJsonWithChannels(r2.text)) return r2.text;
        winToken = c2;
        lastErr = "HTTP " + r2.status + ", " + r2.text.length + " chars";
        break;
      } catch (e) {
        lastErr = String(e && e.message ? e.message : e);
        log("channels probe failed: " + lastErr);
      }
    }
    for (var j = 0; j < urls.length; j++) {
      if (urls[j] === probeUrl) continue;
      try {
        var r3 = await fetchText(urls[j], winToken ? winToken.token : null);
        log("status " + r3.status + ", " + r3.text.length + " chars from " + originPath(urls[j]));
        if (r3.ok && isJsonWithChannels(r3.text)) return r3.text;
        if (r3.status >= 400 && r3.text.charAt(0) !== "<") {
          log("error body: " + r3.text.slice(0, 200));
        }
      } catch (e) {
        log("fetch failed for " + originPath(urls[j]) + ": " + (e && e.message ? e.message : e));
      }
    }
    throw new Error(lastErr);
  }

  async function sendChunks(kind, text) {
    var total = Math.ceil(text.length / CHUNK);
    log("sending " + total + " " + kind + " chunks");
    for (var i = 0; i < total; i++) {
      await send({
        type: kind,
        chunk: i,
        total: total,
        data: text.slice(i * CHUNK, (i + 1) * CHUNK)
      });
    }
    await send({ type: kind + "-done" });
  }

  // The grid payload maps tmsGuideId -> programs (with callSigns) but has
  // no channel numbers; the app's lineup call carries the number/name/id
  // mapping. Best-effort: a lineup failure does not fail the harvest.
  async function tryLineup(found, tokens) {
    var urls = found.lineupUrls.slice();
    urls.push("https://apis-vid.spectrum.net/lantern/api/smarttv/lineup/v1");
    var attempts = [null].concat(tokens);
    for (var u = 0; u < urls.length; u++) {
      for (var a = 0; a < attempts.length; a++) {
        var cand = attempts[a];
        try {
          var res = await fetchText(urls[u], cand ? cand.token : null);
          log("lineup probe " + (cand ? cand.where : "no token") + " " +
              originPath(urls[u]) + " -> HTTP " + res.status + ", " + res.text.length + " chars");
          if (res.ok && res.text.charAt(0) !== "<" && res.text.length > 100) {
            try {
              JSON.parse(res.text);
              return res.text;
            } catch (e) { /* not JSON */ }
          }
          if (res.status !== 400 && res.status !== 401) break;
        } catch (e) {
          log("lineup probe failed: " + (e && e.message ? e.message : e));
          break;
        }
      }
    }
    return null;
  }

  // Last resort for the number/name mapping: the app caches API responses
  // and UI state in web storage (lkgcache-*, ven-library-state). Walk any
  // stored JSON that mentions tmsGuideId and collect the channel-shaped
  // objects (id + number/name/callSign) — only those objects are sent.
  function harvestFromState() {
    var w = window.wrappedJSObject;
    var foundObjs = [];
    var seenIds = {};
    function walk(o, depth) {
      if (!o || typeof o !== "object" || depth > 6) return;
      if (!Array.isArray(o)) {
        var id = o.tmsGuideId || o.tmsGuideServiceId;
        if (id && (o.channelNumber !== undefined || o.number !== undefined ||
                   o.displayChannel !== undefined || o.callSign || o.name || o.title)) {
          var key = String(id);
          if (!seenIds[key]) {
            seenIds[key] = true;
            foundObjs.push(o);
          }
        }
      }
      for (var k in o) {
        try { walk(o[k], depth + 1); } catch (e) {}
      }
    }
    var stores = [];
    try { stores.push(w.localStorage); } catch (e) {}
    try { stores.push(w.sessionStorage); } catch (e) {}
    for (var s = 0; s < stores.length; s++) {
      var store = stores[s];
      if (!store) continue;
      var n = 0;
      try { n = store.length; } catch (e) { continue; }
      for (var i = 0; i < n; i++) {
        var v;
        try { v = store.getItem(store.key(i)); } catch (e) { continue; }
        if (!v || v.indexOf("tmsGuideId") === -1) continue;
        try { walk(JSON.parse(v), 0); } catch (e) {}
      }
    }
    log("state scan found " + foundObjs.length + " channel objects");
    return foundObjs.length ? JSON.stringify(foundObjs) : null;
  }

  async function main() {
    try {
      if (document.readyState !== "complete") {
        await new Promise(function (res) {
          window.addEventListener("load", res, { once: true });
        });
      }
      log("page loaded; waiting for app boot");
      await sleep(6000);
      var found = discover();
      var tokens = collectTokens();
      log(tokens.length + " token candidates in storage");
      var text = await tryFetch(found, tokens);
      await sendChunks("channels", text);
      var lineup = await tryLineup(found, tokens);
      if (!lineup) lineup = harvestFromState();
      if (lineup) {
        await sendChunks("lineup", lineup);
      } else {
        log("lineup fetch failed (grid data still harvested)");
      }
      log("harvest sent");
    } catch (e) {
      fail(e && e.message ? e.message : String(e));
    }
  }

  // DVR reachability probe (read-only): ask the cDVR API for the
  // account quota and the recorded-programs list from inside the
  // signed-in page, reusing the harvest's token discovery. Only
  // HTTP statuses, JSON key names and array lengths are reported -
  // never bodies, values or tokens. Nothing is scheduled or changed.
  async function dvrMain() {
    try {
      if (document.readyState !== "complete") {
        await new Promise(function (res) {
          window.addEventListener("load", res, { once: true });
        });
      }
      log("dvr probe: page loaded; waiting for app boot");
      await sleep(6000);
      var found = discover();
      var tokens = collectTokens();
      log("dvr probe: " + tokens.length + " token candidates in storage");
      var origins = [];
      if (found.apiOrigin) origins.push(found.apiOrigin);
      if (origins.indexOf(location.origin) === -1) origins.push(location.origin);
      var targets = [
        "/ipvs/api/smarttv/cdvr/v1/quota",
        "/ipvs/api/smarttv/cdvr/v1/programs"
      ];
      var attempts = [null].concat(tokens);
      for (var t = 0; t < targets.length; t++) {
        var settled = false;
        for (var o = 0; o < origins.length && !settled; o++) {
          for (var a = 0; a < attempts.length && !settled; a++) {
            var cand = attempts[a];
            try {
              var res = await fetchText(origins[o] + targets[t], cand ? cand.token : null);
              var summary = "";
              if (res.ok) {
                try {
                  var j = JSON.parse(res.text);
                  summary = Array.isArray(j) ? "json array len " + j.length
                    : "json keys " + Object.keys(j).slice(0, 12).join(",");
                } catch (e) { summary = "non-json " + res.text.length + " chars"; }
              }
              log("dvr probe " + targets[t] + " @ " + origins[o] +
                  " (" + (cand ? cand.where : "no token") + ") -> HTTP " + res.status +
                  (summary ? ", " + summary : ""));
              if (res.status !== 400 && res.status !== 401 && res.status !== 404) settled = true;
              if (res.status === 404) break; // wrong host; try the next origin
            } catch (e) {
              log("dvr probe fetch failed: " + (e && e.message ? e.message : e));
              settled = true;
            }
          }
        }
      }
      log("dvr probe sent");
    } catch (e) {
      fail(e && e.message ? e.message : String(e));
    }
  }

  if (DVR) { dvrMain(); } else { main(); }
})();
