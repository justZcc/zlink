/*
 * 注入到 ZCode 官方手机页面的脚本（构建时打进 assets，运行时读取后内联到首屏 HTML）。
 *
 * 1. 可见性伪装（KEEP_VISIBLE=true 时）：把 document.hidden 固定为 false，
 *    吞掉 visibilitychange / pagehide / freeze，官方页就不会在切后台时挂起 relay socket。
 * 2. 连接状态上报：包一层 WebSocket，把 open/close/error 通过 __ZLinkNative 回报原生。
 * 3. 页面状态识别：登录卡片 / 设备选择 / 桌面离线。
 */
(function () {
  var KEEP_VISIBLE = __KEEP_VISIBLE__;
  var DEBUG = __DEBUG__;

  function report(name, detail) {
    var payload = String(detail || '');
    try {
      // 新 WebView：WebMessageListener（仅 zcode.z.ai 源可收到）
      if (window.ZLinkNative && window.ZLinkNative.postMessage) {
        window.ZLinkNative.postMessage(JSON.stringify({ e: name, d: payload }));
        return;
      }
      // 老 WebView 兜底：JS 接口
      if (window.__ZLinkNative && window.__ZLinkNative.onRelay) {
        window.__ZLinkNative.onRelay(name, payload);
      }
    } catch (_) {}
  }

  if (KEEP_VISIBLE) {
    try {
      var proto = Document.prototype;
      Object.defineProperty(proto, 'hidden', { get: function () { return false; }, configurable: true });
      Object.defineProperty(proto, 'visibilityState', { get: function () { return 'visible'; }, configurable: true });
      proto.hasFocus = function () { return true; };
      var swallow = function (e) { try { e.stopImmediatePropagation(); } catch (_) {} };
      ['visibilitychange', 'pagehide', 'pageshow'].forEach(function (n) {
        window.addEventListener(n, swallow, true);
      });
      document.addEventListener('visibilitychange', swallow, true);
      document.addEventListener('freeze', swallow, true);
      document.addEventListener('resume', swallow, true);
    } catch (e) {}
  }

  // ---- S1 抓帧探针：只记录事件结构/统计，不改变页面行为，S1 结束后关闭 ----
  var FRAME_PROBE = __FRAME_PROBE__;
  var probeCount = 0;
  var probeSeen = {};
  var frameStats = {};
  var frameTotal = 0;
  var parseBudget = 5000;

  function b64ToText(b64) {
    var s = String(b64 || '').replace(/-/g, '+').replace(/_/g, '/');
    var bin = atob(s);
    var bytes = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return new TextDecoder('utf-8').decode(bytes);
  }

  function probeStat(k) {
    if (!FRAME_PROBE) return;
    frameTotal++;
    frameStats[k] = (frameStats[k] || 0) + 1;
    if (frameTotal % 200 === 0) {
      report('probeStats', 'n=' + frameTotal + ' ' + JSON.stringify(frameStats));
    }
  }

  function summarize(inner, bytes, rawText) {
    if (!inner || typeof inner !== 'object') return;
    var topic = String(inner.topic || inner.type || inner.zcode_type || '?');
    var kind = inner.kind ? ('#' + inner.kind) : '';
    var keys = Object.keys(inner).slice(0, 12).join(',');
    var f = (inner.frame && typeof inner.frame === 'object') ? inner.frame : null;
    var fType = f ? String(f.type || f.kind || f.zcode_type || '?') : '';
    var fKeys = f ? Object.keys(f).slice(0, 14).join(',') : '';
    var body = inner.data || inner.payload || inner.result || inner.body || null;
    var bodyKeys = (body && typeof body === 'object')
      ? Object.keys(body).slice(0, 14).join(',') : '';
    var sig = topic + kind + '|' + keys +
      (fType ? '|F:' + fType : '') + (fKeys ? '|' + fKeys : '') +
      (bodyKeys ? '|B:' + bodyKeys : '');

    // 任务状态：workspace_task_list_changed 的 taskMeta.status / 任务列表里的 status 分布
    var st = inner.status || (inner.taskMeta && inner.taskMeta.status);
    if (st) sig += '|status=' + st;
    if (Array.isArray(inner.tasks)) {
      var counts = {};
      var odd = null;
      for (var i = 0; i < inner.tasks.length; i++) {
        var t = inner.tasks[i] || {};
        var s = t.status || t.state || '?';
        counts[s] = (counts[s] || 0) + 1;
        if (!odd && !t.status && !t.state) odd = t;
      }
      sig += '|tasks=' + JSON.stringify(counts);
      if (odd) sig += '|odd:' + Object.keys(odd).slice(0, 18).join(',');
    }
    if (inner.reason) sig += '|reason=' + inner.reason;
    if (inner.taskMeta && inner.taskMeta.title) {
      sig += '|titleLen=' + String(inner.taskMeta.title).length;
    }
    if (inner.taskMeta && typeof inner.taskMeta === 'object') {
      sig += '|TM:' + Object.keys(inner.taskMeta).slice(0, 10).join(',') +
        '/s=' + String(inner.taskMeta.status || '?');
    }

    // 任务状态上报：完成/中断/失败都走这里，由原生决定是否提醒
    reportTaskEvents(inner);

    if (!FRAME_PROBE) return;

    if ((probeSeen[sig] || 0) >= 3) return;
    probeSeen[sig] = (probeSeen[sig] || 0) + 1;
    if (probeCount++ >= 400) return;
    report('probe', sig + '|bytes=' + bytes);
    if (rawText && rawText.indexOf('"turn') >= 0) note('TURN ' + sig);
  }

  /** 业务事件：任务完成/运行中快照。与诊断开关解耦，必须始终执行。 */
  function reportTaskEvents(inner) {
    if (!inner || typeof inner !== 'object') return;
    // 有些消息把内容包在 frame 里
    var body = (inner.frame && typeof inner.frame === 'object') ? inner.frame : inner;
    var tm = inner.taskMeta || body.taskMeta;
    if (tm && tm.taskId) {
      var st = String(tm.status || body.status || '');
      var payload = JSON.stringify({
        id: String(tm.taskId),
        title: String(tm.title || ''),
        status: st,
        reason: String(inner.reason || body.reason || ''),
        updatedAt: Number(tm.updatedAt || 0)
      });
      // 只有终态才发通知；运行中不需要
      if (st) report('task-status', payload);
      return;
    }
  }

  function note(sig) {
    if (!FRAME_PROBE) return;
    var k = 'note:' + sig;
    if ((probeSeen[k] || 0) >= 2) return;
    probeSeen[k] = (probeSeen[k] || 0) + 1;
    if (probeCount++ >= 400) return;
    report('probe', 'NOTE|' + sig);
  }

  /** 帧结构：二进制头 + 明文 JSON，从第一个 '{' 开始解析。 */
  function parseWire(text) {
    if (!text) return null;
    var i = text.indexOf('{');
    if (i < 0) return null;
    try { return JSON.parse(text.slice(i)); } catch (_) { return null; }
  }

  /** 组装分片（只用于探针，最多保留 16 条未完成消息）。 */
  var fragBuf = {};
  var fragOrder = [];

  function probeRpc(obj, bytes) {
    // S1 探针有成本：超大报文和解析预算之外直接跳过，避免影响页面流畅度
    if (bytes > 262144) { note('skip-large b=' + bytes); return; }
    if (parseBudget <= 0) return;
    parseBudget--;

    var msgSeq = Number(obj.messageSeq || 0);
    var count = Number(obj.fragmentCount || 1);
    var idx = Number(obj.fragmentIndex || 0);
    var chunk = String(obj.dataBase64 || '');

    if (count === 1) {
      var text = b64ToText(chunk);
      var parsed = parseWire(text);
      if (parsed) summarize(parsed, bytes, text);
      else note('no-json b64=' + chunk.length);
      return;
    }

    var entry = fragBuf[msgSeq];
    if (!entry) {
      entry = { count: count, parts: new Array(count), got: 0, bytes: 0 };
      fragBuf[msgSeq] = entry;
      fragOrder.push(msgSeq);
      if (fragOrder.length > 16) {
        var stale = fragOrder.shift();
        delete fragBuf[stale];
      }
    }
    if (!entry.parts[idx]) {
      entry.parts[idx] = chunk;
      entry.got++;
      entry.bytes += bytes;
    }
    if (entry.got >= entry.count) {
      delete fragBuf[msgSeq];
      var joined = b64ToText(entry.parts.join(''));
      var whole = parseWire(joined);
      if (whole) summarize(whole, entry.bytes, joined);
    }
  }

  function probeFrame(raw) {
    var m;
    try { m = JSON.parse(raw); } catch (_) { return; }
    if (!m) return;
    var t = m.type || '?';
    probeStat(t);
    if (t === 'data') {
      var p = m.payload;
      if (!p || typeof p !== 'object') return;
      var zt = String(p.zcode_type || '?');
      probeStat('data:' + zt);
      if (zt !== 'rpc-frame') {
        if (zt !== '?') summarize(p, Number(p.messageBytes || 0));
        return;
      }
      probeRpc(p, Number(p.messageBytes || 0));
      return;
    }
    if (t !== 'rpc-frame') return;
    probeRpc(m, Number(m.messageBytes || 0));
  }

  try {
    var O = window.WebSocket;
    if (O && !O.__zlinkWrapped) {
      var W = function (u, p) {
        var ws = (p === undefined) ? new O(u) : new O(u, p);
        try {
          ws.addEventListener('open', function () { report('open', u); });
          ws.addEventListener('close', function (e) { report('close', u + '|' + ((e && e.code) || 0)); });
          ws.addEventListener('error', function () { report('error', u); });
          ws.addEventListener('message', function (e) {
            try { probeFrame(typeof e.data === 'string' ? e.data : ''); } catch (_) {}
          });
        } catch (_) {}
        return ws;
      };
      W.prototype = O.prototype;
      W.CONNECTING = O.CONNECTING;
      W.OPEN = O.OPEN;
      W.CLOSING = O.CLOSING;
      W.CLOSED = O.CLOSED;
      W.__zlinkWrapped = true;
      window.WebSocket = W;
    }
  } catch (e) {
    console.log('[zlink-shim] failed ' + (e && e.message));
  }

  function samplePage() {
    try {
      var text = (document.body && document.body.innerText) || '';
      if (text.indexOf('Sign In To Continue') >= 0 || text.indexOf('Authorize in browser') >= 0) {
        report('login-required', '');
      } else if (text.indexOf('Choose a device') >= 0 || text.indexOf('Choose device') >= 0 ||
                 text.indexOf('选择设备') >= 0) {
        report('picker', '');
      } else if (text.indexOf('device offline') >= 0 || text.indexOf('desktop disconnected') >= 0 ||
                 text.indexOf('设备离线') >= 0 || text.indexOf('桌面已断开') >= 0) {
        report('device-offline', '');
      } else {
        report('loaded', '');
      }
    } catch (_) {}
  }

  setTimeout(samplePage, 2500);

})();
