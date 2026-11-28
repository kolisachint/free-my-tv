/*
 * Free My TV: home mock logic on the reference design (free-my-tv-home.html). Plain ES5, no frameworks.
 * Keys: arrows, Enter (hold 500 ms on Watchlist removes), Backspace/Esc back, N night, R low-RAM, S search,
 * W wifi, M mic, O overview, D debug, H hint. URL flags: ?night ?lowram ?drawer ?offline ?overview ?search ?debug
 * ?nowatchlist ?nocontinue ?details=movie:2|show:3|cont:0|watch:0 ?focus=movie:5|show:3|cont:0|watch:2|apps:2|short:2
 */
var FLAGS = {};
location.search.replace(/^\?/, '').split('&').forEach(function (p) { if (p) { var a = p.split('='); FLAGS[a[0]] = a[1] || '1'; } });
var NOCONT = !!FLAGS.nocontinue, NOWATCH = !!FLAGS.nowatchlist;
var THISYEAR = new Date().getFullYear();
var $ = function (id) { return document.getElementById(id); };
var stage = $('stage');
var SYM = '../app/assets/symbols/';
var CARD_W = 352, PITCH = 380;   // reference card: 352 wide, 28 gap

function E(tag, cls, parent, text, css) {
  var e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  if (css) e.style.cssText = css;
  if (parent) parent.appendChild(e);
  return e;
}
function sym(parent, name) {
  var s = document.createElement('img');
  s.className = 'sym';
  s.src = SYM + name + '.png';
  parent.appendChild(s);
  return s;
}
/* search.js still draws its own focus rings with this */
function ring(parent, w, h, r, pad, bw) {
  pad = pad == null ? 9 : pad; bw = bw == null ? 6 : bw;
  return E('div', 'ring', parent, null, 'left:' + (-pad) + 'px;top:' + (-pad) + 'px;width:' + (w + 2 * pad - 2 * bw) + 'px;height:' + (h + 2 * pad - 2 * bw) + 'px;border-radius:' + r + 'px');
}
function magIcon(parent) { var m = E('div', 'magico', parent); E('div', 'mc', m); E('div', 'mh', m); return m; }
var SVG_SEARCH = '<svg viewBox="0 0 24 24"><circle cx="11" cy="11" r="7"/><path d="M20 20l-3.6-3.6"/></svg>';
var SVG_PLUS = '<svg viewBox="0 0 24 24"><path d="M12 5v14M5 12h14"/></svg>';
var SVG_CHECK = '<svg viewBox="0 0 24 24"><path d="M5 12.5l4.5 4.5L19 7.5"/></svg>';
function grad(title) { var h = hashStr(title) % 360; return 'background:linear-gradient(135deg,hsl(' + h + ',14%,20%),hsl(' + ((h + 40) % 360) + ',16%,11%))'; }
/* Windowed card image: gradient + title until updateWindow() asks for the real image (small, ~w300). */
function holder(parent, url, title) {
  parent.setAttribute('data-src', url);
  var fb = E('div', 'fb', parent, null, grad(title));
  E('div', 'fbt', fb, title);
}
function cardPic(card, on) {
  var h = card.querySelector('.img'), im = h && h.querySelector('img');
  if (!h || !h.getAttribute('data-src')) return;
  if (on && !im) {
    im = document.createElement('img');
    im.onerror = function () { if (im.parentNode) im.parentNode.removeChild(im); };
    im.src = h.getAttribute('data-src');
    h.insertBefore(im, h.firstChild.nextSibling);
  } else if (!on && im) { im.removeAttribute('src'); h.removeChild(im); }
}
/* picture with a gradient + title fallback underneath; a broken image just removes itself */
function pic(parent, url, title) {
  var fb = E('div', 'fb', parent, null, grad(title));
  E('div', 'fbt', fb, title);
  var img = document.createElement('img');
  img.onerror = function () { if (img.parentNode) img.parentNode.removeChild(img); };
  img.src = url;
  parent.appendChild(img);
}
function stripTx(d, c) {
  var max = Math.max(0, 96 + d.items.length * PITCH - 28 - 1920 + 96);
  return -Math.min(max, Math.max(0, c - 1) * PITCH);
}
/* Focused row: on-screen cards +-1; the rows next to it keep 2 cards; every other row is unloaded. */
function updateWindow() {
  rows.forEach(function (d, r) {
    if (d.kind === 'apps' || d.kind === 'short') return;
    var n = d.items.length, c = S.cols[r], lo = -1, hi = -1, dist = Math.abs(r - S.row), j;
    if (dist === 0) {
      var tx = stripTx(d, c);
      for (j = 0; j < n; j++) { var x0 = 96 + j * PITCH + tx; if (x0 + CARD_W > 0 && x0 < 1920) { if (lo < 0) lo = j; hi = j; } }
      lo = Math.max(0, lo - 1); hi = Math.min(n - 1, hi + 1);
    } else if (dist === 1) { lo = c; hi = Math.min(n - 1, c + 1); }
    d.els.forEach(function (el, i) { cardPic(el, i >= lo && i <= hi); });
  });
}
function fmtMin(m) { return m >= 60 ? Math.floor(m / 60) + 'h ' + (m % 60) + 'm' : m + ' min'; }
function metaLine(it) {
  var p = [it.year, it.genres.join(', ')];
  if (it.seasons) p.push(it.seasons + (it.seasons > 1 ? ' seasons' : ' season'));
  p.push(fmtMin(it.minutes));
  p.push('IMDb ' + it.rating.toFixed(1));
  return p.join(' \u00B7 ');
}
/* ways to watch, grouped Stream / Rent / Buy, installed first */
function waysFor(it) {
  var all = providersFor(it), groups = [];
  ['stream', 'rent', 'buy'].forEach(function (k) {
    var l = all.filter(function (p) { return p.kind === k; });
    l.sort(function (a, b) { return (b.installed ? 1 : 0) - (a.installed ? 1 : 0); });
    if (l.length) groups.push({ kind: k, list: l });
  });
  return groups;
}
function firstInstalled(it) {
  var g = waysFor(it), i, j;
  for (i = 0; i < g.length; i++) for (j = 0; j < g[i].list.length; j++) if (g[i].list[j].installed) return g[i].list[j].name;
  return 'Stremio';
}
/* installed apps for the hero: best first, max 2 + Stremio last (3 pills + the + button fit the 980px hero) */
function heroApps(it) {
  var out = [], seen = {};
  waysFor(it).forEach(function (g) { g.list.forEach(function (p) { if (!seen[p.name] && p.installed && p.name !== 'Stremio') { seen[p.name] = 1; out.push(p.name); } }); });
  out = out.slice(0, 2); out.push('Stremio');
  return out;
}
/* provider badge: [label, color] (reference .pv squares) */
var PV = { 'Netflix': ['N', '#e50914'], 'Prime Video': ['PV', '#00a8e1'], 'Apple TV': ['tv', '#333'], 'YouTube': ['\u25B6', '#ff0033'], 'JioHotstar': ['JH', '#1f2a6b'], 'Disney+': ['D+', '#113ccf'], 'SonyLIV': ['SL', '#444'], 'Google Play': ['GP', '#01875f'], 'Max': ['M', '#002be7'], 'Hulu': ['H', '#1ce783'], 'Paramount+': ['P+', '#0064ff'], 'Stremio': ['S', ''] };
function pvHtml(name, colored) {
  var p = PV[name] || [name.charAt(0), '#444'];
  return '<span class="pv' + (name === 'Stremio' ? ' st' : '') + '"' + (colored && p[1] ? ' style="background:' + p[1] + '"' : '') + '>' + p[0] + '</span>';
}

