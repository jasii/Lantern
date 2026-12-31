/*
 * Lantern service worker. Plain script, no build step: it is copied to the site root and served at /sw.js.
 *
 * - The page itself (/ and invite links): network first, so a new release shows on the first load; the cached copy
 *   answers only offline or when the server is too slow. Icons under /assets: stale-while-revalidate. Bundles under
 *   /static are named by content, so they are cache-first.
 * - Covers (/cache/...): cache-first with a size cap.
 * - /api/library: network first, falling back to the last copy when the server is slow or unreachable.
 * - /api/audio/...: the network first, so the server's rules (rest, story lock, shelf, sharing) always apply. The
 *   saved copy of a book (with byte ranges, so seeking works) answers only when the server cannot be reached,
 *   fails, or is too slow.
 * - Every other API call goes straight to the network and is never stored.
 *
 * Anything that belongs to one person (library, covers, saved books) lives in a cache named after their user id.
 * The page tells this worker who is signed in; sign-out deletes that person's library and covers.
 * Cache names carry a version, and stale versions are deleted when a new worker activates.
 */
"use strict";

var VERSION = "v1";
var SHELL = "lantern-shell-" + VERSION;
var STATIC = "lantern-static-" + VERSION;
var META = "lantern-meta";
var MAX_COVERS = 300;
var MAX_STATIC = 80;
var LIBRARY_WAIT_MS = 4000;
var AUDIO_WAIT_MS = 4000;

var coversName = function (uid) { return "lantern-covers-" + VERSION + "-" + uid; };
var apiName = function (uid) { return "lantern-api-" + VERSION + "-" + uid; };
/* Saved books are the person's own downloads: not versioned, never deleted by a clean-up. */
var savedName = function (uid) { return "lantern-saved-" + uid; };

/** Which strategy a request gets, or null to leave it to the network. */
function classify(method, pathname, mode, hasRange) {
  if (method !== "GET") return null;
  if (pathname.indexOf("/api/audio/") === 0) return "audio";
  if (pathname === "/api/library") return "library";
  if (pathname.indexOf("/api/thumbnails/") === 0 || pathname.indexOf("/api/card-art/") === 0 || pathname.indexOf("/api/collection-art/") === 0) {
    return hasRange ? null : "cover";
  }
  if (pathname.indexOf("/api/") === 0) return null;
  if (hasRange) return null;
  if (pathname.indexOf("/cache/") === 0) return "cover";
  if (pathname.indexOf("/static/") === 0) return "static";
  if (pathname.indexOf("/assets/") === 0) return "asset";
  if (mode === "navigate" && (pathname === "/" || pathname.indexOf("/invite/") === 0)) return "shell";
  return null;
}

/** Parses `Range: bytes=...` against a body of `size` bytes: null (no range), "unsatisfiable", or {start, end} inclusive. */
function parseRange(header, size) {
  var m = /^bytes=(\d*)-(\d*)$/.exec((header || "").trim());
  if (!m || (m[1] === "" && m[2] === "")) return null;
  if (size <= 0) return "unsatisfiable";
  if (m[1] === "") {
    var suffix = Number(m[2]);
    if (suffix <= 0) return "unsatisfiable";
    return { start: Math.max(0, size - suffix), end: size - 1 };
  }
  var start = Number(m[1]);
  if (start >= size) return "unsatisfiable";
  var end = m[2] === "" ? size - 1 : Math.min(Number(m[2]), size - 1);
  if (end < start) return "unsatisfiable";
  return { start: start, end: end };
}

/** The response for a request that may carry a Range header, built from a whole stored body. */
function sliceResponse(rangeHeader, blob, contentType) {
  var size = blob.size;
  var range = parseRange(rangeHeader, size);
  if (range === null) {
    return new Response(blob, { status: 200, headers: { "Content-Type": contentType, "Accept-Ranges": "bytes", "Content-Length": String(size) } });
  }
  if (range === "unsatisfiable") return new Response(null, { status: 416, headers: { "Content-Range": "bytes */" + size } });
  return new Response(blob.slice(range.start, range.end + 1), {
    status: 206,
    headers: {
      "Content-Type": contentType,
      "Accept-Ranges": "bytes",
      "Content-Length": String(range.end - range.start + 1),
      "Content-Range": "bytes " + range.start + "-" + range.end + "/" + size,
    },
  });
}

