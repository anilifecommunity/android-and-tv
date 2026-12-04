// SPDX-License-Identifier: GPL-3.0-only
// Mangapill source: https://mangapill.com
// Clean SSR-rendered pages: search results & chapter images both in HTML.

var SOURCE_ID = 'mangapill';
var SITE = 'https://mangapill.com';
var REFERER = SITE + '/';

function getInfo() {
  return {
    name: 'Mangapill',
    lang: 'en',
    baseUrl: SITE,
    logo: SITE + '/static/favicon.ico',
    type: 'manga',
    version: '1.0.1'
  };
}

function _allMatches(html, regex) {
  var out = [];
  var m; regex.lastIndex = 0;
  while ((m = regex.exec(html)) !== null) {
    out.push(m);
    if (m.index === regex.lastIndex) regex.lastIndex++;
  }
  return out;
}

function _clean(s) { return htmlText(s || '').replace(/\s+/g, ' ').trim(); }

function _statusOf(s) {
  s = (s || '').toLowerCase();
  if (s.indexOf('ongoing') !== -1 || s.indexOf('publishing') !== -1) return 'ongoing';
  if (s.indexOf('finished') !== -1 || s.indexOf('completed') !== -1) return 'completed';
  if (s.indexOf('hiatus') !== -1) return 'hiatus';
  if (s.indexOf('discontinued') !== -1 || s.indexOf('cancelled') !== -1) return 'cancelled';
  return 'unknown';
}

function _documentUrl(url, kind) {
  var value = String(url);
  var path = value.indexOf(SITE + '/') === 0 ? value.substring(SITE.length) : value;
  var re = kind === 'manga'
    ? /^\/manga\/[1-9][0-9]*\/[A-Za-z0-9_-]+\/?$/
    : /^\/chapters\/[A-Za-z0-9_-]+\/[A-Za-z0-9_-]+\/?$/;
  var match = re.exec(path);
  if (!match || match[0] !== path) throw new Error('Invalid source document URL');
  return SITE + path;
}

function _attribute(tag, name) {
  var match = new RegExp('\\s' + name + '\\s*=\\s*(["\'])([\\s\\S]*?)\\1', 'i').exec(tag);
  return match ? match[2].replace(/&amp;/g, '&') : '';
}

function _imageUrl(url) {
  if (!url) return '';
  if (url.indexOf('//') === 0) url = 'https:' + url;
  else if (url[0] === '/') url = SITE + url;
  var match = /^https?:\/\/[^\/\s?#@]+(?:\/[^\s<>"#]*)?$/.exec(url);
  return match && match[0] === url ? url : '';
}

function _images(html) { return html.match(/<img\b[^>]*>/gi) || []; }

async function search(query, page, opts) {
  if (page === undefined || page === null) page = 1;
  if (!Number.isSafeInteger(page) || page < 1 || page > 1000000) throw new Error('Invalid search page');
  var category = typeof opts === 'string' ? opts : ((opts || {}).category || '');
  var hasQuery = query && String(query).trim().length > 0;
  // These browse endpoints have no cursor; do not repeatedly return page one.
  if (!hasQuery && page > 1) return [];
  // Mangapill's /search needs a non-empty q for keyword searches; otherwise
  // hit category-specific browse pages.
  var url;
  if (hasQuery) {
    url = SITE + '/search?q=' + encodeURIComponent(String(query).trim()) + '&page=' + page;
  } else if (category === 'latest') {
    url = SITE + '/chapters';
  } else if (category === 'trending') {
    url = SITE + '/'; // Home page features trending in its hero rows.
  } else {
    url = SITE + '/'; // Default popular.
  }
  return fetch(url, { headers: { Referer: REFERER } }).then(function(r) {
    if (r.status !== 200) throw new Error('search HTTP ' + r.status);
    var html = r.body || '';
    var results = [];
    // Each result card has two <a> elements pointing at the same /manga/<id>
    // URL. The first wraps the cover <img>, the second wraps a clean
    // <div class="line-clamp-2">TITLE</div>. We capture title from the second.
    var re = /<a[^>]+href="(\/manga\/\d+\/[^"]+)"[^>]*>\s*<figure[\s\S]*?<img[^>]+(?:data-src|src)="([^"]+)"[\s\S]*?<a[^>]+href="\1"[^>]*>\s*<div[^>]+line-clamp-2[^>]*>([^<]+)<\/div>/g;
    var matches = _allMatches(html, re);
    var seen = {};
    for (var i = 0; i < matches.length; i++) {
      var link = matches[i][1];
      if (seen[link]) continue;
      seen[link] = true;
      var cover = _imageUrl(matches[i][2]);
      var title = _clean(matches[i][3]);
      var idMatch = link.match(/\/manga\/(\d+)/);
      var id = idMatch ? idMatch[1] : link;
      results.push({
        id: id,
        sourceId: SOURCE_ID,
        title: title,
        cover: cover,
        coverHeaders: { 'Referer': REFERER },
        url: _documentUrl(link, 'manga'),
        type: 'manga'
      });
    }
    return results;
  });
}

function _parseChapters(html) {
  var out = [];
  var seen = {};
  // <a href="/chapters/<id>"><div>Chapter N - title</div></a>
  var re = /<a[^>]+href="(\/chapters\/[^"]+)"[^>]*>([\s\S]*?)<\/a>/g;
  var matches = _allMatches(html, re);
  for (var i = 0; i < matches.length; i++) {
    var link = matches[i][1];
    if (seen[link]) continue;
    seen[link] = true;
    var title = _clean(matches[i][2]);
    if (!/chapter|vol/i.test(title)) continue;
    var numMatch = title.match(/chapter\s*([0-9.]+)/i);
    var num = numMatch ? parseFloat(numMatch[1]) : null;
    out.push({
      id: link.replace(/\/chapters\//, ''),
      title: title,
      number: isNaN(num) ? null : num,
      url: _documentUrl(link, 'chapters'),
      date: ''
    });
  }
  return out;
}