/* MARK: - State */
var S = { zone: 'rows', row: 0, cols: [0, 0, 0, 0, 0, 0], top: 0, act: 0, dr: 0, dc: 0, night: false, lowram: false, det: null, hero: null, heroKind: '', picSlot: 1 };
var rows = [], topEls = [], drawerEls = [[], []], actEls = [], actFns = [];

/* MARK: - Top bar: Search pill + clock (reference header) */
function buildTop() {
  var sp = $('searchBtn');
  sp.onmouseenter = function () { setFocus('top', 0); };
  sp.onclick = function () { setFocus('top', 0); openSearch(); };
  topEls.push(sp);
  tick(); setInterval(tick, 15000);
}
function tick() {
  var d = new Date(), z = function (n) { return (n < 10 ? '0' : '') + n; };
  $('time').textContent = z(d.getHours()) + ':' + z(d.getMinutes());
  var D = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'], M = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  $('date').textContent = D[d.getDay()] + ', ' + M[d.getMonth()] + ' ' + d.getDate();
}
/* Wi-Fi: 4 bars (3 lit); offline = faint bars + slash and "No internet" */
var WIFI = { name: 'Home-5G', bars: 3, off: false };
function wifiIcon(parent) { var w = E('div', 'wifi', parent); for (var i = 0; i < 4; i++) E('i', 'wb', w); E('b', 'wslash', w); paintWifi(w); return w; }
function paintWifi(w) {
  var bars = w.querySelectorAll('.wb'), i;
  for (i = 0; i < 4; i++) bars[i].className = 'wb' + (!WIFI.off && i < WIFI.bars ? ' on' : '');
  w.querySelector('.wslash').style.display = WIFI.off ? 'block' : 'none';
}
function setWifi(off) {
  WIFI.off = off;
  var all = stage.querySelectorAll('.wifi'), i;
  for (i = 0; i < all.length; i++) paintWifi(all[i]);
  rows.forEach(function (d) { if (d.wifiNm) d.wifiNm.textContent = off ? 'No internet' : WIFI.name; });
}
function shortAct(i) {
  if (i === 0) { openSearch(); return; }
  toast(['', 'HDMI Inputs (mock)', WIFI.off ? 'Opening Wi-Fi settings (no internet)' : 'Opening Wi-Fi settings', 'Settings (mock)'][i]);
}

