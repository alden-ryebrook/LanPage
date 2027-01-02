(function () {
  'use strict';

  var $ = function (id) { return document.getElementById(id); };

  var S = {
    state: null,
    tab: 'overview',
    logs: null,
    logsSeq: 0,
    audit: null,
    auditSeq: 0,
    dataSite: '',
    dataCollection: '',
    dataCollections: null,
    dataLoading: false,
    dataSeq: 0,
    dataExpanded: {},
    siteSel: {},
    restartSeq: 0,
    deploy: null,
    deploySiteId: '',
    deployProvider: 'github',
    deploySeq: 0,
    gate: null,
    gateSeq: 0,
    accounts: null,
    netdiag: null,
    netdiagSeq: 0,
    nas: null,
    live: { running: false, paused: false, timer: null, seq: 0, rttAvg: 0, payload: 0, interval: 0.3, prevBytes: {}, prevAt: 0, lastRes: null, hideBefore: 0 }
  };

  var KIND_LABEL = {
    site: '网页', file: '文件', download: '下载直链', api: '数据接口', blocked: '拦截',
    ratelimit: '限速', portal: '门户', listing: '目录', miss: '未找到', other: '其他'
  };
  var KIND_CLASS = {
    site: 'pill-green', file: 'pill-soft', download: 'pill-gold', api: 'pill-blue', blocked: 'pill-red',
    ratelimit: 'pill-red', portal: 'pill-green', listing: 'pill-plain', miss: 'pill-gold', other: 'pill-plain'
  };
  var STARTUP_LABEL = { auto: '自动启动', confirm: '先设置再启动', manual: '仅手动启动' };
  var THEME_LABEL = { green: '松绿', indigo: '靛蓝', brick: '砖红', amber: '琥珀' };
  var CACHE_LABEL = { '0': '不缓存', '300': '5 分钟', '3600': '1 小时', '86400': '1 天' };

  // ---------------------------------------------------------------------
  // Small helpers
  // ---------------------------------------------------------------------

  function esc(v) {
    return String(v == null ? '' : v).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }

  function fmtBytes(n) {
    n = Number(n) || 0;
    if (n < 1024) return n + ' B';
    if (n < 1024 * 1024) return (n / 1024).toFixed(n < 10240 ? 1 : 0) + ' KB';
    if (n < 1024 * 1024 * 1024) return (n / 1048576).toFixed(1) + ' MB';
    return (n / 1073741824).toFixed(2) + ' GB';
  }

  function fmtNum(n) {
    n = Number(n) || 0;
    try { return n.toLocaleString('zh-CN'); } catch (_) { return String(n); }
  }

  function pad2(n) { return n < 10 ? '0' + n : '' + n; }

  function fmtExpiryInput(ms) {
    var d = new Date(ms);
    if (isNaN(d.getTime())) return '';
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes());
  }

  function fmtUptime(sec) {
    sec = Math.max(0, Number(sec) || 0);
    var h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s2 = Math.floor(sec % 60);
    if (h > 0) return h + ' 小时 ' + m + ' 分';
    if (m > 0) return m + ' 分 ' + s2 + ' 秒';
    return s2 + ' 秒';
  }

  function fmtTime(ts) {
    if (!ts) return '';
    var d = new Date(ts);
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' +
      pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
  }

  function fmtShort(ts) {
    if (!ts) return '—';
    var d = new Date(ts);
    return pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
  }

  function ago(ts) {
    if (!ts) return '还没有访问过';
    var diff = Date.now() - ts;
    if (diff < 0) diff = 0;
    if (diff < 60 * 1000) return '刚刚';
    if (diff < 3600 * 1000) return Math.floor(diff / 60000) + ' 分钟前';
    if (diff < 86400 * 1000) return Math.floor(diff / 3600000) + ' 小时前';
    return fmtShort(ts);
  }

  function encodePath(p) {
    return String(p || '').split('/').map(function (seg) { return encodeURIComponent(seg); }).join('/');
  }

  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }

  function isPattern(text) {
    var parts = String(text || '').trim().split('.');
    if (parts.length !== 4) return false;
    for (var i = 0; i < parts.length; i++) {
      var p = parts[i];
      if (p === '*') continue;
      if (!/^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)$/.test(p)) return false;
    }
    return true;
  }

  function showError(el, msg) {
    if (!el) return;
    if (msg) { el.textContent = msg; el.hidden = false; }
    else { el.textContent = ''; el.hidden = true; }
  }

  var toastTimer = null;
  function showToast(msg, isError) {
    var el = $('toast');
    el.textContent = msg;
    el.className = 'toast' + (isError ? ' is-error' : '');
    el.hidden = false;
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.hidden = true; }, 2800);
  }

  function copyText(text, btn) {
    function done() {
      if (!btn) return;
      var old = btn.getAttribute('data-old-text') || btn.textContent;
      btn.setAttribute('data-old-text', old);
      btn.textContent = '已复制';
      setTimeout(function () { btn.textContent = old; }, 1300);
    }
    if (navigator.clipboard && window.isSecureContext) {
      navigator.clipboard.writeText(text).then(done, function () { fallbackCopy(text, done); });
    } else {
      fallbackCopy(text, done);
    }
  }

  function fallbackCopy(text, onDone) {
    try {
      var ta = document.createElement('textarea');
      ta.value = text;
      ta.setAttribute('readonly', '');
      ta.style.position = 'fixed';
      ta.style.left = '-9999px';
      document.body.appendChild(ta);
      ta.select();
      var ok = document.execCommand('copy');
      document.body.removeChild(ta);
      if (ok) onDone(); else showToast('复制失败，请长按地址手动复制', true);
    } catch (_) {
      showToast('复制失败，请长按地址手动复制', true);
    }
  }

  // ---------------------------------------------------------------------
  // API
  // ---------------------------------------------------------------------

  function api(path, body) {
    var init = { credentials: 'same-origin', headers: {} };
    if (body !== undefined && body !== null) {
      init.method = 'POST';
      init.headers['Content-Type'] = 'application/x-www-form-urlencoded; charset=utf-8';
      var p = new URLSearchParams();
      Object.keys(body).forEach(function (k) {
        var v = body[k];
        if (v !== undefined && v !== null) p.append(k, String(v));
      });
      init.body = p.toString();
    }
    return fetch('/admin/api/' + path, init).catch(function () {
      throw { network: true, message: '无法连接服务，请确认手机上的「轻页」仍在运行。' };
    }).then(function (res) {
      return res.json().catch(function () { return null; }).then(function (json) {
        if (!res.ok) {
          throw {
            status: res.status,
            auth: !!(json && json.auth),
            totp: !!(json && json.totp),
            message: (json && json.error) || ('请求失败（' + res.status + '）')
          };
        }
        return json || {};
      });
    });
  }

  function handleAuthError(e) {
    if (e && (e.auth || e.status === 401)) {
      showLogin('登录已失效，请重新登录。');
      return true;
    }
    return false;
  }

  // ---------------------------------------------------------------------
  // Views & routing
  // ---------------------------------------------------------------------

  function showView(which) {
    $('loginView').hidden = which !== 'login';
    $('dashboardView').hidden = which !== 'dash';
    $('stoppedView').hidden = which !== 'stopped';
    window.scrollTo(0, 0);
  }

  function showLogin(notice) {
    var tf = $('loginTotpField');
    if (tf) {
      // keep the field visible only when the last login attempt reported TOTP is enabled
      if (!tf.hidden && !S.keepTotp) tf.hidden = true;
    }
    S.restartSeq++;
    stopLive();
    closeModal();
    stopPingPolling();
    S.state = null;
    S.logs = null;
    S.audit = null;
    S.dataCollections = null;
    S.dataCollection = '';
    S.dataExpanded = {};
    showView('login');
    showError($('loginError'), '');
    var n = $('loginNotice');
    if (notice) { n.textContent = notice; n.hidden = false; } else { n.textContent = ''; n.hidden = true; }
    $('loginPass').value = '';
    var user = $('loginUser');
    setTimeout(function () { (user.value ? $('loginPass') : user).focus(); }, 438);
  }

  function showStopped() {
    S.restartSeq++;
    stopLive();
    closeModal();
    showView('stopped');
    $('retryHint').hidden = true;
    $('retryConnectBtn').disabled = false;
    $('retryConnectBtn').textContent = '重新连接后台';
  }

  function enterDashboard() {
    showView('dash');
    return loadState();
  }

  function loadState() {
    return api('state').then(function (st) {
      S.state = st;
      renderAll();
      return st;
    }).catch(function (e) {
      if (handleAuthError(e)) return;
      if (e.network) { showStopped(); return; }
      showToast(e.message || '加载失败', true);
    });
  }

  // ---------------------------------------------------------------------
  // 2.7.0 Site password gate log
  // ---------------------------------------------------------------------

  function loadGate() {
    if (!S.state) return Promise.resolve();
    var seq = ++S.gateSeq;
    var params = new URLSearchParams();
    params.set('limit', val('gateLimit') || '200');
    var site = val('gateSite'); if (site) params.set('site', site);
    var result = val('gateResult'); if (result) params.set('result', result);
    var q = val('gateSearch'); if (q) params.set('q', q);
    if ($('gateList')) $('gateList').innerHTML = '<div class="empty">正在加载密码记录…</div>';
    return api('sitegate/logs?' + params.toString()).then(function (res) {
      if (seq !== S.gateSeq) return;
      S.gate = res;
      renderGate();
    }).catch(function (e) {
      if (seq !== S.gateSeq) return;
      if (!handleAuthError(e) && $('gateList')) $('gateList').innerHTML = '<div class="empty">加载失败：' + esc((e && e.message) || '未知错误') + '</div>';
    });
  }

  function renderGate() {
    var res = S.gate;
    if (!res) return;
    var sel = $('gateSite');
    if (sel) {
      var cur = sel.value;
      var sites = res.sites || [];
      sel.innerHTML = '<option value="">全部站点</option>' + sites.map(function (s) {
        return '<option value="' + esc(s.id) + '">' + esc(s.title || s.slug || s.id) + '（/' + esc(s.slug || s.id) + '/）</option>';
      }).join('');
      if (cur && sites.some(function (s) { return s.id === cur || s.slug === cur; })) sel.value = cur;
    }
    var st = res.stats || {};
    if ($('gateCountText')) $('gateCountText').textContent = '匹配 ' + fmtNum(res.matched || 0) + ' 条 · 共 ' + fmtNum(st.total || 0) + ' 条';
    if ($('gateStats')) {
      $('gateStats').innerHTML =
        '<span class="pill pill-green">解锁成功 ' + fmtNum(st.ok || 0) + '</span>' +
        '<span class="pill pill-red">密码错误 ' + fmtNum(st.fail || 0) + '</span>' +
        '<span class="pill pill-gold">被临时锁定 ' + fmtNum(st.locked || 0) + '</span>' +
        '<span class="pill pill-soft">打开密码页 ' + fmtNum(st.view || 0) + '</span>' +
        '<span class="pill pill-plain">独立 IP ' + fmtNum(st.uniqueIps || 0) + '</span>';
    }
    var entries = res.entries || [];
    if (!entries.length) {
      $('gateList').innerHTML = '<div class="empty">还没有密码输入记录。给任意站点设置访问口令后，访客打开站点并尝试输入密码时，这里就会出现记录。</div>';
      return;
    }
    function cls(r) {
      if (r === 'ok') return 'pill-green';
      if (r === 'fail') return 'pill-red';
      if (r === 'locked') return 'pill-gold';
      return 'pill-soft';
    }
    $('gateList').innerHTML = entries.map(function (e) {
      var extra = '';
      if (e.passLen > 0) extra += ' · 输入密码长度 ' + esc(e.passLen) + ' 位';
      return '<div class="simple-item"><div class="simple-main">' +
        '<div class="simple-title">' + esc(e.title || e.slug || '站点') + ' <span class="muted" style="font-weight:400">/' + esc(e.slug || '') + '/</span> ' +
          '<span class="pill ' + cls(e.result) + '">' + esc(e.resultText || e.result) + '</span></div>' +
        '<div class="simple-sub">' + esc(e.reason || '') + '</div>' +
        '<div class="simple-sub">时间 ' + esc(e.timeText || '') + ' · 来源 IP <code>' + esc(e.ip || '未知') + '</code>' + extra + ' · 路径 <code>' + esc(e.path || '') + '</code></div>' +
        '<div class="simple-sub muted">浏览器标识：' + esc(e.ua || '（未提供）') + '</div>' +
        '</div></div>';
    }).join('');
  }

  // ---------------------------------------------------------------------
  // 2.6.0 One-click public deployment (GitHub Pages)
  // ---------------------------------------------------------------------

  function deployBytes(n) {
    n = Number(n) || 0;
    if (n >= 1048576) return (n / 1048576).toFixed(1) + ' MB';
    if (n >= 1024) return Math.round(n / 1024) + ' KB';
    return n + ' B';
  }

  function loadDeploy() {
    if (!S.state) return Promise.resolve();
    var seq = ++S.deploySeq;
    return api('deploy/state').then(function (r) {
      if (seq !== S.deploySeq) return;
      S.deploy = r || { github: {}, history: [] };
      renderDeploy();
    }).catch(function (e) {
      if (handleAuthError(e)) return;
      if (e && e.network) return;
    });
  }

  function deployStatusPill(rec) {
    var st = (rec.status || '').toLowerCase();
    if (st === 'built') return '<span class="pill pill-green">已上线</span>';
    if (st === 'building') return '<span class="pill pill-gold">构建中</span>';
    if (st === 'queued') return '<span class="pill pill-blue">排队中</span>';
    if (st === 'errored') return '<span class="pill pill-red">构建失败</span>';
    return '<span class="pill pill-soft">' + esc(st || '未知') + '</span>';
  }

  var DEPLOY_PROVIDERS = {
    github: {
      label: 'GitHub Pages',
      desc: '连接 GitHub 后，站点会推送到一个公开仓库并开启 GitHub Pages，公网链接形如 https://用户名.github.io/仓库名/ 。',
      tokenLabel: 'GitHub 令牌（Personal Access Token，需带 repo 权限）',
      placeholder: 'ghp_… 或 github_pat_…',
      hint: '还没有令牌？点“打开 GitHub 生成令牌”：先登录或注册 GitHub，在 Token 页面勾选 repo 后点底部的 Generate token，复制生成的令牌粘贴到这里即可。',
      link: 'https://github.com/settings/tokens/new?scopes=repo&description=LanPage',
      linkText: '打开 GitHub 生成令牌',
      targetLabel: '仓库名（默认“站点路径-site”；同名的轻页仓库会更新为新版本，不会覆盖别人的仓库）',
      targetPlaceholder: '例如 my-site',
      uploadHint: '每次部署都是完整快照：隐藏文件（.git、.env 等）和密钥文件不会上传；单文件 ≤ 20MB、总共 ≤ 45MB、最多 1500 个文件。首次部署后通常 1–3 分钟生效。',
      privateRow: true
    },
    cloudflare: {
      label: 'Cloudflare Pages',
      desc: '连接 Cloudflare 后，站点会以 Direct Upload 方式直接上传到 Cloudflare Pages（无需连 Git 仓库），公网链接形如 https://项目名.pages.dev/ ，国内访问通常比 GitHub Pages 稳定。',
      tokenLabel: 'Cloudflare API 令牌（需带 Account → Cloudflare Pages → Edit 与 Account → Account Settings → Read 权限）',
      placeholder: '粘贴 Cloudflare API Token',
      hint: '还没有令牌？点“打开 Cloudflare 创建令牌”→ 登录或注册 Cloudflare → 创建 API 令牌（Custom token）：权限选 Account → Cloudflare Pages → Edit 和 Account → Account Settings → Read → 创建后复制令牌粘贴到这里。Account ID 留空会自动选择令牌下的第一个账户。',
      link: 'https://dash.cloudflare.com/profile/api-tokens',
      linkText: '打开 Cloudflare 创建令牌',
      targetLabel: 'Cloudflare Pages 项目名（只能用小写字母、数字、连字符；链接为 https://项目名.pages.dev/；同名项目会更新为最新版本）',
      targetPlaceholder: '例如 my-site',
      uploadHint: '每次部署都是完整快照：隐藏文件和密钥文件不会上传；单文件 ≤ 20MB、总共 ≤ 45MB、最多 1500 个文件。上传完成后通常几秒到 1 分钟生效。',
      privateRow: false
    },
    netlify: {
      label: 'Netlify',
      desc: '连接 Netlify 后，站点会直接上传到一个 Netlify 站点，公网链接形如 https://站点名.netlify.app/ 。',
      tokenLabel: 'Netlify 个人访问令牌（Personal access token）',
      placeholder: '粘贴 Netlify 令牌',
      hint: '还没有令牌？点“打开 Netlify 生成令牌”→ 登录或注册 Netlify → 在 Personal access tokens 页面点 New access token → 复制生成的令牌粘贴到这里。',
      link: 'https://app.netlify.com/user/applications#personal-access-tokens',
      linkText: '打开 Netlify 生成令牌',
      targetLabel: 'Netlify 站点名（只能用小写字母、数字、连字符；链接为 https://站点名.netlify.app/；同名站点会更新为最新版本）',
      targetPlaceholder: '例如 my-site',
      uploadHint: '每次部署都是完整快照：隐藏文件和密钥文件不会上传；单文件 ≤ 20MB、总共 ≤ 45MB、最多 1500 个文件。上传完成后通常几秒到 1 分钟生效。',
      privateRow: false
    }
  };

  function deployProviderLabel(pv) {
    return (DEPLOY_PROVIDERS[pv] && DEPLOY_PROVIDERS[pv].label) || pv || 'GitHub Pages';
  }

  function renderDeployProviderForm() {
    var d = S.deploy || {};
    var accounts = d.accounts || {};
    var pv = DEPLOY_PROVIDERS[S.deployProvider] ? S.deployProvider : 'github';
    S.deployProvider = pv;
    var meta = DEPLOY_PROVIDERS[pv];
    var a = accounts[pv] || {};
    var sel = $('deployProvider');
    if (sel) sel.value = pv;
    if ($('deployProviderDesc')) $('deployProviderDesc').textContent = meta.desc;
    if ($('deployTokenLabel')) $('deployTokenLabel').textContent = meta.tokenLabel;
    if ($('deployToken')) $('deployToken').setAttribute('placeholder', meta.placeholder);
    if ($('deployTokenHint')) $('deployTokenHint').textContent = meta.hint;
    if ($('deployTokenLink')) { $('deployTokenLink').setAttribute('href', meta.link); $('deployTokenLink').textContent = meta.linkText; }
    if ($('deployAccountIdField')) $('deployAccountIdField').hidden = !(pv === 'cloudflare' && !a.connected);
    if ($('deployConnectBtn')) $('deployConnectBtn').hidden = !!a.connected;
    if ($('deployTokenField')) $('deployTokenField').hidden = !!a.connected;
    if ($('deployTokenLink')) $('deployTokenLink').hidden = !!a.connected;
    if ($('deployTokenHint')) $('deployTokenHint').hidden = !!a.connected;
    if ($('deployDisconnectBtn')) $('deployDisconnectBtn').hidden = !a.connected;
    if ($('deployTargetLabel')) $('deployTargetLabel').textContent = meta.targetLabel;
    if ($('deployRepo')) $('deployRepo').setAttribute('placeholder', meta.targetPlaceholder || '例如 my-site');
    if ($('deployUploadHint')) $('deployUploadHint').textContent = meta.uploadHint;
    if ($('deployPrivateRow')) $('deployPrivateRow').hidden = !meta.privateRow;
    if ($('deployBtn')) $('deployBtn').textContent = a.connected ? ('一键上传并部署到 ' + meta.label) : '一键上传并部署';
  }

  function renderDeploy() {
    var d = S.deploy;
    if (!d) return;
    var accounts = d.accounts || {};
    if (!accounts.github && d.github) accounts.github = { connected: !!d.github.connected, login: d.github.login || '' };
    var pv = DEPLOY_PROVIDERS[S.deployProvider] ? S.deployProvider : 'github';
    var order = ['github', 'cloudflare', 'netlify'];
    var connectedCount = order.filter(function (k) { return accounts[k] && accounts[k].connected; }).length;
    var pill = $('deployAccountPill');
    if (pill) {
      pill.textContent = connectedCount ? ('已连接 ' + connectedCount + '/' + order.length) : '未连接';
      pill.className = 'pill ' + (connectedCount ? 'pill-green' : 'pill-plain');
    }
    var box = $('deployAccountBox');
    if (box) {
      box.innerHTML = order.map(function (k) {
        var a = accounts[k] || {};
        var meta = DEPLOY_PROVIDERS[k];
        if (a.connected) {
          var extra = '';
          if (k === 'cloudflare' && a.detail) extra = ' · Account ID ' + esc(String(a.detail).slice(0, 8)) + '…';
          if (k === 'netlify' && a.detail) extra = ' · ' + esc(a.detail);
          return '<div class="simple-item"><div class="simple-main"><div class="simple-title">' + esc(meta.label) + ' <span class="pill pill-green">已连接</span></div>' +
            '<div class="simple-sub">账号 ' + esc(a.login || '') + (a.name && a.name !== a.login ? '（' + esc(a.name) + '）' : '') + extra +
            ' · 令牌 ' + esc(a.hint || '已保存') + ' · 保存在本机 App 私有目录</div></div></div>';
        }
        return '<div class="simple-item"><div class="simple-main"><div class="simple-title">' + esc(meta.label) + ' <span class="pill pill-plain">未连接</span></div>' +
          '<div class="simple-sub">' + (k === pv ? '在下方粘贴令牌并点“验证并连接”即可启用。' : '在上面选择该平台后，在下方粘贴令牌连接。') + '</div></div></div>';
      }).join('');
    }
    renderDeployProviderForm();

    // site picker
    var sites = (S.state && S.state.sites) || [];
    var sel = $('deploySite');
    if (sel) {
      if (S.deploySiteId && !sites.some(function (s) { return s.id === S.deploySiteId; })) S.deploySiteId = '';
      if (!S.deploySiteId && sites.length) S.deploySiteId = sites[0].id;
      sel.innerHTML = sites.map(function (s) {
        var label = (s.title || s.slug || s.id) + '（/' + (s.slug || s.id) + '/）';
        return '<option value="' + esc(s.id) + '"' + (s.id === S.deploySiteId ? ' selected' : '') + '>' + esc(label) + '</option>';
      }).join('') || '<option value="">还没有站点</option>';
      var cur = sites.filter(function (s) { return s.id === S.deploySiteId; })[0];
      var repoInput = $('deployRepo');
      if (repoInput && repoInput.getAttribute('data-auto') !== '0') {
        repoInput.value = cur ? ((cur.slug || cur.id) + '-site') : '';
      }
    }

    // history
    var hist = d.history || [];
    var wrap = $('deployHistory');
    if ($('deployHistoryCount')) $('deployHistoryCount').textContent = String(hist.length);
    if ($('deployLatestPill')) {
      if (hist.length) {
        var top = hist[0];
        $('deployLatestPill').textContent = '最近部署：' + (top.title || top.slug || top.repo);
      } else {
        $('deployLatestPill').textContent = '未部署';
      }
    }
    if (wrap) {
      if (!hist.length) {
        wrap.innerHTML = '<p class="hint">还没有部署记录。连接任一平台后在上方选择站点，点“一键上传并部署”即可得到公开链接。</p>';
      } else {
        wrap.innerHTML = hist.map(function (r) {
          var url = r.url || '';
          var plabel = deployProviderLabel(r.provider);
          var kind = r.provider === 'github' ? '仓库' : (r.provider === 'cloudflare' ? '项目' : '站点');
          return '<div class="simple-item" data-deploy-id="' + esc(r.id) + '" data-provider="' + esc(r.provider || '') + '">' +
            '<div class="simple-main">' +
              '<div class="simple-title">' + esc(r.title || r.slug || '站点') + ' <span class="pill pill-soft">' + esc(plabel) + '</span> ' + deployStatusPill(r) + '</div>' +
              '<div class="simple-sub">' + kind + ' <code>' + esc(r.repo || '') + '</code>' +
                (r.provider === 'github' ? ' · 分支 ' + esc(r.branch || 'main') : '') +
                (r.commit ? ' · ' + (r.provider === 'github' ? '提交 ' : '部署 ') + esc(String(r.commit).slice(0, 7)) : '') + ' · ' + esc(r.timeText || '') + '</div>' +
              '<div class="simple-sub">公开链接：<a href="' + esc(url) + '" target="_blank" rel="noopener"><code>' + esc(url) + '</code></a></div>' +
              '<div class="simple-sub">' + esc(r.statusText || '') + '</div>' +
              '<div class="actions-row">' +
                '<button class="btn btn-ghost btn-sm" type="button" data-deploy-act="copy" data-url="' + esc(url) + '">复制链接</button>' +
                '<a class="btn btn-ghost btn-sm" href="' + esc(url) + '" target="_blank" rel="noopener">打开站点</a>' +
                '<button class="btn btn-ghost btn-sm" type="button" data-deploy-act="refresh" data-id="' + esc(r.id) + '">刷新状态</button>' +
                '<button class="btn btn-danger btn-sm" type="button" data-deploy-act="delete" data-id="' + esc(r.id) + '">删除记录</button>' +
              '</div>' +
            '</div></div>';
        }).join('');
      }
    }
  }

  function activateTab(name) {
    S.tab = name;
    var tabs = document.querySelectorAll('#navTabs .tab');
    for (var i = 0; i < tabs.length; i++) {
      var active = tabs[i].getAttribute('data-tab') === name;
      tabs[i].classList.toggle('is-active', active);
      tabs[i].setAttribute('aria-selected', active ? 'true' : 'false');
    }
    var panels = document.querySelectorAll('.panel');
    for (var j = 0; j < panels.length; j++) panels[j].classList.toggle('is-active', panels[j].id === 'panel-' + name);
    window.scrollTo(0, 0);
    if (name === 'logs') { loadLogs(); startLive(); } else { stopLive(); }
    if (name === 'audit') loadAudit();
    if (name === 'data') { ensureDataSite(); loadData(); loadDataStats(); }
    if (name === 'deploy') loadDeploy();
    if (name === 'gate') loadGate();
    if (name === 'settings') loadAccounts();
    if (name === 'tools') { updateToolsPanel(); startPingPolling(); } else { stopPingPolling(); }
    syncMobileActive(name);
    closeMobileDrawer();
  }

  // ---------------------------------------------------------------------
  // 2.9.0 accounts (multi-account + roles)
  // ---------------------------------------------------------------------

  function loadAccounts() {
    var box = $('accountsList');
    if (!box || !S.state) return;
    if (S.state.role !== 'admin') {
      box.innerHTML = '<div class="empty">仅管理员账号可以查看和管理后台账号。</div>';
      return;
    }
    api('accounts').then(function (r) {
      S.accounts = r;
      renderAccounts(r);
    }).catch(function (e) {
      if (!handleAuthError(e)) box.innerHTML = '<div class="empty">加载账号失败：' + esc((e && e.message) || '未知错误') + '</div>';
    });
  }

  function renderAccounts(r) {
    var box = $('accountsList');
    if (!box) return;
    var list = (r && r.accounts) || [];
    var html = list.map(function (a) {
      var badge = a.primary
        ? '<span class="pill pill-green">主管理员</span>'
        : (a.role === 'admin' ? '<span class="pill pill-blue">管理员</span>' : '<span class="pill pill-soft">普通用户（只读）</span>');
      var sub = '最近登录：' + (a.lastLoginText || '从未登录') + (a.createdText ? ' · 创建于 ' + a.createdText : '');
      var actions = '';
      if (!a.primary && S.state.role === 'admin') {
        actions = '<div class="simple-actions">' +
          '<button class="btn btn-ghost btn-sm" type="button" data-acct-role="' + esc(a.user) + '" data-role="' + (a.role === 'admin' ? 'user' : 'admin') + '">' + (a.role === 'admin' ? '降为普通用户' : '升为管理员') + '</button>' +
          '<button class="btn btn-danger-soft btn-sm" type="button" data-acct-del="' + esc(a.user) + '">删除</button></div>';
      }
      return '<div class="simple-item"><div class="simple-main"><div class="simple-title">' + esc(a.user) + ' ' + badge + '</div><div class="simple-sub">' + esc(sub) + '</div></div>' + actions + '</div>';
    }).join('');
    if (!r || !r.multiAccount) html += '<div class="empty">当前环境为单账号模式，仅支持主管理员登录。</div>';
    box.innerHTML = html || '<div class="empty">还没有账号</div>';
  }

  // ---------------------------------------------------------------------
  // 2.9.0 network tools (speedtest & IP/port diagnostics)
  // ---------------------------------------------------------------------

  function updateToolsPanel() {
    if (!$('toolsSpeedState') || !S.state) return;
    loadNas();
    loadFirewall();
    loadPing();
    startPingPolling();
    loadDistanceDevices();
    var on = !!(S.state.server && S.state.server.speedtestEnabled);
    $('toolsSpeedState').textContent = on ? '测速页已开启' : '测速页未开启';
    var link = $('toolsSpeedLink');
    if (link) { link.style.opacity = on ? '1' : '.55'; link.textContent = on ? '打开测速页 /speedtest' : '/speedtest（尚未开启）'; }
    var enableBtn = $('toolsSpeedEnableBtn');
    var disableBtn = $('toolsSpeedDisableBtn');
    if (enableBtn) enableBtn.hidden = on;
    if (disableBtn) disableBtn.hidden = !on;
    var hint = $('toolsSpeedHint');
    if (hint) hint.textContent = on ? '把下面的 /speedtest 链接发给同一 Wi-Fi 下的设备，对方打开即可测试它到本机的下载、上传速度和延迟。' : '测速页默认关闭（防止被陌生设备刷流量）。点「一键开启测速页」即可启用，之后可随时关闭。';
  }

  // ---- 3.0.0 NAS mode (LAN file server) ----
  function loadNas() {
    if (!$('nasState')) return;
    api('nas').then(function (r) {
      S.nas = r;
      renderNas();
    }).catch(function (e) {
      if (!handleAuthError(e)) $('nasState').textContent = '读取失败';
    });
  }
  function renderNas() {
    var r = S.nas || {};
    var on = !!r.enabled;
    var pill = $('nasState');
    if (pill) { pill.textContent = on ? 'NAS 已开启' : 'NAS 未开启'; pill.className = 'pill ' + (on ? 'pill-green' : 'pill-soft'); }
    if ($('nasFolderPath')) $('nasFolderPath').textContent = r.path || '—';
    var link = $('nasLink');
    if (link) { link.style.opacity = on ? '1' : '.5'; link.textContent = on ? (location.origin + '/nas/') : '/nas/（开启后可用）'; }
    if ($('nasEnableBtn')) $('nasEnableBtn').hidden = on;
    if ($('nasDisableBtn')) $('nasDisableBtn').hidden = !on;
  }
  function setNasEnabled(enable) {
    var btn = $(enable ? 'nasEnableBtn' : 'nasDisableBtn');
    if (btn) btn.disabled = true;
    api('nas/save', { enabled: enable ? '1' : '0' }).then(function (r) {
      if (btn) btn.disabled = false;
      S.nas = r; renderNas();
      showToast(enable ? 'NAS 模式已开启：同一 Wi-Fi 设备可打开 /nas/ 登录使用' : 'NAS 模式已关闭');
      loadState();
    }).catch(function (e) {
      if (btn) btn.disabled = false;
      if (!handleAuthError(e)) showToast((e && e.message) || '操作失败', true);
    });
  }

  function setSpeedtestEnabled(enable) {
    var btn = $(enable ? 'toolsSpeedEnableBtn' : 'toolsSpeedDisableBtn');
    if (btn) btn.disabled = true;
    return api('settings/advanced', { speedtestEnabled: enable ? '1' : '0' }).then(function () {
      if (btn) btn.disabled = false;
      showToast(enable ? '测速页已开启，可以打开 /speedtest 了' : '测速页已关闭');
      return loadState();
    }).catch(function (e) {
      if (btn) btn.disabled = false;
      if (!handleAuthError(e)) showToast((e && e.message) || '操作失败', true);
    });
  }

  function runNetDiag() {
    var box = $('netdiagResult');
    var btn = $('netdiagRunBtn');
    if (!box || !btn) return;
    var ports = val('netdiagPorts');
    var seq = ++S.netdiagSeq;
    btn.disabled = true;
    box.innerHTML = '<div class="empty">正在检测，请稍候（最多几秒）…</div>';
    var q = ports ? ('?ports=' + encodeURIComponent(ports)) : '';
    api('netdiag' + q).then(function (r) {
      btn.disabled = false;
      if (seq !== S.netdiagSeq) return;
      S.netdiag = r;
      renderNetDiag(r);
    }).catch(function (e) {
      btn.disabled = false;
      if (seq !== S.netdiagSeq) return;
      if (!handleAuthError(e)) box.innerHTML = '<div class="empty">检测失败：' + esc((e && e.message) || '未知错误') + '</div>';
    });
  }

  function renderNetDiag(r) {
    var box = $('netdiagResult');
    if (!box) return;
    var ips = r.ips || [];
    var html = '<p class="hint">检测时间：' + esc(fmtTime(r.time)) + ' · 当前 HTTP 服务端口：<strong>' + esc(r.boundPort) + '</strong>' +
      (r.httpsEnabled ? (' · HTTPS 端口：<strong>' + esc(r.httpsPort) + '</strong>') : '') + '</p>';
    ips.forEach(function (ip) {
      var rows = (r.probes || []).filter(function (p) { return p.ip === ip; }).map(function (p) {
        var tag, cls;
        if (p.open && p.lanpage) { tag = '✓ 轻页服务'; cls = 'diag-ok'; }
        else if (p.open) { tag = '○ 其他服务'; cls = 'diag-warn'; }
        else { tag = '✗ 未开放'; cls = 'diag-bad'; }
        return '<tr><td>' + esc(p.port) + '</td><td class="' + cls + '">' + tag + '</td><td>' + (p.open && p.latencyMs >= 0 ? esc(p.latencyMs) + ' ms' : '—') + '</td><td>' + esc(p.detail || '') + '</td></tr>';
      }).join('');
      var noPort;
      if ((r.noPortOkIps || []).indexOf(ip) >= 0) {
        noPort = '<div class="diag-line diag-ok">✓ 不带端口号可直接访问：在浏览器输入 http://' + esc(ip) + '/ 即可打开轻页（80 端口正在提供轻页服务）。</div>';
      } else if ((r.noPortUsedByOtherIps || []).indexOf(ip) >= 0) {
        noPort = '<div class="diag-line diag-warn">✗ 80 端口被其他程序占用，不是轻页；请访问 http://' + esc(ip) + ':' + esc(r.boundPort) + '/（带端口号）。</div>';
      } else {
        noPort = '<div class="diag-line diag-bad">✗ 不能省略端口号：80 端口未开放。请访问 http://' + esc(ip) + ':' + esc(r.boundPort) + '/ ，或在设置里把服务端口改为 80。</div>';
      }
      html += '<div class="diag-ip"><h3>' + esc(ip) + '</h3>' + noPort +
        '<table class="diag-table"><thead><tr><th>端口</th><th>检测结果</th><th>延迟</th><th>说明</th></tr></thead><tbody>' + rows + '</tbody></table></div>';
    });
    box.innerHTML = html;
  }

  // ---------------------------------------------------------------------
  // 0.0.2 firewall / ping / LAN distance
  // ---------------------------------------------------------------------

  function fmtNum(v, digits) {
    if (v === null || v === undefined || v === '' || isNaN(Number(v))) return '—';
    return Number(v).toFixed(digits === undefined ? 2 : digits);
  }

  function fmtMeters(m) {
    if (m === null || m === undefined || isNaN(Number(m))) return '—';
    var v = Number(m);
    if (v >= 1000) return (v / 1000).toFixed(2) + ' 公里';
    if (v >= 10) return v.toFixed(1) + ' 米';
    return v.toFixed(2) + ' 米';
  }

  function fwTypeLabel(t) {
    return ({ scan: '恶意扫描', rate: '请求洪水', conn: '连接洪水', conn_max: '并发超限', ban: '临时封禁' })[t] || t || '拦截';
  }

  function setReadonlyDisabled(ids) {
    var ro = !S.state || S.state.role !== 'admin';
    ids.forEach(function (id) { var el = $(id); if (el) el.disabled = !!ro; });
  }

  // ---- firewall ----
  function loadFirewall() {
    if (!$('firewallCard')) return;
    api('firewall').then(function (r) {
      S.firewall = r;
      renderFirewall(r);
    }).catch(function (e) {
      if (!handleAuthError(e)) $('firewallState').textContent = '读取失败';
    });
  }

  function renderFirewall(r) {
    if (!$('firewallCard') || !r) return;
    var c = r.config || {};
    var st = r.stats || {};
    var on = !!c.enabled;
    var pill = $('firewallState');
    if (pill) { pill.textContent = on ? '防火墙已启用' : '防火墙已关闭'; pill.className = 'pill ' + (on ? 'pill-green' : 'pill-soft'); }
    var map = { fwStatBlocked: st.blockedTotal, fwStatRate: st.rateBlocked, fwStatConn: st.connectionBlocked, fwStatScan: st.scanBlocked, fwStatMax: st.maxConnBlocked, fwStatBan: st.banTotal, fwStatActive: r.activeConnections, fwStatBans: (r.bans || []).length };
    Object.keys(map).forEach(function (id) { var el = $(id); if (el) el.textContent = map[id] === undefined || map[id] === null ? '—' : String(map[id]); });
    if ($('fwEnabled')) $('fwEnabled').checked = on;
    if ($('fwReq')) $('fwReq').value = c.perIpRequestsPer10s !== undefined ? c.perIpRequestsPer10s : '';
    if ($('fwConn')) $('fwConn').value = c.perIpConnectionsPer10s !== undefined ? c.perIpConnectionsPer10s : '';
    if ($('fwMaxConn')) $('fwMaxConn').value = c.maxTotalConnections !== undefined ? c.maxTotalConnections : '';
    if ($('fwBanMin')) $('fwBanMin').value = c.banMinutes !== undefined ? c.banMinutes : '';
    setReadonlyDisabled(['fwEnabled', 'fwReq', 'fwConn', 'fwMaxConn', 'fwBanMin', 'pingTarget', 'pingCount', 'distanceIp', 'distanceMedium', 'distanceBaseline', 'distanceCount']);
    var bans = r.bans || [];
    var bansBox = $('fwBans');
    if (bansBox) {
      bansBox.innerHTML = bans.length ? bans.map(function (b) {
        var src = b.source === 'manual' ? '手动封禁' : '防火墙自动封禁';
        var action = (!S.state || S.state.role === 'admin') ? '<div class="simple-actions"><button class="btn btn-ghost btn-sm" type="button" data-fw-unban="' + esc(b.ip) + '">解除封禁</button></div>' : '';
        return '<div class="simple-item fw-event"><div class="simple-main"><div class="simple-title">' + esc(b.ip) + ' <span class="pill ' + (b.source === 'manual' ? 'pill-gold' : 'pill-red') + '">' + src + '</span></div>' +
          '<div class="simple-sub">解封时间：' + esc(fmtTime(b.until)) + ' · 命中 ' + esc(String(b.hits || 0)) + ' 次 · ' + esc(b.reason || '') + '</div></div>' + action + '</div>';
      }).join('') : '<div class="empty">暂无封禁记录。</div>';
    }
    var events = r.events || [];
    var evBox = $('fwEvents');
    if (evBox) {
      evBox.innerHTML = events.length ? events.slice(0, 80).map(function (e) {
        var pathTxt = e.path ? (' · <code>' + esc(e.method || '') + ' ' + esc(e.path) + '</code>') : '';
        return '<div class="simple-item fw-event"><div class="simple-main"><div class="simple-title">' + esc(fwTypeLabel(e.type)) + ' · ' + esc(e.action || '拦截') + ' · ' + esc(e.ip) + '</div>' +
          '<div class="simple-sub">' + esc(fmtTime(e.time)) + ' · ' + esc(e.reason || '') + pathTxt + (e.ua ? (' · UA：' + esc(e.ua)) : '') + '</div></div></div>';
      }).join('') : '<div class="empty">暂无拦截事件。</div>';
    }
  }

  function saveFirewall() {
    if (!S.state || S.state.role !== 'admin') { showToast('普通用户只读，不能修改防火墙设置', true); return; }
    var btn = $('fwSaveBtn'); if (btn) btn.disabled = true;
    var body = {
      enabled: $('fwEnabled') && $('fwEnabled').checked ? '1' : '0',
      perIpRequestsPer10s: val('fwReq'),
      perIpConnectionsPer10s: val('fwConn'),
      maxTotalConnections: val('fwMaxConn'),
      banMinutes: val('fwBanMin')
    };
    api('firewall/save', body).then(function () {
      if (btn) btn.disabled = false;
      showToast('防火墙设置已保存并立即生效');
      if ($('firewallMsg')) $('firewallMsg').textContent = '保存成功：' + new Date().toLocaleTimeString();
      loadFirewall();
    }).catch(function (e) {
      if (btn) btn.disabled = false;
      if (!handleAuthError(e)) { if ($('firewallMsg')) $('firewallMsg').textContent = '保存失败：' + (e.message || '未知错误'); showToast(e.message || '保存失败', true); }
    });
  }

  function clearFirewallEvents() {
    if (!S.state || S.state.role !== 'admin') return;
    api('firewall/clear', {}).then(function () { showToast('已清空防火墙拦截事件'); loadFirewall(); }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '操作失败', true); });
  }

  function unbanFirewallIp(ip) {
    if (!S.state || S.state.role !== 'admin') return;
    api('firewall/unban', { ip: ip }).then(function (r) {
      showToast(r && r.removed ? ('已解除封禁：' + ip) : (ip + ' 当前没有封禁记录'));
      loadFirewall();
    }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '操作失败', true); });
  }

  // ---- ping / inbound ping monitor ----
  var pingPollTimer = null;
  var pingLoading = false;

  function startPingPolling() {
    if (pingPollTimer) return;
    pingPollTimer = setInterval(function () {
      if (S.tab === 'tools' && !document.hidden && S.state) loadPing(true);
    }, 2000);
  }
  function stopPingPolling() {
    if (pingPollTimer) { clearInterval(pingPollTimer); pingPollTimer = null; }
  }

  function applyPingMonitor(m) {
    m = m || {};
    var pill = $('pingMonitorState');
    if (pill) {
      if (m.running) { pill.textContent = '正在监听入站 Ping'; pill.className = 'pill pill-green'; }
      else if (m.mode === 'elevating') { pill.textContent = '等待管理员授权…'; pill.className = 'pill pill-gold'; }
      else { pill.textContent = '未监听入站 Ping'; pill.className = 'pill pill-gold'; }
    }
    if ($('pingMonitorMsg')) $('pingMonitorMsg').textContent = (m.message || '—') + (m.mode && m.mode !== 'unavailable' ? ('（模式：' + m.mode + '）') : '');
    var elevate = $('pingElevateBtn');
    if (elevate) elevate.hidden = !!(m.running || m.mode === 'elevating' || !m.canElevate);
    var stopBtn = $('pingStopBtn');
    if (stopBtn) stopBtn.hidden = !(m.running || m.mode === 'elevating');
    var restartBtn = $('pingRestartBtn');
    if (restartBtn) restartBtn.hidden = !!(m.mode === 'elevating');
  }

  function loadPing(silent) {
    if (!$('pingCard')) return;
    if (pingLoading) return;
    pingLoading = true;
    api('ping?limit=80').then(function (r) {
      pingLoading = false;
      S.ping = r;
      renderPing(r);
    }).catch(function (e) {
      pingLoading = false;
      if (!handleAuthError(e) && !silent) $('pingMonitorState').textContent = '读取失败';
    });
  }

  function renderPing(r) {
    if (!$('pingCard') || !r) return;
    applyPingMonitor(r.monitor || {});
    var all = r.logs || [];
    var inbound = all.filter(function (e) { return e.kind === 'in'; });
    var outbound = all.filter(function (e) { return e.kind !== 'in'; });

    var inBox = $('pingInboundList');
    if (inBox) {
      if (!inbound.length) {
        inBox.innerHTML = '<div class="empty">还没有收到别人 ping 本机的记录。先确认上方监听状态为「正在监听入站 Ping」。</div>';
      } else {
        inBox.innerHTML = inbound.slice(0, 40).map(function (e, idx) {
          var packets = e.packets || 1;
          var fAt = e.firstAt || e.time, lAt = e.lastAt || e.time;
          var badges = '<span class="pill pill-blue">入站 ICMP</span>';
          if (packets > 1) badges += ' <span class="pill pill-gold">连续 ' + esc(String(packets)) + ' 次</span>';
          var sub = '目标 ' + esc(e.target) + ' · 首次到达 ' + esc(fmtTime(fAt)) + (packets > 1 ? (' · 最近到达 ' + esc(fmtTime(lAt))) : '');
          var raw = e.raw ? ('<details class="raw-details"' + (idx < 2 ? ' open' : '') + '><summary>查看收到的 ICMP 请求包解码文本</summary><pre class="ping-pre">' + esc(e.raw) + '</pre></details>') : '';
          return '<div class="ping-log-item kind-in"><div class="ping-box-title">有人 Ping 本机 · 来源 ' + esc(e.clientIp) + ' ' + badges + '</div>' +
            '<div class="ping-box-sub">' + sub + '</div><div class="ping-summary">' + esc(e.summary || '') + '</div>' + raw + '</div>';
        }).join('');
      }
    }

    var box = $('pingLogs');
    if (box) {
      if (!outbound.length) {
        box.innerHTML = '<div class="empty">还没有本机发起的 Ping 记录。</div>';
      } else {
        box.innerHTML = outbound.slice(0, 60).map(function (e) {
          var title = '本工具 Ping · 目标 ' + esc(e.target);
          var badge = e.ok ? '<span class="pill pill-green">成功</span>' : '<span class="pill pill-red">失败</span>';
          var sub = '操作人 ' + esc(e.operator || '—') + ' · 来源 IP ' + esc(e.clientIp || '—') + ' · ' + esc(fmtTime(e.time));
          var raw = e.raw ? ('<details class="raw-details"><summary>查看完整输出文本</summary><pre class="ping-pre">' + esc(e.raw) + '</pre></details>') : '';
          return '<div class="ping-log-item kind-out' + (e.ok ? '' : ' is-bad') + '"><div class="ping-box-title">' + title + badge + '</div>' +
            '<div class="ping-box-sub">' + sub + '</div><div class="ping-summary">' + esc(e.summary || '') + '</div>' + raw + '</div>';
        }).join('');
      }
    }
  }

  function renderPingResult(res) {
    var box = $('pingResult');
    if (!box || !res) return;
    box.hidden = false;
    var ok = !!res.ok;
    var title = '本次 Ping：' + esc(res.target || '') + (ok ? ' <span class="pill pill-green">成功</span>' : ' <span class="pill pill-red">失败</span>');
    var sub = '发送 ' + esc(String(res.sent)) + ' · 接收 ' + esc(String(res.received)) + ' · 丢包 ' + esc(fmtNum(res.lossPct, 1)) + '% · 最小 ' + esc(fmtNum(res.minMs, 2)) + ' ms · 平均 ' + esc(fmtNum(res.avgMs, 2)) + ' ms · 最大 ' + esc(fmtNum(res.maxMs, 2)) + ' ms · 抖动 ' + esc(fmtNum(res.jitterMs, 2)) + ' ms · TTL ' + esc(res.ttl === null || res.ttl === undefined ? '—' : String(res.ttl)) + ' · 耗时 ' + esc(String(res.durationMs || 0)) + ' ms';
    var err = res.error ? ('<div class="ping-summary" style="color:#A24B35;font-weight:700">' + esc(res.error) + '</div>') : '';
    box.innerHTML = '<div class="ping-box ' + (ok ? 'is-ok' : 'is-bad') + '"><div class="ping-box-title">' + title + '</div><div class="ping-box-sub">' + sub + '</div>' + err +
      '<pre class="ping-pre">' + esc(res.raw || '（没有输出）') + '</pre></div>';
  }

  function runPing() {
    if (!S.state || S.state.role !== 'admin') { showToast('普通用户只读，不能执行 Ping 测试', true); return; }
    var target = val('pingTarget');
    if (!target) { showToast('请填写要 Ping 的 IP 或域名，例如 192.168.1.1', true); return; }
    var count = val('pingCount') || '4';
    var btn = $('pingRunBtn'); if (btn) { btn.disabled = true; btn.textContent = 'Ping 中…'; }
    var box = $('pingResult');
    if (box) { box.hidden = false; box.innerHTML = '<div class="empty">正在 Ping ' + esc(target) + '，请稍候…</div>'; }
    api('ping/run', { target: target, count: count }).then(function (r) {
      if (btn) { btn.disabled = false; btn.textContent = '开始 Ping'; }
      renderPingResult(r.result);
      loadPing(true);
    }).catch(function (e) {
      if (btn) { btn.disabled = false; btn.textContent = '开始 Ping'; }
      if (!handleAuthError(e)) {
        if (box) { box.hidden = false; box.innerHTML = '<div class="ping-box is-bad"><div class="ping-box-title">Ping 失败</div><div class="ping-summary">' + esc(e.message || '未知错误') + '</div></div>'; }
        showToast(e.message || 'Ping 失败', true);
      }
    });
  }

  function pingMonitorAction(act) {
    if (!S.state || S.state.role !== 'admin') { showToast('普通用户只读，不能调整入站监听', true); return; }
    if (act === 'elevate') showToast('已请求管理员权限：如系统弹出 UAC / 授权框，请点「是 / 允许」');
    api('ping/monitor', { action: act }).then(function (r) {
      if (r && r.monitor) applyPingMonitor(r.monitor);
      if (act === 'stop') showToast('已停止入站监听');
      else if (act === 'restart') showToast('已重启入站监听');
      loadPing(true);
      if (act === 'elevate') { setTimeout(function () { loadPing(true); }, 1500); setTimeout(function () { loadPing(true); }, 4000); }
    }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '操作失败', true); });
  }

  function clearPingLogs() {
    if (!S.state || S.state.role !== 'admin') return;
    api('ping/clear', {}).then(function () { showToast('已清空 Ping 日志'); loadPing(); }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '操作失败', true); });
  }

  // ---- LAN distance ----
  function loadDistanceDevices() {
    if (!$('distanceIpList')) return;
    api('live?limit=40').catch(function () { return null; }).then(function (r) {
      var seen = {};
      var opts = ['<option value="127.0.0.1">本机回环（0 米）</option>'];
      seen['127.0.0.1'] = true;
      if (r) {
        var all = (r.active || []).concat(r.recent || []);
        all.forEach(function (d) {
          var ip = d && d.ip ? String(d.ip) : '';
          if (!ip || seen[ip]) return;
          if (!/^(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.|169\.254\.|127\.)/.test(ip)) return;
          seen[ip] = true;
          var label = (d.device || '设备') + (d.visitor ? (' · ' + d.visitor) : '') + ' · ' + (d.network || '局域网');
          opts.push('<option value="' + esc(ip) + '">' + esc(label) + '</option>');
        });
      }
      $('distanceIpList').innerHTML = opts.join('');
    });
  }

  function renderDistance(res) {
    var box = $('distanceResult');
    if (!box || !res) return;
    var pill = $('distanceState');
    if (pill) {
      pill.textContent = res.resolvable ? '已估算（非精确）' : (res.distanceMeters === 0 ? '本机 0 米' : '无法分辨');
      pill.className = 'pill ' + (res.resolvable ? 'pill-gold' : 'pill-soft');
    }
    var big = res.distanceMeters === null || res.distanceMeters === undefined ? '—' : fmtMeters(res.distanceMeters);
    var warnCls = res.resolvable ? '' : ' distance-warn';
    var errTxt = res.errorMeters === null || res.errorMeters === undefined ? '—' : ('± ' + fmtMeters(res.errorMeters));
    var maxTxt = res.maxTheoreticalMeters === null || res.maxTheoreticalMeters === undefined ? '—' : ('≤ ' + fmtMeters(res.maxTheoreticalMeters));
    var oneWay = res.oneWayMs === null || res.oneWayMs === undefined ? '—' : (fmtNum(res.oneWayMs, 4) + ' ms');
    var html = '<div class="ping-box ' + (res.resolvable ? 'is-ok' : 'is-bad') + '">' +
      '<div class="distance-hero"><div class="distance-big">' + esc(big) + '</div><div class="distance-confidence">' + esc(res.confidence || '—') + '</div></div>' +
      '<div class="ping-box-sub">目标 ' + esc(res.target || '') + ' · 介质：' + esc(res.mediumLabel || res.medium || '') + ' · 信号速度 ' + esc(String(Math.round(res.signalSpeedMps || 0))) + ' m/s · 基线 ' + esc(fmtNum(res.baselineMs, 3)) + ' ms</div>' +
      '<div class="distance-metrics">' +
        '<div class="live-metric"><span>最小 RTT</span><b>' + esc(fmtNum(res.minMs, 3)) + ' ms</b></div>' +
        '<div class="live-metric"><span>平均 RTT</span><b>' + esc(fmtNum(res.avgMs, 3)) + ' ms</b></div>' +
        '<div class="live-metric"><span>抖动</span><b>' + esc(fmtNum(res.jitterMs, 3)) + ' ms</b></div>' +
        '<div class="live-metric"><span>丢包 / TTL</span><b>' + esc(fmtNum(res.lossPct, 1)) + '% / ' + esc(res.ttl === null || res.ttl === undefined ? '—' : String(res.ttl)) + '</b></div>' +
        '<div class="live-metric"><span>单程传播时间</span><b>' + esc(oneWay) + '</b></div>' +
        '<div class="live-metric"><span>抖动折算误差</span><b>' + esc(errTxt) + '</b></div>' +
        '<div class="live-metric"><span>光速上限</span><b>' + esc(maxTxt) + '</b></div>' +
        '<div class="live-metric"><span>发送 / 接收</span><b>' + esc(String(res.sent)) + ' / ' + esc(String(res.received)) + '</b></div>' +
      '</div>' +
      '<div class="distance-formula"><b>计算公式：</b>' + esc(res.formula || '—') + '</div>' +
      '<div class="distance-formula' + warnCls + '"><b>结果说明：</b>' + esc(res.explanation || '—') + '</div>' +
      (res.raw ? ('<details class="raw-details"><summary>查看原始 ping 输出</summary><pre class="ping-pre">' + esc(res.raw) + '</pre></details>') : '') +
      '</div>';
    box.innerHTML = html;
  }

  function runDistance() {
    if (!S.state || S.state.role !== 'admin') { showToast('普通用户只读，不能执行测距', true); return; }
    var ip = val('distanceIp');
    if (!ip) { showToast('请填写同一局域网内另一台设备的 IP，例如 192.168.1.20', true); return; }
    var btn = $('distanceRunBtn'); if (btn) { btn.disabled = true; btn.textContent = '测量中…'; }
    var box = $('distanceResult');
    if (box) box.innerHTML = '<div class="empty">正在 ping ' + esc(ip) + ' 并计算传播延迟，请稍候…</div>';
    api('distance/measure', {
      ip: ip,
      medium: val('distanceMedium') || 'wifi',
      baselineMs: val('distanceBaseline') || '0',
      count: val('distanceCount') || '6'
    }).then(function (r) {
      if (btn) { btn.disabled = false; btn.textContent = '开始测量'; }
      renderDistance(r.result);
    }).catch(function (e) {
      if (btn) { btn.disabled = false; btn.textContent = '开始测量'; }
      if (!handleAuthError(e)) {
        var msg = (e && e.message) || '未知错误';
        if (box) box.innerHTML = '<div class="ping-box is-bad"><div class="ping-box-title">测距失败</div><div class="ping-summary">' + esc(msg) + '</div></div>';
        showToast(msg, true);
      }
    });
  }

  function renderAll() {
    var st = S.state;
    if (!st) return;
    $('versionText').textContent = 'v' + st.version;
    $('footVersion').textContent = 'v' + st.version;
    var isReadonly = st.role === 'user';
    $('adminUserChip').textContent = (st.adminUser || 'admin') + (isReadonly ? ' · 只读' : ' · 管理员');
    if ($('mobileDrawerUser')) $('mobileDrawerUser').textContent = '当前账号：' + (st.adminUser || 'admin') + ' · ' + (isReadonly ? '普通用户（只读）' : '管理员') + (st.primaryAdminUser ? ' · 主管理员：' + st.primaryAdminUser : '');
    if ($('readonlyBanner')) $('readonlyBanner').hidden = !isReadonly;
    $('dashboardView').classList.toggle('readonly-mode', isReadonly);
    renderOverview();
    renderRuntime();
    renderInsights();
    if (S.tab === 'overview') { loadBackups(); loadSessions(); loadTotp(); loadSelfCheck(); }
    renderSites();
    renderAccess();
    renderHttps();
    renderDataSiteOptions();
    renderLogsSiteOptions();
    renderSettings();
    if (S.tab === 'logs') { loadLogs(); startLive(); } else { stopLive(); }
    if (S.tab === 'audit') loadAudit();
    if (S.tab === 'data') { ensureDataSite(); loadData(); loadDataStats(); }
    if (S.tab === 'deploy') loadDeploy();
    if (S.tab === 'gate') loadGate();
    if (S.tab === 'tools') updateToolsPanel();
    if (S.tab === 'settings') loadAccounts();
  }

  // ---------------------------------------------------------------------
  // Modal
  // ---------------------------------------------------------------------

  function openModal(title, body, buttons) {
    $('toast').hidden = true;
    $('modalTitle').textContent = title;
    var bodyEl = $('modalBody');
    bodyEl.innerHTML = '';
    if (typeof body === 'string') bodyEl.innerHTML = body;
    else if (body) bodyEl.appendChild(body);
    showError($('modalError'), '');
    var actions = $('modalActions');
    actions.innerHTML = '';
    (buttons || []).forEach(function (b) {
      var btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'btn ' + (b.cls || 'btn-ghost');
      btn.textContent = b.label;
      btn.addEventListener('click', function () {
        if (typeof b.onClick === 'function') b.onClick(closeModal, btn);
      });
      actions.appendChild(btn);
    });
    $('modalRoot').hidden = false;
    var firstInput = bodyEl.querySelector('input, select, textarea');
    if (firstInput) setTimeout(function () { try { firstInput.focus(); } catch (_) {} }, 180);
  }

  function closeModal() {
    $('modalRoot').hidden = true;
    $('modalBody').innerHTML = '';
    $('modalActions').innerHTML = '';
  }

  function confirmModal(title, html, confirmLabel, danger, onConfirm) {
    openModal(title, html, [
      { label: '取消', cls: 'btn-ghost', onClick: function (close) { close(); } },
      {
        label: confirmLabel || '确定', cls: danger ? 'btn-danger' : 'btn-primary',
        onClick: function (close, btn) {
          btn.disabled = true;
          Promise.resolve(onConfirm(close)).catch(function (e) {
            btn.disabled = false;
            if (!handleAuthError(e)) showError($('modalError'), e.message || '操作失败');
          });
        }
      }
    ]);
  }

  function val(id) {
    var el = $(id);
    if (!el) return '';
    return el.type === 'checkbox' ? (el.checked ? '1' : '0') : String(el.value == null ? '' : el.value).trim();
  }

  function modalFormVal(id) {
    var el = document.querySelector('#modalBody [data-f="' + id + '"]');
    if (!el) return undefined;
    if (el.type === 'checkbox') return el.checked ? '1' : '0';
    return String(el.value == null ? '' : el.value).trim();
  }

  // ---------------------------------------------------------------------
  // Overview
  // ---------------------------------------------------------------------

  function adminUrls(srv) {
    var out = [];
    function add(ip) {
      var u = 'http://' + ip + ':' + srv.port;
      if (out.indexOf(u) < 0) out.push(u);
    }
    if (srv.bindMode === 'loopback') {
      add('127.0.0.1');
    } else if (srv.bindIp === '0.0.0.0') {
      (srv.ifaces || []).forEach(function (i) { add(i.ip); });
      if (!out.length) add('127.0.0.1');
    } else {
      add(srv.bindIp);
    }
    if (!out.length) add('127.0.0.1');
    return out;
  }

  function httpsUrls(srv) {
    var out = [];
    if (!srv.httpsEnabled) return out;
    adminUrls(srv).forEach(function (u) {
      out.push(u.replace('http://', 'https://').replace(':' + srv.port, ':' + srv.httpsPort));
    });
    return out;
  }

  function allUrls(srv) {
    return adminUrls(srv).concat(httpsUrls(srv));
  }

  function renderOverview() {
    var st = S.state;
    var srv = st.server;
    var stats = st.stats || {};
    var urls = allUrls(srv);
    var box = $('urlList');

    function statusBadge(site) {
      if (site.available === false) return '<span class="pill pill-red">授权失效</span>';
      if (site.maintenance) return '<span class="pill pill-gold">维护中</span>';
      if (!site.enabled) return '<span class="pill pill-plain">已停用</span>';
      if (site.passwordSet) return '<span class="pill pill-gold">有口令</span>';
      return '';
    }

    box.innerHTML = urls.map(function (u) {
      var isHttps = u.indexOf('https://') === 0;
      return '<li><div class="copy-row"><code>' + esc(u) + '</code>' +
        '<span class="pill ' + (isHttps ? 'pill-soft' : 'pill-plain') + '">' + (isHttps ? 'HTTPS' : 'HTTP') + '</span>' +
        '<button class="btn btn-ghost btn-sm" type="button" data-copy="' + esc(u) + '">复制</button></div></li>';
    }).join('');

    var today = stats.today || {};
    $('statTodayReq').textContent = fmtNum(today.requests || 0);
    $('statTodayReqSub').textContent = '累计 ' + fmtNum(stats.totalRequests || 0);
    $('statTodayBlocked').textContent = fmtNum(today.blocked || 0);
    $('statTodayBlockedSub').textContent = '累计 ' + fmtNum(stats.totalBlocked || 0);
    $('statTodayBytes').textContent = fmtBytes(today.bytes || 0);
    $('statTodayBytesSub').textContent = '累计 ' + fmtBytes(stats.totalBytes || 0);
    $('statVisitors').textContent = fmtNum(stats.totalVisitors || 0);

    var sites = st.sites || [];
    var blockedSites = sites.filter(function (s) { return !s.enabled || s.maintenance || s.available === false; }).length;
    var activeTickets = (st.tickets || []).filter(function (t) { return t.active; }).length;
    var items = [
      { label: 'HTTP 服务', value: '端口 ' + srv.port + ' · ' + (srv.bindIp || '0.0.0.0'), cls: 'is-on' },
      {
        label: 'HTTPS', value: srv.httpsEnabled ? (srv.httpsActive ? '运行中 · 端口 ' + srv.httpsPort : '已开启，待重启生效') : '未开启',
        cls: srv.httpsEnabled && srv.httpsActive ? 'is-on' : (srv.httpsEnabled ? 'is-warn' : 'is-off')
      },
      { label: '启动方式', value: STARTUP_LABEL[srv.startupMode] || srv.startupMode, cls: srv.startupMode === 'confirm' ? 'is-on' : 'is-off' },
      { label: '站点', value: sites.length + ' 个' + (blockedSites ? ' · ' + blockedSites + ' 个需注意' : ' · 全部正常'), cls: blockedSites ? 'is-warn' : 'is-on' },
      { label: '全局访问模式', value: srv.visitorMode === 'allowlist' ? '仅访客名单可访问' : '所有设备可访问', cls: srv.visitorMode === 'allowlist' ? 'is-on' : 'is-off' },
      { label: '访客 / 黑名单', value: (st.visitors || []).length + ' 位访客 · ' + (st.blocks || []).length + ' 条黑名单', cls: (st.blocks || []).length ? 'is-warn' : 'is-off' },
      { label: '有效通行券', value: activeTickets + ' 张有效 / 共 ' + (st.tickets || []).length + ' 张', cls: activeTickets ? 'is-on' : 'is-off' },
      { label: '门户', value: srv.portalEnabled ? ('已开启 · ' + (THEME_LABEL[srv.portalTheme] || srv.portalTheme) + '主题') : '已关闭', cls: srv.portalEnabled ? 'is-on' : 'is-off' },
      { label: '限速', value: (srv.globalRateLimit ? srv.globalRateLimit + ' 次/分钟/IP' : '请求不限速') + ' · ' + (srv.storeWriteLimit ? srv.storeWriteLimit + ' 次写入/分钟' : '写入不限速'), cls: srv.globalRateLimit || srv.storeWriteLimit ? 'is-warn' : 'is-off' },
      { label: '登录安全', value: srv.loginMaxFails + ' 次失败锁 ' + srv.loginLockMinutes + ' 分钟 · 会话 ' + srv.sessionTimeoutMinutes + ' 分钟', cls: 'is-on' },
      { label: '点击劫持防护', value: srv.frameProtect ? '已开启（SAMEORIGIN）' : '未开启', cls: srv.frameProtect ? 'is-on' : 'is-warn' },
      { label: '后台审计', value: fmtNum(st.auditCount || 0) + ' 条操作记录', cls: 'is-off' }
    ];
    $('healthGrid').innerHTML = items.map(function (it) {
      return '<div class="health-item ' + it.cls + '"><small>' + esc(it.label) + '</small><strong>' + esc(it.value) + '</strong></div>';
    }).join('');

    var days = stats.days || [];
    var maxReq = 1;
    days.forEach(function (d) { if (d.requests > maxReq) maxReq = d.requests; });
    var totalReq = 0;
    days.forEach(function (d) { totalReq += d.requests; });
    $('trendSummary').textContent = days.length ? ('近 ' + days.length + ' 天共 ' + fmtNum(totalReq) + ' 次请求') : '暂无数据';
    $('trendBars').innerHTML = days.length ? days.map(function (d) {
      var h = Math.max(4, Math.round(d.requests / maxReq * 100));
      return '<div class="trend-col" title="' + esc(d.date) + '：' + d.requests + ' 次请求，拦截 ' + d.blocked + '">' +
        '<div class="trend-bar" style="height:' + h + '%"></div>' +
        '<span class="trend-day">' + esc(String(d.date).slice(5)) + '</span></div>';
    }).join('') : '<div class="muted">还没有访问记录</div>';
    $('trendLegend').innerHTML = days.length ? '<span class="trend-dot"></span>柱高代表请求量 · 最早 ' + esc(days[0].date) + ' · 最新 ' + esc(days[days.length - 1].date) : '';

    var siteStats = stats.sites || [];
    var siteMap = {};
    sites.forEach(function (s) { siteMap[s.slug] = s; });
    var totalSiteReq = 1;
    siteStats.forEach(function (s) { if (s.requests > totalSiteReq) totalSiteReq = s.requests; });
    $('overviewSites').innerHTML = siteStats.length ? siteStats.map(function (s) {
      var site = siteMap[s.slug];
      var pct = Math.round(s.requests / totalSiteReq * 100);
      return '<div class="simple-item"><div class="simple-main">' +
        '<div class="simple-title">' + esc(s.title || s.slug) + ' <code>/' + esc(s.slug) + '/</code> ' + (site ? statusBadge(site) : '') + '</div>' +
        '<div class="simple-sub">' + fmtNum(s.requests) + ' 次请求 · ' + fmtBytes(s.bytes || 0) + ' · 最近 ' + esc(ago(s.lastAt)) + '</div>' +
        '<div class="bar"><i style="width:' + pct + '%"></i></div>' +
        '</div></div>';
    }).join('') : '<div class="empty">还没有站点访问数据</div>';
  }

  // ---------------------------------------------------------------------
  // Sites
  // ---------------------------------------------------------------------

  function renderRuntime() {
    var st = S.state;
    var rt = st.runtime || {};
    var dev = st.device || {};
    var rtGrid = $('runtimeGrid');
    if (rtGrid) {
      var items = [
        { label: '运行时长', value: fmtUptime(rt.uptimeSec), cls: 'is-on' },
        { label: '当前连接 / 累计', value: (rt.activeConnections || 0) + ' 个连接 · 累计 ' + fmtNum(rt.totalConnections || 0), cls: 'is-off' },
        { label: '已发送流量', value: fmtBytes(rt.sentBytes || 0), cls: 'is-off' },
        { label: 'Keep-Alive 复用', value: fmtNum(rt.keepAliveReused || 0) + ' 次', cls: (rt.keepAliveReused || 0) > 0 ? 'is-on' : 'is-off' },
        { label: 'Gzip 节省流量', value: fmtBytes(rt.gzipSavedBytes || 0), cls: (rt.gzipSavedBytes || 0) > 0 ? 'is-on' : 'is-off' },
        { label: '内存缓存文件', value: (rt.cacheFiles || 0) + ' 个 · ' + fmtBytes(rt.cacheBytes || 0), cls: (rt.cacheFiles || 0) > 0 ? 'is-on' : 'is-off' },
        { label: '手机电量', value: dev.batteryPercent == null || dev.batteryPercent < 0 ? '未知' : (dev.batteryPercent + '%' + (dev.charging ? ' · 充电中' : '')), cls: (dev.batteryPercent != null && dev.batteryPercent >= 0 && dev.batteryPercent < 20 && !dev.charging) ? 'is-warn' : 'is-on' },
        { label: '存储空间', value: dev.diskTotalBytes ? (fmtBytes(dev.diskFreeBytes) + ' 可用 / ' + fmtBytes(dev.diskTotalBytes)) : '未知', cls: dev.lowSpace ? 'is-warn' : 'is-on' },
        { label: '自动封禁中', value: (rt.autoBans || []).length + ' 个 IP', cls: (rt.autoBans || []).length ? 'is-warn' : 'is-off' },
        { label: '手动封禁中（2.5.0）', value: (rt.manualBans || []).length + ' 个 IP', cls: (rt.manualBans || []).length ? 'is-warn' : 'is-off' },
        { label: '当前在线设备', value: (rt.onlineNow || 0) + ' 台（60 秒内活跃）', cls: (rt.onlineNow || 0) > 0 ? 'is-on' : 'is-off' },
        { label: '启动耗时', value: (rt.startupMs == null ? '—' : (rt.startupMs + ' ms')), cls: 'is-off' },
        { label: '累计访问次数', value: fmtNum((st.stats || {}).totalRequests || 0) + ' 次', cls: 'is-off' }
      ];
      rtGrid.innerHTML = items.map(function (it) {
        return '<div class="health-item ' + it.cls + '"><small>' + esc(it.label) + '</small><strong>' + esc(it.value) + '</strong></div>';
      }).join('');
    }
    var sc = $('selfCheckLine');
    if (sc) {
      var msgs = [];
      if (dev.lowSpace) msgs.push('存储空间低于阈值（' + (st.server.lowSpaceMb || 0) + ' MB），请清理手机空间');
      if (dev.nativeLoaded === false) msgs.push('原生库未加载，已使用纯 Java 回退');
      (rt.autoBans || []).forEach(function (b) { msgs.push('已临时封禁 ' + b.ip + '（' + b.reason + '，' + fmtTime(b.until) + ' 解封）'); });
      (rt.manualBans || []).forEach(function (b) { msgs.push('手动封禁 ' + b.ip + '（' + b.reason + '，' + fmtTime(b.until) + ' 解封）'); });
      if (st.server.globalMaintenance) msgs.push('全局维护模式已开启');
      msgs.push('自检：' + ((st.sites || []).filter(function (x) { return x.available === false; }).length ? '有站点授权失效' : '所有站点可用') + (rt.cacheBytes != null ? ' · 内存缓存正常' : ''));
      sc.textContent = msgs.join(' ｜ ');
    }
    var sp = $('speedtestLink');
    if (sp) {
      if (st.server.speedtestEnabled) { sp.textContent = '/speedtest（已开启）'; sp.style.display = ''; }
      else { sp.textContent = '/speedtest（未开启，可在高级设置中打开）'; sp.style.opacity = '.6'; }
    }
    var mb = $('manualBanList');
    if (mb) {
      var mlist = rt.manualBans || [];
      mb.innerHTML = mlist.length ? mlist.map(function (b) {
        return '<div class="simple-item"><div class="simple-main"><div class="simple-title"><span class="pill pill-red">封禁中</span> ' + esc(b.ip) +
          '</div><div class="simple-sub">' + esc(b.reason) + ' · 解封时间 ' + esc(fmtTime(b.until)) + '</div></div>' +
          '<div class="simple-actions"><button class="btn btn-ghost btn-sm" type="button" data-unban="' + esc(b.ip) + '">解除</button></div></div>';
      }).join('') : '<div class="empty">当前没有被手动封禁的设备</div>';
    }
    var rl = $('recentList');
    if (rl) {
      var recent = st.recent || [];
      rl.innerHTML = recent.length ? recent.map(function (r) {
        var ok = r.status >= 200 && r.status < 400;
        return '<div class="simple-item"><div class="simple-main"><div class="simple-title">' +
          '<span class="pill ' + (ok ? 'pill-green' : 'pill-red') + '">' + esc(r.status) + '</span> ' +
          esc(r.method) + ' <span class="mono-small">' + esc((r.site ? '/' + r.site : '') + r.path) + '</span></div>' +
          '<div class="simple-sub">' + esc(fmtTime(r.ts)) + ' · ' + esc(r.ip) + (r.name ? ('（' + esc(r.name) + '）') : '') +
          ' · ' + fmtBytes(r.bytes || 0) + (r.kind ? (' · ' + esc(r.kind)) : '') + '</div></div></div>';
      }).join('') : '<div class="empty">还没有访问记录</div>';
    }
  }

  function siteById(id) {
    var list = (S.state && S.state.sites) || [];
    for (var i = 0; i < list.length; i++) if (list[i].id === id) return list[i];
    return null;
  }

  function siteBadges(site) {
    var out = [];
    out.push(site.origin === 'direct' ? '<span class="pill pill-soft">原地引用</span>' : '<span class="pill pill-plain">复制导入</span>');
    if (site.available === false) out.push('<span class="pill pill-red">授权失效</span>');
    if (!site.enabled) out.push('<span class="pill pill-plain">已停用</span>');
    if (site.maintenance) out.push('<span class="pill pill-gold">维护中</span>');
    if (site.passwordSet) out.push('<span class="pill pill-gold">有口令</span>');
    if (!site.allowDownload) out.push('<span class="pill pill-gold">禁止下载</span>');
    if (site.allowlistOnly) out.push('<span class="pill pill-blue">仅名单</span>');
    if (site.redirectUrl) out.push('<span class="pill pill-blue">外部跳转</span>');
    if (site.hourlyLimit > 0) out.push('<span class="pill pill-plain">限 ' + site.hourlyLimit + '/时</span>');
    if (site.badge) out.push('<span class="pill pill-green">' + esc(site.badge) + '</span>');
    if (site.portalHidden) out.push('<span class="pill pill-plain">门户隐藏</span>');
    if (site.entryDownload) out.push('<span class="pill pill-blue">入口即下载</span>');
    if (site.cacheSeconds > 0) out.push('<span class="pill pill-plain">缓存 ' + esc(CACHE_LABEL[String(site.cacheSeconds)] || site.cacheSeconds + '秒') + '</span>');
    if (site.custom404) out.push('<span class="pill pill-plain">自定义 404</span>');
    if (site.customHeaders && site.customHeaders.length) out.push('<span class="pill pill-plain">' + site.customHeaders.length + ' 个响应头</span>');
    return out.join('');
  }

  function siteCardHtml(site) {
    var selected = !!S.siteSel[site.id];
    var entry = site.entry || '';
    return '<div class="site-card' + (site.enabled ? '' : ' is-off') + '" data-id="' + esc(site.id) + '">' +
      '<div class="site-top">' +
        '<div class="site-title-wrap">' +
          '<div class="site-badges"><label class="site-select"><input type="checkbox" data-action="select" ' + (selected ? 'checked' : '') + '> 选择</label>' + siteBadges(site) + '</div>' +
          '<div class="site-title">' + esc(site.title) + '</div>' +
          '<div class="site-path">/' + esc(site.slug) + '/</div>' +
          (site.description ? '<div class="site-meta">' + esc(site.description) + '</div>' : '') +
          '<div class="site-meta">首页：' + esc(site.resolvedEntry || '显示文件列表') +
            (entry ? '（指定入口 ' + esc(entry) + '）' : '') +
            ' · ' + fmtNum(site.files) + ' 个文件（' + fmtNum(site.htmls) + ' 个 HTML）· ' + (site.size > 0 ? fmtBytes(site.size) : '大小未知') + '</div>' +
          (site.redirectUrl ? '<div class="site-meta">跳转到：' + esc(site.redirectUrl) + '</div>' : '') +
          (site.maintenance ? '<div class="site-meta">维护提示：' + esc(site.maintenanceMessage || '（默认提示）') + '</div>' : '') +
          ((site.collections || []).length ? '<div class="site-meta">本地数据：' + site.collections.map(function (c) { return esc(c.name) + '（' + c.count + ' 条）'; }).join('、') + '</div>' : '') +
          (site.available === false ? '<div class="site-meta" style="color:var(--red);font-weight:700">原文件夹授权失效：请回 App 删除后重新引用，或改用复制导入。</div>' : '') +
        '</div>' +
      '</div>' +
      '<div class="site-actions" style="margin-top:10px">' +
        '<a class="btn btn-soft btn-sm" href="/' + esc(encodePath(site.slug)) + '/" target="_blank" rel="noopener">打开站点</a>' +
        '<button class="btn btn-ghost btn-sm" type="button" data-action="copy">复制链接</button>' +
        '<button class="btn btn-primary btn-sm" type="button" data-action="edit">编辑路径/首页</button>' +
        '<button class="btn btn-ghost btn-sm" type="button" data-action="adv">高级设置</button>' +
        '<button class="btn btn-ghost btn-sm" type="button" data-action="up">上移</button>' +
        '<button class="btn btn-ghost btn-sm" type="button" data-action="down">下移</button>' +
        (site.origin === 'direct' ? '' : '<button class="btn btn-ghost btn-sm" type="button" data-action="clone">复制站点</button>') +
        '<button class="btn btn-ghost btn-sm" type="button" data-action="refresh">刷新文件</button>' +
        '<button class="btn btn-danger-soft btn-sm" type="button" data-action="delete">删除站点</button>' +
      '</div>' +
    '</div>';
  }

  function renderSites() {
    var sites = (S.state.sites || []).slice();
    var q = val('siteSearch').toLowerCase();
    $('siteCountText').textContent = sites.length + ' 个站点' + (sites.some(function (s) { return s.origin === 'direct'; }) ? '（含原地引用）' : '');
    var exists = {};
    sites.forEach(function (s) { exists[s.id] = true; });
    Object.keys(S.siteSel).forEach(function (id) { if (!exists[id]) delete S.siteSel[id]; });
    var shown = sites.filter(function (s) {
      if (!q) return true;
      return (s.title + ' ' + s.slug + ' ' + (s.entry || '') + ' ' + (s.description || '')).toLowerCase().indexOf(q) >= 0;
    });
    $('siteList').innerHTML = shown.length ? shown.map(siteCardHtml).join('') :
      '<div class="empty">' + (sites.length ? '没有匹配的站点' : '还没有站点，请在手机 App 里“引用文件夹/文件”或“复制导入”。') + '</div>';
  }

  function openSiteEditModal(site) {
    var htmlFiles = site.htmlFiles || [];
    var otherFiles = site.otherFiles || [];
    function opts(list) {
      return list.map(function (f) { return '<option value="' + esc(f) + '"></option>'; }).join('');
    }
    var body = '' +
      '<label class="field"><span>访问路径（IP 后缀，1–32 位小写字母、数字、- 或 _）</span>' +
      '<input data-f="slug" type="text" maxlength="32" value="' + esc(site.slug) + '" placeholder="home / game"></label>' +
      '<label class="field"><span>站点名称（1–40 字）</span>' +
      '<input data-f="title" type="text" maxlength="40" value="' + esc(site.title) + '"></label>' +
      '<label class="field"><span>默认入口（可留空=自动选 index.html 或显示文件列表；也可以直接填写下面的文件名）</span>' +
      '<input data-f="entry" type="text" list="entryList" value="' + esc(site.entry || '') + '" placeholder="留空自动选择">' +
      '<datalist id="entryList">' + opts(htmlFiles.concat(otherFiles)) + '</datalist></label>' +
      '<label class="field-check"><input data-f="entryDownload" type="checkbox" ' + (site.entryDownload ? 'checked' : '') + '> 入口是文件时强制作为下载（直链下载，不显示网页）</label>' +
      '<label class="field-check"><input data-f="dataEnabled" type="checkbox" ' + (site.dataEnabled ? 'checked' : '') + '> 允许该站点网页使用本地数据接口 /api/store/…</label>' +
      '<p class="hint">当前解析到的首页：' + esc(site.resolvedEntry || '显示文件列表') + '。修改路径后请同步更新网页里的相对链接（如有）。</p>';
    openModal('编辑站点 · ' + site.title, body, [
      { label: '取消', cls: 'btn-ghost', onClick: function (close) { close(); } },
      {
        label: '保存', cls: 'btn-primary', onClick: function (close, btn) {
          btn.disabled = true;
          api('site/update', {
            id: site.id,
            slug: modalFormVal('slug'),
            title: modalFormVal('title'),
            entry: modalFormVal('entry'),
            entryDownload: modalFormVal('entryDownload') === '1' ? '1' : '0',
            dataEnabled: modalFormVal('dataEnabled') === '1' ? '1' : '0'
          }).then(function () {
            close();
            showToast('已保存站点设置');
            return loadState();
          }).catch(function (e) {
            btn.disabled = false;
            if (!handleAuthError(e)) showError($('modalError'), e.message || '保存失败');
          });
        }
      }
    ]);
  }

  function openSiteAdvModal(site) {
    var allFiles = (site.htmlFiles || []).concat(site.otherFiles || []);
    var body = '' +
      '<div class="form-grid">' +
        '<label class="field"><span>站点徽标（最多 4 个字符，如 NEW / 新版）</span>' +
          '<input data-f="badge" type="text" maxlength="8" value="' + esc(site.badge || '') + '"></label>' +
        '<label class="field"><span>缓存时长</span><select data-f="cacheSeconds">' +
          '<option value="0">不缓存</option><option value="300">5 分钟</option><option value="3600">1 小时</option><option value="86400">1 天</option>' +
        '</select></label>' +
        '<label class="field"><span>每小时请求上限（0=不限，最多 100000）</span>' +
          '<input data-f="hourlyLimit" type="number" min="0" max="100000" value="' + esc(site.hourlyLimit || 0) + '"></label>' +
        '<label class="field"><span>自定义 404 页面（站点内文件路径，可留空）</span>' +
          '<input data-f="custom404" type="text" list="site404List" value="' + esc(site.custom404 || '') + '" placeholder="如 404.html">' +
          '<datalist id="site404List">' + allFiles.map(function (f) { return '<option value="' + esc(f) + '"></option>'; }).join('') + '</datalist></label>' +
      '</div>' +
      '<label class="field"><span>站点简介（最多 80 字符，显示在门户卡片上）</span>' +
        '<input data-f="description" type="text" maxlength="80" value="' + esc(site.description || '') + '"></label>' +
      '<label class="field"><span>外部跳转地址（可选，http:// 或 https:// 开头；访问该站点时 302 跳转）</span>' +
        '<input data-f="redirectUrl" type="text" maxlength="300" value="' + esc(site.redirectUrl || '') + '" placeholder="https://example.com/"></label>' +
      '<label class="field"><span>维护提示（开启维护模式后显示，最多 200 字符）</span>' +
        '<textarea data-f="maintenanceMessage" rows="2" maxlength="200">' + esc(site.maintenanceMessage || '') + '</textarea></label>' +
      '<label class="field"><span>自定义响应头（每行一条“名称: 值”，最多 5 条；如 X-Robots-Tag: noindex）</span>' +
        '<textarea data-f="headers" rows="3">' + esc(site.customHeadersText || '') + '</textarea></label>' +
      '<div class="form-grid">' +
        '<label class="field"><span>站点访问口令</span><select data-f="passwordMode">' +
          '<option value="keep">' + (site.passwordSet ? '保持现有口令不变' : '不设置口令') + '</option>' +
          '<option value="set">' + (site.passwordSet ? '设置新口令' : '设置访问口令') + '</option>' +
          '<option value="clear">清除口令（公开访问）</option>' +
        '</select></label>' +
        '<label class="field"><span>新口令（4–32 位可见字符，不含空格；仅“设置”时生效）</span>' +
          '<input data-f="password" type="text" maxlength="32" autocomplete="off" placeholder="输入访问口令"></label>' +
      '</div>' +
      '<div class="adv-grid">' +
        '<label class="field-check"><input data-f="enabled" type="checkbox" ' + (site.enabled ? 'checked' : '') + '> 启用站点</label>' +
        '<label class="field-check"><input data-f="portalHidden" type="checkbox" ' + (site.portalHidden ? 'checked' : '') + '> 在门户首页隐藏</label>' +
        '<label class="field-check"><input data-f="allowDownload" type="checkbox" ' + (site.allowDownload ? 'checked' : '') + '> 允许下载文件</label>' +
        '<label class="field-check"><input data-f="maintenance" type="checkbox" ' + (site.maintenance ? 'checked' : '') + '> 维护模式（503）</label>' +
        '<label class="field-check"><input data-f="allowlistOnly" type="checkbox" ' + (site.allowlistOnly ? 'checked' : '') + '> 仅访客名单可访问</label>' +
        '<label class="field-check"><input data-f="hotlinkProtect" type="checkbox" ' + (site.hotlinkProtect ? 'checked' : '') + '> 防盗链（禁止其他站引用）</label>' +
        '<label class="field-check"><input data-f="forceDownloadAll" type="checkbox" ' + (site.forceDownloadAll ? 'checked' : '') + '> 整站强制下载（不直接打开）</label>' +
        '<label class="field-check"><input data-f="noListing" type="checkbox" ' + (site.noListing ? 'checked' : '') + '> 禁止目录列表</label>' +
      '</div>' +
      '<div class="card-head" style="margin-top:6px"><h2>访问策略与限制（2.4.0）</h2></div>' +
      '<div class="form-grid">' +
        '<label class="field"><span>到期时间（YYYY-MM-DD HH:mm，留空=永久）</span>' +
          '<input data-f="expiresAt" type="text" maxlength="20" placeholder="2026-12-31 23:59" value="' + esc(site.expiresAt ? fmtExpiryInput(site.expiresAt) : '') + '"></label>' +
        '<label class="field"><span>每日开放时段（HH:mm–HH:mm，留空=全天；支持跨午夜如 22:00–06:00）</span>' +
          '<div style="display:flex;gap:8px"><input data-f="openFrom" type="text" maxlength="5" placeholder="08:00" value="' + esc(site.openFrom || '') + '"><input data-f="openTo" type="text" maxlength="5" placeholder="22:00" value="' + esc(site.openTo || '') + '"></div></label>' +
        '<label class="field"><span>每日流量上限（MB，0=不限）</span>' +
          '<input data-f="dailyLimitMb" type="number" min="0" value="' + esc(site.dailyBytesLimit ? Math.round(site.dailyBytesLimit / 1048576) : 0) + '"></label>' +
        '<label class="field"><span>总访问次数上限（0=不限）</span>' +
          '<input data-f="totalHitsLimit" type="number" min="0" value="' + esc(site.totalLimit || 0) + '"></label>' +
        '<label class="field"><span>单文件下载上限（MB，0=不限）</span>' +
          '<input data-f="maxFileMb" type="number" min="0" max="102400" value="' + esc(site.maxFileMb || 0) + '"></label>' +
        '<label class="field"><span>站点别名（最多 3 个，逗号分隔；访问别名会跳转到主路径 /' + esc(site.slug) + '/）</span>' +
          '<input data-f="aliases" type="text" maxlength="120" placeholder="home, index" value="' + esc((site.aliases || []).join(', ')) + '"></label>' +
      '</div>' +
      '<label class="field"><span>禁止访问的扩展名（逗号分隔，如 exe, bat, psd；不影响目录列表外正常浏览）</span>' +
        '<input data-f="blockedExts" type="text" maxlength="300" placeholder="exe, bat, cmd, apk" value="' + esc((site.blockedExts || []).join(', ')) + '"></label>' +
      '<label class="field"><span>隐藏文件通配（逗号分隔，支持 * 和 ?，命中的文件/目录按不存在处理）</span>' +
        '<input data-f="hidePatterns" type="text" maxlength="300" placeholder="*.bak, secret-*, .*" value="' + esc((site.hidePatterns || []).join(', ')) + '"></label>' +
      '<label class="field"><span>防盗链白名单域名（逗号分隔；*.example.com 表示所有子域；同源与直接输入网址始终放行）</span>' +
        '<input data-f="allowedReferers" type="text" maxlength="300" placeholder="blog.example.com, *.myhome.cn" value="' + esc((site.allowedReferers || []).join(', ')) + '"></label>' +
      '<div class="card-head" style="margin-top:6px"><h2>自定义域名与网卡 IP 绑定（2.9.0）</h2></div>' +
      '<label class="field"><span>本站专用域名（逗号分隔，最多 10 个；只填域名，如 nas.home、*.lan.example.com；用 Host 路由到本站，无需 /站点路径/）</span>' +
        '<input data-f="domains" type="text" maxlength="400" placeholder="nas.home, chat.lan" value="' + esc((site.domains || []).join(', ')) + '"></label>' +
      '<label class="field"><span>绑定本机网卡 IP（逗号分隔，最多 10 条；支持 192.168.1.*；留空=所有网卡 IP 都能访问，本机 127.0.0.1 始终放行）</span>' +
        '<input data-f="bindIps" type="text" maxlength="300" placeholder="192.168.1.23, 10.0.0.*" value="' + esc((site.bindIps || []).join(', ')) + '"></label>' +
      '<p class="hint">示例：同一条 Wi‑Fi 下，把站点 A 的域名设为 <code>a.home</code> 并绑定 <code>192.168.1.10</code>，站点 B 设为 <code>b.home</code> 并绑定 <code>192.168.1.20</code>，两台设备访问 http://a.home/ 和 http://b.home/ 就会进入不同站点。若开启了内置本地 DNS 且设备 DNS 指向本机，这些域名会自动解析到本机。</p>' +
      '<div class="card-head" style="margin-top:6px"><h2>内容展示与访问控制（2.5.0）</h2></div>' +
      (site.changeNote ? '<p class="hint">最近变更：' + esc(site.changeNote) + '</p>' : '') +
      '<div class="form-grid">' +
        '<label class="field"><span>门户分类（最多 8 个字，如「游戏」「工具」；留空=未分类）</span>' +
          '<input data-f="category" type="text" maxlength="16" value="' + esc(site.category || '') + '" placeholder="例如 游戏"></label>' +
        '<label class="field"><span>目录最多显示条数（50–5000）</span>' +
          '<input data-f="maxListing" type="number" min="50" max="5000" value="' + esc(site.maxListing || 500) + '"></label>' +
        '<label class="field"><span>允许访问的 IP（逗号分隔，最多 20 条；支持 192.168.1.*；留空=不限制）</span>' +
          '<input data-f="ipAllow" type="text" maxlength="300" value="' + esc((site.ipAllow || []).join(', ')) + '" placeholder="192.168.1.20, 192.168.1.*"></label>' +
        '<label class="field"><span>禁止访问的 IP（逗号分隔，最多 20 条）</span>' +
          '<input data-f="ipBlock" type="text" maxlength="300" value="' + esc((site.ipBlock || []).join(', ')) + '" placeholder="192.168.1.99"></label>' +
      '</div>' +
      '<div class="adv-grid">' +
        '<label class="field-check"><input data-f="markdownRender" type="checkbox" ' + (site.markdownRender ? 'checked' : '') + '> 渲染 Markdown（.md 自动转为网页）</label>' +
        '<label class="field-check"><input data-f="portalBackButton" type="checkbox" ' + (site.portalBackButton ? 'checked' : '') + '> 网页右下角显示「返回门户」悬浮按钮</label>' +
        '<label class="field-check"><input data-f="noindex" type="checkbox" ' + (site.noindex ? 'checked' : '') + '> 禁止搜索引擎收录（X-Robots-Tag: noindex）</label>' +
        '<label class="field-check"><input data-f="autoRobots" type="checkbox" ' + (site.autoRobots ? 'checked' : '') + '> 自动生成 /robots.txt 与 /sitemap.xml</label>' +
        '<label class="field-check"><input data-f="apiIndex" type="checkbox" ' + (site.apiIndex ? 'checked' : '') + '> 开放文件索引接口 /_lanpage/index.json</label>' +
        '<label class="field-check"><input data-f="searchEnabled" type="checkbox" ' + (site.searchEnabled !== false ? 'checked' : '') + '> 开启站内搜索（/_lanpage/search?q=）</label>' +
      '</div>' +
      '<label class="field"><span>MIME 类型覆盖（每行 ext=mime，最多 20 条；例如 apk=application/vnd.android.package-archive）</span>' +
        '<textarea data-f="mimeMap" rows="2" placeholder="md=text/markdown">' + esc(site.mimeMap || '') + '</textarea></label>' +
      '<label class="field"><span>页脚注入 HTML（最多 4096 字符，插入到网页 &lt;/body&gt; 前；脚本/iframe/事件属性会被自动移除）</span>' +
        '<textarea data-f="injectHtml" rows="2" placeholder="&lt;div style=&quot;text-align:center;font-size:12px&quot;&gt;由轻页提供&lt;/div&gt;">' + esc(site.injectHtml || '') + '</textarea></label>' +
      '<p class="hint">开启口令后，访问该站点需要先输入口令，验证通过 12 小时内有效；连续输错会临时锁定该 IP。禁止下载会隐藏目录里的下载按钮并拒绝直接下载非网页文件。</p>';
    openModal('站点高级设置 · /' + site.slug + '/', body, [
      { label: '取消', cls: 'btn-ghost', onClick: function (close) { close(); } },
      {
        label: '保存高级设置', cls: 'btn-primary', onClick: function (close, btn) {
          btn.disabled = true;
          api('site/options', {
            id: site.id,
            enabled: modalFormVal('enabled') === '1' ? '1' : '0',
            portalHidden: modalFormVal('portalHidden') === '1' ? '1' : '0',
            allowDownload: modalFormVal('allowDownload') === '1' ? '1' : '0',
            maintenance: modalFormVal('maintenance') === '1' ? '1' : '0',
            allowlistOnly: modalFormVal('allowlistOnly') === '1' ? '1' : '0',
            badge: modalFormVal('badge'),
            description: modalFormVal('description'),
            maintenanceMessage: modalFormVal('maintenanceMessage'),
            redirectUrl: modalFormVal('redirectUrl'),
            cacheSeconds: modalFormVal('cacheSeconds'),
            headers: modalFormVal('headers'),
            custom404: modalFormVal('custom404'),
            hourlyLimit: modalFormVal('hourlyLimit'),
            hotlinkProtect: modalFormVal('hotlinkProtect') === '1' ? '1' : '0',
            forceDownloadAll: modalFormVal('forceDownloadAll') === '1' ? '1' : '0',
            noListing: modalFormVal('noListing') === '1' ? '1' : '0',
            expiresAt: modalFormVal('expiresAt'),
            openFrom: modalFormVal('openFrom'),
            openTo: modalFormVal('openTo'),
            dailyLimitMb: modalFormVal('dailyLimitMb'),
            totalHitsLimit: modalFormVal('totalHitsLimit'),
            maxFileMb: modalFormVal('maxFileMb'),
            aliases: modalFormVal('aliases'),
            blockedExts: modalFormVal('blockedExts'),
            hidePatterns: modalFormVal('hidePatterns'),
            allowedReferers: modalFormVal('allowedReferers'),
            domains: modalFormVal('domains'),
            bindIps: modalFormVal('bindIps'),
            passwordMode: modalFormVal('passwordMode'),
            password: modalFormVal('passwordMode') === 'set' ? modalFormVal('password') : '',
            category: modalFormVal('category'),
            maxListing: modalFormVal('maxListing'),
            ipAllow: modalFormVal('ipAllow'),
            ipBlock: modalFormVal('ipBlock'),
            mimeMap: modalFormVal('mimeMap'),
            injectHtml: modalFormVal('injectHtml'),
            markdownRender: modalFormVal('markdownRender') === '1' ? '1' : '0',
            portalBackButton: modalFormVal('portalBackButton') === '1' ? '1' : '0',
            noindex: modalFormVal('noindex') === '1' ? '1' : '0',
            autoRobots: modalFormVal('autoRobots') === '1' ? '1' : '0',
            apiIndex: modalFormVal('apiIndex') === '1' ? '1' : '0',
            searchEnabled: modalFormVal('searchEnabled') === '1' ? '1' : '0'
          }).then(function () {
            close();
            showToast('已保存站点高级设置');
            return loadState();
          }).catch(function (e) {
            btn.disabled = false;
            if (!handleAuthError(e)) showError($('modalError'), e.message || '保存失败');
          });
        }
      }
    ]);
    var sel = document.querySelector('#modalBody [data-f="cacheSeconds"]');
    if (sel) {
      var target = String(site.cacheSeconds == null ? 0 : site.cacheSeconds);
      for (var i = 0; i < sel.options.length; i++) if (sel.options[i].value === target) sel.selectedIndex = i;
    }
  }

  function confirmDeleteSite(site) {
    var msg = site.origin === 'direct'
      ? '站点「' + esc(site.title) + '」（/' + esc(site.slug) + '/）是原地引用站点。删除只会移除授权记录，不会删除或修改手机里原来的文件夹和文件。'
      : '站点「' + esc(site.title) + '」（/' + esc(site.slug) + '/）删除后路径立即无法访问，App 私有目录里复制导入的网页文件也会被清除（原手机文件不受影响）。';
    confirmModal('删除站点？', '<p>' + msg + '</p>', '删除', true, function (close) {
      return api('site/delete', { id: site.id }).then(function () {
        close();
        showToast('已删除站点 /' + site.slug + '/');
        return loadState();
      });
    });
  }

  function onSiteListClick(ev) {
    var btn = ev.target.closest ? ev.target.closest('[data-action]') : null;
    if (!btn) return;
    var act = btn.getAttribute('data-action');
    if (act === 'select') return;
    var card = btn.closest('.site-card');
    if (!card) return;
    var site = siteById(card.getAttribute('data-id'));
    if (!site) return;
    if (act === 'copy') {
      copyText(location.protocol + '//' + location.host + '/' + site.slug + '/', btn);
      return;
    }
    if (act === 'edit') { openSiteEditModal(site); return; }
    if (act === 'adv') { openSiteAdvModal(site); return; }
    if (act === 'delete') { confirmDeleteSite(site); return; }
    if (act === 'up' || act === 'down') {
      api('site/reorder', { id: site.id, dir: act }).then(function () {
        showToast(act === 'up' ? '已上移' : '已下移');
        return loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '调整失败', true); });
      return;
    }
    if (act === 'clone') {
      confirmModal('复制站点？', '<p>会把「' + esc(site.title) + '」复制成一个新站点（新路径 + 新目录），适合做修改前的备份。原地引用站点请改用“复制导入”。</p>', '复制', false, function (close) {
        return api('site/clone', { id: site.id }).then(function (r) {
          close();
          showToast('已复制为 /' + r.slug + '/');
          return loadState();
        });
      });
      return;
    }
    if (act === 'refresh') {
      api('site/refresh', { id: site.id }).then(function () {
        showToast('已刷新文件列表');
        return loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '刷新失败', true); });
    }
  }

  function onSiteListChange(ev) {
    var el = ev.target;
    if (!el || el.getAttribute('data-action') !== 'select') return;
    var card = el.closest('.site-card');
    if (!card) return;
    var id = card.getAttribute('data-id');
    if (el.checked) S.siteSel[id] = true; else delete S.siteSel[id];
  }

  function batchSites(action) {
    var ids = Object.keys(S.siteSel);
    if (!ids.length) { showToast('请先勾选要操作的站点', true); return; }
    function run(close) {
      return api('site/batch', { action: action, ids: ids.join(',') }).then(function (r) {
        if (close) close();
        S.siteSel = {};
        showToast('批量操作完成：' + (r.affected || 0) + ' 个站点');
        return loadState();
      });
    }
    if (action === 'delete') {
      confirmModal('批量删除站点？', '<p>将删除选中的 ' + ids.length + ' 个站点。原地引用站点只移除授权，复制导入站点会删除 App 内复制件；原手机文件不受影响。</p>', '批量删除', true, run);
    } else {
      run(null).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '批量操作失败', true); });
    }
  }

  // ---------------------------------------------------------------------
  // Access control
  // ---------------------------------------------------------------------

  function ruleItemHtml(rule, kind) {
    var sub = [];
    if (kind === 'visitor') {
      sub.push('命中 ' + fmtNum(rule.hits || 0) + ' 次 · 最近 ' + esc(ago(rule.lastSeen)));
      if ((rule.ips || []).length) sub.push('IP：' + rule.ips.map(esc).join('、'));
    }
    if (rule.note) sub.push(esc(rule.note));
    return '<div class="simple-item" data-id="' + esc(rule.id) + '" data-kind="' + kind + '">' +
      '<div class="simple-main">' +
        '<div class="simple-title">' + esc(rule.name) + ' <code>' + esc(rule.pattern) + '</code></div>' +
        '<div class="simple-sub">' + sub.join(' · ') + '</div>' +
        '<div class="item-actions">' +
          '<button class="btn btn-ghost btn-sm" type="button" data-action="rule-edit">编辑</button>' +
          '<button class="btn btn-danger-soft btn-sm" type="button" data-action="rule-delete">删除</button>' +
        '</div>' +
      '</div>' +
    '</div>';
  }

  function renderAccess() {
    var st = S.state;
    var srv = st.server;
    var mode = srv.visitorMode === 'allowlist' ? 'allowlist' : 'open';
    var radios = document.querySelectorAll('input[name="accessMode"]');
    for (var i = 0; i < radios.length; i++) radios[i].checked = radios[i].value === mode;
    $('accessModePill').textContent = mode === 'allowlist' ? '仅访客名单' : '所有设备';

    var cands = st.candidates || [];
    $('candidateList').innerHTML = cands.length ? cands.map(function (c) {
      return '<div class="simple-item" data-ip="' + esc(c.ip) + '">' +
        '<div class="simple-main">' +
          '<div class="simple-title"><code>' + esc(c.ip) + '</code>' + (c.name ? ' · ' + esc(c.name) : '') + ' <span class="pill pill-plain">' + fmtNum(c.requests) + ' 次</span></div>' +
          '<div class="simple-sub">最近 ' + esc(c.lastSeenText || ago(c.lastSeen)) + ' · 最近访问 ' + esc(c.lastPath || '—') + (c.lastSite ? '（' + esc(c.lastSite) + '）' : '') + ' · 被拦截 ' + fmtNum(c.blocked || 0) + ' 次</div>' +
          '<div class="item-actions">' +
            '<button class="btn btn-soft btn-sm" type="button" data-action="cand-allow">加入访客名单</button>' +
            '<button class="btn btn-danger-soft btn-sm" type="button" data-action="cand-block">加入黑名单</button>' +
          '</div>' +
        '</div>' +
      '</div>';
    }).join('') : '<div class="empty">暂无候选访客（有设备访问门户或站点后会出现在这里）</div>';

    var visitors = st.visitors || [];
    $('visitorList').innerHTML = visitors.length ? visitors.map(function (v) { return ruleItemHtml(v, 'visitor'); }).join('') : '<div class="empty">还没有访客名单：点上方候选访客的“加入访客名单”，或手动添加。</div>';

    var blocks = st.blocks || [];
    $('blockList').innerHTML = blocks.length ? blocks.map(function (b) { return ruleItemHtml(b, 'block'); }).join('') : '<div class="empty">黑名单为空</div>';

    var siteSel = $('ticketSite');
    if (siteSel) {
      var keepSite = siteSel.value;
      siteSel.innerHTML = '<option value="">全站通用</option>' + (st.sites || []).map(function (s) {
        return '<option value="' + esc(s.slug) + '">仅 /' + esc(s.slug) + '/ · ' + esc(s.title) + '</option>';
      }).join('');
      siteSel.value = keepSite;
      if (siteSel.value !== keepSite) siteSel.value = '';
    }
    var tickets = st.tickets || [];
    $('ticketList').innerHTML = tickets.length ? tickets.map(function (t) {
      var cls = t.status === 'active' ? 'pill-green' : (t.status === 'revoked' ? 'pill-red' : 'pill-plain');
      var full = location.protocol + '//' + location.host + (t.site ? ('/?ticket=' + t.token + '&next=/' + t.site + '/') : ('/?ticket=' + t.token));
      return '<div class="simple-item" data-id="' + esc(t.id) + '" data-kind="ticket">' +
        '<div class="simple-main">' +
          '<div class="simple-title">' + esc(t.label) + ' <span class="pill ' + cls + '">' + esc(t.statusText) + '</span>' +
            (t.site ? (' <span class="pill pill-soft">仅站点 /' + esc(t.site) + '/</span>') : ' <span class="pill pill-plain">全站通用</span>') +
            ' <span class="pill pill-plain">' + (t.maxUses > 0 ? ('已用 ' + t.uses + '/' + t.maxUses) : ('已用 ' + t.uses + ' 次 · 不限')) + '</span></div>' +
          '<div class="simple-sub">到期：' + esc(fmtTime(t.expiresAt)) + ' · 链接：<span class="mono-small">' + esc(full) + '</span></div>' +
          '<div class="item-actions">' +
            '<button class="btn btn-soft btn-sm" type="button" data-action="ticket-copy" data-url="' + esc(full) + '">复制链接</button>' +
            (t.status === 'active' ? '<button class="btn btn-ghost btn-sm" type="button" data-action="ticket-revoke">撤销</button>' : '') +
            '<button class="btn btn-danger-soft btn-sm" type="button" data-action="ticket-delete">删除</button>' +
          '</div>' +
        '</div>' +
      '</div>';
    }).join('') : '<div class="empty">还没有通行券</div>';
  }

  function openRuleEditModal(rule, kind) {
    var title = kind === 'visitor' ? '编辑访客' : '编辑黑名单';
    var endpoint = kind === 'visitor' ? 'visitor/update' : 'block/update';
    var body = '' +
      '<label class="field"><span>名称</span><input data-f="name" type="text" maxlength="30" value="' + esc(rule.name) + '"></label>' +
      '<label class="field"><span>IP / 网段（支持 192.168.1.* 形式）</span><input data-f="pattern" type="text" maxlength="40" value="' + esc(rule.pattern) + '"></label>' +
      '<label class="field"><span>备注</span><input data-f="note" type="text" maxlength="60" value="' + esc(rule.note || '') + '"></label>';
    openModal(title, body, [
      { label: '取消', cls: 'btn-ghost', onClick: function (close) { close(); } },
      {
        label: '保存', cls: 'btn-primary', onClick: function (close, btn) {
          btn.disabled = true;
          api(endpoint, { id: rule.id, name: modalFormVal('name'), pattern: modalFormVal('pattern'), note: modalFormVal('note') }).then(function () {
            close(); showToast('已保存'); return loadState();
          }).catch(function (e) {
            btn.disabled = false;
            if (!handleAuthError(e)) showError($('modalError'), e.message || '保存失败');
          });
        }
      }
    ]);
  }

  function onAccessClick(ev) {
    var btn = ev.target.closest ? ev.target.closest('[data-action]') : null;
    if (!btn) return;
    var act = btn.getAttribute('data-action');
    var item = btn.closest('.simple-item');
    if (!item) return;
    var kind = item.getAttribute('data-kind');
    if (act === 'cand-allow' || act === 'cand-block') {
      var ip = item.getAttribute('data-ip');
      var endpoint = act === 'cand-allow' ? 'visitor/add' : 'block/add';
      api(endpoint, { name: ip, pattern: ip, note: '从候选访客加入' }).then(function () {
        showToast(act === 'cand-allow' ? '已加入访客名单' : '已加入黑名单');
        return loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '操作失败', true); });
      return;
    }
    var id = item.getAttribute('data-id');
    if (act === 'ticket-copy') { copyText(btn.getAttribute('data-url') || '', btn); return; }
    if (act === 'ticket-revoke') {
      api('ticket/revoke', { id: id }).then(function () { showToast('已撤销通行券'); return loadState(); })
        .catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '撤销失败', true); });
      return;
    }
    if (act === 'ticket-delete') {
      api('ticket/delete', { id: id }).then(function () { showToast('已删除通行券'); return loadState(); })
        .catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '删除失败', true); });
      return;
    }
    if (kind === 'visitor' || kind === 'block') {
      var list = kind === 'visitor' ? (S.state.visitors || []) : (S.state.blocks || []);
      var rule = null;
      list.forEach(function (r) { if (r.id === id) rule = r; });
      if (!rule) return;
      if (act === 'rule-edit') openRuleEditModal(rule, kind);
      if (act === 'rule-delete') {
        var delEndpoint = kind === 'visitor' ? 'visitor/delete' : 'block/delete';
        confirmModal(kind === 'visitor' ? '删除访客？' : '删除黑名单？', '<p>确定删除「' + esc(rule.name) + '」（' + esc(rule.pattern) + '）吗？</p>', '删除', true, function (close) {
          return api(delEndpoint, { id: id }).then(function () { close(); showToast('已删除'); return loadState(); });
        });
      }
    }
  }

  // ---------------------------------------------------------------------
  // Local data
  // ---------------------------------------------------------------------

  function slugOfSite(id) {
    var sites = (S.state && S.state.sites) || [];
    for (var i = 0; i < sites.length; i++) if (sites[i].id === id) return sites[i].slug;
    return '';
  }

  function renderDataSiteOptions() {
    var sel = $('dataSiteSelect');
    var sites = S.state.sites || [];
    if (!sites.length) {
      sel.innerHTML = '<option value="">还没有站点</option>';
      return;
    }
    sel.innerHTML = sites.map(function (s) {
      return '<option value="' + esc(s.id) + '">/' + esc(s.slug) + '/ · ' + esc(s.title) + '（' + (s.collections || []).length + ' 个集合）</option>';
    }).join('');
    if (S.dataSite && sites.some(function (s) { return s.id === S.dataSite; })) sel.value = S.dataSite;
    else S.dataSite = sites[0].id;
    sel.value = S.dataSite;
    $('dataExportLink').href = '/admin/api/export?what=data&site=' + encodeURIComponent(S.dataSite);
  }

  function ensureDataSite() {
    var sites = (S.state && S.state.sites) || [];
    if (!S.dataSite || !sites.some(function (s) { return s.id === S.dataSite; })) {
      S.dataSite = sites.length ? sites[0].id : '';
      S.dataCollection = '';
    }
  }

  function loadData() {
    ensureDataSite();
    var siteId = S.dataSite;
    if (!siteId) {
      $('dataCollectionList').innerHTML = '';
      $('dataRecords').innerHTML = '<div class="empty">还没有站点，无法查看本地数据</div>';
      return;
    }
    var seq = ++S.dataSeq;
    var q = val('dataSearchInput');
    var url = 'data?site=' + encodeURIComponent(siteId);
    if (S.dataCollection && !q) url += '&collection=' + encodeURIComponent(S.dataCollection);
    if (q) url += '&q=' + encodeURIComponent(q);
    S.dataLoading = true;
    $('dataRecords').innerHTML = '<div class="empty">正在加载数据…</div>';
    api(url).then(function (res) {
      if (seq !== S.dataSeq) return;
      S.dataLoading = false;
      if (res.collection) {
        S.dataCollections = [{ name: res.collection, count: (res.records || []).length }];
        renderDataCollections(res.collection);
        renderDataRecords(res.collection, res.records || []);
      } else {
        var map = res.collections || {};
        var names = Object.keys(map);
        S.dataCollections = names.map(function (n) { return { name: n, count: map[n].length }; });
        if (!S.dataCollection && names.length) S.dataCollection = names[0];
        if (S.dataCollection && names.indexOf(S.dataCollection) < 0) S.dataCollection = names.length ? names[0] : '';
        renderDataCollections(S.dataCollection);
        if (q) {
          var allRecords = [];
          names.forEach(function (n) {
            (map[n] || []).forEach(function (r) { allRecords.push({ collection: n, record: r }); });
          });
          renderDataRecords('', allRecords, true);
        } else if (S.dataCollection) {
          renderDataRecords(S.dataCollection, map[S.dataCollection] || []);
        } else {
          $('dataRecords').innerHTML = '<div class="empty">该站点还没有写入任何本地数据。网页可以 POST 到 <code>/api/store/' + esc(slugOfSite(siteId)) + '/集合名</code> 保存记录。</div>';
        }
      }
    }).catch(function (e) {
      if (seq !== S.dataSeq) return;
      S.dataLoading = false;
      if (!handleAuthError(e)) $('dataRecords').innerHTML = '<div class="empty">加载失败：' + esc(e.message || '未知错误') + '</div>';
    });
  }

  function renderDataCollections(activeName) {
    var cols = S.dataCollections || [];
    if (!cols.length) {
      $('dataCollectionList').innerHTML = '';
      return;
    }
    $('dataCollectionList').innerHTML = cols.map(function (c) {
      var active = c.name === activeName;
      return '<button class="btn ' + (active ? 'btn-primary' : 'btn-ghost') + ' btn-sm" type="button" data-collection="' + esc(c.name) + '">' +
        esc(c.name) + ' · ' + fmtNum(c.count) + ' 条</button>';
    }).join('');
  }

  function renderDataRecords(collection, records, grouped) {
    if (!records.length) {
      $('dataRecords').innerHTML = '<div class="empty">没有记录' + (collection ? '（集合 ' + esc(collection) + '）' : '') + '</div>';
      return;
    }
    $('dataRecords').innerHTML = '<div class="data-list">' + records.map(function (entry) {
      var r = grouped ? entry.record : entry;
      var col = grouped ? entry.collection : collection;
      var key = col + '#' + r.id;
      var open = !!S.dataExpanded[key];
      var full = String(r.value || '');
      var shown = open ? full : full.slice(0, 220) + (full.length > 220 ? '…' : '');
      return '<div class="simple-item data-item" data-col="' + esc(col) + '" data-id="' + esc(r.id) + '">' +
        '<div class="simple-main">' +
          '<div class="simple-title">#' + esc(r.id) + ' <span class="muted">' + esc(fmtTime(r.createdAt)) + '</span> <span class="pill pill-plain">' + esc(col) + '</span></div>' +
          '<div class="simple-sub"><span class="mono-small">' + esc(shown) + '</span></div>' +
          '<div class="item-actions">' +
            '<button class="btn btn-ghost btn-sm" type="button" data-action="data-toggle">' + (open ? '收起' : '展开完整内容') + '</button>' +
            '<button class="btn btn-danger-soft btn-sm" type="button" data-action="data-delete">删除记录</button>' +
          '</div>' +
        '</div>' +
      '</div>';
    }).join('') + '</div>';
  }

  function onDataClick(ev) {
    var btn = ev.target.closest ? ev.target.closest('[data-action]') : null;
    if (!btn) return;
    var item = btn.closest('.data-item');
    if (!item) return;
    var col = item.getAttribute('data-col');
    var id = item.getAttribute('data-id');
    var act = btn.getAttribute('data-action');
    if (act === 'data-toggle') {
      var key = col + '#' + id;
      S.dataExpanded[key] = !S.dataExpanded[key];
      loadData();
      return;
    }
    if (act === 'data-delete') {
      confirmModal('删除这条记录？', '<p>站点 <code>/' + esc(slugOfSite(S.dataSite)) + '/</code> 集合 <code>' + esc(col) + '</code> 中的记录 #' + esc(id) + ' 将被删除。</p>', '删除', true, function (close) {
        return api('data/delete', { site: S.dataSite, collection: col, id: id }).then(function () {
          close(); showToast('已删除记录'); return loadState();
        });
      });
    }
  }

  // ---------------------------------------------------------------------
  // Logs
  // ---------------------------------------------------------------------

  function renderLogsSiteOptions() {
    var sel = $('logSite');
    var sites = S.state.sites || [];
    var cur = sel.value;
    sel.innerHTML = '<option value="">全部站点</option>' + sites.map(function (s) {
      return '<option value="' + esc(s.slug) + '">/' + esc(s.slug) + '/ · ' + esc(s.title) + '</option>';
    }).join('');
    if (cur) sel.value = cur;
  }

  function loadLogs() {
    var seq = ++S.logsSeq;
    var params = new URLSearchParams();
    var site = val('logSite');
    var kind = val('logKind');
    var status = val('logStatus');
    var q = val('logSearch');
    params.set('limit', val('logLimitSelect') || '200');
    if (site) params.set('site', site);
    if (kind) params.set('kind', kind);
    if (status) params.set('status', status);
    if (q) params.set('q', q);
    $('logTableWrap').innerHTML = '<div class="empty">正在加载访问记录…</div>';
    api('logs?' + params.toString()).then(function (res) {
      if (seq !== S.logsSeq) return;
      S.logs = res;
      renderLogs();
    }).catch(function (e) {
      if (seq !== S.logsSeq) return;
      if (!handleAuthError(e)) $('logTableWrap').innerHTML = '<div class="empty">加载失败：' + esc(e.message || '未知错误') + '</div>';
    });
  }

  function renderLogs() {
    var res = S.logs;
    if (!res) return;
    var sm = res.summary || {};
    $('logSummary').textContent = '匹配 ' + fmtNum(res.total || 0) + ' 条 · 2xx ' + fmtNum(sm.s2 || 0) + ' / 3xx ' + fmtNum(sm.s3 || 0) + ' / 4xx ' + fmtNum(sm.s4 || 0) + ' / 5xx ' + fmtNum(sm.s5 || 0) + ' · 保留 ' + fmtNum(res.retention || 0) + ' 条';
    var entries = res.entries || [];
    if (!entries.length) {
      $('logTableWrap').innerHTML = '<div class="empty">没有符合条件的访问记录</div>';
      return;
    }
    $('logTableWrap').innerHTML = '<table class="data-table"><thead><tr>' +
      '<th>时间</th><th>访客</th><th>类型</th><th>站点</th><th>请求</th><th>状态</th><th>流量</th>' +
      '</tr></thead><tbody>' + entries.map(function (e) {
        return '<tr>' +
          '<td class="mono-small">' + esc(e.time) + '</td>' +
          '<td>' + esc(e.name || e.ip) + (e.name ? '<br><span class="muted mono-small">' + esc(e.ip) + '</span>' : '') + '</td>' +
          '<td><span class="pill ' + (KIND_CLASS[e.kind] || 'pill-plain') + '">' + esc(KIND_LABEL[e.kind] || e.kind) + '</span></td>' +
          '<td><code>/' + esc(e.site) + '/</code></td>' +
          '<td class="mono-small">' + esc(e.method) + ' ' + esc(e.path) + '<br><span class="muted">' + esc((e.ua || '').slice(0, 90)) + '</span></td>' +
          '<td><span class="pill ' + (e.status >= 500 ? 'pill-red' : (e.status >= 400 ? 'pill-gold' : 'pill-green')) + '">' + esc(e.status) + '</span></td>' +
          '<td>' + fmtBytes(e.bytes || 0) + '</td>' +
        '</tr>';
      }).join('') + '</tbody></table>';
  }

  // ---------------------------------------------------------------------
  // 0.0.2 实时请求监视（RTT / 吞吐自适应 0.25–1.5 秒刷新）
  // ---------------------------------------------------------------------
  var LIVE_KIND_LABEL = {
    file: '文件', download: '下载', site: '网页', api: '接口', blocked: '拦截', ratelimit: '限速',
    portal: '门户', listing: '目录', miss: '未找到', other: '其他', admin: '后台', nas: 'NAS',
    speedtest: '测速', health: '健康检查'
  };

  function liveTime(ts) {
    var d = new Date(Number(ts) || Date.now());
    return pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds()) + '.' + Math.floor(d.getMilliseconds() / 100);
  }
  function liveHash(str) {
    var h = 2166136261;
    str = String(str || '');
    for (var i = 0; i < str.length; i++) { h ^= str.charCodeAt(i); h = Math.imul(h, 16777619); }
    return h >>> 0;
  }
  function liveDeviceTag(ip, ua) {
    var hex = (liveHash(ip + '|' + ua) % 65536).toString(16).toUpperCase();
    while (hex.length < 4) hex = '0' + hex;
    return '设备-' + hex;
  }
  function liveTagClass(ip, ua) { return liveHash(ip + '|' + ua) % 6; }
  function liveIsFileKind(kind) {
    return kind === 'file' || kind === 'download' || kind === 'nas' || kind === 'speedtest';
  }
  function liveMatches(e) {
    if (S.live.hideBefore && Number(e.endAt || 0) > 0 && Number(e.endAt) <= S.live.hideBefore) return false;
    if ($('liveOnlyFiles') && $('liveOnlyFiles').checked) {
      if (!liveIsFileKind(e.kind)) return false;
      if ((e.path || '').indexOf('/favicon.ico') === 0) return false;
      if (!e.active && (Number(e.status) === 204 || Number(e.bytes || 0) === 0)) return false;
    }
    return true;
  }
  function liveDeviceCell(e) {
    var tag = '<span class="live-devtag d' + (liveTagClass(e.ip, e.ua) % 6) + '">' + esc(liveDeviceTag(e.ip, e.ua)) + '</span>';
    var out = tag + ' <strong>' + esc(e.device || '未知设备') + '</strong>';
    if (e.visitor) out += ' <span class="pill pill-gold">' + esc(e.visitor) + '</span>';
    out += '<br><code>' + esc(e.ip || '') + '</code> ';
    var ncls = e.network === '局域网' ? 'pill-green' : (e.network === '本机' ? 'pill-blue' : 'pill-gold');
    out += '<span class="pill ' + ncls + '">' + esc(e.network || '未知网络') + '</span>';
    if (e.host) out += ' <span class="muted mono-small">' + esc(e.host) + '</span>';
    if (e.ua) out += '<span class="live-ua" title="' + esc(e.ua) + '">' + esc(e.ua) + '</span>';
    return out;
  }
  function liveStatusPill(e) {
    if (e.active) return '<span class="pill pill-gold">获取中</span>';
    var st = Number(e.status) || 0;
    var cls = st >= 500 ? 'pill-red' : (st >= 400 ? 'pill-gold' : (st >= 300 ? 'pill-blue' : 'pill-green'));
    return '<span class="pill ' + cls + '">' + esc(st || '—') + '</span>';
  }
  function liveFmtMs(ms) {
    ms = Math.max(0, Number(ms) || 0);
    if (ms < 1000) return (ms < 10 ? ms.toFixed(1) : Math.round(ms)) + ' ms';
    return (ms / 1000).toFixed(2) + ' s';
  }
  function liveFmtSpeed(bps) { return fmtBytes(Math.max(0, Number(bps) || 0)) + '/s'; }
  function liveDistanceInfo(rtt) {
    rtt = Math.max(0, Number(rtt) || 0);
    if (rtt <= 2) return { label: '本机 / 直连', sub: 'RTT ≤ 2 ms' };
    if (rtt <= 15) return { label: '局域网 · 很近', sub: 'RTT 2–15 ms' };
    if (rtt <= 50) return { label: '同网段 / 同城', sub: 'RTT 15–50 ms' };
    if (rtt <= 150) return { label: '同城 / 周边', sub: 'RTT 50–150 ms' };
    if (rtt <= 400) return { label: '跨城 / 跨网', sub: 'RTT 150–400 ms' };
    return { label: '远距离 / 跨网', sub: 'RTT > 400 ms' };
  }
  function liveComputeInterval(rtt, bytes) {
    // 0.25s 起步；RTT 每 1 ms 增加约 1.5 ms；每次数据量越大略增；限制在 0.25–1.5 秒。
    var kb = Math.max(0, Number(bytes) || 0) / 1024;
    var d = 0.25 + Math.max(0, Number(rtt) || 0) * 0.0015 + Math.min(0.35, kb * 0.012);
    d = Math.max(0.25, Math.min(1.5, d));
    return Math.round(d * 20) / 20;
  }
  function liveUpdateMetrics(res, rawLen, rtt) {
    var avg = S.live.rttAvg || rtt;
    if ($('liveRtt')) $('liveRtt').textContent = (rtt < 10 ? rtt.toFixed(1) : rtt.toFixed(0)) + ' ms';
    if ($('liveIntervalNow')) $('liveIntervalNow').textContent = S.live.interval.toFixed(2) + ' 秒';
    if ($('liveAdaptiveLabel')) $('liveAdaptiveLabel').textContent = '每 ' + S.live.interval.toFixed(2) + ' 秒自适应刷新';
    var bps = rawLen * 1000 / Math.max(rtt, 0.1);
    if ($('liveSpeed')) $('liveSpeed').textContent = fmtBytes(bps) + '/s';
    if ($('livePayloadSub')) $('livePayloadSub').textContent = '每次 ' + fmtBytes(rawLen);
    var di = liveDistanceInfo(avg);
    if ($('liveDistance')) $('liveDistance').textContent = di.label;
    if ($('liveDistanceSub')) $('liveDistanceSub').textContent = '按平均 RTT ' + (avg < 10 ? avg.toFixed(1) : avg.toFixed(0)) + ' ms · ' + di.sub + '（非物理米数）';
    if ($('liveRttSub')) $('liveRttSub').textContent = '最近 ' + (rtt < 10 ? rtt.toFixed(1) : rtt.toFixed(0)) + ' ms · 平滑 ' + (avg < 10 ? avg.toFixed(1) : avg.toFixed(0)) + ' ms';
  }
  function liveRender(res) {
    if (!res || !$('liveTableWrap')) return;
    S.live.lastRes = res;
    var actAll = res.active || [];
    var recAll = res.recent || [];
    var active = actAll.filter(liveMatches);
    var recent = recAll.filter(liveMatches);
    var limit = Number(val('liveLimit')) || 50;
    var shown = recent.slice(0, limit);
    var nowServer = Number(res.now) || Date.now();
    var devSeen = {};
    var all = actAll.concat(recAll);
    for (var di = 0; di < all.length; di++) {
      var de = all[di];
      if (de.active || (nowServer - Number(de.endAt || 0)) <= 60000) devSeen[(de.ip || '') + '|' + (de.ua || '')] = 1;
    }
    if ($('liveActiveNum')) $('liveActiveNum').textContent = fmtNum(actAll.length);
    if ($('liveDeviceNum')) $('liveDeviceNum').textContent = fmtNum(Object.keys(devSeen).length);
    if ($('liveStats')) {
      $('liveStats').classList.remove('is-err');
      $('liveStats').textContent = '正在获取 ' + actAll.length + ' · 最近 ' + recAll.length + ' 条 · 已跟踪 ' + fmtNum(res.totalTracked || 0);
    }
    if ($('liveActiveCount')) $('liveActiveCount').textContent = active.length + (active.length !== actAll.length ? ' / ' + actAll.length : '');
    if ($('liveRecentCount')) $('liveRecentCount').textContent = '显示 ' + shown.length + ' / ' + recAll.length + ' 条' + (($('liveOnlyFiles') && $('liveOnlyFiles').checked) ? ' · 仅文件/下载' : '');

    // 正在获取列表（用相邻两次轮询的字节差计算瞬时速度）
    var prev = S.live.prevBytes || {};
    var prevAt = S.live.prevAt || 0;
    var perfNow = (window.performance && performance.now) ? performance.now() : Date.now();
    var nextPrev = {};
    var actHtml = '';
    var actShow = active.slice(0, 30);
    for (var i = 0; i < actShow.length; i++) {
      var e = actShow[i];
      var inst = 0;
      var dtSec = prevAt ? (perfNow - prevAt) / 1000 : 0;
      if (dtSec > 0.03 && prev[e.id] != null && Number(e.bytes) >= Number(prev[e.id])) inst = (Number(e.bytes) - Number(prev[e.id])) / dtSec;
      var curSpeed = inst > 0 ? inst : (Number(e.speedBps) || 0);
      nextPrev[e.id] = e.bytes;
      var kindLabel = LIVE_KIND_LABEL[e.kind] || e.kind || '请求';
      actHtml += '<div class="live-active-row">' +
        '<span class="live-spinner"></span>' +
        '<div class="live-active-main">' +
          '<div class="live-active-title">' + liveDeviceCell(e) + '</div>' +
          '<div class="live-active-path"><code>' + esc(e.method || 'GET') + ' ' + esc(e.path || '') + '</code> <span class="pill ' + (e.kind === 'file' || e.kind === 'download' || e.kind === 'nas' ? 'pill-green' : 'pill-plain') + '">' + esc(kindLabel) + '</span></div>' +
          '<div class="live-bar"><i></i></div>' +
          '<div class="live-active-sub">已发送 <b>' + fmtBytes(e.bytes || 0) + '</b> · 平均 <b>' + liveFmtSpeed(e.speedBps || 0) + '</b> · 已用 <b>' + liveFmtMs(e.durationMs || 0) + '</b>' + (e.status ? ' · 状态 ' + esc(e.status) : '') + '</div>' +
        '</div>' +
        '<div class="live-active-speed"><b>' + liveFmtSpeed(curSpeed) + '</b><span>当前速度</span></div>' +
      '</div>';
    }
    S.live.prevBytes = nextPrev;
    S.live.prevAt = perfNow;
    $('liveActiveWrap').innerHTML = actHtml || ('<div class="live-empty">' + (($('liveOnlyFiles') && $('liveOnlyFiles').checked) ? '当前没有正在获取的文件 / 下载' : '当前没有正在进行的请求') + '</div>');

    // 最近完成表格
    if (!shown.length) {
      $('liveTableWrap').innerHTML = '<div class="live-empty">' + (recAll.length ? '当前筛选条件下没有记录' : '还没有完成的请求；让其他设备访问站点或下载文件后，这里会自动出现') + '</div>';
      return;
    }
    var rows = '';
    for (var j = 0; j < shown.length; j++) {
      var r = shown[j];
      var kl = LIVE_KIND_LABEL[r.kind] || r.kind || '其他';
      var kcls = KIND_CLASS[r.kind] || (r.kind === 'admin' ? 'pill-plain' : (r.kind === 'nas' ? 'pill-blue' : 'pill-soft'));
      rows += '<tr>' +
        '<td class="mono-small">' + esc(liveTime(r.endAt)) + '</td>' +
        '<td>' + liveDeviceCell(r) + '</td>' +
        '<td class="mono-small live-req"><code>' + esc(r.method || 'GET') + ' ' + esc(r.path || '') + '</code>' + (r.site ? ' <span class="muted">· /' + esc(r.site) + '/</span>' : '') + '</td>' +
        '<td><span class="pill ' + kcls + '">' + esc(kl) + '</span></td>' +
        '<td>' + liveStatusPill(r) + '</td>' +
        '<td class="live-num">' + fmtBytes(r.bytes || 0) + '</td>' +
        '<td class="live-num">' + liveFmtMs(r.durationMs || 0) + '</td>' +
        '<td class="live-num">' + liveFmtSpeed(r.speedBps || 0) + '</td>' +
      '</tr>';
    }
    $('liveTableWrap').innerHTML = '<table class="data-table"><thead><tr>' +
      '<th>完成时间</th><th>来源设备（谁在获取）</th><th>请求</th><th>类型</th><th>状态</th><th>大小</th><th>耗时</th><th>速度</th>' +
      '</tr></thead><tbody>' + rows + '</tbody></table>';
  }
  function liveSchedule(sec) {
    if (S.live.timer) { clearTimeout(S.live.timer); S.live.timer = null; }
    if (!S.live.running) return;
    var ms = Math.max(150, Math.min(3000, Math.round((sec || 0.5) * 1000)));
    S.live.timer = setTimeout(function () { S.live.timer = null; liveTick(); }, ms);
  }
  function liveTick() {
    if (!S.live.running) return;
    if (S.live.paused || document.hidden || S.tab !== 'logs' || !S.state) { liveSchedule(0.5); return; }
    var seq = ++S.live.seq;
    var t0 = (window.performance && performance.now) ? performance.now() : Date.now();
    api('live').then(function (res) {
      if (seq !== S.live.seq || !S.live.running) return;
      var nowPerf = (window.performance && performance.now) ? performance.now() : Date.now();
      var rtt = Math.max(0.1, nowPerf - t0);
      var rawLen = 0;
      try { rawLen = JSON.stringify(res).length; } catch (_) {}
      S.live.rttAvg = S.live.rttAvg > 0 ? (S.live.rttAvg * 0.7 + rtt * 0.3) : rtt;
      S.live.payload = rawLen;
      S.live.interval = liveComputeInterval(S.live.rttAvg, rawLen);
      liveUpdateMetrics(res, rawLen, rtt);
      liveRender(res);
      liveSchedule(S.live.interval);
    }).catch(function (e) {
      if (seq !== S.live.seq || !S.live.running) return;
      if (handleAuthError(e)) { stopLive(); return; }
      if ($('liveStats')) {
        $('liveStats').textContent = '实时刷新失败：' + ((e && e.message) || '连接中断') + '，稍后自动重试';
        $('liveStats').classList.add('is-err');
      }
      liveSchedule(1.2);
    });
  }
  function liveSyncPauseUi() {
    var p = !!S.live.paused;
    if ($('liveAuto')) $('liveAuto').checked = !p;
    if ($('livePauseBtn')) $('livePauseBtn').textContent = p ? '继续' : '暂停';
    var pulse = $('livePulse');
    if (pulse) pulse.className = 'live-pulse ' + (p ? 'is-paused' : (S.live.running ? 'is-on' : ''));
  }
  function liveSetPaused(paused) {
    S.live.paused = !!paused;
    if (S.live.timer) { clearTimeout(S.live.timer); S.live.timer = null; }
    liveSyncPauseUi();
    if (!S.live.paused && S.live.running) liveTick();
    else if ($('liveStats')) {
      $('liveStats').textContent = '已暂停自动刷新（正在获取与最近记录保留在最后一次快照）';
    }
  }
  function startLive() {
    if (!S.state || S.tab !== 'logs' || !$('liveCard') || S.live.running) return;
    S.live.running = true;
    S.live.paused = false;
    S.live.rttAvg = 0;
    S.live.prevBytes = {};
    S.live.prevAt = 0;
    S.live.seq++;
    liveSyncPauseUi();
    liveTick();
  }
  function stopLive() {
    S.live.running = false;
    S.live.seq++;
    if (S.live.timer) { clearTimeout(S.live.timer); S.live.timer = null; }
    var pulse = $('livePulse');
    if (pulse) pulse.className = 'live-pulse';
  }

  // ---------------------------------------------------------------------
  // Audit
  // ---------------------------------------------------------------------

  function loadAudit() {
    var seq = ++S.auditSeq;
    var params = new URLSearchParams();
    params.set('limit', val('auditLimit') || '200');
    var q = val('auditSearch');
    if (q) params.set('q', q);
    $('auditList').innerHTML = '<div class="empty">正在加载审计记录…</div>';
    api('audit?' + params.toString()).then(function (res) {
      if (seq !== S.auditSeq) return;
      S.audit = res;
      renderAudit();
    }).catch(function (e) {
      if (seq !== S.auditSeq) return;
      if (!handleAuthError(e)) $('auditList').innerHTML = '<div class="empty">加载失败：' + esc(e.message || '未知错误') + '</div>';
    });
  }

  function renderAudit() {
    var res = S.audit;
    if (!res) return;
    $('auditCountText').textContent = '匹配 ' + fmtNum(res.total || 0) + ' 条 · 最多保留 ' + fmtNum(res.retention || 0) + ' 条';
    var entries = res.entries || [];
    if (!entries.length) {
      $('auditList').innerHTML = '<div class="empty">没有符合条件的审计记录</div>';
      return;
    }
    $('auditList').innerHTML = entries.map(function (e) {
      return '<div class="simple-item"><div class="simple-main">' +
        '<div class="simple-title">' + esc(e.action) + ' <span class="pill ' + (e.ok ? 'pill-green' : 'pill-red') + '">' + (e.ok ? '成功' : '失败') + '</span></div>' +
        '<div class="simple-sub">' + esc(e.detail || '') + '</div>' +
        '<div class="simple-sub muted">' + esc(e.time) + ' · IP ' + esc(e.ip) + '</div>' +
        '</div></div>';
    }).join('');
  }

  // ---------------------------------------------------------------------
  // HTTPS
  // ---------------------------------------------------------------------

  // ---- 2.5.1: custom domain hints + built-in local DNS ----
  var LOCAL_SUFFIXES = ['.lan', '.local', '.home', '.home.arpa', '.internal', '.localhost', '.test', '.example', '.invalid'];

  function parseDomainList(text) {
    return String(text || '').split(/[,，\s;；]+/).map(function (d) { return d.trim().toLowerCase().replace(/\.$/, ''); }).filter(function (d) { return !!d; });
  }

  function publicDomainList(text) {
    return parseDomainList(text).filter(function (d) {
      if (d.indexOf('.') < 0) return false; // single-label names are LAN-style
      return !LOCAL_SUFFIXES.some(function (sfx) { return d === sfx.slice(1) || d.slice(-sfx.length) === sfx; });
    });
  }

  function renderDomainWarning() {
    var list = publicDomainList(val('tlsDomains'));
    var box = $('tlsDomainWarn');
    if (box) {
      if (list.length) {
        box.hidden = false;
        box.innerHTML = '<strong>注意：</strong>' + list.map(esc).join('、') + ' 看起来是公网域名。轻页不会修改公网 DNS——如果它没有在你的路由器 / hosts 里指向这台手机，浏览器打开的就是外网上的同名网站，而不是本机。建议：改用 <code>nas.lan</code>、<code>home.lan</code> 这类只有局域网认识的域名；或者保留这个域名，同时开启下方「本地 DNS」，并把访问设备的 DNS 改成这台手机的 IP。';
      } else {
        box.hidden = true;
        box.textContent = '';
      }
    }
    var box2 = $('dnsPublicHint');
    if (box2) {
      if (list.length) {
        box2.hidden = false;
        box2.innerHTML = '开启本地 DNS 后，填写的自定义域名 ' + list.map(function (d) { return '<code>' + esc(d) + '</code>'; }).join('、') + ' 会解析到这台手机；上方证书 SAN 必须包含同样的域名（在「自定义域名」里保存后自动重签）。';
      } else {
        box2.hidden = false;
        box2.innerHTML = '当前还没有填写自定义域名，开启后只会解析 <code>lanpage.lan</code>、<code>lanpage.local</code>、<code>lan.home</code> 这三个内置名字。想要 <code>example.lan</code> 这类名字生效，请先在上方「自定义域名」里填写并保存。';
      }
    }
  }

  function renderDns() {
    var srv = S.state.server || {};
    var dns = srv.dns || {};
    var pill = $('dnsStatePill');
    if (pill) {
      if (dns.running) { pill.textContent = '运行中'; pill.className = 'pill pill-green'; }
      else if (dns.enabled) { pill.textContent = '已开启 · 未运行'; pill.className = 'pill pill-gold'; }
      else { pill.textContent = '未开启'; pill.className = 'pill pill-plain'; }
    }
    if ($('dnsEnabled')) $('dnsEnabled').checked = !!dns.enabled;
    if ($('dnsPort')) $('dnsPort').value = dns.port || 53;
    if ($('dnsUpstream')) $('dnsUpstream').value = dns.upstream || '';
    var box = $('dnsStatus');
    if (box) {
      var items = [];
      if (dns.running) {
        items.push('<div class="simple-item"><div class="simple-main"><div class="simple-title">正在监听 UDP ' + esc(dns.port) + ' <span class="pill pill-green">解析到 ' + esc(dns.ip || '（请先连接 Wi‑Fi）') + '</span></div>' +
          '<div class="simple-sub">把访问设备的 Wi‑Fi DNS 改成 <code>' + esc(dns.ip || '手机 IP') + '</code>，然后访问自定义域名即可打开本机。</div></div></div>');
      } else if (dns.enabled) {
        items.push('<div class="simple-item"><div class="simple-main"><div class="simple-title">已开启但未能启动</div><div class="simple-sub">' + esc(dns.error || '服务尚未运行（请先启动局域网共享）') + '</div></div></div>');
      } else {
        items.push('<div class="simple-item"><div class="simple-main"><div class="simple-title">本地 DNS 未开启</div><div class="simple-sub">开启后，自定义域名和 lanpage.lan / lan.home 会被解析到这台手机；其他域名转发到上游 DNS。</div></div></div>');
      }
      if (dns.running) {
        items.push('<div class="simple-item"><div class="simple-main"><div class="simple-title">解析到本机的名字</div><div class="simple-sub"><div class="tag-list">' +
          (dns.names || []).map(function (n) { return '<span class="pill pill-soft">' + esc(n) + '</span>'; }).join('') + '</div></div></div></div>');
        items.push('<div class="simple-item"><div class="simple-main"><div class="simple-title">查询统计</div><div class="simple-sub">共 ' + fmtNum(dns.queries || 0) + ' 次 · 本机命中 ' + fmtNum(dns.hits || 0) + ' · 转发上游 ' + fmtNum(dns.forwarded || 0) + ' · 失败 ' + fmtNum(dns.failed || 0) + '</div></div></div>');
      }
      box.innerHTML = items.join('');
    }
    renderDomainWarning();
  }

  function renderHttps() {
    var srv = S.state.server;
    var tls = srv.tls;
    var pill = $('tlsStatePill');
    if (srv.httpsEnabled) {
      pill.textContent = srv.httpsActive ? '运行中' : '已开启 · 待生效';
      pill.className = 'pill ' + (srv.httpsActive ? 'pill-green' : 'pill-gold');
    } else {
      pill.textContent = '未开启';
      pill.className = 'pill pill-plain';
    }
    $('tlsEnabled').checked = !!srv.httpsEnabled;
    $('tlsRedirect').checked = !!srv.httpsRedirect;
    $('tlsPort').value = srv.httpsPort || 8443;
    $('tlsDomains').value = srv.customDomains || '';

    var httpUrls = adminUrls(srv);
    var list = [];
    list.push('<div class="simple-item"><div class="simple-main"><div class="simple-title">HTTP 访问</div><div class="simple-sub">' +
      httpUrls.map(function (u) { return '<code>' + esc(u) + '</code>'; }).join(' · ') + ' · 端口 ' + esc(srv.port) + '</div></div></div>');
    if (srv.httpsEnabled) {
      var hUrls = httpsUrls(srv);
      list.push('<div class="simple-item"><div class="simple-main"><div class="simple-title">HTTPS 访问 <span class="pill ' + (srv.httpsActive ? 'pill-green' : 'pill-gold') + '">' + (srv.httpsActive ? '正在监听' : '待重启生效') + '</span></div>' +
        '<div class="simple-sub">' + hUrls.map(function (u) { return '<code>' + esc(u) + '</code>'; }).join(' · ') + ' · 端口 ' + esc(srv.httpsPort) + '</div>' +
        '<div class="simple-sub">HTTP 自动跳转 HTTPS：' + (srv.httpsRedirect ? '已开启' : '未开启') + ' · 自定义域名：' + esc(srv.customDomains || '未填写') + '</div></div></div>');
    } else {
      list.push('<div class="simple-item"><div class="simple-main"><div class="simple-title">HTTPS 未开启</div><div class="simple-sub">在下方“HTTPS 设置”打开开关并保存即可同时监听 HTTP 与 HTTPS。</div></div></div>');
    }
    $('tlsStatus').innerHTML = list.join('');
    renderDns();

    var cert = $('tlsCertInfo');
    if (!tls) {
      cert.innerHTML = '<div class="empty">还没有生成证书：保存 HTTPS 设置或点击“重签服务器证书”后会自动生成根证书 CA 与服务器证书。</div>';
      return;
    }
    function row(k, v) { return '<div class="cert-row"><span>' + esc(k) + '</span><div>' + v + '</div></div>'; }
    cert.innerHTML =
      row('根证书 CA', '有效期 ' + esc(fmtTime(tls.caNotBefore)) + ' 至 ' + esc(fmtTime(tls.caNotAfter))) +
      row('CA 指纹', '<code>SHA-256 ' + esc(tls.caFingerprint) + '</code>') +
      row('服务器证书', '有效期 ' + esc(fmtTime(tls.serverNotBefore)) + ' 至 ' + esc(fmtTime(tls.serverNotAfter))) +
      row('服务器指纹', '<code>SHA-256 ' + esc(tls.serverFingerprint) + '</code>') +
      row('签发者', esc(tls.issuer || '')) +
      row('使用者', esc(tls.subject || '')) +
      row('域名 SAN', '<div class="tag-list">' + (tls.dnsNames || []).map(function (d) { return '<span class="pill pill-soft">' + esc(d) + '</span>'; }).join('') + '</div>') +
      row('IP SAN', '<div class="tag-list">' + (tls.ipAddresses || []).map(function (d) { return '<span class="pill pill-plain">' + esc(d) + '</span>'; }).join('') + '</div>');
  }

  // ---------------------------------------------------------------------
  // Settings
  // ---------------------------------------------------------------------

  function renderBindOptions(srv) {
    var box = $('bindOptions');
    var cur = srv.bindMode || 'auto';
    var items = [];
    items.push({ value: 'auto', title: '自动 · 所有网卡（推荐）', sub: '监听 0.0.0.0，Wi‑Fi / 热点下其他设备都能访问' });
    (srv.ifaces || []).forEach(function (i) {
      items.push({ value: 'iface:' + i.name, title: i.ip + '（' + i.name + '）', sub: '只监听这张网卡的地址' });
    });
    items.push({ value: 'loopback', title: '仅本机 127.0.0.1', sub: '只有这台手机自己能访问' });
    items.push({ value: 'manual', title: '手动指定 IP…', sub: '填写本机当前网卡 IP，并在下方输入' });
    var known = items.some(function (it) { return it.value === cur; });
    if (!known && cur) items.unshift({ value: cur, title: cur + '（当前配置）', sub: '网卡当前可能不可用，保存前建议重新选择' });
    box.innerHTML = items.map(function (it) {
      return '<label class="choice"><input type="radio" name="bindMode" value="' + esc(it.value) + '"' + (it.value === cur ? ' checked' : '') + '>' +
        '<span class="choice-body"><strong>' + esc(it.title) + '</strong><small>' + esc(it.sub) + '</small></span></label>';
    }).join('');
  }

  function renderSettings() {
    var srv = S.state.server;
    $('serverPort').value = srv.port;
    $('manualIpInput').value = srv.manualIp || '';
    renderBindOptions(srv);

    $('portalTitle').value = srv.portalTitle || '';
    $('portalSubtitle').value = srv.portalSubtitle || '';
    $('portalAnnouncement').value = srv.portalAnnouncement || '';
    $('portalFooter').value = srv.portalFooter || '';
    $('portalTheme').value = srv.portalTheme || 'green';
    $('portalEnabled').checked = !!srv.portalEnabled;
    $('directoryListing').checked = !!srv.directoryListing;

    $('startupMode').value = srv.startupMode || 'confirm';
    $('globalRateLimit').value = srv.globalRateLimit;
    $('storeWriteLimit').value = srv.storeWriteLimit;
    $('loginMaxFails').value = srv.loginMaxFails;
    $('loginLockMinutes').value = srv.loginLockMinutes;
    $('sessionTimeoutMinutes').value = srv.sessionTimeoutMinutes;
    $('logLimitInput').value = srv.logLimit;
    $('frameProtect').checked = !!srv.frameProtect;
    $('workerThreads').value = srv.workerThreads == null ? 8 : srv.workerThreads;
    $('maxConnPerIp').value = srv.maxConnPerIp == null ? 0 : srv.maxConnPerIp;
    $('logKeepDays').value = srv.logKeepDays == null ? 0 : srv.logKeepDays;
    $('rateLimitExempt').value = srv.rateLimitExempt || '';
    $('autoBanThreshold').value = srv.autoBanThreshold == null ? 20 : srv.autoBanThreshold;
    $('autoBanMinutes').value = srv.autoBanMinutes == null ? 10 : srv.autoBanMinutes;
    $('dailyStopTime').value = srv.dailyStopTime || '';
    $('idleStopMinutes').value = srv.idleStopMinutes == null ? 0 : srv.idleStopMinutes;
    $('lowSpaceMb').value = srv.lowSpaceMb == null ? 500 : srv.lowSpaceMb;
    $('speedtestEnabled').checked = !!srv.speedtestEnabled;
    $('healthzEnabled').checked = srv.healthzEnabled !== false;
    $('autoBanEnabled').checked = !!srv.autoBanEnabled;
    // ---- 2.5.0 ----
    $('adminAllowlist').value = srv.adminAllowlist || '';
    $('bandwidthKbps').value = srv.bandwidthKbps == null ? 0 : srv.bandwidthKbps;
    $('dailyIpLimit').value = srv.dailyIpLimit == null ? 0 : srv.dailyIpLimit;
    $('backupTime').value = srv.backupTime || '03:00';
    $('backupKeep').value = srv.backupKeep == null ? 7 : srv.backupKeep;
    $('portalAccent').value = srv.portalAccent || '';
    $('globalMaintenanceMsg').value = srv.globalMaintenanceMsg || '';
    $('uaBlocklist').value = srv.uaBlocklist || '';
    $('globalHeaders').value = srv.globalHeaders || '';
    $('globalMaintenance').checked = !!srv.globalMaintenance;
    $('sensitiveGuard').checked = srv.sensitiveGuard !== false;
    $('strictMethods').checked = !!srv.strictMethods;
    $('logNoUa').checked = !!srv.logNoUa;
    $('backupEnabled').checked = !!srv.backupEnabled;

    $('accountUser').value = S.state.primaryAdminUser || S.state.adminUser || '';
    updateStrength();
  }

  function selectedBindMode() {
    var els = document.querySelectorAll('input[name="bindMode"]');
    for (var i = 0; i < els.length; i++) if (els[i].checked) return els[i].value;
    return 'auto';
  }

  function serverPayload() {
    var srv = S.state.server;
    return {
      port: val('serverPort'),
      bindMode: selectedBindMode(),
      manualIp: val('manualIpInput'),
      autoStart: (val('startupMode') || srv.startupMode) === 'auto' ? '1' : '0',
      portalTitle: val('portalTitle'),
      portalSubtitle: val('portalSubtitle'),
      portalEnabled: val('portalEnabled'),
      directoryListing: val('directoryListing'),
      visitorMode: srv.visitorMode || 'open',
      logLimit: val('logLimitInput')
    };
  }

  function advancedPayload(override) {
    var srv = S.state.server;
    var base = {
      startupMode: val('startupMode') || srv.startupMode,
      httpsEnabled: val('tlsEnabled'),
      httpsPort: val('tlsPort'),
      httpsRedirect: val('tlsRedirect'),
      customDomains: val('tlsDomains'),
      portalAnnouncement: val('portalAnnouncement'),
      portalFooter: val('portalFooter'),
      portalTheme: val('portalTheme') || srv.portalTheme,
      globalRateLimit: val('globalRateLimit'),
      storeWriteLimit: val('storeWriteLimit'),
      loginMaxFails: val('loginMaxFails'),
      loginLockMinutes: val('loginLockMinutes'),
      sessionTimeoutMinutes: val('sessionTimeoutMinutes'),
      frameProtect: val('frameProtect'),
      workerThreads: val('workerThreads'),
      maxConnPerIp: val('maxConnPerIp'),
      logKeepDays: val('logKeepDays'),
      rateLimitExempt: val('rateLimitExempt'),
      autoBanThreshold: val('autoBanThreshold'),
      autoBanMinutes: val('autoBanMinutes'),
      dailyStopTime: val('dailyStopTime'),
      idleStopMinutes: val('idleStopMinutes'),
      lowSpaceMb: val('lowSpaceMb'),
      speedtestEnabled: val('speedtestEnabled'),
      healthzEnabled: val('healthzEnabled'),
      autoBanEnabled: val('autoBanEnabled'),
      adminAllowlist: val('adminAllowlist'),
      bandwidthKbps: val('bandwidthKbps'),
      dailyIpLimit: val('dailyIpLimit'),
      backupTime: val('backupTime'),
      backupKeep: val('backupKeep'),
      portalAccent: val('portalAccent'),
      globalMaintenanceMsg: val('globalMaintenanceMsg'),
      uaBlocklist: val('uaBlocklist'),
      globalHeaders: val('globalHeaders'),
      globalMaintenance: val('globalMaintenance'),
      sensitiveGuard: val('sensitiveGuard'),
      strictMethods: val('strictMethods'),
      logNoUa: val('logNoUa'),
      backupEnabled: val('backupEnabled')
    };
    if (override) Object.keys(override).forEach(function (k) { base[k] = override[k]; });
    return base;
  }

  // ===================== 2.5.0 新面板 =====================
  function rankListHtml(items, unit) {
    if (!items || !items.length) return '<div class="empty">暂无数据</div>';
    var max = 1;
    items.forEach(function (it) { var n = Number(it.count) || 0; if (n > max) max = n; });
    return items.map(function (it) {
      var name = String(it.name == null ? '' : it.name);
      var n = Number(it.count) || 0;
      var pct = Math.max(4, Math.round(n / max * 100));
      return '<div class="rank-row"><div class="rank-name" title="' + esc(name) + '">' + esc(name.length > 48 ? name.slice(0, 46) + '…' : name) + '</div>' +
        '<div class="rank-bar"><span style="width:' + pct + '%"></span></div><div class="rank-val">' + fmtNum(n) + ' ' + unit + '</div></div>';
    }).join('');
  }

  function renderInsights() {
    var st = S.state;
    if (!st) return;
    var stats = st.stats || {};
    var rt = (st.runtime && st.runtime.runtime) || {};
    var hourly = stats.hourly || [];
    var maxH = 1;
    for (var i = 0; i < 24; i++) { var v = Number(hourly[i]) || 0; if (v > maxH) maxH = v; }
    var hb = $('hourlyHeat'); var hl = $('hourlyLabels');
    if (hb) {
      var hh = '';
      for (var h = 0; h < 24; h++) {
        var cnt = Number(hourly[h]) || 0;
        var ph = Math.round(Math.sqrt(cnt / maxH) * 100);
        hh += '<div class="heat-col" title="' + h + ':00 - ' + h + ':59：' + fmtNum(cnt) + ' 次"><span style="height:' + (cnt ? Math.max(6, ph) : 2) + '%"></span></div>';
      }
      hb.innerHTML = hh;
    }
    if (hl) { var lh = ''; for (var k = 0; k < 24; k += 3) lh += '<span>' + k + '时</span>'; hl.innerHTML = lh; }
    var el;
    function kvPairs(list) {
      return (list || []).map(function (x) { return { name: x.k != null ? x.k : (x.name != null ? x.name : ''), count: x.n != null ? x.n : (x.count || 0) }; });
    }
    el = $('topPathsList');
    if (el) el.innerHTML = rankListHtml(kvPairs(stats.topPaths), '次');
    el = $('topIpsList');
    if (el) el.innerHTML = rankListHtml(kvPairs(stats.topIps), '次');
    el = $('topFilesList');
    if (el) el.innerHTML = rankListHtml((stats.topFiles || []).map(function (x) {
      var nm = (x.site && x.site !== 'portal' ? '/' + x.site : (x.site === 'portal' ? '/（门户）' : '')) + (x.path || '');
      return { name: nm || x.path || '—', count: x.n != null ? x.n : (x.count || 0) };
    }), '次');
    el = $('topUasList');
    if (el) el.innerHTML = rankListHtml(kvPairs(stats.topUas), '次');
    el = $('statusDistList');
    if (el) el.innerHTML = rankListHtml(kvPairs(stats.statusDist).map(function (x) {
      var k2 = String(x.name);
      return { name: k2 + ' ' + ({ '2': '成功', '3': '重定向', '4': '客户端错误', '5': '服务端错误' }[k2.charAt(0)] || ''), count: x.count };
    }), '次');
    var smp = rt.samples || [];
    var last = smp.slice(-6).reverse();
    el = $('sampleList');
    if (el) {
      el.innerHTML = last.length ? last.map(function (p) {
        var d = new Date(p.t * 1000);
        var hhmm = ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
        return '<div class="rank-row"><div class="rank-name">' + hhmm + '</div><div class="rank-val" style="width:auto">在线 ' + (p.active || 0) + ' · ' + fmtNum(p.reqMin || 0) + ' 次/分 · ' + fmtBytes(p.bytes || 0) + '/分</div></div>';
      }).join('') : '<div class="empty">采样将在服务启动约 30 秒后出现</div>';
    }
  }

  function loadBackups() {
    return api('backups').then(function (r) {
      var box = $('backupList'); if (!box) return;
      var items = r.items || [];
      var total = 0;
      items.forEach(function (x) { total += Number(x.size) || 0; });
      var info = $('backupInfo');
      if (info) info.textContent = '自动备份：' + (r.enabled ? ('已开启，每天 ' + (r.time || '03:00') + '，保留 ' + (r.keep || 7) + ' 份') : '未开启（在「设置 → 安全 / 访问 / 运维（2.5.0）」里开启）') + ' · 现有 ' + items.length + ' 份 · 共 ' + fmtBytes(total);
      box.innerHTML = items.length ? items.map(function (b2) {
        return '<div class="simple-item"><div class="simple-main"><div class="simple-title">' + esc(b2.name) + '</div><div class="simple-sub">' + fmtBytes(b2.size || 0) + ' · ' + esc(b2.timeText || fmtTime(b2.mtime)) + '</div></div>' +
          '<div class="simple-actions"><a class="btn btn-ghost btn-sm" href="/admin/api/backup/download?name=' + encodeURIComponent(b2.name) + '" download>下载</a>' +
          '<button class="btn btn-danger-soft btn-sm" type="button" data-delbackup="' + esc(b2.name) + '">删除</button></div></div>';
      }).join('') : '<div class="empty">还没有备份，点「立即备份」生成一份</div>';
    }).catch(function (e) { if (handleAuthError(e)) return; if (!e.network) showToast(e.message || '加载备份失败', true); });
  }

  function loadSessions() {
    return api('sessions').then(function (r) {
      var box = $('sessionList'); if (!box) return;
      var list = r.sessions || [];
      box.innerHTML = list.length ? list.map(function (s) {
        return '<div class="simple-item"><div class="simple-main"><div class="simple-title">' + (s.current ? '<span class="pill pill-soft">当前会话</span> ' : '') + '会话 ' + esc(s.id) + '</div>' +
          '<div class="simple-sub">IP ' + esc(s.ip || '—') + ' · 登录 ' + esc(s.createdText || fmtTime(s.created)) + ' · 最近活动 ' + esc(s.lastSeenText || fmtTime(s.lastSeen)) + (s.ua ? ' · ' + esc(String(s.ua).slice(0, 60)) : '') + '</div></div>' +
          (s.current ? '' : '<div class="simple-actions"><button class="btn btn-danger-soft btn-sm" type="button" data-kicksession="' + esc(s.id) + '">注销</button></div>') + '</div>';
      }).join('') : '<div class="empty">暂无会话</div>';
    }).catch(function (e) { if (handleAuthError(e)) return; });
  }

  function loadTotp() {
    return api('totp/status').then(function (r) {
      var pill = $('totpStatusPill'); var box = $('totpBox'); var setup = $('totpSetupBox');
      if (!pill) return;
      if (r.enabled) {
        pill.textContent = '已开启'; pill.className = 'pill pill-green';
        box.innerHTML = '<button id="totpDisableBtn" class="btn btn-danger-soft btn-sm" type="button">关闭两步验证</button>';
        if (setup) setup.hidden = true;
      } else {
        pill.textContent = '未开启'; pill.className = 'pill pill-plain';
        box.innerHTML = '<button id="totpSetupBtn" class="btn btn-primary btn-sm" type="button">开始设置两步验证</button>';
        if (setup) setup.hidden = true;
      }
    }).catch(function (e) { if (handleAuthError(e)) return; });
  }

  function loadSelfCheck() {
    return api('selfcheck').then(function (r) {
      var box = $('selfCheckGrid'); if (!box) return;
      var items = r.checks || [];
      var passed = 0;
      box.innerHTML = items.map(function (c) {
        if (c.ok) passed++;
        return '<div class="health-item ' + (c.ok ? 'is-on' : 'is-warn') + '"><div class="health-label">' + esc(c.name) + '</div><div class="health-value">' + esc(c.detail) + '</div></div>';
      }).join('');
      var line = $('selfCheckLine');
      if (line) line.textContent = '自检：' + passed + ' 项正常，' + (r.failed || 0) + ' 项需关注' + (r.checkedAt ? '（' + fmtTime(r.checkedAt) + '）' : '');
    }).catch(function (e) { if (handleAuthError(e)) return; });
  }

  function loadDataStats() {
    return api('data/stats').then(function (r) {
      var box = $('dataStatsBox'); if (!box) return;
      var sitesStats = r.sites || [];
      var sel = $('dataImportCollection');
      var cur = S.dataCollection || '';
      var cols = [];
      box.innerHTML = sitesStats.length ? sitesStats.map(function (st2) {
        var cs = st2.collections || [];
        if (st2.id === S.dataSite) cs.forEach(function (c) { cols.push(c.name); });
        return '<div class="simple-item"><div class="simple-main"><div class="simple-title">' + esc(st2.title || st2.slug) + '</div><div class="simple-sub">集合 ' + cs.length + ' 个 · 记录 ' + fmtNum(st2.records || 0) + ' 条 · 占用 ' + fmtBytes(st2.bytes || 0) + '</div></div></div>';
      }).join('') + '<div class="simple-item"><div class="simple-main"><div class="simple-title">合计</div><div class="simple-sub">' + fmtNum(r.totalRecords || 0) + ' 条记录 · 占用 ' + fmtBytes(r.totalBytes || 0) + '</div></div></div>' : '<div class="empty">暂无站点数据</div>';
      if (sel) {
        if (cur && cols.indexOf(cur) < 0) cols.push(cur);
        if (!cols.length) cols = ['records'];
        sel.innerHTML = cols.map(function (c) { return '<option value="' + esc(c) + '"' + (c === cur ? ' selected' : '') + '>' + esc(c) + '</option>'; }).join('');
      }
    }).catch(function (e) { if (handleAuthError(e)) return; });
  }

  function runGlobalSearch(q) {
    q = (q || '').trim().toLowerCase();
    if (!q) return;
    var st = S.state || {};
    var hits = [];
    (st.sites || []).forEach(function (s) {
      if ((s.title || '').toLowerCase().indexOf(q) >= 0 || (s.slug || '').toLowerCase().indexOf(q) >= 0 || (s.description || '').toLowerCase().indexOf(q) >= 0) hits.push({ kind: '站点', title: s.title, sub: '/' + s.slug + '/' + (s.category ? ' · ' + s.category : ''), tab: 'sites', site: s.title });
    });
    (st.visitors || []).forEach(function (v) { if ((v.name || '').toLowerCase().indexOf(q) >= 0 || (v.pattern || '').indexOf(q) >= 0) hits.push({ kind: '访客', title: v.name, sub: v.pattern, tab: 'access' }); });
    (st.tickets || []).forEach(function (t) { if ((t.name || '').toLowerCase().indexOf(q) >= 0 || (t.note || '').toLowerCase().indexOf(q) >= 0) hits.push({ kind: '通行券', title: t.name, sub: t.note || '', tab: 'access' }); });
    (st.logs || []).forEach(function (l) { if ((l.path || '').toLowerCase().indexOf(q) >= 0 || (l.ip || '').indexOf(q) >= 0) hits.push({ kind: '日志', title: l.path, sub: l.ip + ' · ' + l.status, tab: 'logs' }); });
    var seen = {}; var uniq = [];
    hits.forEach(function (h) { var key = h.kind + '|' + h.title + '|' + h.sub; if (!seen[key]) { seen[key] = 1; uniq.push(h); } });
    var html;
    if (!uniq.length) html = '<p class="hint">没有找到与「' + esc(q) + '」相关的站点、访客、通行券或访问日志。</p>';
    else html = '<div class="simple-list">' + uniq.slice(0, 60).map(function (h) {
        return '<div class="simple-item"><div class="simple-main"><div class="simple-title"><span class="pill pill-plain">' + h.kind + '</span> ' + esc(h.title) + '</div><div class="simple-sub">' + esc(h.sub) + '</div></div>' +
          '<div class="simple-actions"><button class="btn btn-soft btn-sm" type="button" data-gs-tab="' + h.tab + '" data-gs-site="' + esc(h.site || '') + '">前往</button></div></div>';
      }).join('') + '</div>';
    openModal('搜索结果：' + q + '（' + uniq.length + ' 条）', html, [{ label: '关闭', cls: 'btn-ghost', onClick: function () { closeModal(); } }]);
  }

  function showRestartModal(urls) {
    var list = (urls || []).length ? urls : [];
    var html = '<p>设置已保存，服务正在自动重启。重启后如果端口或监听地址变了，旧地址会失效，请使用下面的新地址访问后台：</p>' +
      (list.length ? '<ul class="url-list">' + list.map(function (u) { return '<li><code>' + esc(u) + '/admin/</code></li>'; }).join('') + '</ul>' : '<p>请稍候刷新本页。</p>') +
      '<p class="hint">手机 App 前台通知会自动更新；如果浏览器提示无法连接，请等待几秒后点“重新加载”。</p>';
    openModal('服务正在重启', html, [
      { label: '我知道了', cls: 'btn-primary', onClick: function (close) { close(); } }
    ]);
  }

  function waitRestart() {
    S.restartSeq++;
    var seq = S.restartSeq;
    (function retry(n) {
      sleep(1800).then(function () {
        if (seq !== S.restartSeq) return;
        api('session').then(function (s) {
          if (seq !== S.restartSeq) return;
          if (s && s.authenticated) loadState().then(function () { showToast('服务已重启并生效'); });
          else if (s && !s.authenticated) loadState();
        }).catch(function () { if (n < 8) retry(n + 1); });
      });
    })(0);
  }

  function saveWithRestart(promiseFn, errorEl, btn) {
    showError(errorEl, '');
    btn.disabled = true;
    return promiseFn().then(function (r) {
      btn.disabled = false;
      if (r && r.restart) {
        showRestartModal(r.urls || []);
        waitRestart();
      } else {
        return loadState().then(function () { showToast('已保存'); });
      }
    }).catch(function (e) {
      btn.disabled = false;
      if (!handleAuthError(e)) showError(errorEl, e.message || '保存失败');
    });
  }

  function accountStrength(pw) {
    if (!pw) return 0;
    var score = 0;
    if (pw.length >= 8) score++;
    if (pw.length >= 12) score++;
    if (/[a-z]/.test(pw) && /[A-Z]/.test(pw)) score++;
    if (/\d/.test(pw) && /[^A-Za-z0-9]/.test(pw)) score++;
    return Math.min(4, Math.max(1, score));
  }

  function updateStrength() {
    var el = $('passStrength');
    if (!el) return;
    var pw = val('accountPass');
    var score = accountStrength(pw);
    el.className = 'strength s' + score;
    var labels = ['', '较弱', '一般', '较强', '很强'];
    el.innerHTML = '<div class="strength-bar"><i style="width:' + (score * 25) + '%"></i></div><span>' + (pw ? ('密码强度：' + labels[score]) : '4–32 位可见字符，建议混合大小写、数字与符号') + '</span>';
  }

  // ---------------------------------------------------------------------
  // Wire events
  // ---------------------------------------------------------------------

  function wireEvents() {
    $('loginForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      var user = val('loginUser');
      var pass = $('loginPass').value;
      showError($('loginError'), '');
      $('loginNotice').hidden = true;
      if (!user || !pass) { showError($('loginError'), '请输入账号和密码'); return; }
      var btn = $('loginBtn');
      btn.disabled = true;
      btn.textContent = '正在登录…';
      var code = val('loginCode');
      api('login', { user: user, pass: pass, code: code }).then(function () {
        btn.disabled = false;
        btn.textContent = '登录后台';
        $('loginPass').value = '';
        $('loginCode').value = '';
        return enterDashboard();
      }).catch(function (e) {
        btn.disabled = false;
        btn.textContent = '登录后台';
        if (e && e.totp) { $('loginTotpField').hidden = false; }
        showError($('loginError'), e.message || '登录失败');
      });
    });

    $('logoutBtn').addEventListener('click', function () {
      api('logout', {}).then(function () { showLogin('已退出登录'); }).catch(function () { showLogin('已退出登录'); });
    });
    $('refreshBtn').addEventListener('click', function () {
      loadState().then(function () { showToast('已刷新'); });
    });
    $('retryConnectBtn').addEventListener('click', function () {
      var b = $('retryConnectBtn');
      b.disabled = true; b.textContent = '正在连接…';
      api('session').then(function (r) {
        if (r && r.authenticated) enterDashboard(); else showLogin('');
      }).catch(function () {
        b.disabled = false; b.textContent = '重新连接后台';
        $('retryHint').textContent = '仍无法连接，请看手机 App 是否已启动共享。';
        $('retryHint').hidden = false;
      });
    });

    var tabs = document.querySelectorAll('#navTabs .tab');
    for (var i = 0; i < tabs.length; i++) {
      tabs[i].addEventListener('click', function () { activateTab(this.getAttribute('data-tab')); });
    }
    document.addEventListener('click', function (ev) {
      var t = ev.target.closest ? ev.target.closest('[data-goto]') : null;
      if (t) { activateTab(t.getAttribute('data-goto')); return; }
      var c = ev.target.closest ? ev.target.closest('[data-copy]') : null;
      if (c) copyText(c.getAttribute('data-copy'), c);
    });
    $('copyAllUrlsBtn').addEventListener('click', function () {
      copyText(allUrls(S.state.server).join('\n'), this);
    });

    $('siteSearch').addEventListener('input', function () { renderSites(); });
    $('siteList').addEventListener('click', onSiteListClick);
    $('siteList').addEventListener('change', onSiteListChange);
    $('siteSelectAllBtn').addEventListener('click', function () {
      var q = val('siteSearch').toLowerCase();
      var shown = (S.state.sites || []).filter(function (s) {
        return !q || (s.title + ' ' + s.slug + ' ' + (s.entry || '')).toLowerCase().indexOf(q) >= 0;
      });
      var allSelected = shown.length > 0 && shown.every(function (s) { return S.siteSel[s.id]; });
      if (allSelected) shown.forEach(function (s) { delete S.siteSel[s.id]; });
      else shown.forEach(function (s) { S.siteSel[s.id] = true; });
      renderSites();
    });
    $('siteBatchEnableBtn').addEventListener('click', function () { batchSites('enable'); });
    $('siteBatchDisableBtn').addEventListener('click', function () { batchSites('disable'); });
    $('siteBatchDeleteBtn').addEventListener('click', function () { batchSites('delete'); });

    // Access
    $('accessModeSaveBtn').addEventListener('click', function () {
      var els = document.querySelectorAll('input[name="accessMode"]');
      var mode = 'open';
      for (var k = 0; k < els.length; k++) if (els[k].checked) mode = els[k].value;
      api('access', { mode: mode }).then(function () {
        showToast('已保存访问模式'); return loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '保存失败', true); });
    });
    $('visitorAddForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      var p = val('visitorPattern');
      if (!isPattern(p)) { showToast('IP / 网段格式不正确，例如 192.168.1.20 或 192.168.1.*', true); return; }
      var expMin = parseInt(val('visitorExpires') || '0', 10) || 0;
      api('visitor/add', { name: val('visitorName') || p, pattern: p, note: val('visitorNote'), expiresMinutes: expMin > 0 ? expMin : '' }).then(function () {
        $('visitorName').value = ''; $('visitorPattern').value = ''; $('visitorNote').value = ''; $('visitorExpires').value = '0';
        showToast('已添加访客'); return loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '添加失败', true); });
    });
    $('visitorImportBtn').addEventListener('click', function () {
      var text = $('visitorImportText').value;
      if (!text.trim()) { showToast('请先粘贴要导入的名单', true); return; }
      var btn = this; btn.disabled = true;
      api('visitor/import', { text: text }).then(function (r) {
        btn.disabled = false;
        var box = $('visitorImportResult');
        box.hidden = false;
        var msg = '导入完成：成功 ' + (r.added || 0) + ' 条，跳过 ' + (r.skipped || 0) + ' 条。';
        if ((r.errors || []).length) msg += ' ' + (r.errors || []).join('；');
        box.textContent = msg;
        $('visitorImportText').value = '';
        showToast('导入完成：成功 ' + (r.added || 0) + ' 条');
        return loadState();
      }).catch(function (e) {
        btn.disabled = false;
        if (!handleAuthError(e)) showToast(e.message || '导入失败', true);
      });
    });
    $('blockAddForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      var p = val('blockPattern');
      if (!isPattern(p)) { showToast('IP / 网段格式不正确，例如 192.168.1.99 或 192.168.1.*', true); return; }
      api('block/add', { name: val('blockName') || p, pattern: p, note: val('blockNote') }).then(function () {
        $('blockName').value = ''; $('blockPattern').value = ''; $('blockNote').value = '';
        showToast('已加入黑名单'); return loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '添加失败', true); });
    });
    $('ticketAddForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      api('ticket/add', { label: val('ticketLabel'), ttlMinutes: val('ticketTtl') || '120', maxUses: val('ticketMaxUses') || '0', site: val('ticketSite') || '' }).then(function (r) {
        $('ticketLabel').value = '';
        var box = $('ticketJustCreated');
        var rel = r.url || ('/?ticket=' + r.token);
        var full = location.protocol + '//' + location.host + rel;
        box.hidden = false;
        box.innerHTML = '<strong>通行券已生成：' + esc(r.label) + '</strong><br><span class="mono-small">' + esc(full) + '</span><br>' +
          '<button class="btn btn-soft btn-sm" type="button" data-copy="' + esc(full) + '">复制通行链接</button> ' +
          '<a class="btn btn-ghost btn-sm" href="' + esc(rel) + '" target="_blank" rel="noopener">打开看看</a>';
        showToast('通行券已生成');
        return loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '生成失败', true); });
    });
    $('panel-access').addEventListener('click', onAccessClick);

    // Data
    $('dataSiteSelect').addEventListener('change', function () {
      S.dataSite = this.value; S.dataCollection = ''; S.dataExpanded = {}; $('dataSearchInput').value = '';
      renderDataSiteOptions(); loadData();
    });
    $('dataSearchBtn').addEventListener('click', function () { loadData(); });
    $('dataSearchInput').addEventListener('keydown', function (ev) { if (ev.key === 'Enter') { ev.preventDefault(); loadData(); } });
    $('dataClearAllBtn').addEventListener('click', function () {
      if (!S.dataSite) return;
      confirmModal('清空该站点全部本地数据？', '<p>站点 <code>/' + esc(slugOfSite(S.dataSite)) + '/</code> 的所有集合记录都会被删除，无法恢复。建议先点“导出该站点数据 JSON”备份。</p>', '清空全部', true, function (close) {
        return api('data/clear', { site: S.dataSite }).then(function (r) {
          close(); showToast('已清空 ' + (r.removed || 0) + ' 条记录'); return loadState();
        });
      });
    });
    $('dataRecords').addEventListener('click', onDataClick);
    $('dataCollectionList').addEventListener('click', function (ev) {
      var b = ev.target.closest ? ev.target.closest('[data-collection]') : null;
      if (!b) return;
      S.dataCollection = b.getAttribute('data-collection');
      $('dataSearchInput').value = '';
      loadData();
    });

    // Logs
    $('logApplyBtn').addEventListener('click', loadLogs);
    $('logSearch').addEventListener('keydown', function (ev) { if (ev.key === 'Enter') { ev.preventDefault(); loadLogs(); } });
    $('logSite').addEventListener('change', loadLogs);
    $('logKind').addEventListener('change', loadLogs);
    $('logStatus').addEventListener('change', loadLogs);
    $('logLimitSelect').addEventListener('change', loadLogs);
    $('logClearBtn').addEventListener('click', function () {
      confirmModal('清空访问记录？', '<p>会清空请求明细、访客统计与每日趋势（站点顺序、本地数据、访客名单、黑名单不受影响）。</p>', '清空记录', true, function (close) {
        return api('logs/clear', {}).then(function () { close(); showToast('访问记录已清空'); S.logs = null; return loadState(); });
      });
    });
    // 0.0.2 live monitor controls
    if ($('liveAuto')) $('liveAuto').addEventListener('change', function () { liveSetPaused(!this.checked); });
    if ($('livePauseBtn')) $('livePauseBtn').addEventListener('click', function () { liveSetPaused(!S.live.paused); });
    if ($('liveOnlyFiles')) $('liveOnlyFiles').addEventListener('change', function () { if (S.live.lastRes) liveRender(S.live.lastRes); });
    if ($('liveLimit')) $('liveLimit').addEventListener('change', function () { if (S.live.lastRes) liveRender(S.live.lastRes); });
    if ($('liveClearBtn')) $('liveClearBtn').addEventListener('click', function () {
      S.live.hideBefore = Date.now();
      if (S.live.lastRes) { S.live.lastRes.recent = []; liveRender(S.live.lastRes); }
      api('live/clear', {}).then(function () { showToast('已清空最近完成的实时请求列表'); }).catch(function (e) { if (!handleAuthError(e)) showToast((e && e.message) || '清空失败', true); });
    });
    document.addEventListener('visibilitychange', function () {
      if (!document.hidden && S.live.running && S.tab === 'logs' && !S.live.paused) liveTick();
    });

    // Audit
    $('auditApplyBtn').addEventListener('click', loadAudit);
    $('auditSearch').addEventListener('keydown', function (ev) { if (ev.key === 'Enter') { ev.preventDefault(); loadAudit(); } });
    $('auditLimit').addEventListener('change', loadAudit);
    $('auditClearBtn').addEventListener('click', function () {
      confirmModal('清空审计日志？', '<p>所有后台操作审计记录都会被删除，无法恢复。建议先导出备份。</p>', '清空审计', true, function (close) {
        return api('audit/clear', {}).then(function () { close(); showToast('审计日志已清空'); S.audit = null; return loadState(); });
      });
    });

    // 2.7.0 site password gate logs
    if ($('gateApplyBtn')) $('gateApplyBtn').addEventListener('click', function () { loadGate(); });
    if ($('gateSite')) $('gateSite').addEventListener('change', function () { loadGate(); });
    if ($('gateResult')) $('gateResult').addEventListener('change', function () { loadGate(); });
    if ($('gateSearch')) $('gateSearch').addEventListener('keydown', function (ev) { if (ev.key === 'Enter') { ev.preventDefault(); loadGate(); } });
    if ($('gateClearBtn')) $('gateClearBtn').addEventListener('click', function () {
      openModal('清空密码记录？', '<p>会清空全部站点的密码输入 / 解锁记录，不影响各站点已经设置的访问密码。</p>', [
        { label: '取消', cls: 'btn-ghost', onClick: function (close) { close(); } },
        { label: '清空记录', cls: 'btn-danger', onClick: function (close) {
          api('sitegate/clear', {}).then(function () { close(); showToast('已清空密码记录'); return loadGate(); })
            .catch(function (e) { if (!handleAuthError(e)) showToast((e && e.message) || '清空失败', true); });
        } }
      ]);
    });
    // 2.6.0 / 2.7.0 multi-provider one-click deploy
    if ($('deployProvider')) {
      $('deployProvider').addEventListener('change', function () {
        S.deployProvider = val('deployProvider') || 'github';
        if ($('deployError')) { $('deployError').hidden = true; $('deployError').textContent = ''; }
        if ($('deployUploadError')) { $('deployUploadError').hidden = true; $('deployUploadError').textContent = ''; }
        if ($('deployAccountId')) $('deployAccountId').value = '';
        if ($('deployToken')) $('deployToken').value = '';
        var repoInput = $('deployRepo');
        if (repoInput) repoInput.setAttribute('data-auto', '1');
        renderDeploy();
      });
    }
    if ($('deployConnectForm')) {
      $('deployConnectForm').addEventListener('submit', function (ev) {
        ev.preventDefault();
        var err = $('deployError');
        if (err) { err.hidden = true; err.textContent = ''; }
        var pv = S.deployProvider || 'github';
        var token = val('deployToken');
        if (!token) { if (err) { err.hidden = false; err.textContent = '请先粘贴 ' + deployProviderLabel(pv) + ' 的访问令牌'; } return; }
        var btn = $('deployConnectBtn');
        btn.disabled = true;
        api('deploy/connect', { provider: pv, token: token, accountId: pv === 'cloudflare' ? val('deployAccountId') : '' }).then(function (r) {
          $('deployToken').value = '';
          if ($('deployAccountId')) $('deployAccountId').value = '';
          showToast((r && r.message) || ('已连接 ' + deployProviderLabel(pv)));
          return loadDeploy();
        }).catch(function (e) {
          if (handleAuthError(e)) return;
          if (err) { err.hidden = false; err.textContent = (e && e.message) || '连接失败'; }
        }).then(function () { btn.disabled = false; });
      });
    }
    if ($('deployDisconnectBtn')) {
      $('deployDisconnectBtn').addEventListener('click', function () {
        var pv = S.deployProvider || 'github';
        var plabel = deployProviderLabel(pv);
        openModal('断开 ' + plabel + ' 账号？', '<p>断开后会删除本机保存的 ' + esc(plabel) + ' 令牌，之后再部署需要重新粘贴令牌；已经部署出去的网站不受影响。</p>', [
          { label: '取消', cls: 'btn-ghost', onClick: function (close) { close(); } },
          { label: '断开连接', cls: 'btn-danger', onClick: function (close) {
            api('deploy/disconnect', { provider: pv }).then(function () {
              close(); showToast('已断开 ' + plabel + ' 账号'); return loadDeploy();
            }).catch(function (e) { if (!handleAuthError(e)) showToast((e && e.message) || '断开失败', true); });
          } }
        ]);
      });
    }
    if ($('deploySite')) {
      $('deploySite').addEventListener('change', function () {
        S.deploySiteId = val('deploySite');
        var repoInput = $('deployRepo');
        if (repoInput) {
          var sites = (S.state && S.state.sites) || [];
          var cur = sites.filter(function (s) { return s.id === S.deploySiteId; })[0];
          repoInput.value = cur ? ((cur.slug || cur.id) + '-site') : '';
          repoInput.setAttribute('data-auto', '1');
        }
      });
    }
    if ($('deployRepo')) $('deployRepo').addEventListener('input', function () { $('deployRepo').setAttribute('data-auto', '0'); });
    if ($('deployForm')) {
      $('deployForm').addEventListener('submit', function (ev) {
        ev.preventDefault();
        var err = $('deployUploadError');
        if (err) { err.hidden = true; err.textContent = ''; }
        var siteId = val('deploySite');
        if (!siteId) { if (err) { err.hidden = false; err.textContent = '还没有可部署的站点，请先添加站点'; } return; }
        var btn = $('deployBtn');
        var pv = S.deployProvider || 'github';
        var oldText = btn.textContent;
        btn.disabled = true;
        btn.textContent = '正在上传并部署…';
        api('deploy/run', {
          provider: pv,
          site: siteId,
          repo: val('deployRepo'),
          private: (pv === 'github' && $('deployPrivate') && $('deployPrivate').checked) ? '1' : '0',
          message: val('deployMessage')
        }).then(function (r) {
          showToast('部署完成：' + (r.url || ''));
          S.deploySiteId = siteId;
          return loadDeploy();
        }).catch(function (e) {
          if (handleAuthError(e)) return;
          if (err) { err.hidden = false; err.textContent = (e && e.message) || '部署失败'; }
        }).then(function () { btn.disabled = false; btn.textContent = oldText; });
      });
    }
    if ($('deployHistory')) {
      $('deployHistory').addEventListener('click', function (ev) {
        var t = ev.target;
        while (t && t !== this && !t.getAttribute('data-deploy-act')) t = t.parentNode;
        if (!t || t === this) return;
        var act = t.getAttribute('data-deploy-act');
        if (act === 'copy') {
          ev.preventDefault();
          copyText(t.getAttribute('data-url') || '', t);
        } else if (act === 'refresh') {
          t.disabled = true;
          api('deploy/refresh', { id: t.getAttribute('data-id') || '' }).then(function (r) {
            showToast((r && r.message) || '状态已刷新');
            return loadDeploy();
          }).catch(function (e) {
            if (!handleAuthError(e)) showToast((e && e.message) || '刷新失败', true);
          }).then(function () { t.disabled = false; });
        } else if (act === 'delete') {
          var id = t.getAttribute('data-id') || '';
          openModal('删除部署记录？', '<p>只删除这条历史记录，部署平台上的项目和已部署的网站不会被删除。</p>', [
            { label: '取消', cls: 'btn-ghost', onClick: function (close) { close(); } },
            { label: '删除记录', cls: 'btn-danger', onClick: function (close) {
              api('deploy/delete', { id: id }).then(function () {
                close(); showToast('已删除部署记录'); return loadDeploy();
              }).catch(function (e) { if (!handleAuthError(e)) showToast((e && e.message) || '删除失败', true); });
            } }
          ]);
        }
      });
    }
    // HTTPS
    if ($('tlsDomains')) $('tlsDomains').addEventListener('input', renderDomainWarning);
    $('dnsForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      var btn = $('dnsSaveBtn');
      var err = $('dnsError');
      if (err) { err.hidden = true; err.textContent = ''; }
      btn.disabled = true;
      api('dns/save', {
        enabled: $('dnsEnabled').checked ? '1' : '0',
        port: val('dnsPort') || '53',
        upstream: val('dnsUpstream')
      }).then(function (r) {
        showToast(r && r.restart ? '本地 DNS 设置已保存' : '本地 DNS 设置已保存');
        return loadState();
      }).catch(function (e) {
        if (err) { err.hidden = false; err.textContent = (e && e.message) || '保存失败'; }
      }).then(function () { btn.disabled = false; });
    });
    $('tlsForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      var btn = $('tlsSaveBtn');
      saveWithRestart(function () {
        return api('settings/advanced', advancedPayload({
          httpsEnabled: val('tlsEnabled'),
          httpsPort: val('tlsPort'),
          httpsRedirect: val('tlsRedirect'),
          customDomains: val('tlsDomains')
        }));
      }, $('tlsError'), btn);
    });
    $('tlsResignBtn').addEventListener('click', function () {
      confirmModal('重签服务器证书？', '<p>会用现有根证书 CA 重新签发服务器证书（域名/IP 按当前设置写入），已安装根证书的设备无需重装，重新打开 https 即可。</p>', '重签', false, function (close) {
        return api('tls/generate', { resetRoot: '0' }).then(function (r) {
          close();
          showToast('服务器证书已重签');
          if (r.restart) { showRestartModal(r.urls || []); waitRestart(); }
          else loadState();
        });
      });
    });
    $('tlsResetBtn').addEventListener('click', function () {
      confirmModal('重置根证书？', '<p>会生成全新的根证书 CA 和服务器证书。<strong>所有设备都需要重新安装并信任新的根证书</strong>，旧证书立即失效。</p>', '重置并重新生成', true, function (close) {
        return api('tls/generate', { resetRoot: '1' }).then(function (r) {
          close();
          showToast('已重置根证书');
          if (r.restart) { showRestartModal(r.urls || []); waitRestart(); }
          else loadState();
        });
      });
    });

    // Settings forms
    $('serverForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      saveWithRestart(function () { return api('server', serverPayload()); }, $('serverError'), $('serverSaveBtn'));
    });
    $('portalForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      // 2.3.0: 门户表单同时包含「标题/副标题/门户开关」（server 接口）与「公告/页脚/主题」（高级设置接口），
      // 先保存服务设置，再保存高级设置，保证「保存门户与外观」一次生效。
      saveWithRestart(function () {
        return api('server', serverPayload()).then(function (r1) {
          return api('settings/advanced', advancedPayload()).then(function (r2) {
            var urls = (r2 && r2.urls && r2.urls.length) ? r2.urls : ((r1 && r1.urls) || []);
            return { restart: !!((r1 && r1.restart) || (r2 && r2.restart)), urls: urls };
          });
        });
      }, $('portalError'), $('portalSaveBtn'));
    });
    $('advancedForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      saveWithRestart(function () { return api('settings/advanced', advancedPayload()); }, $('advError'), $('advSaveBtn'));
    });
    $('advResetBtn').addEventListener('click', function () {
      confirmModal('恢复高级设置默认值？', '<p>会恢复：启动方式=先设置再启动、HTTPS 关闭、门户主题=松绿、公告/页脚清空、限速默认、登录锁定 5 次/1 分钟、会话 720 分钟、点击劫持防护开启。账号、站点、访客、黑名单与本地数据保留。</p>', '恢复默认', true, function (close) {
        return api('settings/reset', {}).then(function (r) {
          close();
          showToast('高级设置已恢复默认');
          if (r.restart) { showRestartModal(r.urls || []); waitRestart(); }
          else loadState();
        });
      });
    });
    $('accountPass').addEventListener('input', updateStrength);
    $('accountForm').addEventListener('submit', function (ev) {
      ev.preventDefault();
      showError($('accountError'), '');
      var current = $('accountCurrent').value;
      var user = val('accountUser');
      var p1 = $('accountPass').value;
      var p2 = $('accountPass2').value;
      if (!current) { showError($('accountError'), '请输入当前密码验证身份'); return; }
      if (p1 && (p1.length < 4 || /\s/.test(p1))) { showError($('accountError'), '新密码需为 4–32 位可见字符，不能包含空格'); return; }
      if (p1 !== p2) { showError($('accountError'), '两次输入的新密码不一致'); return; }
      var btn = $('accountSaveBtn');
      btn.disabled = true;
      api('account', { currentPass: current, user: user, newPass: p1, confirmPass: p2 }).then(function () {
        btn.disabled = false;
        $('accountCurrent').value = '';
        $('accountPass').value = '';
        $('accountPass2').value = '';
        showLogin('账号设置已更新，请用新账号密码重新登录。');
      }).catch(function (e) {
        btn.disabled = false;
        if (!handleAuthError(e)) showError($('accountError'), e.message || '保存失败');
      });
    });
    // ===================== 2.9.0 多账号 / 网络工具 / 导入示例 =====================
    function bindClick29(id, fn) { var el = $(id); if (el) el.addEventListener('click', fn); }
    bindClick29('accountsAddBtn', function () {
      showError($('accountsError'), '');
      var user = val('newAcctUser');
      var pass = $('newAcctPass').value;
      var role = val('newAcctRole') || 'user';
      if (!user) { showError($('accountsError'), '请填写用户名'); return; }
      if (!pass) { showError($('accountsError'), '请填写初始密码'); return; }
      var btn = $('accountsAddBtn'); btn.disabled = true;
      api('accounts/save', { user: user, pass: pass, role: role }).then(function () {
        btn.disabled = false;
        $('newAcctUser').value = ''; $('newAcctPass').value = '';
        showToast('已添加后台账号：' + user + '（' + (role === 'admin' ? '管理员' : '普通用户（只读）') + '）');
        loadAccounts();
      }).catch(function (e) {
        btn.disabled = false;
        if (!handleAuthError(e)) showError($('accountsError'), e.message || '添加失败');
      });
    });
    bindClick29('accountsList', function (ev) {
      var delBtn = ev.target.closest ? ev.target.closest('[data-acct-del]') : null;
      if (delBtn) {
        var du = delBtn.getAttribute('data-acct-del');
        confirmModal('删除后台账号？', '<p>账号 <strong>' + esc(du) + '</strong> 将被删除，它已登录的会话会立即失效。</p>', '删除', true, function (close) {
          return api('accounts/delete', { user: du }).then(function () { close(); showToast('已删除账号 ' + du); loadAccounts(); });
        });
        return;
      }
      var roleBtn = ev.target.closest ? ev.target.closest('[data-acct-role]') : null;
      if (roleBtn) {
        var u = roleBtn.getAttribute('data-acct-role');
        var newRole = roleBtn.getAttribute('data-role');
        roleBtn.disabled = true;
        api('accounts/save', { original: u, user: u, pass: '', role: newRole }).then(function () {
          showToast('已把 ' + u + ' 设为' + (newRole === 'admin' ? '管理员' : '普通用户（只读）'));
          loadAccounts();
        }).catch(function (e) {
          roleBtn.disabled = false;
          if (!handleAuthError(e)) showToast(e.message || '操作失败', true);
        });
      }
    });
    bindClick29('toolsSpeedEnableBtn', function () { setSpeedtestEnabled(true); });
    bindClick29('toolsSpeedDisableBtn', function () { setSpeedtestEnabled(false); });
    bindClick29('toolsSpeedLink', function (ev) {
      if (!S.state || !S.state.server || !S.state.server.speedtestEnabled) {
        ev.preventDefault();
        showToast('测速页还没开启，请先点「一键开启测速页」', true);
      }
    });
    bindClick29('netdiagRunBtn', runNetDiag);
    // 0.0.2 firewall / ping / distance
    bindClick29('fwSaveBtn', saveFirewall);
    bindClick29('fwRefreshBtn', loadFirewall);
    bindClick29('fwClearBtn', clearFirewallEvents);
    bindClick29('fwBans', function (ev) {
      var btn = ev.target.closest ? ev.target.closest('[data-fw-unban]') : null;
      if (btn) unbanFirewallIp(btn.getAttribute('data-fw-unban'));
    });
    bindClick29('pingRunBtn', runPing);
    bindClick29('pingElevateBtn', function () { pingMonitorAction('elevate'); });
    bindClick29('pingRestartBtn', function () { pingMonitorAction('restart'); });
    bindClick29('pingStopBtn', function () { pingMonitorAction('stop'); });
    bindClick29('pingClearBtn', clearPingLogs);
    bindClick29('pingRefreshBtn', function () { loadPing(false); });
    bindClick29('distanceRunBtn', runDistance);
    bindClick29('distanceLocalBtn', function () { if ($('distanceIp')) $('distanceIp').value = '127.0.0.1'; runDistance(); });
    bindClick29('nasEnableBtn', function () { setNasEnabled(true); });
    bindClick29('nasDisableBtn', function () { setNasEnabled(false); });
    bindClick29('nasCopyBtn', function () {
      var url = location.origin + '/nas/';
      if (!S.nas || !S.nas.enabled) showToast('NAS 还没开启，先点「开启 NAS 模式」', true);
      else copyText(url, $('nasCopyBtn'));
    });
    bindClick29('siteImportDemoBtn', function () {
      var btn = $('siteImportDemoBtn'); btn.disabled = true;
      api('site/import-demo', { kind: 'demo' }).then(function (r) {
        btn.disabled = false;
        showToast('已导入示例站：' + (r.title || '轻页示例站') + '（/' + (r.slug || '') + '/）');
        return loadState();
      }).catch(function (e) {
        btn.disabled = false;
        if (!handleAuthError(e)) showToast(e.message || '导入失败', true);
      });
    });
    bindClick29('siteImportChatBtn', function () {
      var btn = $('siteImportChatBtn'); btn.disabled = true;
      api('site/import-demo', { kind: 'chat' }).then(function (r) {
        btn.disabled = false;
        showToast('已导入示例聊天室：/' + (r.slug || '') + '/（已开启本地数据接口）');
        return loadState();
      }).catch(function (e) {
        btn.disabled = false;
        if (!handleAuthError(e)) showToast(e.message || '导入失败', true);
      });
    });

    // ===================== 2.5.0 事件 =====================
    function bindClick(id, fn) { var el = $(id); if (el) el.addEventListener('click', fn); }
    bindClick('statsResetBtn', function () {
      confirmModal('重置访问统计？', '<p>会清零：今日/累计访问次数与流量、每日趋势、24 小时热力、Top 路径/IP/UA/文件排行与状态码分布。<strong>站点、本地数据、访客名单、黑名单、通行券、审计日志不受影响。</strong></p>', '重置统计', true, function (close) {
        return api('stats/reset', {}).then(function () { close(); showToast('访问统计已重置'); return loadState(); });
      });
    });
    bindClick('backupCreateBtn', function () {
      var btn = $('backupCreateBtn'); btn.disabled = true;
      api('backup/create', {}).then(function (r) {
        btn.disabled = false; showToast('备份已生成'); loadBackups();
      }).catch(function (e) { btn.disabled = false; if (!handleAuthError(e)) showToast(e.message || '备份失败', true); });
    });
    bindClick('backupRefreshBtn', function () { loadBackups().then(function () { showToast('已刷新备份列表'); }); });
    bindClick('selfCheckRefreshBtn', function () { loadSelfCheck().then(function () { showToast('自检完成'); }); });
    bindClick('backupList', function (ev) {
      var b = ev.target.closest ? ev.target.closest('[data-delbackup]') : null;
      if (!b) return;
      var name = b.getAttribute('data-delbackup');
      confirmModal('删除这份备份？', '<p><code>' + esc(name) + '</code> 将被永久删除。</p>', '删除', true, function (close) {
        return api('backup/delete', { name: name }).then(function () { close(); showToast('已删除'); loadBackups(); });
      });
    });
    bindClick('sessionList', function (ev) {
      var b = ev.target.closest ? ev.target.closest('[data-kicksession]') : null;
      if (!b) return;
      var sid = b.getAttribute('data-kicksession');
      api('session/revoke', { id: sid }).then(function () { showToast('会话已注销'); loadSessions(); }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '操作失败', true); });
    });
    bindClick('sessionsClearBtn', function () {
      confirmModal('注销其他全部会话？', '<p>除当前正在使用的这个浏览器以外，其他设备上的后台登录会全部失效（例如之前在电脑、平板上登录过的）。</p>', '全部注销', false, function (close) {
        return api('sessions/clear', {}).then(function (r) { close(); showToast('已注销 ' + (r.removed || 0) + ' 个会话'); loadSessions(); });
      });
    });
    bindClick('totpBox', function (ev) {
      var t = ev.target.closest ? ev.target.closest('button') : null;
      if (!t) return;
      if (t.id === 'totpSetupBtn') {
        api('totp/setup', {}).then(function (r) {
          $('totpSetupBox').hidden = false;
          $('totpSecretText').textContent = r.secret || '';
          var link = $('totpUriLink');
          if (link) { link.href = r.uri || '#'; link.textContent = '在验证器 App 中打开 otpauth 链接（或手动输入上方密钥）'; }
          $('totpEnableCode').value = '';
          $('totpEnableCode').focus();
        }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '生成密钥失败', true); });
      } else if (t.id === 'totpDisableBtn') {
        openModal('关闭两步验证', '<p>请输入身份验证器 App 里<strong>当前显示的 6 位验证码</strong>以确认关闭：</p><div class="inline-form"><input id="totpDisableCode" class="search-input" type="text" inputmode="numeric" maxlength="6" placeholder="6 位验证码"></div>', [
          { label: '取消', cls: 'btn-ghost', onClick: function (c) { c(); } },
          { label: '确认关闭', cls: 'btn-danger', onClick: function (c) {
            var code = ($('totpDisableCode') || {}).value || '';
            api('totp/disable', { code: code }).then(function () { c(); showToast('两步验证已关闭'); loadTotp(); })
              .catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '关闭失败', true); });
          } }
        ]);
      }
    });
    bindClick('totpEnableBtn', function () {
      var code = val('totpEnableCode');
      if (!/^\d{6}$/.test(code)) { showToast('请输入 6 位数字验证码', true); return; }
      api('totp/enable', { code: code }).then(function () {
        showToast('两步验证已开启，之后登录需要输入动态验证码');
        loadTotp(); loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '验证码不正确', true); });
    });
    var mbf = $('manualBanForm');
    if (mbf) mbf.addEventListener('submit', function (ev) {
      ev.preventDefault();
      var ip = val('manualBanIp').trim();
      if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(ip)) { showToast('请输入正确的 IPv4 地址，例如 192.168.1.50', true); return; }
      api('ban/add', { ip: ip, minutes: val('manualBanMin') || '30', reason: val('manualBanReason') }).then(function () {
        $('manualBanIp').value = ''; $('manualBanReason').value = '';
        showToast('已封禁 ' + ip); return loadState();
      }).catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '封禁失败', true); });
    });
    var mbl = $('manualBanList');
    if (mbl) mbl.addEventListener('click', function (ev) {
      var b = ev.target.closest ? ev.target.closest('[data-unban]') : null;
      if (!b) return;
      api('ban/remove', { ip: b.getAttribute('data-unban') }).then(function () { showToast('已解除封禁'); return loadState(); })
        .catch(function (e) { if (!handleAuthError(e)) showToast(e.message || '操作失败', true); });
    });
    var gs = $('globalSearch');
    if (gs) {
      gs.addEventListener('keydown', function (ev) { if (ev.key === 'Enter') { ev.preventDefault(); runGlobalSearch(gs.value); } });
    }
    document.addEventListener('keydown', function (ev) {
      if (ev.key === '/' && !/^(INPUT|TEXTAREA|SELECT)$/.test((ev.target && ev.target.tagName) || '')) {
        if ($('dashboardView') && !$('dashboardView').hidden && gs) { ev.preventDefault(); gs.focus(); }
      }
    });
    $('modalBody').addEventListener('click', function (ev) {
      var b = ev.target.closest ? ev.target.closest('[data-gs-tab]') : null;
      if (!b) return;
      var tab = b.getAttribute('data-gs-tab');
      var site = b.getAttribute('data-gs-site') || '';
      closeModal();
      activateTab(tab);
      if (tab === 'sites' && site) { var ss = $('siteSearch'); if (ss) { ss.value = site; renderSites(); } }
    });
    bindClick('dataStatsBtn', function () { loadDataStats().then(function () { showToast('配额已刷新'); }); });
    bindClick('dataImportBtn', function () {
      var text = $('dataImportText').value;
      if (!text.trim()) { showToast('请先粘贴 JSON 数组或 CSV 文本', true); return; }
      if (!S.dataSite) { showToast('请先在左上角选择站点', true); return; }
      var col = val('dataImportCollection') || S.dataCollection || '';
      if (!col) { showToast('请填写集合名', true); return; }
      var btn = $('dataImportBtn'); btn.disabled = true;
      api('data/import', { site: S.dataSite, collection: col, text: text }).then(function (r) {
        btn.disabled = false;
        $('dataImportText').value = '';
        var msg = '导入完成：成功 ' + (r.added || 0) + ' 条，跳过 ' + (r.skipped || 0) + ' 条';
        if ((r.errors || []).length) msg += '（' + r.errors[0] + '）';
        showToast(msg);
        S.dataCollection = col;
        loadData(); loadDataStats();
      }).catch(function (e) { btn.disabled = false; if (!handleAuthError(e)) showToast(e.message || '导入失败', true); });
    });

    $('stopBtn').addEventListener('click', function () {
      confirmModal('停止局域网服务？', '<p>停止后所有站点与管理后台都会立即无法访问，手机 App 的前台通知也会消失，需要回到手机 App 重新启动。</p>', '停止服务', true, function (close) {
        return api('stop', {}).then(function () {
          close();
          showStopped();
        });
      });
    });

    $('modalBackdrop').addEventListener('click', closeModal);
    document.addEventListener('keydown', function (ev) {
      if (ev.key === 'Escape' && !$('modalRoot').hidden) closeModal();
    });
  }

  // ---------------------------------------------------------------------
  // 3.0.0: 手机端后台 UI（窗口缩窄 <= 760px 自动切换，与桌面端同一套数据）
  // ---------------------------------------------------------------------
  function syncMobileActive(name) {
    var mb = document.querySelectorAll('#mobileBottomNav button[data-mtab]');
    for (var i = 0; i < mb.length; i++) mb[i].classList.toggle('is-active', mb[i].getAttribute('data-mtab') === name);
    var dt = document.querySelectorAll('#mobileDrawerTabs button[data-tab]');
    for (var j = 0; j < dt.length; j++) dt[j].classList.toggle('is-active', dt[j].getAttribute('data-tab') === name);
  }
  function openMobileDrawer() {
    var d = $('mobileDrawer'); if (!d) return;
    d.hidden = false;
    document.body.style.overflow = 'hidden';
    syncMobileActive(S.tab);
  }
  function closeMobileDrawer() {
    var d = $('mobileDrawer'); if (!d || d.hidden) return;
    d.hidden = true; document.body.style.overflow = '';
  }
  function syncMobileLayout() {
    var isMobile = window.innerWidth <= 760;
    document.body.classList.toggle('mobile-ui', isMobile);
    if (!isMobile) closeMobileDrawer();
    var ver = $('versionText'); if (ver && $('footVersion')) $('footVersion').textContent = $('footVersion').textContent || ver.textContent;
  }
  function setupMobileUI() {
    var tabs = document.querySelectorAll('#navTabs .tab');
    var dc = $('mobileDrawerTabs');
    if (dc && !dc.children.length) {
      var icons = { overview: '🏠', sites: '🗂', access: '🛡', data: '🗃', logs: '📋', audit: '📝', gate: '🔒', https: '🔐', deploy: '🚀', tools: '🛠', settings: '⚙️' };
      for (var i = 0; i < tabs.length; i++) {
        (function (t) {
          var name = t.getAttribute('data-tab');
          var b = document.createElement('button');
          b.type = 'button'; b.setAttribute('data-tab', name);
          b.innerHTML = '<span>' + (icons[name] || '•') + ' ' + esc(t.textContent) + '</span>';
          b.addEventListener('click', function () { activateTab(name); });
          dc.appendChild(b);
        })(tabs[i]);
      }
    }
    var mb = document.querySelectorAll('#mobileBottomNav button[data-mtab]');
    for (var k = 0; k < mb.length; k++) {
      mb[k].addEventListener('click', function () { activateTab(this.getAttribute('data-mtab')); });
    }
    if ($('mobileMoreBtn')) $('mobileMoreBtn').addEventListener('click', openMobileDrawer);
    if ($('mobileMenuBtn')) $('mobileMenuBtn').addEventListener('click', openMobileDrawer);
    if ($('mobileDrawerClose')) $('mobileDrawerClose').addEventListener('click', closeMobileDrawer);
    if ($('mobileDrawerLogout')) $('mobileDrawerLogout').addEventListener('click', function () { closeMobileDrawer(); if ($('logoutBtn')) $('logoutBtn').click(); });
    var dr = $('mobileDrawer');
    if (dr) dr.addEventListener('click', function (ev) { if (ev.target && ev.target.getAttribute && ev.target.getAttribute('data-mobile-close')) closeMobileDrawer(); });
    window.addEventListener('resize', syncMobileLayout);
    syncMobileLayout();
    syncMobileActive(S.tab);
  }

  function boot() {
    wireEvents();
    setupMobileUI();
    api('session').then(function (r) {
      if (r && r.authenticated) enterDashboard();
      else showLogin('');
    }).catch(function () {
      showStopped();
    });
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot);
  else boot();
})();