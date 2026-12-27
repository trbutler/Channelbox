"use strict";
/*
 * Cablebox bridge content script.
 *
 * Runs on https://watch.spectrum.net/* and https://tv.youtube.com/* (there only for
 * the pause/resume control). Otherwise inert unless the page URL carries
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

  // Content-side control handler: receives tune/pause/resume from background.js
  // over either a runtime extension port or tabs.sendMessage. The native port to
  // Kotlin lives permanently in background.js so page navigations never kill it.
  var unloading = false;
  var activeTuneCleanup = null;
  var activeTuneId = 0;
  var pausedByNative = false;
  var contentPort = null;
  window.addEventListener("pagehide", function () { unloading = true; });
  // A player that starts after the pause command (slow page load) must stay quiet too.
  document.addEventListener("playing", function (e) {
    if (pausedByNative) {
      e.target.muted = true;
      e.target.pause();
    }
  }, true);

  function postBg(msg) {
    if (contentPort) {
      try {
        contentPort.postMessage(msg);
        return;
      } catch (e) {
        contentPort = null;
      }
    }
    try {
      browser.runtime.sendMessage(msg).catch(function () {});
    } catch (e) {}
  }

  function exportFn(fn, w) {
    return typeof exportFunction === "function" ? exportFunction(fn, w) : fn;
  }

  function fromPagePromise(w, p) {
    return new Promise(function (resolve, reject) {
      if (!p || typeof p.then !== "function") {
        resolve(p);
        return;
      }
      try {
        p.then(
          exportFn(function (val) { resolve(val); }, w),
          exportFn(function (err) { reject(err); }, w)
        );
      } catch (e) {
        reject(e);
      }
    });
  }

  function errStr(e) {
    if (!e) return "unknown";
    if (typeof e === "string") return e.slice(0, 120);
    var msg = e.errorCode || e.errorMessage || e.message || e.cause || String(e);
    return String(msg).slice(0, 120);
  }

  function setVideoPaused(paused) {
    pausedByNative = !!paused;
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
    postBg({ type: paused ? "paused" : "resumed", count: count });
  }

  // Spectrum's watch.spectrum.net/livetv is an AngularJS 1.x + UI-Router app.
  // Calling history.pushState + popstate only re-runs LiveController's
  // playerService.playStream() (creating an empty <video>), without invoking
  // playerStreamService.playChannel() — leaving a blank #000304 screen.
  //
  // Instead, invoke Spectrum's own in-page channel-switch services (mirroring
  // miniGuide.playSelectedChannel) via the AngularJS injector, and only send
  // tune-ack once the new <video> element actually decodes frames.
  function spaTune(tmsid, seq) {
    if (activeTuneCleanup) {
      activeTuneCleanup();
      activeTuneCleanup = null;
    }
    var myId = ++activeTuneId;
    var w = window.wrappedJSObject;
    var idStr = String(tmsid);
    var cancelled = false;
    var done = false;
    var t0 = Date.now();
    pausedByNative = false;

    var poll = null;
    var stopTimer = null;
    var watchedVideo = null;
    var onPlayingEvt = null;

    function cleanup() {
      cancelled = true;
      if (poll) { clearInterval(poll); poll = null; }
      if (stopTimer) { clearTimeout(stopTimer); stopTimer = null; }
      if (watchedVideo && onPlayingEvt) {
        try { watchedVideo.removeEventListener("playing", onPlayingEvt); } catch (err) {}
      }
      watchedVideo = null;
      onPlayingEvt = null;
      if (activeTuneCleanup === cleanup) activeTuneCleanup = null;
    }

    function failTune(reason) {
      if (done || cancelled || myId !== activeTuneId) return;
      done = true;
      cleanup();
      postBg({
        type: "tune-fail",
        seq: seq,
        tmsid: tmsid,
        reason: String(reason || "unknown").slice(0, 120),
        ms: Date.now() - t0
      });
    }

    function confirmPlaying(via, v, detail) {
      if (done || cancelled || myId !== activeTuneId) return;
      done = true;
      cleanup();
      var vw = 0, vh = 0;
      try {
        if (v) {
          vw = v.videoWidth || 0;
          vh = v.videoHeight || 0;
          if (!pausedByNative) v.muted = false;
        }
      } catch (e) {}
      postBg({
        type: "tune-ack",
        seq: seq,
        tmsid: tmsid,
        via: via,
        ms: Date.now() - t0,
        w: vw,
        h: vh,
        detail: detail || ""
      });
    }

    activeTuneCleanup = cleanup;

    (async function run() {
      var ng = w.angular;
      if (!ng || typeof ng.element !== "function") {
        failTune("no-angular");
        return;
      }
      var injector = null;
      try { injector = ng.element(w.document.body).injector(); } catch (e) {}
      if (!injector) {
        try {
          var rootEl = w.document.querySelector("[ng-app], .ng-scope");
          if (rootEl) injector = ng.element(rootEl).injector();
        } catch (e) {}
      }
      if (!injector || typeof injector.get !== "function") {
        failTune("no-injector");
        return;
      }

      var $state, miniGuideData, playerService, playerStreamService;
      var $rootScope = null, playerOverlayTimer = null;
      try {
        $state = injector.get("$state");
        miniGuideData = injector.get("miniGuideData");
        playerService = injector.get("playerService");
        playerStreamService = injector.get("playerStreamService");
      } catch (e) {
        failTune("missing-service:" + errStr(e));
        return;
      }
      try { $rootScope = injector.get("$rootScope"); } catch (e) {}
      try { playerOverlayTimer = injector.get("playerOverlayTimer"); } catch (e) {}

      var stateName = ($state && $state.current && $state.current.name)
        ? String($state.current.name) : "";
      if (stateName !== "ovp.livetv") {
        failTune("state:" + (stateName || "none"));
        return;
      }

      var dataPromise;
      try {
        dataPromise = miniGuideData.getData();
        if ($rootScope && !$rootScope.$$phase && typeof $rootScope.$applyAsync === "function") {
          $rootScope.$applyAsync();
        }
      } catch (e) {
        failTune("getData-sync:" + errStr(e));
        return;
      }

      var data;
      try {
        data = await fromPagePromise(w, dataPromise);
      } catch (e) {
        failTune("getData:" + errStr(e));
        return;
      }
      if (cancelled || myId !== activeTuneId) return;

      var channels = data && data.channels;
      var ch = null;
      var chCount = (channels && typeof channels.length === "number") ? channels.length : 0;
      for (var i = 0; i < chCount; i++) {
        var c = channels[i];
        if (!c) continue;
        if (String(c.tmsId) === idStr || String(c.tmsGuideId) === idStr) {
          ch = c;
          break;
        }
      }
      if (!ch) {
        failTune("channel-not-found:" + chCount);
        return;
      }
      if (ch.available === false) {
        failTune("channel-unavailable");
        return;
      }

      // Channel found in the live AngularJS app: notify native to extend the
      // watchdog for DRM license + first decoded video frame.
      var tLookupEnd = Date.now();
      var lookupMs = tLookupEnd - t0;
      postBg({ type: "tune-started", seq: seq, tmsid: tmsid, ms: lookupMs });

      var phase = "init";
      var sawNewSource = false;

      function currentVideo() {
        return document.querySelector("#spectrum-player video") ||
          document.querySelector("video");
      }

      // Fail just inside Kotlin's 6500ms Stage-2 watchdog with phase + video
      // diagnostics so native falls back to loadUri immediately if anything stalls.
      stopTimer = setTimeout(function () {
        if (done || cancelled || myId !== activeTuneId) return;
        var v = currentVideo();
        var diag = "timeout:" + phase + "(no-video,newSrc=" + (sawNewSource ? 1 : 0) + ")";
        if (v) {
          try {
            var merr = (v.error && v.error.code) ? v.error.code : 0;
            diag = "timeout:" + phase + "(rs=" + (v.readyState || 0) +
              ",w=" + (v.videoWidth || 0) +
              ",paused=" + (v.paused ? 1 : 0) +
              ",newSrc=" + (sawNewSource ? 1 : 0) +
              ",err=" + merr + ")";
          } catch (e) { diag = "timeout:" + phase; }
        }
        failTune(diag);
      }, 6200);

      // Keep Spectrum's mini-guide component state in sync if mounted.
      try {
        var mgEl = w.document.querySelector("mini-guide");
        if (mgEl) {
          var mgCtrl = ng.element(mgEl).controller("miniGuide");
          if (mgCtrl) {
            mgCtrl.focusedChannel = ch;
            mgCtrl.selectedChannel = ch;
            mgCtrl.channelSelectedBy = "user";
          }
        }
      } catch (e) {}

      try {
        if (playerOverlayTimer && typeof playerOverlayTimer.isMiniGuideOpen === "function" &&
            playerOverlayTimer.isMiniGuideOpen()) {
          playerOverlayTimer.toggleMiniGuide();
        }
      } catch (e) {}

      // Mark user-unmuted so Spectrum keeps audio on across channel switches.
      try {
        if (typeof playerService.userUnmutedPlayer === "function") {
          playerService.userUnmutedPlayer();
        }
      } catch (e) {}

      try {
        if (typeof miniGuideData.startChannelUpdateTimer === "function") {
          miniGuideData.startChannelUpdateTimer(ch);
        }
      } catch (e) {}

      // Step 1: Reuse the live SpectrumPlayerShaka LINEAR instance when already
      // initialized (setSrc resets per-stream state, refreshes DRM headers/config,
      // and calls shakaPlayer.load() directly without destroying <video> or Shaka).
      // Only fall back to full playerService.playStream() teardown/re-init if no
      // live LINEAR player exists.
      var existingPlayer = null;
      try {
        var playerFactory = injector.get("playerFactory");
        if (playerFactory && typeof playerFactory.getPlayerImmediate === "function") {
          var cand = playerFactory.getPlayerImmediate();
          if (cand && cand.isInitialized && cand.streamType === "LINEAR" &&
              cand.videoElement && cand.videoElement.isConnected &&
              typeof cand.setSrc === "function") {
            existingPlayer = cand;
          }
        }
      } catch (e) {}

      var reused = !!existingPlayer;
      var prevSrc = "";
      var prevVideoSource = null;

      if (reused) {
        try {
          var pv = currentVideo();
          if (pv) prevSrc = pv.currentSrc || pv.src || "";
          prevVideoSource = existingPlayer.videoSource || null;
          if (!pausedByNative && typeof existingPlayer.setMuted === "function") {
            existingPlayer.setMuted(false);
          }
        } catch (e) {}
      } else {
        phase = "playStream";
        try {
          var streamOpts = new w.Object();
          streamOpts.streamType = "LINEAR";
          if (ch.asset) streamOpts.asset = ch.asset;
          await fromPagePromise(w, playerService.playStream(streamOpts));
        } catch (e) {
          failTune("playStream:" + errStr(e));
          return;
        }
        if (cancelled || myId !== activeTuneId) return;
      }
      var tInitEnd = Date.now();
      var initMs = tInitEnd - tLookupEnd;

      // Step 2: Acquire stream URI + Widevine license and load into Shaka.
      phase = "playChannel";
      try {
        var playArgs = new w.Object();
        playArgs.channel = ch;
        playArgs.triggeredBy = "user";
        await fromPagePromise(w, playerStreamService.playChannel(playArgs));
      } catch (e) {
        failTune("playChannel:" + errStr(e));
        return;
      }
      if (cancelled || myId !== activeTuneId) return;
      var tChEnd = Date.now();
      var chMs = tChEnd - tInitEnd;

      try {
        if (typeof miniGuideData.setSelectedChannel === "function") {
          miniGuideData.setSelectedChannel(ch);
        }
      } catch (e) {}
      try {
        if (playerOverlayTimer && typeof playerOverlayTimer.isMiniGuideOpen === "function" &&
            playerOverlayTimer.isMiniGuideOpen()) {
          playerOverlayTimer.toggleMiniGuide();
        }
      } catch (e) {}
      if ($rootScope && !$rootScope.$$phase && typeof $rootScope.$applyAsync === "function") {
        try { $rootScope.$applyAsync(); } catch (e) {}
      }

      // Step 3: Verify the target <video> element actually decodes and presents
      // frames of the NEW channel before confirming tune-ack. When reusing the
      // existing <video>, gate on BOTH videoSource change and new MediaSource
      // currentSrc so frames from the previous channel can never false-confirm.
      phase = "waitFrames";
      sawNewSource = !reused;
      var postSrcFrames = 0;
      var seenTime = null;
      var nudgedPlay = false;
      var viaPrefix = reused ? "ng-reuse-" : "ng-";

      function buildDetail() {
        var playMs = Date.now() - tChEnd;
        return "lookup=" + lookupMs + ",init=" + initMs + ",ch=" + chMs + ",play=" + playMs;
      }

      function decodedFrameCount(v) {
        try {
          if (typeof v.getVideoPlaybackQuality === "function") {
            var q = v.getVideoPlaybackQuality();
            if (q && typeof q.totalVideoFrames === "number" && q.totalVideoFrames > 0) {
              return q.totalVideoFrames;
            }
          }
        } catch (e) {}
        try {
          if (typeof v.mozPaintedFrames === "number" && v.mozPaintedFrames > 0) {
            return v.mozPaintedFrames;
          }
        } catch (e) {}
        return 0;
      }

      function checkVideo(source) {
        if (done || cancelled || myId !== activeTuneId) return;
        var v = currentVideo();
        if (!v) return;

        if (v !== watchedVideo) {
          if (watchedVideo && onPlayingEvt) {
            try { watchedVideo.removeEventListener("playing", onPlayingEvt); } catch (e) {}
          }
          watchedVideo = v;
          onPlayingEvt = function () { checkVideo("playing"); };
          try { v.addEventListener("playing", onPlayingEvt); } catch (e) {}
        }

        if (!sawNewSource) {
          var curSrc = "";
          var srcObjChanged = false;
          try { curSrc = v.currentSrc || v.src || ""; } catch (e) {}
          try {
            srcObjChanged = !!(existingPlayer && existingPlayer.videoSource &&
              existingPlayer.videoSource !== prevVideoSource);
          } catch (e) {}
          var mediaSrcChanged = curSrc && (prevSrc ? curSrc !== prevSrc : true);
          if (srcObjChanged && mediaSrcChanged) {
            sawNewSource = true;
            seenTime = null;
            postSrcFrames = decodedFrameCount(v);
            nudgedPlay = false;
          } else {
            return;
          }
        }

        var rs = 0, vw = 0, vh = 0, paused = true, ct = 0;
        try {
          rs = v.readyState || 0;
          vw = v.videoWidth || 0;
          vh = v.videoHeight || 0;
          paused = !!v.paused;
          ct = v.currentTime || 0;
        } catch (e) { return; }

        if (rs >= 2 && vw > 0 && vh > 0) {
          if (paused && !pausedByNative && !nudgedPlay) {
            nudgedPlay = true;
            try {
              v.muted = false;
              var pp = v.play();
              if (pp && typeof pp.catch === "function") pp.catch(function () {});
            } catch (e) {}
            return;
          }
          if (!paused) {
            if (seenTime === null) seenTime = ct;
            var shakaStarted = false;
            try {
              if (existingPlayer && typeof existingPlayer.hasPlaybackStarted === "function") {
                shakaStarted = !!existingPlayer.hasPlaybackStarted();
              }
            } catch (e) {}
            var frames = decodedFrameCount(v);
            if (frames < postSrcFrames) postSrcFrames = frames;
            if (shakaStarted && (frames > postSrcFrames || frames > 0 || rs >= 3)) {
              confirmPlaying(viaPrefix + "playing", v, buildDetail());
              return;
            }
            if (frames > postSrcFrames) {
              confirmPlaying(viaPrefix + (source === "playing" ? "playing" : "frames"), v, buildDetail());
              return;
            }
            if (ct > seenTime + 0.05) {
              confirmPlaying(viaPrefix + "time", v, buildDetail());
              return;
            }
            if (source === "playing" && rs >= 3) {
              confirmPlaying(viaPrefix + "playing", v, buildDetail());
              return;
            }
          }
        }
      }

      checkVideo("poll");
      if (done || cancelled) return;

      poll = setInterval(function () { checkVideo("poll"); }, 50);
    })().catch(function (err) {
      failTune("exception:" + errStr(err));
    });
  }

  function handleControlCmd(msg) {
    if (!msg || typeof msg !== "object") return;
    if (msg.cmd === "tune" && msg.tmsid) {
      spaTune(msg.tmsid, msg.seq || 0);
    } else if (msg.cmd === "pause") {
      setVideoPaused(true);
    } else if (msg.cmd === "resume") {
      setVideoPaused(false);
    }
  }

  function startControlPort() {
    if (unloading) return;
    // Always accept one-shot tabs.sendMessage from background.js as fallback.
    try {
      browser.runtime.onMessage.addListener(function (msg) {
        handleControlCmd(msg);
      });
    } catch (e) {}

    try {
      var p = browser.runtime.connect({ name: "cbcontrol" });
      contentPort = p;
      p.onMessage.addListener(handleControlCmd);
      p.onDisconnect.addListener(function () {
        if (contentPort === p) contentPort = null;
        if (window.__cbContentPort === p) window.__cbContentPort = null;
      });
      window.__cbContentPort = p;
    } catch (e) {}

    postBg({ type: "ready", path: location.pathname });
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