/* MARK: - Continue in Stremio (last 2 in-progress) and Watchlist (8, hold OK removes) */
function findItem(id) {
  var all = MOVIES.concat(SHOWS, EXTRA), i;
  for (i = 0; i < all.length; i++) if (all[i].id === id) return all[i];
  return null;
}
function contItems() { return NOCONT ? [] : CONTINUE.slice(0, 2).map(function (c) { return { item: SHOWS[c.index], cont: c }; }); }
var WATCHLIST = null;
function getWatch() {
  if (!WATCHLIST) WATCHLIST = NOWATCH ? [] : [MOVIES[1], SHOWS[4], MOVIES[3], SHOWS[8], MOVIES[9], SHOWS[11], MOVIES[13], SHOWS[5]];
  return WATCHLIST;
}
function refreshWatch() {
  var d = rows[1];
  d.track.innerHTML = ''; d.els = [];
  d.items = getWatch().map(function (m) { return { item: m }; });
  fillCards(d, 1);
  d.el.style.display = d.items.length ? '' : 'none';
  S.cols[1] = d.items.length ? Math.min(S.cols[1], d.items.length - 1) : 0;
  updateWindow();
}
function addWatch(item) {
  var w = getWatch();
  if (w.indexOf(item) >= 0) { toast('Already in Watchlist'); return; }
  w.push(item);
  toast('Added \u201C' + item.name + '\u201D to Watchlist (mock)');
  refreshWatch();
  if (S.zone === 'rows') setFocus('rows', S.row);
}
function removeWatch(x) {
  var i = getWatch().indexOf(x.item);
  if (i < 0) return;
  getWatch().splice(i, 1);
  toast('Removed \u201C' + x.item.name + '\u201D from Watchlist (mock)');
  refreshWatch();
  setFocus('rows', getWatch().length ? 1 : skipHidden(1, 1));
}

/* MARK: - Rows (reference .row-head + .track + .card) */
function fillCards(d, r) {
  d.items.forEach(function (x, i) {
    var c = E('div', 'card f', d.track);
    var th = E('div', 'thumb img', c);
    holder(th, x.item.bg.replace('/medium/', '/small/'), x.item.name);
    var cap = E('div', 'cap', c, x.item.name);
    if (x.cont) {
      E('span', 'tag', th, 'S' + x.cont.season + 'E' + x.cont.ep);
      E('b', null, E('div', 'prog', th), null, 'width:' + x.cont.pct + '%');
      E('small', null, cap, 'S' + x.cont.season + ' E' + x.cont.ep + ' \u00B7 ' + x.cont.minsLeft + 'm left');
    } else {
      if (+x.item.year === THISYEAR) E('span', 'tag new', th, 'NEW');
      E('small', null, cap, x.item.year + ' \u00B7 ' + (x.item.genres[0] || '') + ' \u00B7 \u2605 ' + x.item.rating.toFixed(1));
    }
    c.onclick = function () { setFocus('rows', r, i); activate(); };
    d.els.push(c);
  });
}
function rowHead(row, title) {
  var h = E('div', 'row-head', row);
  E('h2', null, h, title);
  return E('span', null, h, '');
}
function buildRows() {
  var host = $('rows');
  var defs = [
    { title: 'Continue in Stremio', kind: 'cont', items: contItems() },
    { title: 'Watchlist', kind: 'watch', items: getWatch().map(function (m) { return { item: m }; }) },
    { title: 'Movies', kind: 'movie', items: MOVIES.slice(0, 15).map(function (m) { return { item: m }; }) },
    { title: 'Shows', kind: 'show', items: SHOWS.slice(0, 15).map(function (m) { return { item: m }; }) },
    { title: 'Apps', kind: 'apps', items: APPS.map(function (a) { return { app: a }; }) },
    { title: 'Shortcuts', kind: 'short', items: [{ icon: 'search', name: 'Search' }, { icon: 'hdmi', name: 'Inputs' }, { icon: 'wifi', name: 'Wi-Fi' }, { icon: 'settings', name: 'Settings' }] }
  ];
  defs.forEach(function (d, r) {
    var row = E('div', 'row', host);
    d.count = rowHead(row, d.title);
    d.el = row;
    d.track = E('div', 'track', row);
    d.els = [];
    if (d.kind === 'apps') {
      d.items.forEach(function (x, i) {
        var c = E('div', 'card app f', d.track);
        var th = E('div', 'thumb', c, null, 'background:' + x.app.bg);
        E('div', 'an', th, x.app.name);
        E('div', 'cap', c, x.app.name).appendChild(E('small', null, null, 'Installed'));
        c.onclick = function () { setFocus('rows', r, i); activate(); };
        d.els.push(c);
      });
    } else if (d.kind === 'short') {
      d.items.forEach(function (x, i) {
        var c = E('div', 'card sc f', d.track), th = E('div', 'thumb', c);
        if (x.icon === 'search') th.innerHTML = SVG_SEARCH; else if (x.icon === 'wifi') wifiIcon(th); else sym(th, x.icon);
        var nm = E('span', 'clip1', th, x.icon === 'wifi' ? WIFI.name : x.name);
        if (x.icon === 'wifi') d.wifiNm = nm;
        c.onclick = function () { setFocus('rows', r, i); activate(); };
        d.els.push(c);
      });
    } else fillCards(d, r);
    if (!d.items.length) row.style.display = 'none';
    rows.push(d);
  });
  rows.forEach(function (d, r) {
    d.els.forEach(function (el, i) { el.addEventListener('mouseenter', function () { if (S.zone === 'rows' && (S.row !== r || S.cols[r] !== i)) setFocus('rows', r, i); }); });
  });
}

