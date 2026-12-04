// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the pinned predecessor bootstrap; provenance accompanies this asset.
function sendMessage(channel, text) {
  if (channel === 'console') return;
  var message = JSON.parse(text);
  if (channel === 'fetch') {
    __anilifeHost('fetch', message).then(function(response) {
      __resolveFetch(message.id, JSON.stringify(response));
    }, function() { __rejectFetch(message.id, 'Source request failed'); });
  } else if (channel === 'crypto') {
    __anilifeHost('crypto', message).then(function(value) {
      __resolveCrypto(message.id, value);
    }, function() { __rejectCrypto(message.id, 'Source crypto request failed'); });
  } else if (channel === 'timer') {
    __anilifeHost('timer', message).then(function() { __fireTimer(message.id); }, function() {
      delete __timers[message.id];
    });
  } else if (channel === 'timerCancel') {
    __anilifeHost('timerCancel', message).catch(function() {});
  } else {
    throw new Error('Unsupported source bridge channel');
  }
}
var __pendingFetches = {};
var __fetchSeq = 0;
// Each source owns a separate worker VM and uses the native Promise bridge.
globalThis.__usePollingBridge = false;
globalThis.__nativeRequests = [];
globalThis.__providerResults = {};
globalThis.__providers = Object.create(null);
globalThis.__extractors = Object.create(null);
globalThis.__settings = Object.create(null);

function __nextFetchId() { __fetchSeq += 1; return 'f' + __fetchSeq; }

globalThis.__resolveFetch = function(id, responseJson) {
  var p = __pendingFetches[id]; if (!p) return;
  delete __pendingFetches[id];
  try { p.resolve(JSON.parse(responseJson)); }
  catch (e) { p.reject('Invalid fetch response JSON: ' + e); }
};

globalThis.__rejectFetch = function(id, reason) {
  var p = __pendingFetches[id]; if (!p) return;
  delete __pendingFetches[id]; p.reject(reason);
};

var __pendingCrypto = {};
var __cryptoSeq = 0;
function __nextCryptoId() { __cryptoSeq += 1; return 'c' + __cryptoSeq; }
globalThis.__resolveCrypto = function(id, value) {
  var p = __pendingCrypto[id]; if (!p) return;
  delete __pendingCrypto[id]; p.resolve(value);
};
globalThis.__rejectCrypto = function(id, reason) {
  var p = __pendingCrypto[id]; if (!p) return;
  delete __pendingCrypto[id]; p.reject(reason);
};
function __crypto(op, payload) {
  var id = __nextCryptoId();
  var msg = { id: id, op: op };
  for (var k in payload) { if (payload.hasOwnProperty(k)) msg[k] = payload[k]; }
  var promise = new Promise(function(resolve, reject) {
    __pendingCrypto[id] = { resolve: resolve, reject: reject };
  });
  if (globalThis.__usePollingBridge) {
    globalThis.__nativeRequests.push({ channel: 'crypto', payload: msg });
  } else {
    sendMessage('crypto', JSON.stringify(msg));
  }
  return promise;
}
globalThis.sha256Hex = function(message) { return __crypto('sha256', { message: String(message) }); };
globalThis.aesCtrDecrypt = function(opts) {
  return __crypto('aesCtrDecrypt', { keyHex: opts.keyHex, counterHex: opts.counterHex, dataB64: opts.dataB64 });
};
globalThis.base64ToBytes = function(b64) {
  var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  var lookup = {}; for (var i = 0; i < chars.length; i++) lookup[chars.charAt(i)] = i;
  var s = String(b64).replace(/[^A-Za-z0-9+/]/g, '');
  var out = []; var n = s.length;
  for (var j = 0; j < n; j += 4) {
    var e1 = lookup[s.charAt(j)], e2 = lookup[s.charAt(j + 1)];
    var e3 = lookup[s.charAt(j + 2)], e4 = lookup[s.charAt(j + 3)];
    out.push((e1 << 2) | (e2 >> 4));
    if (j + 2 < n) out.push(((e2 & 15) << 4) | (e3 >> 2));
    if (j + 3 < n) out.push(((e3 & 3) << 6) | e4);
  }
  return out;
};
globalThis.bytesToHex = function(bytes) {
  var h = ''; for (var i = 0; i < bytes.length; i++) { var x = (bytes[i] & 255).toString(16); h += x.length === 1 ? '0' + x : x; } return h;
};
globalThis.bytesToB64 = function(bytes) {
  var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  var out = '', i = 0;
  while (i < bytes.length) {
    var c1 = bytes[i++] & 255, c2 = i < bytes.length ? bytes[i++] & 255 : NaN, c3 = i < bytes.length ? bytes[i++] & 255 : NaN;
    out += chars.charAt(c1 >> 2) + chars.charAt(((c1 & 3) << 4) | (c2 >> 4))
        + (isNaN(c2) ? '=' : chars.charAt(((c2 & 15) << 2) | (c3 >> 6)))
        + (isNaN(c3) ? '=' : chars.charAt(c3 & 63));
  }
  return out;
};

