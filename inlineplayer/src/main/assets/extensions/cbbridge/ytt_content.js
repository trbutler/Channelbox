"use strict";
/*
 * Cablebox bridge content script for YouTube TV (https://tv.youtube.com/*).
 *
 * Drives tv.youtube.com's own in-page SPA channel-switch flow without tearing
 * down the document or GeckoView session, mirroring the Spectrum rounds 3-5
 * architecture:
 *   1. Drive the app's native navigation / player API (in-page link, Polymer
 *      yt-navigate / resolveCommand, or #movie_player.loadVideoById) — never
 *      synthetic pushState alone.
 *   2. Double-lock against stale frames on the reused <video> element: require
 *      a verified channel/source transition (videoId/pathname/currentSrc/reset)
 *      AND new decoded frames advancing beyond a post-flip baseline.
 *   3. Ack with phase timings (lookup, nav, src, play, ad, strat). Ads on the
 *      newly tuned channel are real decoded video and are acked with ad=1 so
 *      we never trigger a destructive loadUri reload during an opening ad pod;
 *      a non-blocking follow-up watcher logs ytt-ad-end with total adMs when
 *      the programme begins.
 *   4. Any hard failure calls tune-fail immediately so Kotlin's two-stage
 *      watchdog falls back to loadUri("https://tv.youtube.com/watch/<id>").
 *
 * Only paths, statuses, element/method availability flags, counts, and timings
 * are ever logged — never credentials, cookies, tokens, or account data.
 */