/* MARK: - Hero (reference .hero: eyebrow, h1, chips, meta, actions); backdrop crossfades between two .art slots */
function eyebrowFor(it, kind) {
  if (kind === 'cont') return 'Continue in Stremio';
  if (kind === 'watch') return 'In your Watchlist';
  if (it.rating >= 8) return 'Critics pick';
  if (+it.year === THISYEAR) return it.seasons ? 'New this year' : 'New release';
  return it.seasons ? 'Popular show' : 'Popular movie';
}
function setHero(it, kind, cont) {
  if (S.hero === it && S.heroKind === kind) return;
  S.hero = it; S.heroKind = kind;
  $('eyebrow').textContent = eyebrowFor(it, kind);
  var t = $('title'); t.textContent = it.name;
  t.className = it.name.length > 26 ? 'xlong' : it.name.length > 16 ? 'long' : '';
  if (t.className !== 'xlong' && t.scrollWidth > 900) t.className = t.className ? 'xlong' : 'long';   // one size down before the ellipsis
  var ch = '<span class="chip imdb"><small>IMDb</small>' + it.rating.toFixed(1) + '</span>';
  it.genres.forEach(function (g) { ch += '<span class="chip">' + g + '</span>'; });
  $('chips').innerHTML = ch;
  var m = [it.year, it.seasons ? it.seasons + (it.seasons > 1 ? ' seasons' : ' season') + ' \u00B7 ' + fmtMin(it.minutes) : fmtMin(it.minutes)];
  if (cont) m.push('S' + cont.season + ' E' + cont.ep + ' \u00B7 ' + cont.minsLeft + 'm left');
  else if (it.cast && it.cast.length) m.push(it.cast.slice(0, 2).join(', '));
  $('meta').innerHTML = m.map(function (s) { return '<span>' + s + '</span>'; }).join('<i></i>');
  var A = $('actions'); A.innerHTML = ''; actEls = []; actFns = [];
  var apps = cont ? ['Stremio'] : heroApps(it);
  apps.forEach(function (n, k) {
    var b = E('div', 'btn f' + (k === 0 ? ' primary' : ''), A);
    b.innerHTML = pvHtml(n, k > 0) + (k === 0 ? (cont ? 'Resume on ' : 'Play on ') : '') + n;
    actEls.push(b);
    actFns.push(function () { toast('Opens ' + n + (cont ? ' at S' + cont.season + ' E' + cont.ep : '') + ' (mock)'); });
  });
  // Already saved: a check instead of the + (pressing it still just says so).
  var saved = getWatch().indexOf(it) >= 0;
  var pl = E('div', 'btn round f', A); pl.title = saved ? 'In your Watchlist' : 'Add to Watchlist'; pl.innerHTML = saved ? SVG_CHECK : SVG_PLUS;
  actEls.push(pl);
  actFns.push(function () { addWatch(it); });
  actEls.forEach(function (b, i) {
    b.onmouseenter = function () { setFocus('act', i); };
    b.onclick = function () { setFocus('act', i); actFns[i](); };
  });
  setHeroPic(it);
}
function setHeroPic(it) {
  var n = 1 - S.picSlot, old = S.picSlot, hs = $('hs' + n);
  S.picSlot = n;
  hs.innerHTML = ''; pic(hs, it.bg, it.name);
  hs.className = 'art on'; $('hs' + old).className = 'art';
  setTimeout(function () { if (S.picSlot !== old) $('hs' + old).innerHTML = ''; }, 750);
}

/* MARK: - Focus (zones: top, act, rows, drawer, details, search) */
function clearFocus() {
  var l = $('home').querySelectorAll('.focus, .sel'), i;
  for (i = 0; i < l.length; i++) { l[i].classList.remove('focus'); l[i].classList.remove('sel'); }
  rows.forEach(function (d) { d.el.classList.remove('on'); });
}
function setFocus(zone, a, b) {
  clearFocus();
  S.zone = zone;
  if (zone === 'top') { S.top = a; topEls[a].classList.add('focus'); }
  if (zone === 'act') { S.act = Math.max(0, Math.min(actEls.length - 1, a)); actEls[S.act].classList.add('focus'); }
  if (zone === 'rows') {
    S.row = a; if (b != null) S.cols[a] = b;
    var d = rows[a];
    S.cols[a] = Math.max(0, Math.min(S.cols[a], d.items.length - 1));
    var c = S.cols[a];
    d.els[c].classList.add('focus');
    if (d.kind !== 'apps' && d.kind !== 'short') {
      d.track.style.transform = 'translateX(' + stripTx(d, c) + 'px)';
      setHero(d.items[c].item, d.kind, d.items[c].cont);
    }
  }
  var cur = rows[S.row];
  if (zone !== 'rows' && cur && cur.els[S.cols[S.row]]) cur.els[S.cols[S.row]].classList.add('sel');
  if (cur) cur.el.classList.add('on');
  rows.forEach(function (d, i) {
    d.el.classList.toggle('above', i < S.row);
    d.count.textContent = d.items.length ? (S.cols[i] + 1) + ' / ' + d.items.length : '';
  });
  updateWindow();
  if (cur) $('rows').style.transform = 'translateY(' + (-cur.el.offsetTop) + 'px)';
}
function firstRow() { return skipHidden(0, 1); }
function skipHidden(r, dir) {
  while (r >= 0 && r < rows.length && (rows[r].el.style.display === 'none' || !rows[r].items.length)) r += dir;
  return r < 0 || r >= rows.length ? -1 : r;
}

