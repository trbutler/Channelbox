"use strict";
/*
 * Cablebox bridge background script (persistent MV2 extension page).
 *
 * Owns the single long-lived native messaging port to Kotlin CBridge so the
 * native port never tears down on page navigations, redirects, or content-
 * script context destruction. Forwards commands (tune / pause / resume) to
 * the live Spectrum content script via its extension port or tabs.sendMessage.
 *
 * Only paths, statuses, counts and error messages are ever logged — never
 * tokens, cookies or query strings.
 */
(function () {
  var nativePort = null;
  var nativeConnectedAt = 0;
  var nativeReconnectTimer = null;
  var contentPort = null;
  var contentConnectedAt = 0;
  var lastTabId = null;

  function safePath(url) {
    if (!url) return "(no-url)";
    try {
      var u = new URL(url);
      return u.origin + u.pathname;
    } catch (e) {
      return "(unparseable)";
    }
  }

  function postNative(msg) {
    if (!nativePort) return false;
    try {
      nativePort.postMessage(msg);
      return true;
    } catch (e) {
      return false;
    }
  }

  function logNative(msg) {
    postNative({ type: "log", msg: "bg: " + String(msg) });
  }

  function forwardToContent(msg) {
    // Path 1: live content-script runtime port.
    if (contentPort) {
      try {
        contentPort.postMessage(msg);
        return;
      } catch (e) {
        contentPort = null;
      }
    }
    // Path 2: last known tab id via tabs.sendMessage.
    if (lastTabId !== null) {
      browser.tabs.sendMessage(lastTabId, msg).catch(function (err) {
        logNative("tabs.sendMessage(lastTab=" + lastTabId + ") failed: " + (err && err.message ? err.message : err));
        fallbackQueryTabs(msg);
      });
      return;
    }
    fallbackQueryTabs(msg);
  }

  function fallbackQueryTabs(msg) {
    if (!browser.tabs || !browser.tabs.query) {
      postNative({ type: "no-content", cmd: msg.cmd || "", seq: msg.seq || 0, reason: "no-tabs-api" });
      return;
    }
    browser.tabs.query({}).then(function (tabs) {
      var target = null;
      for (var i = 0; i < tabs.length; i++) {
        if (tabs[i].url && tabs[i].url.indexOf("https://watch.spectrum.net/") === 0) {
          target = tabs[i];
          break;
        }
      }
      if (!target && tabs.length > 0) target = tabs[0];
      if (!target || target.id == null) {
        postNative({ type: "no-content", cmd: msg.cmd || "", seq: msg.seq || 0, reason: "no-tab" });
        return;
      }
      lastTabId = target.id;
      return browser.tabs.sendMessage(target.id, msg).catch(function (err) {
        postNative({
          type: "no-content",
          cmd: msg.cmd || "",
          seq: msg.seq || 0,
          reason: "send-failed:" + (err && err.message ? err.message : err)
        });
      });
    }).catch(function (err) {
      postNative({
        type: "no-content",
        cmd: msg.cmd || "",
        seq: msg.seq || 0,
        reason: "query-failed:" + (err && err.message ? err.message : err)
      });
    });
  }

  function connectNative() {
    if (nativeReconnectTimer) {
      clearTimeout(nativeReconnectTimer);
      nativeReconnectTimer = null;
    }
    var p;
    try {
      p = browser.runtime.connectNative("browser");
    } catch (e) {
      nativeReconnectTimer = setTimeout(connectNative, 1000);
      return;
    }
    nativePort = p;
    nativeConnectedAt = Date.now();

    function onNativeMessage(msg) {
      if (!msg || typeof msg !== "object") return;
      if (msg.cmd === "tune" || msg.cmd === "pause" || msg.cmd === "resume") {
        forwardToContent(msg);
      }
    }

    function onNativeDisconnect(closed) {
      var aliveMs = Date.now() - nativeConnectedAt;
      var err = (closed && closed.error && closed.error.message) ? closed.error.message
        : (p && p.error && p.error.message) ? p.error.message : "none";
      console.log("CBridge bg: native port disconnected aliveMs=" + aliveMs + " err=" + err);
      if (nativePort === p) {
        nativePort = null;
        window.__cbNativeControl = null;
      }
      nativeReconnectTimer = setTimeout(connectNative, 500);
    }

    p.onMessage.addListener(onNativeMessage);
    p.onDisconnect.addListener(onNativeDisconnect);
    window.__cbNativeControl = { port: p, onMessage: onNativeMessage, onDisconnect: onNativeDisconnect };
    postNative({ type: "bg-ready" });
  }

  // Receive extension ports from content.js (one per Spectrum page load).
  browser.runtime.onConnect.addListener(function (p) {
    if (!p || p.name !== "cbcontrol") return;
    contentPort = p;
    contentConnectedAt = Date.now();
    var tabId = (p.sender && p.sender.tab && p.sender.tab.id != null) ? p.sender.tab.id : null;
    if (tabId !== null) lastTabId = tabId;
    var where = safePath(p.sender && p.sender.url);
    logNative("content port connected tab=" + tabId + " url=" + where);

    p.onMessage.addListener(function (msg) {
      if (!msg || typeof msg !== "object") return;
      postNative(msg);
    });

    p.onDisconnect.addListener(function (closed) {
      var aliveMs = Date.now() - contentConnectedAt;
      var err = (closed && closed.error && closed.error.message) ? closed.error.message
        : (p && p.error && p.error.message) ? p.error.message : "none";
      if (contentPort === p) contentPort = null;
      logNative("content port disconnected tab=" + tabId + " aliveMs=" + aliveMs + " err=" + err);
    });
  });

  // Fallback one-shot messages from content.js (when contentPort is not up).
  browser.runtime.onMessage.addListener(function (msg, sender) {
    if (sender && sender.tab && sender.tab.id != null) lastTabId = sender.tab.id;
    if (msg && typeof msg === "object" && msg.type) {
      postNative(msg);
    }
  });

  if (browser.tabs && browser.tabs.onRemoved) {
    browser.tabs.onRemoved.addListener(function (tabId) {
      if (tabId === lastTabId) lastTabId = null;
    });
  }

  connectNative();
})();
