/* LanPage 3.0.0 · NAS 文件服务器前端（浏览/上传/下载/新建/改名/删除 + 复用 LPViewer 预览/哈希/压缩包） */
(function () {
  'use strict';
  var $ = function (id) { return document.getElementById(id); };
  var state = { cwd: '', entries: [], user: '', role: '', canWrite: false, filter: '', uploading: false };
  var loginView = $('nasLogin'), appView = $('nasApp'), loginErr = $('nasLoginErr');
  var rowsHost = $('nasRows'), crumbEl = $('nasCrumb'), searchEl = $('nasSearch');
  var menuEl = $('nasMenu');

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) { return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]; });
  }
  function enc(s) { return encodeURIComponent(String(s == null ? '' : s)); }
  function fmtSize(n) {
    n = Number(n) || 0;
    if (n < 1024) return n + ' B';
    var u = ['KB', 'MB', 'GB', 'TB'], i = -1;
    do { n /= 1024; i++; } while (n >= 1024 && i < u.length - 1);
    return (n >= 100 ? n.toFixed(0) : n >= 10 ? n.toFixed(1) : n.toFixed(2)) + ' ' + u[i];
  }
  function fmtTime(ms) {
    if (!ms) return '';
    try { var d = new Date(Number(ms)); var p = function (x) { return x < 10 ? '0' + x : '' + x; }; return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes()); } catch (e) { return ''; }
  }
  function kindLabel(k) { return ({ dir: 'DIR', image: '图片', audio: '音频', video: '视频', pdf: 'PDF', text: '文本', archive: 'ZIP', file: '文件' })[k] || '文件'; }
  function rawUrl(path) { return '/nas/api/raw?path=' + enc(path); }
  function dlUrl(path) { return '/nas/api/download?path=' + enc(path); }

  function showLogin() {
    appView.hidden = true; loginView.hidden = false;
    try { $('nasPass').value = ''; } catch (e) {}
  }
  function showApp() { loginView.hidden = true; appView.hidden = false; }
  function errMsg(e) { return (e && e.message) ? e.message : '请求失败'; }

  function api(action, opts) {
    opts = opts || {};
    return fetch('/nas/api/' + action, opts).then(function (r) {
      return r.text().then(function (t) {
        var d = null; try { d = JSON.parse(t); } catch (e) {}
        if (r.status === 401) { showLogin(); throw new Error((d && d.error) || '请先登录'); }
        if (!r.ok || !d || d.ok === false) throw new Error((d && d.error) || ('请求失败 (' + r.status + ')'));
        return d;
      });
    });
  }
  function postForm(action, fields) {
    var body = new URLSearchParams();
    for (var k in fields) if (fields[k] != null) body.append(k, fields[k]);
    return api(action, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8' }, body: body.toString() });
  }

  function hideMenu() { menuEl.hidden = true; menuEl.innerHTML = ''; }
  function openMenu(x, y, items) {
    menuEl.innerHTML = '';
    items.forEach(function (it) {
      var b = document.createElement('button'); b.type = 'button'; b.textContent = it.label; if (it.danger) b.className = 'danger';
      b.onclick = function () { hideMenu(); it.fn(); }; menuEl.appendChild(b);
    });
    menuEl.hidden = false;
    var w = menuEl.offsetWidth || 180, h = menuEl.offsetHeight || 100;
    menuEl.style.left = Math.max(6, Math.min(x, innerWidth - w - 6)) + 'px';
    menuEl.style.top = Math.max(6, Math.min(y, innerHeight - h - 6)) + 'px';
  }

  function renderCrumb() {
    var parts = state.cwd ? state.cwd.split('/').filter(Boolean) : [];
    var h = '<button type="button" data-go="">🗂 NAS</button>';
    var acc = '';
    for (var i = 0; i < parts.length; i++) {
      acc = acc ? acc + '/' + parts[i] : parts[i];
      h += '<span class="sep">/</span>';
      if (i === parts.length - 1) h += '<strong>' + esc(parts[i]) + '</strong>';
      else h += '<button type="button" data-go="' + esc(acc) + '">' + esc(parts[i]) + '</button>';
    }
    crumbEl.innerHTML = h;
    crumbEl.querySelectorAll('button[data-go]').forEach(function (b) {
      b.onclick = function () { load(b.getAttribute('data-go')); };
    });
    $('nasPathHint').textContent = 'NAS' + (state.cwd ? '/' + state.cwd : '');
  }

  function render() {
    var q = (state.filter || '').trim().toLowerCase();
    var list = state.entries.filter(function (e) { return !q || e.name.toLowerCase().indexOf(q) >= 0; });
    var h = '';
    if (!list.length) {
      h = '<div class="nas-empty">' + (state.entries.length ? '没有匹配的文件' : '这个文件夹是空的，点击上方「上传文件」放点东西进来吧') + '</div>';
    }
    list.forEach(function (e, idx) {
      if (e.dir) {
        h += '<div class="row" data-dir="' + esc(e.path) + '" data-name="' + esc(e.name.toLowerCase()) + '">' +
          '<span class="ic">DIR</span><span class="txt"><div class="name">' + esc(e.name) + '/</div><div class="meta">文件夹</div></span>' +
          '<span class="acts"><a class="nas-mini" href="javascript:void(0)" data-dir-open="' + esc(e.path) + '">打开</a>' +
          (state.canWrite ? '<button type="button" class="nas-mini" data-dir-more="' + esc(e.path) + '" data-dir-name="' + esc(e.name) + '">⋯</button>' : '') + '</span></div>';
      } else {
        var k = e.kind || 'file';
        h += '<div class="row file" data-kind="' + esc(k) + '" data-name="' + esc(e.name.toLowerCase()) + '" data-path="' + esc(e.path) + '" data-url="' + esc(rawUrl(e.path)) + '" data-filename="' + esc(e.name) + '" data-size="' + e.size + '">' +
          '<a class="main" href="' + esc(rawUrl(e.path)) + '"><span class="ic">' + esc(kindLabel(k)) + '</span><span class="txt"><div class="name">' + esc(e.name) + '</div>' +
          '<div class="meta">' + fmtSize(e.size) + ' · ' + esc(fmtTime(e.mtime)) + '</div></span></a>' +
          '<span class="acts"><a class="nas-mini dl" href="' + esc(dlUrl(e.path)) + '" download>下载</a></span></div>';
      }
    });
    rowsHost.innerHTML = h;

    // 文件夹点击 / 打开
    rowsHost.querySelectorAll('[data-dir]').forEach(function (row) {
      row.addEventListener('click', function (ev) {
        if (ev.target.closest('button,[data-dir-more]')) return;
        load(row.getAttribute('data-dir'));
      });
      row.addEventListener('contextmenu', function (ev) {
        if (!state.canWrite) return;
        ev.preventDefault(); dirMenu(row.getAttribute('data-dir'), row.querySelector('.name').textContent.replace(/\/$/, ''), ev.clientX, ev.clientY);
      });
    });
    rowsHost.querySelectorAll('[data-dir-more]').forEach(function (btn) {
      btn.addEventListener('click', function (ev) {
        ev.preventDefault(); ev.stopPropagation();
        var r = btn.getBoundingClientRect(); dirMenu(btn.getAttribute('data-dir-more'), btn.getAttribute('data-dir-name'), r.left, r.bottom + 4);
      });
    });
    // 交给 viewer.js 绑定文件点击预览 / 右键哈希 / 更多菜单
    if (window.LPViewer && typeof window.LPViewer.bindDirectory === 'function') {
      try { window.LPViewer.bindDirectory(); } catch (e) {}
    }
    $('nasMkdir').hidden = !state.canWrite;
  }

  function dirMenu(path, name, x, y) {
    openMenu(x, y, [
      { label: '📂 打开文件夹', fn: function () { load(path); } },
      { label: '✏ 重命名', fn: function () { renamePath(path, name); } },
      { label: '🗑 删除文件夹（含内容）', danger: true, fn: function () { deletePath(path, name, true); } }
    ]);
  }

  function renamePath(path, oldName) {
    var name = prompt('重命名为：', oldName);
    if (name == null) return;
    name = name.trim(); if (!name || name === oldName) return;
    postForm('rename', { path: path, name: name }).then(function () { return load(state.cwd); })
      .catch(function (e) { alert('重命名失败：' + errMsg(e)); });
  }
  function deletePath(path, name, isDir) {
    if (!confirm('确定删除' + (isDir ? '文件夹「' + name + '」及其全部内容' : '文件「' + name + '」') + '吗？删除后无法恢复。')) return;
    postForm('delete', { path: path }).then(function () { return load(state.cwd); })
      .catch(function (e) { alert('删除失败：' + errMsg(e)); });
  }

  // 供 viewer.js 的右键菜单追加 NAS 管理操作
  window.__LP_EXTRA_MENU__ = function (item) {
    if (!state.canWrite) return [];
    return [
      { label: '✏ 重命名', fn: function () { renamePath(item.path, item.name); } },
      { label: '🗑 删除文件', danger: true, fn: function () { deletePath(item.path, item.name, false); } }
    ];
  };

  function load(path) {
    path = path || '';
    return api('list?path=' + enc(path)).then(function (d) {
      state.cwd = d.path || '';
      state.entries = d.entries || [];
      state.user = d.user || ''; state.role = d.role || ''; state.roleLabel = d.roleLabel || ''; state.canWrite = !!d.canWrite;
      $('nasUserChip').textContent = state.user + ' · ' + (state.role === 'admin' ? '管理员' : '只读上传');
      $('nasUserChip').title = state.roleLabel || '';
      showApp();
      renderCrumb();
      state.filter = searchEl.value || '';
      render();
      try { if (history.replaceState) history.replaceState(null, '', '/nas/' + (state.cwd ? '#/' + encodeURI(state.cwd) : '')); } catch (e) {}
    }).catch(function (e) {
      // 401 已切回登录；其他错误在列表里提示
      if (!appView.hidden) rowsHost.innerHTML = '<div class="nas-err-row">加载失败：' + esc(errMsg(e)) + '</div>';
    });
  }

  // login
  $('nasLoginForm').addEventListener('submit', function (ev) {
    ev.preventDefault();
    loginErr.hidden = true;
    var user = $('nasUser').value.trim(), pass = $('nasPass').value;
    if (!user || !pass) { loginErr.textContent = '请输入用户名和密码'; loginErr.hidden = false; return; }
    $('nasLoginBtn').disabled = true; $('nasLoginBtn').textContent = '登录中…';
    var body = new URLSearchParams(); body.append('user', user); body.append('pass', pass);
    api('login', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8' }, body: body.toString() })
      .then(function (d) { showApp(); return load(''); })
      .catch(function (e) { loginErr.textContent = errMsg(e); loginErr.hidden = false; })
      .then(function () { $('nasLoginBtn').disabled = false; $('nasLoginBtn').textContent = '登录 NAS'; });
  });
  $('nasLogout').addEventListener('click', function () {
    fetch('/nas/api/logout', { method: 'POST' }).then(function () { showLogin(); }).catch(function () { showLogin(); });
  });
  $('nasRefresh').addEventListener('click', function () { load(state.cwd).then(function () { if (window.LPViewer) window.LPViewer.toast('已刷新'); }); });
  searchEl.addEventListener('input', function () { state.filter = searchEl.value; render(); });

  $('nasMkdir').addEventListener('click', function () {
    var name = prompt('新建文件夹名称：');
    if (name == null) return; name = name.trim(); if (!name) return;
    postForm('mkdir', { path: state.cwd, name: name }).then(function () { return load(state.cwd); })
      .catch(function (e) { alert('新建文件夹失败：' + errMsg(e)); });
  });

  // upload (XHR with progress, multiple files sequentially)
  $('nasFileInput').addEventListener('change', function () {
    var files = Array.prototype.slice.call($('nasFileInput').files || []);
    if (!files.length) return;
    if (state.uploading) { alert('正在上传，请稍候…'); return; }
    state.uploading = true;
    var panel = $('nasUploadPanel'), bar = $('nasProgressBar'), text = $('nasUploadText');
    panel.hidden = false;
    var doneCount = 0;
    function update(idx, file, loaded, total) {
      var pct = total > 0 ? Math.round(loaded / total * 100) : 100;
      bar.style.width = pct + '%';
      text.textContent = '正在上传 ' + (idx + 1) + '/' + files.length + '：' + file.name + '（' + fmtSize(loaded) + ' / ' + fmtSize(total) + '，' + pct + '%）';
    }
    function uploadOne(file) {
      return new Promise(function (resolve, reject) {
        var xhr = new XMLHttpRequest();
        xhr.open('POST', '/nas/api/upload?path=' + enc(state.cwd) + '&name=' + enc(file.name) + '&overwrite=1', true);
        xhr.setRequestHeader('Content-Type', 'application/octet-stream');
        xhr.upload.onprogress = function (e) { if (e.lengthComputable) update(doneCount, file, e.loaded, e.total); };
        xhr.onload = function () {
          var d = null; try { d = JSON.parse(xhr.responseText); } catch (e) {}
          if (xhr.status === 401) { showLogin(); reject(new Error('登录已过期，请重新登录')); return; }
          if (xhr.status >= 200 && xhr.status < 300 && d && d.ok) { doneCount++; resolve(d); }
          else reject(new Error((d && d.error) || ('上传失败 (' + xhr.status + ')')));
        };
        xhr.onerror = function () { reject(new Error('网络错误，上传中断')); };
        xhr.send(file);
      });
    }
    (async function () {
      try {
        for (var i = 0; i < files.length; i++) {
          update(i, files[i], 0, files[i].size);
          await uploadOne(files[i]);
        }
        bar.style.width = '100%'; text.textContent = '上传完成：' + files.length + ' 个文件';
        await load(state.cwd);
        setTimeout(function () { panel.hidden = true; }, 900);
      } catch (e) {
        text.textContent = '上传失败：' + errMsg(e);
        bar.style.width = '0%';
        alert('上传失败：' + errMsg(e));
      } finally {
        state.uploading = false;
        $('nasFileInput').value = '';
      }
    })();
  });

  document.addEventListener('mousedown', function (ev) { if (!menuEl.hidden && !menuEl.contains(ev.target)) hideMenu(); });
  document.addEventListener('keydown', function (ev) { if (ev.key === 'Escape') hideMenu(); });

  $('nasHostLine').textContent = location.host + ' · 局域网文件服务器';
  // 启动：已登录则直接进目录，否则显示登录页
  api('list?path=').then(function (d) {
    loginView.hidden = true; appView.hidden = false;
    state.cwd = d.path || ''; state.entries = d.entries || []; state.user = d.user; state.role = d.role; state.roleLabel = d.roleLabel; state.canWrite = !!d.canWrite;
    $('nasUserChip').textContent = state.user + ' · ' + (state.role === 'admin' ? '管理员' : '只读上传');
    renderCrumb(); render();
  }).catch(function () { showLogin(); });
})();