/* MARK: - Drawer (Down from Shortcuts) */
function buildDrawer() {
  var dr = $('drawer');
  E('div', null, dr).id = 'drawerPanel';
  var inputs = [['hdmi', 'HDMI 1', 'Game console', 1], ['hdmi', 'HDMI 2', 'Set-top box', 1], ['hdmi', 'HDMI 3', 'No signal', 0], ['hdmi', 'HDMI 4', 'PC', 1]];
  var shorts = [['wifi', 'Wi-Fi', ''], ['home', 'Home Settings', ''], ['tv_settings', 'TV Settings', ''], ['apps', 'All Apps', '']];
  E('div', 'dlabel', dr, 'Inputs', 'top:470px');
  E('div', 'dlabel', dr, 'Shortcuts', 'top:730px');
  function mk(def, r, i, y, off) {
    var t = E('div', 'dtile' + (off ? ' off' : ''), dr, null, 'left:' + (96 + i * 328) + 'px;top:' + y + 'px');
    if (def[0] === 'wifi') wifiIcon(t); else sym(t, def[0]);
    E('div', 'nm', t, def[1]);
    if (def[2]) E('div', 'st', t, def[2]);
    t.onclick = function () { S.dr = r; S.dc = i; setDrawerFocus(); toast(off ? def[1] + ' has no signal' : def[1] + ' (mock)'); };
    drawerEls[r].push(t);
  }
  inputs.forEach(function (d, i) { mk(d, 0, i, 530, !d[3]); });
  shorts.forEach(function (d, i) { mk(d, 1, i, 790, false); });
}
function setDrawerFocus() {
  drawerEls.forEach(function (r) { r.forEach(function (e) { e.classList.remove('focus'); }); });
  drawerEls[S.dr][S.dc].classList.add('focus');
}
function openDrawer() { S.zone = 'drawer'; S.dr = 0; S.dc = 0; stage.classList.add('drawer-open'); clearFocus(); setDrawerFocus(); }
function closeDrawer() { stage.classList.remove('drawer-open'); setFocus('rows', rows.length - 1); }

/* MARK: - Details sheet: trailer -> YouTube, ways to watch (installed, not installed, Stremio last) */
function openDetails(r, c, direct) {
  var x = direct ? { item: direct } : rows[r].items[c], it = x.item;
  S.det = { back: direct ? ['search'] : [r, c], idx: 1, els: [], acts: [] };
  var sh = $('sheet'); sh.innerHTML = '';
  var P = E('div', null, sh); P.id = 'sheetPanel';
  var bg = E('div', null, P); bg.id = 'sBg'; pic(bg, it.bg, it.name);
  E('div', 'scrim', P);
  var body = E('div', 's-body', P);
  var po = E('div', null, body); po.id = 'sPoster'; pic(po, it.poster, it.name);
  var cp = E('div', 's-copy', body);
  var eb = E('div', 'eyebrow', cp); E('span', 'dot', eb); E('span', null, eb, it.seasons ? 'Show' : 'Movie');
  E('h1', it.name.length > 22 ? 'xlong' : '', cp, it.name);
  E('div', 'meta', cp).innerHTML = metaLine(it).split(' \u00B7 ').map(function (s) { return '<span>' + s + '</span>'; }).join('<i></i>');
  E('div', null, cp, it.overview).id = 'sOv';
  E('div', null, cp, 'Cast: ' + it.cast.join(', ')).id = 'sCast';
  var app = x.cont ? 'Stremio' : firstInstalled(it);
  var yt = it.trailer || null, ac = E('div', 'actions', cp);
  var b1 = E('div', 'btn', ac); b1.innerHTML = pvHtml('YouTube', true) + (yt ? 'Play trailer' : 'Find trailer');
  var b2 = E('div', 'btn primary', ac); b2.innerHTML = pvHtml(app, false) + (x.cont ? 'Resume S' + x.cont.season + ' E' + x.cont.ep + ' in Stremio' : 'Watch in ' + app);
  E('div', null, cp, yt ? 'Trailer: youtube.com/watch?v=' + yt : 'No trailer id in Cinemeta. Falls back to a YouTube search.').id = 'sNote';
  var W = E('div', null, P); W.id = 'sWays';
  E('div', 'hd', W, 'Ways to watch');
  var det = S.det;
  det.els = [b1, b2]; det.acts = [
    function () { toast(yt ? 'Opening trailer on YouTube (youtube.com/watch?v=' + yt + ')' : 'Searching YouTube for \u2018' + it.name + ' trailer\u2019'); },
    function () { toast('Opens ' + app + (x.cont ? ' at S' + x.cont.season + ' E' + x.cont.ep : '') + ' (mock)'); }
  ];
  var kindTxt = { stream: 'Stream', rent: 'Rent', buy: 'Buy' };
  function way(p, stremio, kind) {
    var w = E('div', 'way' + (p.installed ? ' inst' : ' dim'), W);
    w.innerHTML = pvHtml(p.name, true);
    var nm = E('div', 'wn', w);
    E('b', null, nm, p.name);
    E('small', null, nm, (stremio ? 'via Stremio' : (kindTxt[kind] + (p.installed ? '' : ' \u00B7 Not installed'))) + (p.price ? ' \u00B7 ' + p.price : ''));
    det.els.push(w);
    det.acts.push(function () { toast(p.installed ? 'Opens ' + p.name + (stremio ? ' (Stremio stream)' : '') + ' (mock)' : p.name + ' is not installed on this TV'); });
  }
  var all = [];
  waysFor(it).forEach(function (g) { g.list.forEach(function (p) { if (p.name !== 'Stremio') all.push({ p: p, kind: g.kind }); }); });
  [true, false].forEach(function (inst) {
    var l = all.filter(function (y) { return !!y.p.installed === inst; });
    if (!l.length) return;
    E('div', 'gh', W, inst ? 'Installed' : 'Not installed');
    l.forEach(function (y) { way(y.p, false, y.kind); });
  });
  E('div', 'gh', W, 'Also');
  way({ name: 'Stremio', installed: true }, true);
  E('div', null, W, 'Where-to-watch data: JustWatch via TMDB').id = 'sFoot';
  det.els.forEach(function (el, i) {
    el.onclick = function () { detFocus(i); detAct(); };
    el.onmouseenter = function () { detFocus(i); };
  });
  stage.classList.add('sheet-open');
  S.zone = 'details';
  detFocus(1);
}
function detFocus(i) {
  var d = S.det; d.idx = i;
  d.els.forEach(function (e, k) { e.classList.toggle('focus', k === i); });
}
function detAct() { S.det.acts[S.det.idx](); }
function closeDetails() {
  var b = S.det.back; S.det = null;
  stage.classList.remove('sheet-open');
  if (b[0] === 'search') { S.zone = 'search'; applyFocus(); return; }
  setFocus('rows', b[0], b[1]);
}

