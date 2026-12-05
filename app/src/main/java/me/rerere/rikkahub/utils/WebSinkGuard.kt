package me.rerere.rikkahub.utils

/**
 * The network sinks a WebView's request interceptor never sees: WebRTC (ICE/STUN, incl. the
 * webkit/moz names and data channels), WebSocket, WebSocketStream, WebTransport, EventSource and
 * sendBeacon, plus DNS prefetch. A page could send what it holds out through any of them with no
 * request to intercept (only a CSP's connect-src stops the socket kinds). This
 * prelude defines them away (defineProperty, not delete, so the page can't put them back) and
 * turns DNS prefetch off.
 *
 * Shared by JS skills with an allowlist (JsSkillRunner) and every page the model wrote (an
 * artifact, the ```html preview, a mermaid diagram: withArtifactCsp). App-only WebViews also run
 * [WEB_SINK_GUARD_JS] at document start in every frame, so a same-origin child frame (an
 * about:blank iframe has fresh constructors) is covered too where WebView supports it.
 */
internal const val WEB_SINK_GUARD_JS: String = "(function(){" +
    "['RTCPeerConnection','webkitRTCPeerConnection','mozRTCPeerConnection','RTCDataChannel'," +
    "'WebSocket','WebSocketStream','WebTransport','EventSource'].forEach(function(n){" +
    "try{Object.defineProperty(window,n,{value:undefined,writable:false,configurable:false});}catch(e){}});" +
    "try{Object.defineProperty(Navigator.prototype,'sendBeacon',{value:undefined,writable:false,configurable:false});}catch(e){}" +
    "})();"

internal const val WEB_SINK_GUARD: String = "<script>" + WEB_SINK_GUARD_JS + "</script>" +
    "<meta http-equiv=\"x-dns-prefetch-control\" content=\"off\">"