(function () {
  if (window.__cbYttBridgeStarted) return;
  window.__cbYttBridgeStarted = true;

  var NAV_ACCEPT_STEP_MS = 200;
  var STAGE2_INTERNAL_TIMEOUT_MS = 7700;
  var AD_WATCH_MAX_MS = 120000;

  var unloading = false;
  var activeTuneCleanup = null;
  var activeTuneId = 0;
  var adWatcherCleanup = null;
  var pausedByNative = false;
  var contentPort = null;

  window.addEventListener("pagehide", function () {
    unloading = true;
    if (activeTuneCleanup) activeTuneCleanup();
    if (adWatcherCleanup) adWatcherCleanup();
  });

  function pageWin() {
    return window.wrappedJSObject || window;
  }

  function cloneToPage(obj, w) {
    if (typeof cloneInto === "function") {
      try { return cloneInto(obj, w); } catch (e) {}
    }
    return obj;
  }

  function postBg(msg) {
    if (msg && typeof msg === "object" && !msg.provider) msg.provider = "ytt";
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

  function logBg(msg) {
    postBg({ type: "log", provider: "ytt", msg: "ytt: " + String(msg) });
  }

  function errStr(e) {
    if (!e) return "unknown";
    if (typeof e === "string") return e.slice(0, 120);
    var msg = e.errorCode || e.errorMessage || e.message || e.cause || String(e);
    return String(msg).slice(0, 120);
  }

  function sleep(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
  }

  // Light-DOM first, then open Polymer Shadow DOM traversal (bounded depth).
  function findDeep(root, selector, maxDepth) {
    if (!root || typeof root.querySelector !== "function") return null;
    try {
      var direct = root.querySelector(selector);
      if (direct) return direct;
    } catch (e) {
      return null;
    }
    var limit = typeof maxDepth === "number" ? maxDepth : 6;
    if (limit <= 0) return null;
    var queue = [{ node: root, depth: 0 }];
    var visited = 0;
    while (queue.length > 0 && visited < 400) {
      var item = queue.shift();
      var node = item.node;
      var depth = item.depth;
      if (depth >= limit) continue;
      var children = null;
      try { children = node.querySelectorAll("*"); } catch (e) { continue; }
      if (!children) continue;
      for (var i = 0; i < children.length && visited < 400; i++) {
        visited++;
        var el = children[i];
        var sr = null;
        try { sr = el.shadowRoot; } catch (e) {}
        if (!sr) continue;
        try {
          var hit = sr.querySelector(selector);
          if (hit) return hit;
        } catch (e) {}
        queue.push({ node: sr, depth: depth + 1 });
      }
    }
    return null;
  }

  function findAllDeep(root, selector, maxDepth) {
    var out = [];
    if (!root || typeof root.querySelectorAll !== "function") return out;
    function pushList(list) {
      if (!list) return;
      for (var i = 0; i < list.length; i++) {
        if (out.indexOf(list[i]) === -1) out.push(list[i]);
      }
    }
    try { pushList(root.querySelectorAll(selector)); } catch (e) {}
    var limit = typeof maxDepth === "number" ? maxDepth : 6;
    if (limit <= 0) return out;
    var queue = [{ node: root, depth: 0 }];
    var visited = 0;
    while (queue.length > 0 && visited < 400) {
      var item = queue.shift();
      if (item.depth >= limit) continue;
      var children = null;
      try { children = item.node.querySelectorAll("*"); } catch (e) { continue; }
      if (!children) continue;
      for (var i = 0; i < children.length && visited < 400; i++) {
        visited++;
        var sr = null;
        try { sr = children[i].shadowRoot; } catch (e) {}
        if (!sr) continue;
        try { pushList(sr.querySelectorAll(selector)); } catch (e) {}
        queue.push({ node: sr, depth: item.depth + 1 });
      }
    }
    return out;
  }

  function findAppRoot(w) {
    var doc = w.document;
    var tags = ["ytu-app", "ytv-app", "ytd-app", "yt-navigation-manager"];
    for (var i = 0; i < tags.length; i++) {
      var el = findDeep(doc, tags[i], 3);
      if (el) return el;
    }
    return null;
  }

  function findPlayer(w) {
    var doc = w.document;
    var p = findDeep(doc, "#movie_player", 6) ||
      findDeep(doc, ".html5-video-player", 6);
    if (p) return p;
    try {
      if (w.movie_player) return w.movie_player;
    } catch (e) {}
    var ytuPlayer = findDeep(doc, "ytu-player", 5);
    if (ytuPlayer) {
      try {
        if (ytuPlayer.player && typeof ytuPlayer.player.loadVideoById === "function") {
          return ytuPlayer.player;
        }
        if (ytuPlayer.moviePlayer) return ytuPlayer.moviePlayer;
      } catch (e) {}
    }
    return null;
  }

  function findVideo(w) {
    var doc = w.document;
    var direct = findDeep(doc, "#movie_player video.html5-main-video", 6) ||
      findDeep(doc, "#movie_player video", 6) ||
      findDeep(doc, "video.html5-main-video", 6);
    if (direct) return direct;
    var all = findAllDeep(doc, "video", 6);
    if (all.length === 0) return null;
    if (all.length === 1) return all[0];
    var best = all[0];
    var bestArea = 0;
    for (var i = 0; i < all.length; i++) {
      var v = all[i];
      try {
        var area = (v.videoWidth || 0) * (v.videoHeight || 0);
        if (area > bestArea) {
          bestArea = area;
          best = v;
        }
      } catch (e) {}
    }
    return best;
  }

  function watchIdFromPath(pathname) {
    if (!pathname) return "";
    var m = /^\/watch\/([A-Za-z0-9_-]+)/.exec(pathname);
    return m ? m[1] : "";
  }

  function readPlayerVideoId(player, pathname) {
    if (player) {
      try {
        if (typeof player.getVideoData === "function") {
          var vd = player.getVideoData();
          if (vd && vd.video_id) return String(vd.video_id);
        }
      } catch (e) {}
    }
    return watchIdFromPath(pathname || "");
  }

  function decodedFrameCount(v) {
    if (!v) return 0;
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

  function isAdShowing(w, player) {
    if (player) {
      try {
        if (typeof player.getAdState === "function" && player.getAdState() === 1) {
          return true;
        }
      } catch (e) {}
      try {
        if (player.classList &&
            (player.classList.contains("ad-showing") ||
             player.classList.contains("ad-interrupting"))) {
          return true;
        }
      } catch (e) {}
    }
    try {
      if (findDeep(w.document, ".ytp-ad-player-overlay, .ytp-ad-simple-ad-badge, .ytp-ad-module .ytp-ad-text", 5)) {
        return true;
      }
    } catch (e) {}
    return false;
  }

  function isSignInOrWelcomePath(hostname, pathname) {
    if (hostname !== "tv.youtube.com") return true;
    var p = String(pathname || "").toLowerCase();
    return p.indexOf("/welcome") === 0 ||
      p.indexOf("/signin") === 0 ||
      p.indexOf("/login") === 0 ||
      p.indexOf("/accounts") === 0;
  }

  function setVideoPaused(paused) {
    pausedByNative = !!paused;
    var w = pageWin();
    var player = findPlayer(w);
    try {
      if (player) {
        if (paused && typeof player.pauseVideo === "function") player.pauseVideo();
        else if (!paused && typeof player.playVideo === "function") player.playVideo();
      }
    } catch (e) {}
    var videos = findAllDeep(w.document, "video", 6);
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
    postBg({ type: paused ? "paused" : "resumed", provider: "ytt", count: count });
  }

  function startAdEndWatcher(yttId, adStartMs) {
    if (adWatcherCleanup) {
      adWatcherCleanup();
      adWatcherCleanup = null;
    }
    var timer = null;
    var deadline = Date.now() + AD_WATCH_MAX_MS;
    function stop() {
      if (timer) { clearInterval(timer); timer = null; }
      if (adWatcherCleanup === stop) adWatcherCleanup = null;
    }
    adWatcherCleanup = stop;
    timer = setInterval(function () {
      if (unloading || Date.now() > deadline) {
        stop();
        return;
      }
      var w = pageWin();
      var p = findPlayer(w);
      if (!isAdShowing(w, p)) {
        var adMs = Date.now() - adStartMs;
        logBg("ad-end yttId=" + yttId + " adMs=" + adMs);
        stop();
      }
    }, 250);
  }

  function buildWatchEndpointDetail(w, idStr) {
    return cloneToPage({
      endpoint: {
        watchEndpoint: { videoId: idStr },
        commandMetadata: {
          webCommandMetadata: {
            url: "/watch/" + idStr,
            webPageType: "WEB_PAGE_TYPE_WATCH",
            rootVe: 3832
          }
        }
      }
    }, w);
  }

  function findChannelLink(w, idStr) {
    var doc = w.document;
    var exact = '/watch/' + idStr;
    var full = 'https://tv.youtube.com/watch/' + idStr;
    return findDeep(doc, 'a[href="' + exact + '"], a[href="' + full + '"]', 6);
  }

  function logEnvSnapshot() {
    var w = pageWin();
    var app = findAppRoot(w);
    var player = findPlayer(w);
    var videos = findAllDeep(w.document, "video", 6);
    var appTag = app && app.tagName ? String(app.tagName).toLowerCase() : "none";
    var hasResolve = !!(app && typeof app.resolveCommand === "function");
    var hasFire = !!(app && typeof app.fire === "function");
    var hasHandleNav = !!(app && (typeof app.handleNavigate === "function" || typeof app.onYtNavigate === "function"));
    var hasLoadById = !!(player && typeof player.loadVideoById === "function");
    var hasGetVideoData = !!(player && typeof player.getVideoData === "function");
    var hasGetAdState = !!(player && typeof player.getAdState === "function");
    logBg("env path=" + location.pathname +
      " app=" + appTag +
      " resolve=" + (hasResolve ? 1 : 0) +
      " fire=" + (hasFire ? 1 : 0) +
      " hnav=" + (hasHandleNav ? 1 : 0) +
      " player=" + (player ? 1 : 0) +
      " loadById=" + (hasLoadById ? 1 : 0) +
      " getVid=" + (hasGetVideoData ? 1 : 0) +
      " getAd=" + (hasGetAdState ? 1 : 0) +
      " videos=" + videos.length);
  }

  function spaTuneYtt(yttId, seq) {
    if (activeTuneCleanup) {
      activeTuneCleanup();
      activeTuneCleanup = null;
    }
    if (adWatcherCleanup) {
      adWatcherCleanup();
      adWatcherCleanup = null;
    }

    var myId = ++activeTuneId;
    var w = pageWin();
    var idStr = String(yttId || "").trim();
    var cancelled = false;
    var done = false;
    var t0 = Date.now();
    pausedByNative = false;

    var poll = null;
    var stopTimer = null;
    var watchedVideo = null;
    var onPlayingEvt = null;
    var onMediaResetEvt = null;
    var onNavStartEvt = null;
    var onNavFinishEvt = null;

    var sawNavStart = false;
    var sawNavFinish = false;
    var sawMediaReset = false;

    function detachVideoListeners() {
      if (!watchedVideo) return;
      if (onPlayingEvt) {
        try { watchedVideo.removeEventListener("playing", onPlayingEvt); } catch (e) {}
      }
      if (onMediaResetEvt) {
        try {
          watchedVideo.removeEventListener("emptied", onMediaResetEvt);
          watchedVideo.removeEventListener("loadstart", onMediaResetEvt);
        } catch (e) {}
      }
      watchedVideo = null;
      onPlayingEvt = null;
      onMediaResetEvt = null;
    }

    function cleanup() {
      cancelled = true;
      if (poll) { clearInterval(poll); poll = null; }
      if (stopTimer) { clearTimeout(stopTimer); stopTimer = null; }
      detachVideoListeners();
      if (onNavStartEvt) {
        try { w.removeEventListener("yt-navigate-start", onNavStartEvt); } catch (e) {}
        onNavStartEvt = null;
      }
      if (onNavFinishEvt) {
        try { w.removeEventListener("yt-navigate-finish", onNavFinishEvt); } catch (e) {}
        onNavFinishEvt = null;
      }
      if (activeTuneCleanup === cleanup) activeTuneCleanup = null;
    }

    function failTune(reason) {
      if (done || cancelled || myId !== activeTuneId) return;
      done = true;
      cleanup();
      postBg({
        type: "tune-fail",
        provider: "ytt",
        seq: seq,
        yttId: idStr,
        reason: String(reason || "unknown").slice(0, 140),
        ms: Date.now() - t0
      });
    }

    function confirmPlaying(via, v, detail, adActive) {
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
        provider: "ytt",
        seq: seq,
        yttId: idStr,
        via: via,
        ms: Date.now() - t0,
        w: vw,
        h: vh,
        ad: adActive ? 1 : 0,
        detail: detail || ""
      });
      if (adActive) {
        startAdEndWatcher(idStr, t0);
      }
    }

    activeTuneCleanup = cleanup;

    (async function run() {
      if (!/^[A-Za-z0-9_-]+$/.test(idStr)) {
        failTune("invalid-ytt-id");
        return;
      }
      if (isSignInOrWelcomePath(location.hostname, location.pathname)) {
        failTune("not-signed-in:" + location.pathname);
        return;
      }

      var appRoot = findAppRoot(w);
      var player = findPlayer(w);
      if (!appRoot && !player) {
        failTune("no-ytt-app");
        return;
      }

      var prevPath = location.pathname;
      var prevVideoId = readPlayerVideoId(player, prevPath);
      var prevVideoEl = findVideo(w);
      var prevSrc = "";
      var prevTime = 0;
      try {
        if (prevVideoEl) {
          prevSrc = prevVideoEl.currentSrc || prevVideoEl.src || "";
          prevTime = prevVideoEl.currentTime || 0;
        }
      } catch (e) {}
      var prevFrames = decodedFrameCount(prevVideoEl);

      onNavStartEvt = function () { sawNavStart = true; };
      onNavFinishEvt = function () { sawNavFinish = true; };
      try { w.addEventListener("yt-navigate-start", onNavStartEvt); } catch (e) {}
      try { w.addEventListener("yt-navigate-finish", onNavFinishEvt); } catch (e) {}

      function attachVideoListeners(v, onPlayCb) {
        if (!v || v === watchedVideo) return;
        detachVideoListeners();
        watchedVideo = v;
        onMediaResetEvt = function () { sawMediaReset = true; };
        onPlayingEvt = onPlayCb || function () {};
        try {
          v.addEventListener("emptied", onMediaResetEvt);
          v.addEventListener("loadstart", onMediaResetEvt);
          v.addEventListener("playing", onPlayingEvt);
        } catch (e) {}
      }
      attachVideoListeners(prevVideoEl, null);

      var tLookupEnd = Date.now();
      var lookupMs = tLookupEnd - t0;

      function switchAccepted() {
        if (sawNavStart || sawNavFinish || sawMediaReset) return true;
        if (location.pathname !== prevPath) return true;
        var pNow = findPlayer(w);
        var curVid = readPlayerVideoId(pNow, location.pathname);
        if (curVid && curVid !== prevVideoId) return true;
        var vNow = findVideo(w);
        if (vNow && vNow !== prevVideoEl) return true;
        if (vNow) {
          try {
            var sNow = vNow.currentSrc || vNow.src || "";
            if (prevSrc && sNow && sNow !== prevSrc) return true;
            if ((vNow.readyState || 0) < 2 && prevVideoEl === vNow) {
              sawMediaReset = true;
              return true;
            }
          } catch (e) {}
        }
        return false;
      }

      async function waitForAcceptance(maxMs) {
        var start = Date.now();
        while (!cancelled && myId === activeTuneId && (Date.now() - start) < maxMs) {
          if (switchAccepted()) return true;
          await sleep(25);
        }
        return switchAccepted();
      }

      var strategyUsed = "";
      var accepted = false;
      var tried = [];

      // Strategy A: Click an existing live anchor for /watch/<yttId> so YTT's
      // own router intercepts the click without synthetic history mutations.
      var existingLink = findChannelLink(w, idStr);
      if (existingLink && typeof existingLink.click === "function") {
        tried.push("link");
        try {
          existingLink.click();
          accepted = await waitForAcceptance(NAV_ACCEPT_STEP_MS);
          if (accepted) strategyUsed = "link";
        } catch (e) {}
      }
      if (cancelled || myId !== activeTuneId) return;

      // Strategy B: Dispatch YouTube/Polymer's native yt-navigate / resolveCommand
      // watchEndpoint flow on the app shell.
      if (!accepted && appRoot) {
        tried.push("yt-navigate");
        try {
          var detail = buildWatchEndpointDetail(w, idStr);
          if (typeof appRoot.resolveCommand === "function") {
            appRoot.resolveCommand(detail.endpoint);
          } else if (typeof appRoot.handleNavigate === "function") {
            appRoot.handleNavigate(detail);
          } else if (typeof appRoot.fire === "function") {
            appRoot.fire("yt-navigate", detail);
          } else {
            var ev = new w.CustomEvent("yt-navigate", cloneToPage({
              bubbles: true,
              composed: true,
              detail: detail
            }, w));
            appRoot.dispatchEvent(ev);
          }
          accepted = await waitForAcceptance(NAV_ACCEPT_STEP_MS);
          if (accepted) strategyUsed = "yt-navigate";
        } catch (e) {
          tried.push("yt-navigate-err:" + errStr(e));
        }
      }
      if (cancelled || myId !== activeTuneId) return;

      // Strategy C: Direct #movie_player.loadVideoById(yttId) — reuses the
      // existing MSE/EME player instance directly.
      player = findPlayer(w);
      if (!accepted && player && typeof player.loadVideoById === "function") {
        tried.push("loadVideoById");
        try {
          try {
            player.loadVideoById(cloneToPage({ videoId: idStr }, w));
          } catch (e1) {
            player.loadVideoById(idStr);
          }
          accepted = await waitForAcceptance(NAV_ACCEPT_STEP_MS);
          if (accepted) strategyUsed = "loadVideoById";
        } catch (e) {
          tried.push("loadVideoById-err:" + errStr(e));
        }
      }
      if (cancelled || myId !== activeTuneId) return;

      if (!accepted) {
        failTune("nav-not-accepted(" + tried.join(",") + ")");
        return;
      }

      var tNavEnd = Date.now();
      var navMs = tNavEnd - tLookupEnd;
      postBg({
        type: "tune-started",
        provider: "ytt",
        seq: seq,
        yttId: idStr,
        ms: tNavEnd - t0,
        strategy: strategyUsed
      });

      // Double-locked frame gate: require source/videoId flip + fresh decoded
      // video frames before confirming tune-ack.
      var sawNewSource = false;
      var tSrcEnd = 0;
      var postSrcFrames = 0;
      var seenTime = null;
      var nudgedPlay = false;

      stopTimer = setTimeout(function () {
        if (done || cancelled || myId !== activeTuneId) return;
        var v = findVideo(w);
        var pNow = findPlayer(w);
        var curVid = readPlayerVideoId(pNow, location.pathname);
        var adNow = isAdShowing(w, pNow) ? 1 : 0;
        var diag = "timeout:waitFrames(strat=" + strategyUsed +
          ",newSrc=" + (sawNewSource ? 1 : 0) +
          ",vidChanged=" + (curVid && curVid !== prevVideoId ? 1 : 0) +
          ",pathChanged=" + (location.pathname !== prevPath ? 1 : 0) +
          ",ad=" + adNow;
        if (v) {
          try {
            var merr = (v.error && v.error.code) ? v.error.code : 0;
            diag += ",rs=" + (v.readyState || 0) +
              ",w=" + (v.videoWidth || 0) +
              ",paused=" + (v.paused ? 1 : 0) +
              ",err=" + merr + ")";
          } catch (e) { diag += ")"; }
        } else {
          diag += ",no-video)";
        }
        failTune(diag);
      }, STAGE2_INTERNAL_TIMEOUT_MS);

      function buildDetail(adActive) {
        var srcMs = tSrcEnd > 0 ? (tSrcEnd - tNavEnd) : 0;
        var playMs = tSrcEnd > 0 ? (Date.now() - tSrcEnd) : (Date.now() - tNavEnd);
        return "lookup=" + lookupMs +
          ",nav=" + navMs +
          ",src=" + srcMs +
          ",play=" + playMs +
          ",ad=" + (adActive ? 1 : 0) +
          ",strat=" + strategyUsed;
      }

      function checkVideo(source) {
        if (done || cancelled || myId !== activeTuneId) return;
        var v = findVideo(w);
        if (!v) return;
        attachVideoListeners(v, function () { checkVideo("playing"); });

        var pNow = findPlayer(w);
        var curVid = readPlayerVideoId(pNow, location.pathname);
        var curSrc = "";
        try { curSrc = v.currentSrc || v.src || ""; } catch (e) {}
        var rs = 0, vw = 0, vh = 0, paused = true, ct = 0;
        try {
          rs = v.readyState || 0;
          vw = v.videoWidth || 0;
          vh = v.videoHeight || 0;
          paused = !!v.paused;
          ct = v.currentTime || 0;
        } catch (e) { return; }

        if (rs < 2 && v === prevVideoEl) sawMediaReset = true;

        var frames = decodedFrameCount(v);
        if (!sawNewSource) {
          var vidChanged = !!(curVid && prevVideoId && curVid !== prevVideoId) ||
            (!prevVideoId && !!curVid);
          var pathChanged = location.pathname !== prevPath;
          var elChanged = v !== prevVideoEl;
          var srcChanged = !!curSrc && (prevSrc ? curSrc !== prevSrc : true);
          var frameReset = sawMediaReset || (prevFrames > 0 && frames < prevFrames);
          var timeReset = prevTime > 1 && ct < prevTime - 0.5;

          // Double-lock: require BOTH a media-pipeline transition (so stale frames
          // from the previous channel's active MSE buffer can never false-ack) AND
          // a channel/navigation signal.
          var mediaChanged = srcChanged || elChanged || frameReset || timeReset;
          var channelSignaled = vidChanged || pathChanged || elChanged ||
            sawNavStart || strategyUsed === "loadVideoById";
          var flipped = mediaChanged && channelSignaled;

          if (!flipped) return;

          sawNewSource = true;
          tSrcEnd = Date.now();
          seenTime = null;
          postSrcFrames = frames;
          nudgedPlay = false;
        }

        if (rs >= 2 && vw > 0 && vh > 0) {
          if (paused && !pausedByNative && !nudgedPlay) {
            nudgedPlay = true;
            try {
              v.muted = false;
              if (pNow && typeof pNow.playVideo === "function") pNow.playVideo();
              var pp = v.play();
              if (pp && typeof pp.catch === "function") pp.catch(function () {});
            } catch (e) {}
            return;
          }
          if (!paused) {
            if (seenTime === null) seenTime = ct;
            if (frames < postSrcFrames) postSrcFrames = frames;
            var adActive = isAdShowing(w, pNow);
            var viaBase = "ytt-" + strategyUsed + (adActive ? "-ad" : "");
            if (frames > postSrcFrames) {
              confirmPlaying(viaBase + "-" + (source === "playing" ? "playing" : "frames"), v, buildDetail(adActive), adActive);
              return;
            }
            if (ct > seenTime + 0.05) {
              confirmPlaying(viaBase + "-time", v, buildDetail(adActive), adActive);
              return;
            }
            if (source === "playing" && rs >= 3 && frames > 0) {
              confirmPlaying(viaBase + "-playing", v, buildDetail(adActive), adActive);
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
    if (msg.cmd === "tune" && msg.yttId) {
      spaTuneYtt(msg.yttId, msg.seq || 0);
    } else if (msg.cmd === "pause") {
      setVideoPaused(true);
    } else if (msg.cmd === "resume") {
      setVideoPaused(false);
    }
  }

  function startControlPort() {
    if (unloading) return;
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
        if (window.__cbYttContentPort === p) window.__cbYttContentPort = null;
      });
      window.__cbYttContentPort = p;
    } catch (e) {}

    postBg({ type: "ready", provider: "ytt", path: location.pathname });
    logEnvSnapshot();
  }

  startControlPort();
})();