/* MARK: - Input */
function activate() {
  if (S.zone === 'rows') {
    var d = rows[S.row], c = S.cols[S.row];
    if (d.kind === 'apps') toast('Opens ' + d.items[c].app.name + ' (mock)');
    else if (d.kind === 'short') shortAct(c);
    else if (d.items[c].cont) toast('Resuming S' + d.items[c].cont.season + ' E' + d.items[c].cont.ep + ' in Stremio (mock)');
    else openDetails(S.row, c);
  } else if (S.zone === 'act') actFns[S.act]();
  else if (S.zone === 'search') searchAct();
  else if (S.zone === 'top') openSearch();
  else if (S.zone === 'drawer') {
    var t = drawerEls[S.dr][S.dc], nm = t.querySelector('.nm').textContent;
    toast(t.className.indexOf('off') >= 0 ? nm + ' has no signal' : nm + ' (mock)');
  } else if (S.zone === 'details') detAct();
}
function move(dx, dy) {
  var z = S.zone, r;
  if (z === 'top') { if (dy > 0) setFocus('act', 0); }
  else if (z === 'act') {
    if (dx) setFocus('act', S.act + dx);
    else if (dy < 0) setFocus('top', 0);
    else if (dy > 0) setFocus('rows', S.row);
  } else if (z === 'rows') {
    var d = rows[S.row];
    if (dx) setFocus('rows', S.row, Math.max(0, Math.min(d.items.length - 1, S.cols[S.row] + dx)));
    else if (dy < 0) { r = skipHidden(S.row - 1, -1); if (r < 0) setFocus('act', 0); else setFocus('rows', r); }
    else if (dy > 0) { r = skipHidden(S.row + 1, 1); if (r < 0) openDrawer(); else setFocus('rows', r); }
  } else if (z === 'drawer') {
    if (dx) S.dc = Math.max(0, Math.min(drawerEls[S.dr].length - 1, S.dc + dx));
    else if (dy > 0 && S.dr === 0) S.dr = 1;
    else if (dy < 0) { if (S.dr === 1) S.dr = 0; else { closeDrawer(); return; } }
    setDrawerFocus();
  } else if (z === 'search') searchMove(dx, dy);
  else if (z === 'details') {
    var i = S.det.idx, n = S.det.els.length;
    if (i < 2) { if (dx < 0 && i === 1) detFocus(0); else if (dx > 0 && i === 0) detFocus(1); else if (dx > 0 && i === 1) detFocus(2); }
    else { if (dx < 0) detFocus(1); else if (dy) detFocus(Math.max(2, Math.min(n - 1, i + dy))); }
  }
}
function back() {
  if (S.zone === 'search') { if (MIC) cancelMic(); else closeSearch(); }
  else if (S.zone === 'details') closeDetails();
  else if (S.zone === 'drawer') closeDrawer();
  else if (S.zone === 'top' || S.zone === 'act') setFocus('rows', S.row);
  else if (S.row !== firstRow()) setFocus('rows', firstRow(), 0);
  else toast('Back: already on Home');
}
function setNight(on) { S.night = on; stage.classList.toggle('night', on); document.body.classList.toggle('nightbody', on); if (OV) $('ov').className = on ? 'night' : ''; }
function setLow(on) { S.lowram = on; stage.classList.toggle('lowram', on); }
/* Enter on a Watchlist card: hold 500 ms removes it (toast); a short press opens details on key-up. */
var holdT = 0, holdDone = false, holdDown = false;
function startHold() {
  holdDone = false; holdDown = true; clearTimeout(holdT);
  holdT = setTimeout(function () { holdDone = true; removeWatch(rows[1].items[S.cols[1]]); }, 500);
}
function endHold() {
  if (!holdDown) return;
  holdDown = false; clearTimeout(holdT);
  if (!holdDone) activate();
}
function onWatch() { return S.zone === 'rows' && rows[S.row] && rows[S.row].kind === 'watch'; }
function onKey(e) {
  if (e.__done) return; e.__done = true;
  var k = e.key, used = true;
  if (S.zone === 'search' && !OV) { searchKey(e, k); return; }
  if (OV) {
    if (k === 'o' || k === 'O' || k === 'Escape') leaveOverview();
    else if (k === 'n' || k === 'N') setNight(!S.night);
    else used = false;
    if (used) e.preventDefault();
    return;
  }
  if (k === 'ArrowLeft') move(-1, 0);
  else if (k === 'ArrowRight') move(1, 0);
  else if (k === 'ArrowUp') move(0, -1);
  else if (k === 'ArrowDown') move(0, 1);
  else if (k === 'Enter') { if (onWatch()) { if (!e.repeat && !holdDown) startHold(); } else if (!e.repeat) activate(); }
  else if (k === 'Backspace' || k === 'Escape') back();
  else if (k === 'n' || k === 'N') { setNight(!S.night); toast(S.night ? 'Night look' : 'Day look'); }
  else if (k === 'r' || k === 'R') { setLow(!S.lowram); toast(S.lowram ? 'Low-RAM look: no shadows, blur or filters' : 'Default look'); }
  else if (k === 'd' || k === 'D') toggleDebug();
  else if (k === 'o' || k === 'O') enterOverview();
  else if ((k === 's' || k === 'S' || k === '/') && S.zone !== 'details' && S.zone !== 'drawer') openSearch();
  else if ((k === 'm' || k === 'M') && S.zone !== 'details' && S.zone !== 'drawer') { openSearch(); startMic(); }
  else if (k === 'w' || k === 'W') { setWifi(!WIFI.off); toast(WIFI.off ? 'Wi-Fi: no internet' : 'Wi-Fi: connected to ' + WIFI.name); }
  else if (k === 'h' || k === 'H') $('hint').classList.toggle('off');
  else used = false;
  if (used) e.preventDefault();
}
window.addEventListener('keydown', onKey, true);
document.addEventListener('keydown', onKey, false);
window.addEventListener('keyup', function (e) { if (e.key === 'Enter') endHold(); }, true);
/* mouse hold on a Watchlist card does the same as holding OK */
window.addEventListener('mousedown', function (e) {
  var c = e.target.closest && e.target.closest('.card');
  if (c && rows[1] && rows[1].els.indexOf(c) >= 0) { setFocus('rows', 1, rows[1].els.indexOf(c)); startHold(); e.preventDefault(); }
}, true);
window.addEventListener('mouseup', function () { if (holdDown) { var was = holdDone; holdDown = false; clearTimeout(holdT); if (!was) activate(); swallowClick = true; } }, true);
var swallowClick = false;
window.addEventListener('click', function (e) { if (swallowClick) { swallowClick = false; e.stopPropagation(); e.preventDefault(); } }, true);

