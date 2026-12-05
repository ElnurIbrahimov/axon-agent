/*
 * Axon Agent web companion - service worker.
 *
 * Purpose: make the web UI installable (PWA criteria) and keep our fetch
 * policy explicit. Every request is passed straight to the network - this
 * worker NEVER caches anything. The app streams live phone state over SSE and
 * against a database that changes with every message; a cache here could only
 * ever show stale lies, and the server explicitly forbids caching /api
 * responses. Offline support is intentionally out of scope.
 */
self.addEventListener("install", () => {
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(self.clients.claim());
});

self.addEventListener("fetch", (event) => {
  event.respondWith(fetch(event.request));
});