/** Cache names to delete: ours from an older version. Saved books and the meta cache are always kept. */
function staleCaches(names, version) {
  return names.filter(function (n) {
    if (n.indexOf("lantern-") !== 0 || n === META || n.indexOf("lantern-saved-") === 0) return false;
    return !(n.slice(-("-" + version).length) === "-" + version || n.indexOf("-" + version + "-") !== -1);
  });
}

/** The keys to drop so that at most `max` remain, oldest first (a cache lists keys in insertion order). */
function overflow(keys, max) {
  return keys.length > max ? keys.slice(0, keys.length - max) : [];
}

if (typeof module === "object" && module.exports) {
  module.exports = { serverFailed: serverFailed, classify: classify, parseRange: parseRange, sliceResponse: sliceResponse, staleCaches: staleCaches, overflow: overflow };
}

function getUid() {
  return caches.open(META).then(function (c) {
    return c.match("/__uid").then(function (r) { return r ? r.text() : ""; });
  }).then(function (t) { return t || null; });
}

function setUid(uid) {
  return caches.open(META).then(function (c) { return c.put("/__uid", new Response(uid || "")); });
}

function trim(cache, max) {
  return cache.keys().then(function (keys) {
    return Promise.all(overflow(keys, max).map(function (k) { return cache.delete(k); }));
  });
}

function dropUser(uid) {
  if (!uid) return Promise.resolve();
  return Promise.all([caches.delete(apiName(uid)), caches.delete(coversName(uid))]);
}

/* Whether a network answer means "the server could not serve this" (so a saved copy may stand in). */
function serverFailed(res) {
  return res.status >= 500;
}

function audio(request) {
  return getUid().then(function (uid) {
    if (!uid) return fetch(request);
    return caches.open(savedName(uid)).then(function (cache) {
      return cache.match(request.url, { ignoreSearch: true }).then(function (hit) {
        if (!hit) return fetch(request);
        var saved = function () {
          return hit.blob().then(function (blob) {
            return sliceResponse(request.headers.get("Range"), blob, hit.headers.get("Content-Type") || "audio/mpeg");
          });
        };
        var network = fetch(request);
        var timeout = new Promise(function (resolve) { setTimeout(function () { resolve(null); }, AUDIO_WAIT_MS); });
        // A refusal (403, 404) is the server's answer and goes to the page as it is; only a failure or a wait falls back.
        return Promise.race([network.catch(function () { return "failed"; }), timeout]).then(function (res) {
          if (res === null || res === "failed") return saved();
          return serverFailed(res) ? saved() : res;
        });
      });
    });
  });
}

function cover(request) {
  return getUid().then(function (uid) {
    if (!uid) return fetch(request);
    return caches.open(savedName(uid)).then(function (saved) {
      return saved.match(request.url).then(function (hit) {
        if (hit) return hit;
        return caches.open(coversName(uid)).then(function (cache) {
          return cache.match(request).then(function (cached) {
            if (cached) return cached;
            return fetch(request).then(function (res) {
              if (res.ok) cache.put(request, res.clone()).then(function () { return trim(cache, MAX_COVERS); }).catch(function () {});
              return res;
            });
          });
        });
      });
    });
  });
}

/* The last copy answers when the server fails or takes too long; otherwise the answer is always fresh. */
function library(request) {
  return getUid().then(function (uid) {
    if (!uid) return fetch(request);
    var url = new URL(request.url);
    var key = new Request(url.origin + "/__lantern/library/" + encodeURIComponent(uid) + url.search);
    return caches.open(apiName(uid)).then(function (cache) {
      var network = fetch(request).then(function (res) {
        if (res.ok) cache.put(key, res.clone()).catch(function () {});
        return res;
      });
      var fallback = function () {
        return cache.match(key).then(function (hit) { return hit || network; });
      };
      var timeout = new Promise(function (resolve) { setTimeout(function () { resolve(null); }, LIBRARY_WAIT_MS); });
      return Promise.race([network.catch(function () { return null; }), timeout]).then(function (res) {
        if (!res) return fallback();
        // Only a failing server falls back to the last copy; a refusal (signed out, not allowed) must reach the page.
        if (res.status < 500) return res;
        return fallback().then(function (hit) { return hit && hit !== network ? hit : res; });
      });
    });
  });
}