var lastWheel = 0;
window.addEventListener('wheel', function (e) {
  if (OV) return;
  e.preventDefault();
  var now = Date.now();
  if (now - lastWheel < 220) return;
  var ax = Math.abs(e.deltaX), ay = Math.abs(e.deltaY);
  if (ax < 4 && ay < 4) return;
  lastWheel = now;
  if (e.shiftKey || ax > ay) { var d = ax > ay ? e.deltaX : e.deltaY; move(d > 0 ? 1 : -1, 0); }
  else move(0, e.deltaY > 0 ? 1 : -1);
}, { passive: false });
window.addEventListener('contextmenu', function (e) { e.preventDefault(); if (OV) leaveOverview(); else back(); });
function grab() { try { window.focus(); document.body.focus(); } catch (x) {} }
window.addEventListener('click', grab);
window.addEventListener('load', grab);

/* MARK: - Debug overlay: loaded images, estimated decoded memory, frame time */
var dbgOn = false, lastFrame = 0, frameMs = 0;
function toggleDebug() { dbgOn = !dbgOn; $('dbg').style.display = dbgOn ? 'block' : 'none'; if (dbgOn) dbgTick(); }
function dbgStats() {
  var l = stage.querySelectorAll('img'), n = 0, bytes = 0, i, im;
  for (i = 0; i < l.length; i++) { im = l[i]; if (im.className === 'sym' || !im.complete || !im.naturalWidth) continue; n++; bytes += im.offsetWidth * im.offsetHeight * 4; }
  return { n: n, mb: bytes / 1048576 };
}
function dbgTick() {
  if (!dbgOn) return;
  var st = dbgStats();
  $('dbg').innerHTML = 'Images loaded: <b>' + st.n + '</b><br>Decoded memory (estimate): <b>' + st.mb.toFixed(1) + ' MB</b><br>Last frame: <b>' + frameMs.toFixed(1) + ' ms</b><br><small>target \u2264 10 full images, \u2264 16 MB</small>';
  window.__dbg = st;
  setTimeout(dbgTick, 300);
}
(function loop(t) { frameMs = t - lastFrame; lastFrame = t; requestAnimationFrame(loop); })(0);

