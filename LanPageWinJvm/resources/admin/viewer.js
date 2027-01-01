/* LanPage 3.0.0 · 目录内联查看器：图片图集 / 音频播放器(歌单,进度,标签,封面) / 视频边下边播 / PDF / 文本 / 压缩包 / 哈希 */
(function () {
  'use strict';
  var pathParts = location.pathname.split('/').filter(Boolean);
  var SLUG = pathParts.length ? decodeURIComponent(pathParts[0]) : '';
  var BASE = '/' + encodeURIComponent(SLUG);
  var API = window.__LP_VIEWER_API__ || (BASE + '/_lanpage/');
  function dlUrl(item) {
    if (typeof window.__LP_DOWNLOAD_HREF__ === 'function') return window.__LP_DOWNLOAD_HREF__(item);
    return item.url + (item.url.indexOf('?') >= 0 ? '&' : '?') + 'download=1';
  }
  var ALLOW_DOWNLOAD = !!window.__LP_ALLOW_DOWNLOAD__;
  var mask = null, box = null, bodyEl = null, titleEl = null, subEl = null, chipEl = null, headBtns = null;
  var audioState = { list: [], index: 0, el: null, dragging: false, metaReq: 0, volume: 1 };
  var imageState = { scale: 1 };
  var menuEl = null;

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) { return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]; });
  }
  function fmtSize(n) {
    n = Number(n) || 0;
    if (n < 1024) return n + ' B';
    var u = ['KB', 'MB', 'GB', 'TB'], i = -1;
    do { n /= 1024; i++; } while (n >= 1024 && i < u.length - 1);
    return (n >= 100 ? n.toFixed(0) : n >= 10 ? n.toFixed(1) : n.toFixed(2)) + ' ' + u[i];
  }
  function fmtTime(sec) {
    if (!isFinite(sec) || sec < 0) sec = 0;
    sec = Math.floor(sec);
    var m = Math.floor(sec / 60), s = sec % 60;
    if (m >= 60) { var h = Math.floor(m / 60); m = m % 60; return h + ':' + (m < 10 ? '0' : '') + m + ':' + (s < 10 ? '0' : '') + s; }
    return m + ':' + (s < 10 ? '0' : '') + s;
  }
  function toast(msg) {
    var t = document.createElement('div'); t.className = 'lp-toast'; t.textContent = msg; document.body.appendChild(t);
    setTimeout(function () { try { t.remove(); } catch (e) {} }, 1900);
  }
  function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(function () { toast('已复制'); }, function () { fallbackCopy(text); });
    } else fallbackCopy(text);
  }
  function fallbackCopy(text) {
    try {
      var ta = document.createElement('textarea'); ta.value = text; ta.style.position = 'fixed'; ta.style.opacity = '0';
      document.body.appendChild(ta); ta.select(); document.execCommand('copy'); ta.remove(); toast('已复制');
    } catch (e) { toast('复制失败，请手动选择'); }
  }
  function baseName(p) { return String(p || '').split('/').pop(); }
  function stripExt(n) { return String(n || '').replace(/\.[^.]+$/, ''); }
  function kindOf(name) {
    var e = String(name || '').split('.').pop().toLowerCase();
    if (['zip', 'jar', 'apk', 'epub', 'docx', 'xlsx', 'pptx', 'war', 'aar'].indexOf(e) >= 0) return 'archive';
    if (['mp3', 'm4a', 'aac', 'wav', 'ogg', 'oga', 'flac', 'opus', 'weba', 'mid', 'midi', 'mka'].indexOf(e) >= 0) return 'audio';
    if (['mp4', 'webm', 'm4v', 'mov', 'mkv', 'ogv', 'mpg', 'mpeg', '3gp'].indexOf(e) >= 0) return 'video';
    if (['jpg', 'jpeg', 'jfif', 'png', 'gif', 'webp', 'bmp', 'svg', 'avif', 'ico'].indexOf(e) >= 0) return 'image';
    if (e === 'pdf') return 'pdf';
    if (['txt', 'log', 'json', 'xml', 'csv', 'tsv', 'md', 'markdown', 'html', 'htm', 'css', 'js', 'mjs', 'ts', 'jsx', 'tsx', 'kt', 'java', 'py', 'c', 'h', 'cpp', 'hpp', 'go', 'rs', 'sh', 'bat', 'ps1', 'yml', 'yaml', 'ini', 'conf', 'properties', 'srt', 'vtt', 'sql', 'toml', 'gradle', 'vue'].indexOf(e) >= 0) return 'text';
    return 'file';
  }
  function kindLabel(k) {
    return ({ image: '图片', audio: '音频', video: '视频', pdf: 'PDF', text: '文本', archive: '压缩包', file: '文件' })[k] || '文件';
  }
  function qs(obj) {
    var a = [];
    for (var k in obj) if (obj[k] != null) a.push(encodeURIComponent(k) + '=' + encodeURIComponent(obj[k]));
    return a.join('&');
  }
  function jsonFetch(url, opts) {
    return fetch(url, opts).then(function (r) { return r.text().then(function (t) { var d = null; try { d = JSON.parse(t); } catch (e) {} if (!r.ok || !d || d.ok === false) throw new Error((d && d.error) || ('请求失败 (' + r.status + ')')); return d; }); });
  }

  // ---------------------------------------------------------------- overlay shell
  function ensureMask() {
    if (mask) return;
    mask = document.createElement('div'); mask.className = 'lpv-mask'; mask.hidden = true;
    mask.innerHTML = '<div class="lpv-box"><div class="lpv-head"><div class="lpv-title"><div class="lpv-name"></div><div class="lpv-sub"></div></div><div class="lpv-headacts"></div></div><div class="lpv-body"></div><div class="lpv-foot"><span class="lpv-foot-l"></span><span class="lpv-foot-r"></span></div></div>';
    document.body.appendChild(mask);
    box = mask.querySelector('.lpv-box'); titleEl = mask.querySelector('.lpv-name'); subEl = mask.querySelector('.lpv-sub');
    chipEl = document.createElement('span'); chipEl.className = 'lpv-chip'; chipEl.hidden = true; subEl.parentNode.insertBefore(chipEl, subEl);
    headBtns = mask.querySelector('.lpv-headacts'); bodyEl = mask.querySelector('.lpv-body');
    mask.addEventListener('mousedown', function (e) { if (e.target === mask) closeViewer(); });
    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') { closeHash(); hideMenu(); if (mask && !mask.hidden) closeViewer(); }
    });
  }
  function setHead(item, label, sub) {
    chipEl.hidden = false; chipEl.textContent = label || '';
    titleEl.textContent = baseName(item.name || item.path);
    subEl.textContent = sub || '';
    headBtns.innerHTML = '';
    if (ALLOW_DOWNLOAD && item.url && item.downloadable !== false) {
      var dl = document.createElement('a'); dl.className = 'lpv-btn'; dl.textContent = '下载'; dl.href = dlUrl(item);
      dl.setAttribute('download', ''); headBtns.appendChild(dl);
    }
    var close = document.createElement('button'); close.className = 'lpv-btn icon'; close.type = 'button'; close.textContent = '✕'; close.title = '关闭 (Esc)'; close.onclick = closeViewer; headBtns.appendChild(close);
  }
  function closeViewer() {
    if (!mask) return;
    var a = audioState.el; if (a) { try { a.pause(); } catch (e) {} }
    mask.hidden = true; bodyEl.innerHTML = ''; audioState.el = null; document.body.style.overflow = '';
  }
  function openShell() { ensureMask(); mask.hidden = false; document.body.style.overflow = 'hidden'; }

  // ---------------------------------------------------------------- public open
  function openItem(item, list) {
    hideMenu();
    item = item || {};
    var kind = item.kind || kindOf(item.name || item.path);
    openShell();
    bodyEl.innerHTML = '';
    mask.querySelector('.lpv-foot-l').textContent = 'LanPage 在线预览 · 不下载也可直接查看';
    mask.querySelector('.lpv-foot-r').textContent = '';
    if (kind === 'image') openImage(item, list || []);
    else if (kind === 'audio') openAudio(item, list || []);
    else if (kind === 'video') openVideo(item, list || []);
    else if (kind === 'pdf') openPdf(item);
    else if (kind === 'text') openText(item);
    else if (kind === 'archive') openArchive(item);
    else openGeneric(item);
  }

  function addNav(kindList, idx) {
    if (kindList.length <= 1) return null;
    var prev = document.createElement('button'); prev.className = 'lpv-nav prev'; prev.type = 'button'; prev.innerHTML = '‹'; prev.title = '上一项';
    var next = document.createElement('button'); next.className = 'lpv-nav next'; next.type = 'button'; next.innerHTML = '›'; next.title = '下一项';
    prev.onclick = function () { openItem(kindList[(idx - 1 + kindList.length) % kindList.length], kindList); };
    next.onclick = function () { openItem(kindList[(idx + 1) % kindList.length], kindList); };
    bodyEl.appendChild(prev); bodyEl.appendChild(next);
    return { prev: prev, next: next };
  }

  // ---------------------------------------------------------------- image
  function openImage(item, list) {
    if (!list.length) list = [item];
    var idx = 0; for (var i = 0; i < list.length; i++) if (list[i].path === item.path) idx = i;
    imageState.scale = 1;
    setHead(item, '图片', (idx + 1) + ' / ' + list.length + (item.size ? ' · ' + fmtSize(item.size) : ''));
    var stage = document.createElement('div'); stage.className = 'lpv-stage';
    var img = document.createElement('img'); img.className = 'lpv-img'; img.src = item.url; img.alt = baseName(item.name || item.path);
    img.onclick = function () { imageState.scale = imageState.scale === 1 ? 2 : (imageState.scale === 2 ? 0.5 : 1); img.style.transform = 'scale(' + imageState.scale + ')'; };
    img.onerror = function () { stage.innerHTML = '<div style="color:#ffc9c2;padding:30px">图片加载失败</div>'; };
    stage.appendChild(img); bodyEl.appendChild(stage);
    addNav(list, idx);
    var count = document.createElement('span'); count.className = 'lpv-count'; count.textContent = (idx + 1) + ' / ' + list.length + ' · 点击图片可缩放'; bodyEl.appendChild(count);
    var zoom = document.createElement('div'); zoom.className = 'lpv-zoom';
    function z(d) { imageState.scale = Math.max(0.2, Math.min(5, imageState.scale + d)); img.style.transform = 'scale(' + imageState.scale + ')'; }
    zoom.innerHTML = '<button type="button" title="缩小">−</button><button type="button" title="放大">＋</button><button type="button" title="复位">1:1</button>';
    var zb = zoom.querySelectorAll('button'); zb[0].onclick = function () { z(-0.25); }; zb[1].onclick = function () { z(0.25); }; zb[2].onclick = function () { imageState.scale = 1; img.style.transform = 'scale(1)'; };
    bodyEl.appendChild(zoom);
  }

  // ---------------------------------------------------------------- video
  function openVideo(item, list) {
    if (!list.length) list = [item];
    var idx = 0; for (var i = 0; i < list.length; i++) if (list[i].path === item.path) idx = i;
    setHead(item, '视频', (idx + 1) + ' / ' + list.length + (item.size ? ' · ' + fmtSize(item.size) : '') + ' · 边下边播，可拖动进度');
    var stage = document.createElement('div'); stage.className = 'lpv-stage';
    var v = document.createElement('video'); v.controls = true; v.playsInline = true; v.preload = 'metadata'; v.src = item.url;
    v.onerror = function () { stage.innerHTML = '<div style="color:#ffc9c2;padding:30px;text-align:center">当前浏览器无法播放这个视频格式<br><a style="color:#9edcc8" href="' + esc(item.url) + '" download>下载后使用本地播放器打开</a></div>'; };
    stage.appendChild(v); bodyEl.appendChild(stage);
    addNav(list, idx);
    v.autoplay = true;
    try { var p = v.play(); if (p && p.catch) p.catch(function () {}); } catch (e) {}
  }

  // ---------------------------------------------------------------- pdf / text / generic
  function openPdf(item) {
    setHead(item, 'PDF', item.size ? fmtSize(item.size) : '');
    var stage = document.createElement('div'); stage.className = 'lpv-stage'; stage.style.padding = '0';
    var f = document.createElement('iframe'); f.src = item.url; f.title = baseName(item.name || item.path); stage.appendChild(f); bodyEl.appendChild(stage);
  }
  function openText(item) {
    setHead(item, '文本', item.size ? fmtSize(item.size) : '');
    var stage = document.createElement('div'); stage.className = 'lpv-stage';
    var pre = document.createElement('pre'); pre.className = 'lpv-text'; pre.textContent = '正在加载…'; stage.appendChild(pre); bodyEl.appendChild(stage);
    fetch(item.url).then(function (r) { if (!r.ok) throw new Error('HTTP ' + r.status); return r.text(); }).then(function (t) {
      var lines = t.split('\n'); pre.textContent = lines.slice(0, 4000).join('\n') + (lines.length > 4000 ? '\n\n…（仅显示前 4000 行）' : '');
    }).catch(function (e) { pre.textContent = '加载失败：' + e.message; });
  }
  function openGeneric(item) {
    setHead(item, kindLabel(item.kind), item.size ? fmtSize(item.size) : '');
    var stage = document.createElement('div'); stage.className = 'lpv-stage';
    stage.innerHTML = '<div style="text-align:center;color:#b7cbc4;max-width:360px;line-height:1.9"><div style="font-size:44px;margin-bottom:10px">📄</div><div style="font-weight:700;color:#eef5f2">此类型暂不支持在线预览</div><div style="font-size:12.5px;margin-top:4px">' + (ALLOW_DOWNLOAD ? '可以点击右上角「下载」保存到本地查看。' : '该站点已关闭文件下载。') + '</div></div>';
    bodyEl.appendChild(stage);
  }

  // ---------------------------------------------------------------- audio
  function openAudio(item, list) {
    if (!list.length) list = [item];
    // 只保留音频项
    list = list.filter(function (x) { return (x.kind || kindOf(x.name || x.path)) === 'audio'; });
    if (!list.length) list = [item];
    var idx = 0; for (var i = 0; i < list.length; i++) if (list[i].path === item.path) idx = i;
    if (idx < 0) { list = list.concat([item]); idx = list.length - 1; }
    audioState.list = list; audioState.index = idx;
    setHead(item, '音频播放器', '播放列表 ' + (idx + 1) + ' / ' + list.length);
    bodyEl.innerHTML = '<div class="lpv-stage" style="padding:8px"><div class="lpv-audio">' +
      '<div class="lpv-cover"><span>♪</span><img id="lpCover" alt="专辑封面" hidden></div>' +
      '<div class="lpv-audio-info"><div class="lpv-audio-title" id="lpTitle"></div><div class="lpv-audio-artist" id="lpArtist"></div><div class="lpv-audio-album" id="lpAlbum"></div></div>' +
      '<div class="lpv-player"><audio id="lpAudio" preload="metadata"></audio>' +
      '<div class="lpv-progress-row"><span id="lpCur">0:00</span><input id="lpSeek" type="range" min="0" max="1000" value="0" aria-label="播放进度"><span id="lpDur">0:00</span></div>' +
      '<div class="lpv-ctrls"><button type="button" id="lpPrev" title="上一首">⏮</button><button type="button" class="lpv-play" id="lpPlay" title="播放 / 暂停">▶</button><button type="button" id="lpNext" title="下一首">⏭</button></div>' +
      '<div class="lpv-volume"><span>🔊</span><input id="lpVol" type="range" min="0" max="100" value="100" aria-label="音量"></div></div>' +
      '<div class="lpv-playlist" id="lpList"></div></div></div>';
    var audio = bodyEl.querySelector('#lpAudio'); audioState.el = audio; audioState.dragging = false;
    var seek = bodyEl.querySelector('#lpSeek'), cur = bodyEl.querySelector('#lpCur'), dur = bodyEl.querySelector('#lpDur');
    var playBtn = bodyEl.querySelector('#lpPlay'), cover = bodyEl.querySelector('#lpCover'), coverWrap = bodyEl.querySelector('.lpv-cover');
    var titleNode = bodyEl.querySelector('#lpTitle'), artistNode = bodyEl.querySelector('#lpArtist'), albumNode = bodyEl.querySelector('#lpAlbum');
    var plist = bodyEl.querySelector('#lpList'), vol = bodyEl.querySelector('#lpVol');
    var single = list.length <= 1;
    bodyEl.querySelector('#lpPrev').disabled = single; bodyEl.querySelector('#lpNext').disabled = single;
    bodyEl.querySelector('#lpPrev').style.opacity = single ? '.35' : '1'; bodyEl.querySelector('#lpNext').style.opacity = single ? '.35' : '1';
    audio.volume = audioState.volume; vol.value = String(Math.round(audioState.volume * 100));

    function renderList() {
      var h = '';
      for (var i = 0; i < list.length; i++) {
        h += '<div class="lpv-pl-item' + (i === audioState.index ? ' on' : '') + '" data-i="' + i + '"><span class="idx">' + (i === audioState.index ? '♪' : (i + 1)) + '</span><span class="nm">' + esc(stripExt(baseName(list[i].name || list[i].path))) + '</span></div>';
      }
      plist.innerHTML = h;
      var on = plist.querySelector('.on'); if (on) { try { on.scrollIntoView({ block: 'nearest' }); } catch (e) {} }
    }
    function setMetaUI(m, it) {
      var cur = it || item;
      titleNode.textContent = (m && m.title) || stripExt(baseName(cur.name || cur.path));
      artistNode.textContent = (m && m.artist) ? m.artist : (single ? '单曲播放' : '未知歌手');
      albumNode.textContent = (m && m.album) ? ('专辑：' + m.album) : '';
      if (m && m.cover) { cover.src = m.cover; cover.hidden = false; coverWrap.querySelector('span').style.display = 'none'; }
      else { cover.hidden = true; cover.src = ''; coverWrap.querySelector('span').style.display = ''; }
      document.title && (titleEl.textContent = (m && m.title) || baseName(cur.name || cur.path));
    }
    function loadTrack(i, autoplay) {
      audioState.index = (i + list.length) % list.length;
      var it = list[audioState.index];
      audio.pause(); audio.src = it.url; audio.load();
      currentItem = it;
      titleNode.textContent = stripExt(baseName(it.name || it.path)); artistNode.textContent = '正在读取标签…'; albumNode.textContent = '';
      cover.hidden = true; cover.src = ''; coverWrap.querySelector('span').style.display = '';
      setHead(it, '音频播放器', '播放列表 ' + (audioState.index + 1) + ' / ' + list.length);
      seek.value = '0'; cur.textContent = '0:00'; dur.textContent = '0:00'; playBtn.textContent = '▶';
      renderList();
      var my = ++audioState.metaReq;
      jsonFetch(API + 'media-meta?' + qs({ path: it.path })).then(function (m) { if (my === audioState.metaReq) setMetaUI(m, it); })
        .catch(function () { if (my === audioState.metaReq) setMetaUI(null, it); });
      if (autoplay) { var p = audio.play(); if (p && p.catch) p.catch(function () { toast('点击播放按钮开始播放'); }); }
    }
    var currentItem = item;
    audio.addEventListener('loadedmetadata', function () { dur.textContent = fmtTime(audio.duration); });
    audio.addEventListener('durationchange', function () { dur.textContent = fmtTime(audio.duration); });
    audio.addEventListener('timeupdate', function () {
      cur.textContent = fmtTime(audio.currentTime); dur.textContent = fmtTime(audio.duration);
      if (!audioState.dragging && isFinite(audio.duration) && audio.duration > 0) seek.value = String(Math.round(audio.currentTime / audio.duration * 1000));
    });
    audio.addEventListener('play', function () { playBtn.textContent = '⏸'; });
    audio.addEventListener('pause', function () { playBtn.textContent = '▶'; });
    audio.addEventListener('ended', function () { if (list.length > 1) loadTrack(audioState.index + 1, true); else playBtn.textContent = '▶'; });
    audio.addEventListener('error', function () { artistNode.textContent = '当前浏览器无法播放此音频格式，可点击右上角下载后用本地播放器打开'; });
    playBtn.onclick = function () { if (audio.paused) { var p = audio.play(); if (p && p.catch) p.catch(function () { toast('播放失败，可能浏览器不支持该格式'); }); } else audio.pause(); };
    bodyEl.querySelector('#lpPrev').onclick = function () { if (!single) loadTrack(audioState.index - 1, true); };
    bodyEl.querySelector('#lpNext').onclick = function () { if (!single) loadTrack(audioState.index + 1, true); };
    seek.addEventListener('input', function () { audioState.dragging = true; if (isFinite(audio.duration) && audio.duration > 0) cur.textContent = fmtTime(Number(seek.value) / 1000 * audio.duration); });
    seek.addEventListener('change', function () { audioState.dragging = false; if (isFinite(audio.duration) && audio.duration > 0) audio.currentTime = Number(seek.value) / 1000 * audio.duration; });
    vol.addEventListener('input', function () { audioState.volume = Number(vol.value) / 100; audio.volume = audioState.volume; });
    plist.addEventListener('click', function (e) { var r = e.target.closest('.lpv-pl-item'); if (!r) return; var i = Number(r.getAttribute('data-i')); if (i !== audioState.index || audio.paused) loadTrack(i, true); });
    // 点击进度条也可以跳转（部分浏览器 range 只在 change 触发）
    seek.addEventListener('pointerdown', function () { audioState.dragging = true; });
    seek.addEventListener('pointerup', function () { audioState.dragging = false; });
    loadTrack(audioState.index, false);
  }

  // ---------------------------------------------------------------- archive
  function openArchive(item) {
    setHead(item, '压缩包 · 仅在线查看', item.size ? fmtSize(item.size) : '');
    mask.querySelector('.lpv-foot-l').textContent = '压缩包内文件仅可在线查看，不能单独下载；可下载整个压缩包。';
    bodyEl.innerHTML = '<div class="lpv-archive"><div class="lpv-arch-bar"><span class="lpv-arch-path" id="lpArchPath">正在读取压缩包目录…</span>' +
      (ALLOW_DOWNLOAD ? '<a class="lpv-btn primary" href="' + esc(dlUrl(item)) + '" download>下载整个压缩包</a>' : '') +
      '</div><div class="lpv-arch-list" id="lpArchList"><div class="lpv-arch-empty">正在读取…</div></div><div class="lpv-arch-preview" id="lpArchPreview" hidden></div></div>';
    var listEl = bodyEl.querySelector('#lpArchList'), pathEl = bodyEl.querySelector('#lpArchPath'), prevEl = bodyEl.querySelector('#lpArchPreview');
    var all = [], prefix = '';
    function render() {
      pathEl.textContent = '根目录' + (prefix ? ' / ' + prefix.split('/').filter(Boolean).join(' / ') : '');
      var dirs = {}, files = [];
      for (var i = 0; i < all.length; i++) {
        var e = all[i], n = e.name;
        if (prefix && n.indexOf(prefix) !== 0) continue;
        var rest = n.slice(prefix.length);
        if (!rest) continue;
        var slash = rest.indexOf('/');
        if (slash >= 0) {
          var dn = rest.slice(0, slash);
          if (dn) dirs[dn] = true;
        } else if (!e.dir) files.push(e);
      }
      var h = '';
      if (prefix) h += '<div class="lpv-arch-row dir" data-root="1"><span class="lpv-arch-ic">↑</span><span class="lpv-arch-nm">返回上一层</span></div>';
      var dnames = Object.keys(dirs).sort(function (a, b) { return a.localeCompare(b); });
      for (var d = 0; d < dnames.length; d++) h += '<div class="lpv-arch-row dir" data-dir="' + esc(prefix + dnames[d] + '/') + '"><span class="lpv-arch-ic">DIR</span><span class="lpv-arch-nm">' + esc(dnames[d]) + '/</span></div>';
      files.sort(function (a, b) { return a.name.localeCompare(b.name); });
      for (var f = 0; f < files.length; f++) {
        var fe = files[f], k = kindOf(fe.name);
        h += '<div class="lpv-arch-row" data-entry="' + esc(fe.name) + '"><span class="lpv-arch-ic">' + esc(kindLabel(k).slice(0, 3)) + '</span><span class="lpv-arch-nm">' + esc(fe.name.slice(prefix.length)) + '</span><span class="lpv-arch-sz">' + (k === 'file' ? '' : '可预览 · ') + fmtSize(fe.size) + '</span></div>';
      }
      if (!h) h = '<div class="lpv-arch-empty">这个目录是空的</div>';
      listEl.innerHTML = h;
    }
    listEl.addEventListener('click', function (ev) {
      var row = ev.target.closest('.lpv-arch-row'); if (!row) return;
      if (row.getAttribute('data-root')) { prefix = prefix.replace(/[^/]+\/$/, ''); prevEl.hidden = true; render(); return; }
      var d = row.getAttribute('data-dir'); if (d) { prefix = d; prevEl.hidden = true; render(); return; }
      var entry = row.getAttribute('data-entry'); if (entry) preview(entry);
    });
    listEl.addEventListener('contextmenu', function (ev) {
      var row = ev.target.closest('.lpv-arch-row[data-entry]'); if (!row) return;
      ev.preventDefault(); var entry = row.getAttribute('data-entry');
      showMenu(ev.clientX, ev.clientY, [
        { label: '预览查看', fn: function () { preview(entry); } },
        { label: '检查哈希值', fn: function () { openHash(baseName(entry), function (alg) { return API + 'zip/hash?' + qs({ path: item.path, entry: entry, alg: alg }); }); } },
        { label: '复制压缩包内路径', fn: function () { copyText(entry); } }
      ]);
    });
    function entryUrl(entry) { return API + 'zip/entry?' + qs({ path: item.path, entry: entry }); }
    function preview(entry) {
      var k = kindOf(entry), url = entryUrl(entry);
      prevEl.hidden = false;
      var head = '<div class="pv-head"><span class="nm">' + esc(baseName(entry)) + '</span><span>' + kindLabel(k) + ' · 仅查看</span><button type="button" class="lpv-btn" id="pvClose" style="padding:3px 8px">收起</button></div>';
      var inner = '';
      if (k === 'image') inner = '<img src="' + esc(url) + '" alt="">';
      else if (k === 'audio') inner = '<audio controls autoplay src="' + esc(url) + '"></audio>';
      else if (k === 'video') inner = '<video controls playsinline src="' + esc(url) + '"></video>';
      else if (k === 'pdf') inner = '<iframe style="width:100%;height:100%;border:0;background:#fff" src="' + esc(url) + '"></iframe>';
      else if (k === 'text') inner = '<pre id="pvText">正在加载…</pre>';
      else inner = '<div class="lpv-arch-empty">该类型暂不支持在压缩包内预览，可下载整个压缩包后查看。</div>';
      prevEl.innerHTML = head + '<div class="pv-body">' + inner + '</div>';
      prevEl.querySelector('#pvClose').onclick = function () { prevEl.hidden = true; prevEl.innerHTML = ''; };
      if (k === 'text') {
        fetch(url).then(function (r) { if (!r.ok) throw new Error('HTTP ' + r.status); return r.text(); }).then(function (t) { var p = prevEl.querySelector('#pvText'); if (p) p.textContent = t.slice(0, 300000); })
          .catch(function (e) { var p = prevEl.querySelector('#pvText'); if (p) p.textContent = '加载失败：' + e.message; });
      }
    }
    jsonFetch(API + 'zip/list?' + qs({ path: item.path })).then(function (d) {
      all = d.entries || [];
      if (!all.length) { listEl.innerHTML = '<div class="lpv-arch-empty">压缩包是空的，或不是受支持的 ZIP 格式</div>'; pathEl.textContent = ''; return; }
      if (d.truncated) mask.querySelector('.lpv-foot-r').textContent = '条目较多，仅显示前 ' + all.length + ' 项';
      render();
    }).catch(function (e) {
      listEl.innerHTML = '<div class="lpv-arch-empty">读取压缩包失败：' + esc(e.message) + '</div>'; pathEl.textContent = '';
    });
  }

  // ---------------------------------------------------------------- context menu + hash
  function hideMenu() { if (menuEl) { try { menuEl.remove(); } catch (e) {} menuEl = null; } }
  function showMenu(x, y, items) {
    hideMenu();
    menuEl = document.createElement('div'); menuEl.className = 'lpv-menu';
    for (var i = 0; i < items.length; i++) {
      if (items[i].sep) { menuEl.appendChild(document.createElement('hr')); continue; }
      (function (it) {
        var b = document.createElement('button'); b.type = 'button'; b.textContent = it.label; if (it.danger) b.className = 'danger';
        b.onclick = function () { hideMenu(); it.fn(); }; menuEl.appendChild(b);
      })(items[i]);
    }
    document.body.appendChild(menuEl);
    var w = menuEl.offsetWidth || 200, h = menuEl.offsetHeight || 160;
    menuEl.style.left = Math.max(6, Math.min(x, innerWidth - w - 6)) + 'px';
    menuEl.style.top = Math.max(6, Math.min(y, innerHeight - h - 6)) + 'px';
    setTimeout(function () { document.addEventListener('mousedown', onDocDown, true); }, 0);
  }
  function onDocDown(e) { if (menuEl && !menuEl.contains(e.target)) { hideMenu(); document.removeEventListener('mousedown', onDocDown, true); } }

  var hashMask = null;
  function closeHash() { if (hashMask) { try { hashMask.remove(); } catch (e) {} hashMask = null; } }
  function openHash(name, urlForAlg) {
    closeHash();
    hashMask = document.createElement('div'); hashMask.className = 'lpv-hash-mask';
    hashMask.innerHTML = '<div class="lpv-hash-card"><h3>文件哈希值</h3><div class="lpv-hash-file">' + esc(name) + '</div>' +
      '<div class="lpv-hash-row"><b>MD5</b><span class="lpv-hash-val" data-alg="md5">计算中…</span><button class="lpv-hash-copy" data-copy="md5">复制</button></div>' +
      '<div class="lpv-hash-row"><b>SHA-1</b><span class="lpv-hash-val" data-alg="sha1">计算中…</span><button class="lpv-hash-copy" data-copy="sha1">复制</button></div>' +
      '<div class="lpv-hash-row"><b>SHA-256</b><span class="lpv-hash-val" data-alg="sha256">计算中…</span><button class="lpv-hash-copy" data-copy="sha256">复制</button></div>' +
      '<div class="lpv-hash-foot"><button type="button" class="lpv-btn primary" id="hashCloseBtn" style="border-color:#1e6b58;background:#1e6b58">关闭</button></div></div>';
    document.body.appendChild(hashMask);
    hashMask.addEventListener('mousedown', function (e) { if (e.target === hashMask) closeHash(); });
    hashMask.querySelector('#hashCloseBtn').onclick = closeHash;
    var cache = {};
    ['md5', 'sha1', 'sha256'].forEach(function (alg) {
      jsonFetch(urlForAlg(alg)).then(function (d) {
        var v = String(d.hash || ''); cache[alg] = v;
        var el = hashMask && hashMask.querySelector('.lpv-hash-val[data-alg="' + alg + '"]'); if (el) el.textContent = v;
      }).catch(function (e) {
        var el = hashMask && hashMask.querySelector('.lpv-hash-val[data-alg="' + alg + '"]'); if (el) el.textContent = '计算失败：' + e.message;
      });
    });
    hashMask.querySelectorAll('.lpv-hash-copy').forEach(function (btn) {
      btn.onclick = function () { var a = btn.getAttribute('data-copy'); if (cache[a]) copyText(cache[a]); else toast('还在计算，请稍候'); };
    });
  }

  // ---------------------------------------------------------------- directory binding
  function rowToItem(row) {
    var url = row.getAttribute('data-url');
    var path = row.getAttribute('data-path') || '';
    var name = row.getAttribute('data-filename') || baseName(path);
    return { name: name, path: path, url: url, size: Number(row.getAttribute('data-size')) || 0, kind: row.getAttribute('data-kind') || kindOf(name) };
  }
  function allItems(kind) {
    var out = [];
    document.querySelectorAll('#dirCard .row.file[data-path]').forEach(function (r) {
      var it = rowToItem(r); if (!kind || it.kind === kind) out.push(it);
    });
    return out;
  }
  function bindDirectory() {
    var card = document.getElementById('dirCard'); if (!card) return;
    // 清理上一次注入的「播放全部 / 查看全部图片」按钮，避免动态刷新后重复
    var oldBtns = document.querySelectorAll('.lp-playall.lp-injected');
    for (var ob = 0; ob < oldBtns.length; ob++) { try { oldBtns[ob].remove(); } catch (e) {} }
    var rows = Array.prototype.slice.call(card.querySelectorAll('.row.file[data-path]'));
    if (!rows.length) return;
    rows.forEach(function (row) {
      if (row.getAttribute('data-lpbound') === '1') return;
      row.setAttribute('data-lpbound', '1');
      var item = rowToItem(row);
      row.setAttribute('data-kind', item.kind);
      row.classList.add('lp-clickable');
      row.title = '点击在线预览 · 右键检查哈希 / 更多操作';
      var main = row.querySelector('.main');
      if (!main) {
        // allowDownload=false 时原本是纯 div；让整行可点击预览（不提供下载）
        row.addEventListener('click', function (e) {
          if (e.target.closest('.lp-dots')) return;
          openItem(item, item.kind === 'image' ? allItems('image') : item.kind === 'audio' ? allItems('audio') : item.kind === 'video' ? allItems('video') : []);
        });
      } else {
        main.addEventListener('click', function (e) {
          if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
          e.preventDefault();
          openItem(item, item.kind === 'image' ? allItems('image') : item.kind === 'audio' ? allItems('audio') : item.kind === 'video' ? allItems('video') : []);
        });
      }
      // 更多按钮（移动端也能打开菜单：预览 / 哈希 / 复制地址）
      if (!row.querySelector('.lp-dots')) {
        var dots = document.createElement('button'); dots.type = 'button'; dots.className = 'lp-dots'; dots.title = '更多操作（哈希等）'; dots.textContent = '⋯';
        dots.onclick = function (e) { e.preventDefault(); e.stopPropagation(); var r = dots.getBoundingClientRect(); openRowMenu(item, r.left, r.bottom + 4); };
        var acts = row.querySelector('.acts');
        if (acts) acts.appendChild(dots); else row.appendChild(dots);
      }
      row.addEventListener('contextmenu', function (e) {
        e.preventDefault(); e.stopPropagation(); openRowMenu(item, e.clientX, e.clientY);
      });
    });
    // 音乐「播放全部」入口
    var audios = allItems('audio');
    if (audios.length) {
      var btn = document.createElement('button'); btn.type = 'button'; btn.className = 'lp-playall lp-injected';
      btn.innerHTML = '▶ 播放本目录音乐（' + audios.length + ' 首）';
      btn.onclick = function () { openItem(audios[0], audios); };
      card.parentNode.insertBefore(btn, card);
    }
    var imgs = allItems('image');
    if (imgs.length >= 1) {
      var ib = document.createElement('button'); ib.type = 'button'; ib.className = 'lp-playall lp-injected';
      ib.innerHTML = '▣ 查看本目录图片（' + imgs.length + ' 张）';
      ib.onclick = function () { openItem(imgs[0], imgs); };
      card.parentNode.insertBefore(ib, card);
    }
  }
  function openRowMenu(item, x, y) {
    var menu = [
      { label: '👁 在线预览', fn: function () { openItem(item, item.kind === 'image' ? allItems('image') : item.kind === 'audio' ? allItems('audio') : item.kind === 'video' ? allItems('video') : []); } },
      { label: '🔐 检查哈希值（MD5 / SHA-1 / SHA-256）', fn: function () { openHash(item.name, function (alg) { return API + 'hash?' + qs({ path: item.path, alg: alg }); }); } },
      { label: '🔗 复制文件地址', fn: function () { copyText(location.origin + item.url); } }
    ];
    if (ALLOW_DOWNLOAD) {
      menu.push({ sep: true });
      menu.push({ label: '⬇ 下载文件', fn: function () { location.href = dlUrl(item); } });
    }
    if (typeof window.__LP_EXTRA_MENU__ === 'function') {
      try {
        var extra = window.__LP_EXTRA_MENU__(item) || [];
        if (extra.length) { menu.push({ sep: true }); for (var ei = 0; ei < extra.length; ei++) menu.push(extra[ei]); }
      } catch (e) {}
    }
    showMenu(x, y, menu);
  }

  window.LPViewer = { open: openItem, openHash: openHash, toast: toast, kindOf: kindOf, fmtSize: fmtSize, bindDirectory: bindDirectory };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', bindDirectory); else bindDirectory();
})();