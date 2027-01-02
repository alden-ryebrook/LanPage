(function () {
  'use strict';
  var pathSeg = location.pathname.split('/')[1] || '';
  var SLUG = pathSeg && pathSeg !== 'index.html' ? decodeURIComponent(pathSeg) : '~';
  var API = '/api/store/' + encodeURIComponent(SLUG) + '/';
  var STORE_KEY = 'lanpage_chat_user_v1';
  var COLORS = ['#1E6B58', '#2F6FB0', '#A24B35', '#7A5A14', '#6B4FA0', '#B04A7A', '#3B7A57', '#C06A1B'];

  var me = null;
  var messages = [];
  var users = [];
  var lastKey = '';
  var pollTimer = null;
  var sending = false;

  function $(id) { return document.getElementById(id); }
  function esc(v) { return String(v == null ? '' : v); }
  function colorFor(name) {
    var h = 0;
    for (var i = 0; i < name.length; i++) h = (h * 31 + name.charCodeAt(i)) >>> 0;
    return COLORS[h % COLORS.length];
  }
  function timeText(ts) {
    if (!ts) return '';
    var d = new Date(ts);
    function p(n) { return n < 10 ? '0' + n : '' + n; }
    return (d.getMonth() + 1) + '-' + d.getDate() + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
  }
  function val(id) { var el = $(id); return el ? String(el.value || '').trim() : ''; }

  function apiGet(col, limit) {
    return fetch(API + col + '?limit=' + (limit || 200), { cache: 'no-store', credentials: 'same-origin' }).then(function (r) {
      return r.json().catch(function () { return null; }).then(function (j) {
        if (!r.ok || !j || !j.ok) throw new Error((j && j.error) || ('读取失败 HTTP ' + r.status));
        return j;
      });
    });
  }
  function apiPost(col, obj) {
    return fetch(API + col, {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(obj)
    }).then(function (r) {
      return r.json().catch(function () { return null; }).then(function (j) {
        if (!r.ok || !j || !j.ok) throw new Error((j && j.error) || ('保存失败 HTTP ' + r.status));
        return j;
      });
    });
  }

  function loadUser() {
    try {
      var raw = localStorage.getItem(STORE_KEY);
      if (raw) {
        var u = JSON.parse(raw);
        if (u && u.name) return u;
      }
    } catch (e) {}
    return null;
  }

  function showError(el, msg) {
    var e = $(el);
    if (!e) return;
    if (msg) { e.textContent = msg; e.hidden = false; } else { e.textContent = ''; e.hidden = true; }
  }

  function setMe(u) {
    me = u;
    if (u) {
      try { localStorage.setItem(STORE_KEY, JSON.stringify(u)); } catch (e) {}
      $('meBox').hidden = false;
      $('meName').textContent = u.name;
      $('meDot').style.background = u.color || colorFor(u.name);
      $('joinMask').hidden = true;
      $('msgInput').disabled = false;
      $('sendBtn').disabled = false;
    } else {
      $('meBox').hidden = true;
      $('joinMask').hidden = false;
      $('msgInput').disabled = true;
      $('sendBtn').disabled = true;
    }
  }

  function joinChat() {
    showError('joinError', '');
    var name = val('nickInput');
    if (name.length < 2 || name.length > 16) { showError('joinError', '昵称需要 2–16 个字符'); return; }
    if (/[\u0000-\u001F\u007F<>]/.test(name)) { showError('joinError', '昵称不能包含控制字符或尖括号'); return; }
    var btn = $('joinBtn'); btn.disabled = true; btn.textContent = '正在进入…';
    var user = { name: name, color: colorFor(name), joinedAt: Date.now() };
    apiPost('users', user).then(function () {
      btn.disabled = false; btn.textContent = '进入聊天室';
      setMe(user);
      refresh();
      focusInput();
    }).catch(function (e) {
      btn.disabled = false; btn.textContent = '进入聊天室';
      showError('joinError', '进入失败：' + (e.message || '未知错误'));
    });
  }

  function focusInput() { try { $('msgInput').focus(); } catch (e) {} }

  function renderMessages() {
    var box = $('msgList');
    if (!messages.length) {
      box.innerHTML = '<div class="empty">还没有人发言，来说第一句话吧。</div>';
      $('msgCount').textContent = '0';
      return;
    }
    var html = '';
    messages.forEach(function (m) {
      var own = me && m.user === me.name;
      var color = m.color || colorFor(m.user || '?');
      var initial = (m.user || '?').slice(0, 1).toUpperCase();
      html += '<div class="msg' + (own ? ' own' : '') + '">' +
        '<div class="avatar" style="background:' + color + '">' + esc(initial) + '</div>' +
        '<div class="bubble-wrap"><div class="meta"><span>' + esc(m.user) + '</span><span>' + esc(timeText(m.ts || m.at)) + '</span></div>' +
        '<div class="bubble">' + esc(m.text) + '</div></div></div>';
    });
    var nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 120;
    box.innerHTML = html;
    if (nearBottom) box.scrollTop = box.scrollHeight;
    $('msgCount').textContent = String(messages.length);
  }

  function renderMembers() {
    var seen = {};
    var list = [];
    users.slice().reverse().forEach(function (u) {
      if (!u || !u.name || seen[u.name]) return;
      seen[u.name] = true;
      list.push(u);
    });
    $('memberCount').textContent = list.length + ' 人';
    if (!list.length) {
      $('memberList').innerHTML = '<div class="empty" style="padding:18px 4px">还没有成员</div>';
      return;
    }
    $('memberList').innerHTML = list.map(function (u) {
      var color = u.color || colorFor(u.name);
      return '<div class="member"><span class="dot" style="background:' + color + '"></span>' +
        '<span class="m-name">' + esc(u.name) + '</span>' +
        '<span class="m-time">' + esc(timeText(u.joinedAt)) + '</span></div>';
    }).join('');
  }

  function fetchMessages() {
    return apiGet('messages', 200).then(function (res) {
      var items = res.items || [];
      var next = [];
      for (var i = 0; i < items.length; i++) {
        var it = items[i];
        var v = it && it.value;
        if (v && typeof v === 'object' && typeof v.text === 'string' && typeof v.user === 'string') {
          next.push({ id: it.id, user: v.user, color: v.color || '', text: v.text, ts: v.ts || it.createdAt });
        }
      }
      if (res.count > next.length) $('msgCount').textContent = String(res.count);
      var key = next.map(function (m) { return m.id; }).join(',') + '|' + (me ? me.name : '');
      if (key !== lastKey) {
        lastKey = key;
        messages = next;
        renderMessages();
      }
      var total = Math.max(res.count || 0, next.length);
      $('msgCount').textContent = String(total);
    });
  }

  function fetchUsers() {
    return apiGet('users', 200).then(function (res) {
      var items = res.items || [];
      users = items.map(function (it) {
        var v = it && it.value;
        if (v && typeof v === 'object' && typeof v.name === 'string') return { name: v.name, color: v.color || '', joinedAt: v.joinedAt || it.createdAt };
        return null;
      }).filter(Boolean);
      renderMembers();
    });
  }

  function refresh() {
    return Promise.all([
      fetchMessages().catch(function (e) { showError('chatError', '读取消息失败：' + (e.message || '')); }),
      fetchUsers().catch(function () {})
    ]);
  }

  function sendMessage() {
    if (sending) return;
    showError('chatError', '');
    if (!me) { setMe(null); return; }
    var text = val('msgInput');
    if (!text) return;
    if (text.length > 500) { showError('chatError', '单条消息最多 500 个字符'); return; }
    sending = true;
    $('sendBtn').disabled = true;
    var payload = { user: me.name, color: me.color || colorFor(me.name), text: text, ts: Date.now() };
    apiPost('messages', payload).then(function () {
      $('msgInput').value = '';
      $('msgInput').style.height = 'auto';
      sending = false;
      $('sendBtn').disabled = false;
      focusInput();
      return refresh();
    }).catch(function (e) {
      sending = false;
      $('sendBtn').disabled = false;
      showError('chatError', '发送失败：' + (e.message || '未知错误'));
    });
  }

  function startPolling() {
    if (pollTimer) clearInterval(pollTimer);
    pollTimer = setInterval(function () { refresh(); }, 3000);
  }

  $('joinBtn').addEventListener('click', joinChat);
  $('nickInput').addEventListener('keydown', function (ev) { if (ev.key === 'Enter') { ev.preventDefault(); joinChat(); } });
  $('switchUserBtn').addEventListener('click', function () {
    setMe(null);
    $('nickInput').value = me ? me.name : '';
    setTimeout(function () { $('nickInput').focus(); }, 50);
  });
  $('sendForm').addEventListener('submit', function (ev) { ev.preventDefault(); sendMessage(); });
  $('msgInput').addEventListener('keydown', function (ev) {
    if (ev.key === 'Enter' && !ev.shiftKey) { ev.preventDefault(); sendMessage(); }
  });
  $('msgInput').addEventListener('input', function () {
    this.style.height = 'auto';
    this.style.height = Math.min(this.scrollHeight, 110) + 'px';
  });

  var saved = loadUser();
  if (saved && saved.name) {
    setMe({ name: saved.name, color: saved.color || colorFor(saved.name) });
    var u = fetchUsers().catch(function () {});
    u.then(function () { refresh(); });
  } else {
    setMe(null);
    fetchUsers().catch(function () {});
  }
  startPolling();
})();