/* MARK: - Overview (O): the whole home as one tall page, every part labelled */
var OV = false;
function sec(host, name, h, build) {
  E('div', 'ovh', host, 'Component: ' + name);
  var b = E('div', 'ovb', host, null, h ? 'height:' + h + 'px' : '');
  build(b);
  return b;
}
function loadClone(el) {
  var l = el.querySelectorAll('.img[data-src]'), i, im;
  for (i = 0; i < l.length; i++) if (!l[i].querySelector('img')) { im = document.createElement('img'); im.src = l[i].getAttribute('data-src'); l[i].insertBefore(im, l[i].firstChild.nextSibling); }
}
function stripFocus(el) {
  var f = el.querySelectorAll('.focus, .sel'), i;
  for (i = 0; i < f.length; i++) { f[i].classList.remove('focus'); f[i].classList.remove('sel'); }
}
function buildOverview() {
  var box = $('ov'); box.innerHTML = '';
  var wrap = E('div', 'ovwrap', box);
  sec(wrap, 'Home screen as the TV shows it (header, hero following focus, focused row)', 1080, function (b) {
    var c = $('home').cloneNode(true); c.removeAttribute('id'); c.style.cssText = 'position:absolute;left:0;top:0;width:1920px;height:1080px'; b.appendChild(c);
  });
  rows.forEach(function (d) {
    if (d.el.style.display === 'none') return;
    sec(wrap, d.el.querySelector('h2').textContent + ' (' + d.items.length + ', shown wrapped)', 0, function (b) {
      var c = d.el.cloneNode(true); stripFocus(c); loadClone(c); c.className = 'row'; b.appendChild(c);
    });
  });
  sec(wrap, 'Drawer (Inputs + Shortcuts; Down from the Shortcuts row)', 650, function (b) {
    var c = $('drawer').cloneNode(true); c.removeAttribute('id'); stripFocus(c); c.style.cssText = 'position:absolute;left:0;top:-430px;width:1920px;height:1080px'; b.appendChild(c);
  });
  sec(wrap, 'Details sheet (Enter on any title card)', 1080, function (b) {
    var sz = S.zone, sd = S.det;
    openDetails(2, 2);
    var p = $('sheetPanel').cloneNode(true); stripFocus(p); b.appendChild(p);
    S.det = sd; S.zone = sz; stage.classList.remove('sheet-open'); $('sheet').innerHTML = '';
  });
  sec(wrap, 'Search (query field + mic, TV keyboard, results). Example query: spider', 1080, function (b) { b.appendChild(searchSnapshot('spider')); });
}
function fitOverview() {
  if (!OV) return;
  var s = window.innerWidth / 1920, wrap = document.querySelector('.ovwrap');
  wrap.style.transform = 'scale(' + s + ')';
  $('ov').style.height = Math.ceil(wrap.offsetHeight * s) + 'px';
}
function enterOverview() {
  OV = true;
  document.documentElement.classList.add('ovmode'); document.body.classList.add('ovmode');
  $('ov').style.display = 'block';
  $('ov').className = S.night ? 'night' : '';
  buildOverview();
  stage.style.display = 'none';
  fitOverview(); window.scrollTo(0, 0);
}
function leaveOverview() {
  OV = false;
  document.documentElement.classList.remove('ovmode'); document.body.classList.remove('ovmode');
  $('ov').style.display = 'none'; $('ov').innerHTML = '';
  stage.style.display = 'block'; fit();
}

var toastTimer = 0;
function toast(s) {
  var t = $('toast'); t.textContent = s; t.className = 'on';
  clearTimeout(toastTimer); toastTimer = setTimeout(function () { t.className = ''; }, 2200);
}
/* 1920x1080 canvas: left/top 0, origin 0 0, translate to centre + scale to fit */
function fit() {
  var s = Math.min(window.innerWidth / 1920, window.innerHeight / 1080);
  var x = (window.innerWidth - 1920 * s) / 2, y = (window.innerHeight - 1080 * s) / 2;
  stage.style.transform = 'translate(' + x + 'px,' + y + 'px) scale(' + s + ')';
}
window.addEventListener('resize', function () { fit(); fitOverview(); });

/* MARK: - Start */
buildTop(); buildRows(); buildDrawer(); fit();
(function flags() {
  var f = FLAGS;
  if (f.night) setNight(true);
  if (f.lowram) setLow(true);
  if (f.offline) setWifi(true);
  if (f.debug) toggleDebug();
  var kinds = {}; rows.forEach(function (d, i) { kinds[d.kind] = i; });
  function at(v) { var a = v.split(':'), r = kinds[a[0]]; if (r == null || !rows[r].items.length) r = firstRow(); return [r, +a[1] || 0]; }
  setFocus('rows', firstRow(), 0);
  if (f.focus) { var a = at(f.focus); setFocus('rows', a[0], a[1]); }
  if (f.details) { var b = at(f.details); setFocus('rows', b[0], b[1]); openDetails(b[0], S.cols[b[0]]); }
  if (f.drawer) { setFocus('rows', rows.length - 1, 0); openDrawer(); }
  if (f.overview) window.addEventListener('load', enterOverview);
  grab();
})();