async function getDetail(url) {
  url = _documentUrl(url, 'manga');
  return fetch(url, { headers: { Referer: REFERER } }).then(function(r) {
    if (r.status !== 200) throw new Error('detail HTTP ' + r.status);
    var html = r.body || '';
    var titleM = html.match(/<h1[^>]*>([^<]+)<\/h1>/);
    var title = _clean(titleM ? titleM[1] : '');

    var images = _images(html);
    var cover = null;
    for (var ci = 0; ci < images.length; ci++) {
      var candidate = _imageUrl(_attribute(images[ci], 'data-src') || _attribute(images[ci], 'src'));
      if (!candidate) continue;
      if (!cover || candidate.indexOf('cover') !== -1) cover = candidate;
      if (/\brounded\S*/i.test(_attribute(images[ci], 'class'))) { cover = candidate; break; }
    }

    var descM = html.match(/<p[^>]*class="[^"]*text-sm[^"]*"[^>]*>([\s\S]*?)<\/p>/i);
    var description = descM ? _clean(descM[1]) : '';

    var statusM = html.match(/Status[\s\S]{0,150}?<div[^>]*>([^<]+)<\/div>/i);
    var status = _statusOf(statusM ? statusM[1] : '');

    var genres = [];
    var gRe = /href="\/search\?[^"]*genre=[^"]+"[^>]*>([^<]+)</g;
    var gm;
    while ((gm = gRe.exec(html)) !== null) {
      var g = _clean(gm[1]);
      if (g && genres.indexOf(g) === -1) genres.push(g);
    }

    var chapters = _parseChapters(html);
    var idMatch = url.match(/\/manga\/(\d+)/);
    var id = idMatch ? idMatch[1] : url;

    return {
      id: id, sourceId: SOURCE_ID, title: title, cover: cover,
      coverHeaders: { 'Referer': REFERER },
      url: url,
      description: description, status: status,
      genres: genres, authors: [], chapters: chapters, type: 'manga'
    };
  });
}

async function getChapters(url) {
  url = _documentUrl(url, 'manga');
  return fetch(url, { headers: { Referer: REFERER } }).then(function(r) {
    if (r.status !== 200) throw new Error('chapters HTTP ' + r.status);
    return _parseChapters(r.body || '');
  });
}

async function getPages(chapterUrl) {
  chapterUrl = _documentUrl(chapterUrl, 'chapters');
  return fetch(chapterUrl, { headers: { Referer: REFERER } }).then(function(r) {
    if (r.status !== 200) throw new Error('pages HTTP ' + r.status);
    var html = r.body || '';
    var out = [];
    var images = _images(html);
    var primary = images.filter(function(tag) { return /(^|\s)js-page(\s|$)/.test(_attribute(tag, 'class')); });
    var selected = primary.length ? primary : images;
    for (var i = 0; i < selected.length; i++) {
      var src = _imageUrl(_attribute(selected[i], 'data-src'));
      if (!src) continue;
      if (!primary.length && !/\.(jpg|jpeg|png|webp)(?:\?|$)/i.test(src)) continue;
      out.push({
        url: src,
        index: out.length,
        headers: { 'Referer': REFERER }
      });
    }
    if (out.length === 0) throw new Error('No pages found');
    return out;
  });
}

function getChapterContent(chapterUrl) {
  return { text: 'Mangapill is a manga-only source.', nextUrl: null };
}
