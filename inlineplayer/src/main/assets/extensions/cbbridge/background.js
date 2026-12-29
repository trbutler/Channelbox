"use strict";
/*
 * Cablebox bridge background script (persistent MV2 extension page).
 *
 * Owns the single long-lived native messaging port to Kotlin CBridge so the
 * native port never tears down on page navigations, redirects, or content-
 * script context destruction. Forwards commands (tune / pause / resume) to
 * the live Spectrum or YouTube TV content script via its extension port or
 * tabs.sendMessage.
 *
 * Only paths, statuses, counts and error messages are ever logged — never
 * tokens, cookies or query strings.
 */
(function () {
  var nativePort = null;
  var nativeConnectedAt = 0;
  var nativeReconnectTimer = null;
  var contentPort = null;
  var contentProvider = null;
  var contentConnectedAt = 0;
  var lastTabId = null;
  var lastTabProvider = null;

  function safePath(url) {
    if (!url) return "(no-url)";
    try {
      var u = new URL(url);
      return u.origin + u.pathname;
    } catch (e) {
      return "(unparseable)";
    }
  }

  function providerForUrl(url) {
    if (!url) return null;
    try {
      var host = new URL(url).hostname;
      if (host === "watch.spectrum.net") return "spectrum";
      if (host === "tv.youtube.com") return "ytt";
    } catch (e) {}
    return null;
  }

  function originPrefixForProvider(provider) {
    if (provider === "ytt") return "https://tv.youtube.com/";
    if (provider === "spectrum") return "https://watch.spectrum.net/";
    return null;
  }

  function wantProviderForMsg(msg) {
    if (msg && msg.provider) return msg.provider;
    if (msg && msg.yttId) return "ytt";
    if (msg && msg.tmsid) return "spectrum";
    return null;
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
    var wantProvider = wantProviderForMsg(msg);
    // Reject cross-provider tune immediately so Kotlin falls back to loadUri
    // without burning the Stage-1 watchdog on the wrong site.
    if (msg.cmd === "tune" && wantProvider && contentPort && contentProvider &&
        contentProvider !== wantProvider) {
      postNative({
        type: "no-content",
        cmd: "tune",
        provider: wantProvider,
        seq: msg.seq || 0,
        reason: "wrong-provider:" + contentProvider
      });
      return;
    }
    // Path 1: live content-script runtime port.
    if (contentPort) {
      try {
        contentPort.postMessage(msg);
        return;
      } catch (e) {
        contentPort = null;
        contentProvider = null;
      }
    }
    // Path 2: last known tab id via tabs.sendMessage (only if provider matches for tune).
    if (lastTabId !== null &&
        (msg.cmd !== "tune" || !wantProvider || !lastTabProvider || lastTabProvider === wantProvider)) {
      browser.tabs.sendMessage(lastTabId, msg).catch(function (err) {
        logNative("tabs.sendMessage(lastTab=" + lastTabId + ") failed: " + (err && err.message ? err.message : err));
        fallbackQueryTabs(msg, wantProvider);
      });
      return;
    }
    fallbackQueryTabs(msg, wantProvider);
  }

  function fallbackQueryTabs(msg, wantProvider) {
    if (!browser.tabs || !browser.tabs.query) {
      postNative({
        type: "no-content",
        cmd: msg.cmd || "",
        provider: wantProvider || "",
        seq: msg.seq || 0,
        reason: "no-tabs-api"
      });
      return;
    }
    var wantOrigin = originPrefixForProvider(wantProvider);
    browser.tabs.query({}).then(function (tabs) {
      var target = null;
      for (var i = 0; i < tabs.length; i++) {
        var u = tabs[i].url || "";
        if (wantOrigin) {
          if (u.indexOf(wantOrigin) === 0) {
            target = tabs[i];
            break;
          }
        } else if (u.indexOf("https://watch.spectrum.net/") === 0 ||
                   u.indexOf("https://tv.youtube.com/") === 0) {
          target = tabs[i];
          break;
        }
      }
      if (!target && msg.cmd !== "tune" && tabs.length > 0) target = tabs[0];
      if (!target || target.id == null) {
        postNative({
          type: "no-content",
          cmd: msg.cmd || "",
          provider: wantProvider || "",
          seq: msg.seq || 0,
          reason: wantProvider ? ("no-tab:" + wantProvider) : "no-tab"
        });
        return;
      }
      lastTabId = target.id;
      lastTabProvider = providerForUrl(target.url);
      return browser.tabs.sendMessage(target.id, msg).catch(function (err) {
        postNative({
          type: "no-content",
          cmd: msg.cmd || "",
          provider: wantProvider || "",
          seq: msg.seq || 0,
          reason: "send-failed:" + (err && err.message ? err.message : err)
        });
      });
    }).catch(function (err) {
      postNative({
        type: "no-content",
        cmd: msg.cmd || "",
        provider: wantProvider || "",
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

  // Receive extension ports from content.js / ytt_content.js (one per page load).
  browser.runtime.onConnect.addListener(function (p) {
    if (!p || p.name !== "cbcontrol") return;
    contentPort = p;
    contentConnectedAt = Date.now();
    var senderUrl = p.sender && p.sender.url;
    var prov = providerForUrl(senderUrl);
    contentProvider = prov;
    var tabId = (p.sender && p.sender.tab && p.sender.tab.id != null) ? p.sender.tab.id : null;
    if (tabId !== null) {
      lastTabId = tabId;
      lastTabProvider = prov;
    }
    var where = safePath(senderUrl);
    logNative("content port connected tab=" + tabId + " provider=" + (prov || "unknown") + " url=" + where);

    p.onMessage.addListener(function (msg) {
      if (!msg || typeof msg !== "object") return;
      if (!msg.provider && prov) msg.provider = prov;
      if (msg.type === "ready" && msg.provider) {
        contentProvider = msg.provider;
        if (tabId !== null) lastTabProvider = msg.provider;
      }
      postNative(msg);
    });

    p.onDisconnect.addListener(function (closed) {
      var aliveMs = Date.now() - contentConnectedAt;
      var err = (closed && closed.error && closed.error.message) ? closed.error.message
        : (p && p.error && p.error.message) ? p.error.message : "none";
      var prevProv = contentProvider;
      if (contentPort === p) {
        contentPort = null;
        contentProvider = null;
      }
      logNative("content port disconnected tab=" + tabId + " provider=" + (prevProv || "unknown") +
        " aliveMs=" + aliveMs + " err=" + err);
      postNative({ type: "content-disconnected", provider: prevProv || "" });
    });
  });

  // Fallback one-shot messages from content scripts (when contentPort is not up).
  browser.runtime.onMessage.addListener(function (msg, sender) {
    var senderUrl = sender && sender.url;
    var prov = providerForUrl(senderUrl);
    if (sender && sender.tab && sender.tab.id != null) {
      lastTabId = sender.tab.id;
      if (prov) lastTabProvider = prov;
    }
    if (msg && typeof msg === "object" && msg.type) {
      if (!msg.provider && prov) msg.provider = prov;
      postNative(msg);
    }
  });

  if (browser.tabs && browser.tabs.onRemoved) {
    browser.tabs.onRemoved.addListener(function (tabId) {
      if (tabId === lastTabId) {
        lastTabId = null;
        lastTabProvider = null;
      }
    });
  }

  connectNative();
})();