globalThis.__fetch = function(src, url, opts) {
  opts = opts || {};
  var id = __nextFetchId();
  var payload = {
    __src: src, id: id, url: url,
    method: (opts.method || 'GET').toUpperCase(),
    headers: opts.headers || {},
    body: opts.body == null ? null : (typeof opts.body === 'string' ? opts.body : JSON.stringify(opts.body)),
    responseType: opts.responseType || 'text',
    timeoutMs: (typeof opts.timeoutMs === 'number' && opts.timeoutMs > 0) ? opts.timeoutMs : 0,
    followRedirects: opts.followRedirects === false ? false : true,
    // Browser requirements are checked by the source broker as a capability.
    browser: opts.browser === true || opts.cf === true
  };
  var promise = new Promise(function(resolve, reject) {
    __pendingFetches[id] = { resolve: resolve, reject: reject };
  });
  if (globalThis.__usePollingBridge) {
    globalThis.__nativeRequests.push({ channel: 'fetch', payload: payload });
  } else {
    sendMessage('fetch', JSON.stringify(payload));
  }
  return promise.then(function(res) {
    return {
      ok: res.status >= 200 && res.status < 300,
      status: res.status, statusText: res.statusText || '',
      headers: res.headers || {}, url: res.url || url,
      text: function() { return Promise.resolve(res.body || ''); },
      json: function() {
        try { return Promise.resolve(JSON.parse(res.body || 'null')); }
        catch (e) { return Promise.reject('Invalid JSON: ' + e); }
      },
      body: res.body || ''
    };
  });
};

globalThis.__console = function(src, level, args) {
  try {
    var parts = [];
    for (var i = 0; i < args.length; i++) {
      var a = args[i];
      parts.push(typeof a === 'string' ? a : JSON.stringify(a));
    }
    var payload = { __src: src, level: level, message: parts.join(' ') };
    if (globalThis.__usePollingBridge) {
      globalThis.__nativeRequests.push({ channel: 'console', payload: payload });
    } else {
      sendMessage('console', JSON.stringify(payload));
    }
  } catch (e) {}
};

// Shared extractor dispatcher. Parses the host from `embedUrl` and routes
// to the registered extractor's extract(url, opts).
globalThis.extractVideo = function(embedUrl, opts) {
  var m = String(embedUrl).match(/^https?:\/\/([^\/]+)/i);
  var host = m ? m[1].toLowerCase().replace(/^www\./, '') : '';
  var ex = globalThis.__extractors[host];
  if (!ex) return Promise.reject('No extractor for host: ' + host);
  try { return Promise.resolve(ex.extract(embedUrl, opts || {})); }
  catch (e) { return Promise.reject(String((e && e.message) || e)); }
};

globalThis.__callProvider = function(sourceId, method, argsJson) {
  var args;
  try { args = JSON.parse(argsJson || '[]'); }
  catch (e) { return Promise.reject('Bad argsJson: ' + e); }
  var ns = globalThis.__providers[sourceId];
  if (!ns) return Promise.reject('Provider not loaded: ' + sourceId);
  var fn = ns[method];
  if (typeof fn !== 'function') return Promise.reject('Provider ' + sourceId + ' missing method: ' + method);
  function stringifyErr(e) {
    if (!e) return 'unknown error';
    if (typeof e === 'string') return e;
    if (e instanceof Error) return e.message || String(e);
    if (typeof e === 'object' && e.message) return String(e.message);
    try { return JSON.stringify(e); } catch (_) { return String(e); }
  }
  try {
    var r = fn.apply(null, args);
    return Promise.resolve(r)
      .then(function(v) { return JSON.stringify(v == null ? null : v); })
      .catch(function(e) { return Promise.reject(stringifyErr(e)); });
  } catch (e) { return Promise.reject(stringifyErr(e)); }
};

// Same call as __callProvider, but guaranteed to settle within `ms` even when a
// dead/hung source never resolves. Without this the host's promise poller keeps
// spinning QuickJS forever on a stuck call (the outer Dart timeout only stops
// the *waiting*, not the poll loop). Racing against a setTimeout reject makes the
// promise settle, so the poller sees it done and stops. Resolves with the exact
// same value as __callProvider on success; ms<=0 skips the deadline entirely.
globalThis.__callProviderT = function(sourceId, method, argsJson, ms) {
  var call = __callProvider(sourceId, method, argsJson);
  if (!(ms > 0)) return call;
  var timer = null;
  var deadline = new Promise(function(_res, rej) {
    timer = setTimeout(function() { rej(method + ' timed out'); }, ms);
  });
  function clear() { if (timer != null) { clearTimeout(timer); timer = null; } }
  return Promise.race([call, deadline]).then(
    function(v) { clear(); return v; },
    function(e) { clear(); return Promise.reject(e); }
  );
};