function staleWhileRevalidate(event, request, cacheName, key) {
  return caches.open(cacheName).then(function (cache) {
    return cache.match(key).then(function (cached) {
      // Asks the server even when the browser's own copy still looks fresh, or a new icon would take days to show.
      var network = fetch(request, { cache: "no-cache" }).then(function (res) {
        if (res.ok && res.type !== "opaque") cache.put(key, res.clone()).catch(function () {});
        return res;
      });
      if (cached) {
        event.waitUntil(network.catch(function () {}));
        return cached;
      }
      return network;
    });
  });
}

var SHELL_WAIT_MS = 3000;

/* The page: the network first, so a deploy shows at once; the last copy only when offline or too slow. */
function shellFirst(request) {
  return caches.open(SHELL).then(function (cache) {
    var network = fetch(request).then(function (res) {
      if (res.ok && res.type !== "opaque") cache.put("/", res.clone()).catch(function () {});
      return res;
    });
    var fallback = function () { return cache.match("/"); };
    var timer = new Promise(function (resolve) { setTimeout(function () { resolve(null); }, SHELL_WAIT_MS); });
    return Promise.race([network.catch(function () { return null; }), timer]).then(function (res) {
      if (res) return res;
      return fallback().then(function (hit) { return hit || network; });
    });
  });
}

function hashed(request) {
  return caches.open(STATIC).then(function (cache) {
    return cache.match(request).then(function (cached) {
      if (cached) return cached;
      return fetch(request).then(function (res) {
        if (res.ok) cache.put(request, res.clone()).then(function () { return trim(cache, MAX_STATIC); }).catch(function () {});
        return res;
      });
    });
  });
}

if (typeof self !== "undefined" && self.addEventListener) {
  self.addEventListener("install", function (event) {
    event.waitUntil(
      caches.open(SHELL).then(function (c) { return c.add("/"); }).catch(function () {}).then(function () { return self.skipWaiting(); })
    );
  });

  self.addEventListener("activate", function (event) {
    event.waitUntil(
      caches.keys()
        .then(function (names) { return Promise.all(staleCaches(names, VERSION).map(function (n) { return caches.delete(n); })); })
        .then(function () { return self.clients.claim(); })
    );
  });

  self.addEventListener("message", function (event) {
    var data = event.data || {};
    // The page waits for this answer before it starts asking for anything.
    var ack = function () { if (event.ports && event.ports[0]) event.ports[0].postMessage("ok"); };
    if (data.type === "user" && typeof data.id === "string") {
      var done = getUid().then(function (previous) {
        // Someone else was signed in here before: their library and covers go before the new person's are used.
        return (previous && previous !== data.id ? dropUser(previous) : Promise.resolve()).then(function () { return setUid(data.id); });
      }).then(ack, ack);
      event.waitUntil(done);
    } else if (data.type === "signed-out" && typeof data.id === "string") {
      event.waitUntil(dropUser(data.id).then(function () {
        return getUid().then(function (uid) { return uid === data.id ? setUid("") : null; });
      }).then(ack, ack));
    }
  });

  self.addEventListener("fetch", function (event) {
    var request = event.request;
    var url = new URL(request.url);
    if (url.origin !== self.location.origin) return;
    var kind = classify(request.method, url.pathname, request.mode, request.headers.has("Range"));
    if (!kind) return;
    if (kind === "audio") event.respondWith(audio(request));
    else if (kind === "cover") event.respondWith(cover(request));
    else if (kind === "library") event.respondWith(library(request));
    else if (kind === "static") event.respondWith(hashed(request));
    else if (kind === "asset") event.respondWith(staleWhileRevalidate(event, request, SHELL, request));
    else event.respondWith(shellFirst(request));
  });
}