globalThis.htmlText = function(html) {
  if (!html) return '';
  return String(html)
    .replace(/<[^>]*>/g, '')
    // numeric + hex character references (e.g. &#8212; &#x2014;)
    .replace(/&#x([0-9a-fA-F]+);/g, function(_, h) { return String.fromCodePoint(parseInt(h, 16)); })
    .replace(/&#(\d+);/g, function(_, d) { return String.fromCodePoint(parseInt(d, 10)); })
    .replace(/&nbsp;/g, ' ').replace(/&amp;/g, '&').replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&#39;/g, "'")
    .replace(/&apos;/g, "'")
    .replace(/\s+/g, ' ')
    .trim();
};

globalThis.absUrl = function(href, base) {
  if (!href) return '';
  if (/^https?:\/\//i.test(href)) return href;
  if (href.startsWith('//')) return 'https:' + href;
  if (!base) return href;
  if (href.startsWith('/')) {
    var m = base.match(/^(https?:\/\/[^\/]+)/i);
    return m ? m[1] + href : href;
  }
  return base.replace(/\/$/, '') + '/' + href;
};

var __timers = {};
var __timerSeq = 0;
function __nextTimerId() { __timerSeq += 1; return 't' + __timerSeq; }
globalThis.__fireTimer = function(id) {
  var fn = __timers[id];
  if (!fn) return;
  delete __timers[id];
  try { fn(); } catch (e) {}
};
if (typeof globalThis.setTimeout !== 'function') {
  globalThis.setTimeout = function(fn, ms) {
    var id = __nextTimerId();
    __timers[id] = fn;
    var payload = { id: id, ms: ms || 0 };
    if (globalThis.__usePollingBridge) {
      globalThis.__nativeRequests.push({ channel: 'timer', payload: payload });
    } else {
      sendMessage('timer', JSON.stringify(payload));
    }
    return id;
  };
  globalThis.clearTimeout = function(id) {
    if (!Object.prototype.hasOwnProperty.call(__timers, id)) return;
    delete __timers[id];
    sendMessage('timerCancel', JSON.stringify({ id: id }));
  };
}

globalThis.unpackJs = function(source) {
  var s = String(source);
  // Every marker the slicing below needs, checked before slicing with it.
  // The guard used to accept `}(` plus `.split('|')`, which are far wider than
  // the exact markers used here: an unpacked page carrying a `}(jQuery));`
  // IIFE next to any `.split('|')` got in, indexOf returned -1, and the
  // negative indices truncated the source instead of returning it whole.
  var open = s.indexOf("}('");
  var close = s.indexOf(".split('|'),0,{}))");
  if (open === -1 || close <= open) return s;
  var body = s.slice(open + 3, close);
  // The payload is a single-quoted literal, so the quotes the script itself
  // contains arrive escaped. Splitting on `',` after unescaping the whole body
  // ended the payload at one of those, and the radix, the word list and the
  // rest of the script were then read out of the payload's middle.
  var end = 0;
  while (end < body.length && body.charAt(end) !== "'") {
    end += (body.charAt(end) === '\\') ? 2 : 1;
  }
  if (body.charAt(end + 1) !== ',') return s;
  var payload = body.slice(0, end).replace(/\\'/g, "'");
  var tail = body.slice(end + 2);
  // The words are numbered in the base the packer passed as `a`, often 36
  // (the `c.toString(a)` variant), not always 62.
  var radix = parseInt(tail, 10);
  if (!(radix >= 2 && radix <= 62)) radix = 62;
  var dictStart = tail.indexOf("'");
  var dictEnd = tail.lastIndexOf("'");
  if (dictStart === -1 || dictEnd <= dictStart) return s;
  var dict = tail.slice(dictStart + 1, dictEnd).split('|');
  function unbase(t){ var a=0; for (var i=0;i<t.length;i++){ var c=t.charCodeAt(i); var d = c<=57 ? c-48 : c>=97 ? c-87 : c-29; if (d >= radix) return -1; a = a*radix + d; } return a; }
  return payload.replace(/[0-9A-Za-z]+/g, function(k){ var i=unbase(k); return (i>=0 && i<dict.length && dict[i]!=='') ? dict[i] : k; });
};
