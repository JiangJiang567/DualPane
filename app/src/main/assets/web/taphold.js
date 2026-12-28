/* 【0.1.323】虚拟键点按交互（三页共用）
 *
 * 背景：安卓浏览器（尤其国产壳/车机自带浏览器）在 native 层截走长按，
 * 页内的 contextmenu / selectstart / touchstart.preventDefault 全拦不住，
 * 长按十字键必然弹「复制/翻译/屏幕截图」菜单。所以按键不再依赖「按住不放」：
 *
 *   · 单击     = 自动按住 TAP_MS(320ms) 再松开，走一步 / 按一次
 *   · 同键双击 = 锁定按住（持续），再点一次同键松开
 *
 * 用法：
 *   DPTapHold.bind(el, {
 *     down: function () {},      // 真正按下（发掩码 / 推焦点）
 *     up:   function () {},      // 真正松开
 *     repeat: function () {},    // 可选：锁定后按固定间隔重复发（菜单方向连发）
 *     repeatMs: 160,
 *     holdClass: 'pressed',      // 按下高亮（pad-legacy 用 'on'）
 *     lockClass: 'locked'        // 锁定高亮
 *   })
 *
 * 兼容老设备：没有 PointerEvent 就退回 touch + mouse（60ms 内去重）。
 */
(function (w) {
  var TAP_MS = 320;
  var DBL_MS = 380;

  function nowMs() { return new Date().getTime(); }

  function addCls(el, c) {
    if (!c) return;
    if (el.classList) { el.classList.add(c); return; }
    var s = ' ' + (el.className || '') + ' ';
    if (s.indexOf(' ' + c + ' ') < 0) {
      el.className = (s + c + ' ').replace(/^\s+|\s+$/g, '');
    }
  }
  function delCls(el, c) {
    if (!c) return;
    if (el.classList) { el.classList.remove(c); return; }
    var s = ' ' + (el.className || '') + ' ';
    el.className = s.split(' ' + c + ' ').join(' ').replace(/^\s+|\s+$/g, '');
  }

  function bind(el, opt) {
    opt = opt || {};
    var tapMs = opt.tapMs || TAP_MS;
    var dblMs = opt.dblMs || DBL_MS;
    var downFn = opt.down || function () {};
    var upFn = opt.up || function () {};
    var repeatFn = opt.repeat || null;
    var repeatMs = opt.repeatMs || 160;
    var holdCls = opt.holdClass || 'pressed';
    var lockCls = opt.lockClass || 'locked';

    var tapT = 0, repT = 0, lastTap = 0, locked = false, held = false, lastEvt = 0;

    function realDown() {
      if (held) return;
      held = true;
      addCls(el, holdCls);
      downFn();
    }
    function realUp() {
      if (!held) return;
      held = false;
      delCls(el, holdCls);
      upFn();
    }
    function clearTap() { if (tapT) { clearTimeout(tapT); tapT = 0; } }
    function stopRep() { if (repT) { clearInterval(repT); repT = 0; } }
    function unlock() {
      locked = false;
      stopRep();
      clearTap();
      delCls(el, lockCls);
      realUp();
    }

    function start(ev) {
      var t = nowMs();
      // 老设备 touch 与 mouse 会各来一发，60ms 内去重
      if (t - lastEvt < 60) {
        if (ev && ev.preventDefault) ev.preventDefault();
        return;
      }
      lastEvt = t;
      if (ev && ev.preventDefault) ev.preventDefault();
      if (ev && ev.stopPropagation) ev.stopPropagation();

      if (locked) {                       // 锁定中再点一下 = 松开
        unlock();
        lastTap = 0;
        return;
      }
      if (t - lastTap <= dblMs) {         // 同键双击 = 锁定按住
        lastTap = 0;
        clearTap();
        locked = true;
        addCls(el, lockCls);
        realDown();
        if (repeatFn) {
          stopRep();
          repT = setInterval(function () { if (locked) repeatFn(); }, repeatMs);
        }
        return;
      }

      lastTap = t;
      realDown();                         // 单击 = 按下 TAP_MS 后自动松开
      clearTap();
      tapT = setTimeout(function () {
        tapT = 0;
        if (!locked) realUp();
      }, tapMs);
    }

    function end(ev) {
      // 抬手不负责松键：松键由定时器（单击）或再次点击（锁定）负责
      if (ev && ev.preventDefault) ev.preventDefault();
    }
    function cancel(ev) {
      // 系统取消手势（来电、切后台、浏览器抢走手势）→ 立刻松开，避免卡键
      if (ev && ev.preventDefault) ev.preventDefault();
      unlock();
    }

    if (w.PointerEvent) {
      el.addEventListener('pointerdown', start, false);
      el.addEventListener('pointerup', end, false);
      el.addEventListener('pointercancel', cancel, false);
    } else {
      el.addEventListener('touchstart', start, false);
      el.addEventListener('touchend', end, false);
      el.addEventListener('touchcancel', cancel, false);
      el.addEventListener('mousedown', start, false);
      el.addEventListener('mouseup', end, false);
    }
  }

  /* ---- B 方案：换浏览器提示 ----
   * UA 判不准「是否尊重 contextmenu」（国产壳大多带 Chrome/ 字样），所以只对
   * 能认出是自家壳的、或完全没有 Chromium/Gecko 关键词的老内核提示一次。
   */
  var HINT_KEY = 'dp.th.hint';

  function suspicious() {
    var ua = (navigator.userAgent || '');
    if (/HeyTapBrowser|OppoBrowser|MiuiBrowser|HuaweiBrowser|HonorBrowser|VivoBrowser|Funtouch|UCBrowser|Quark|BaiduBrowser|SamsungBrowser|Silk\/|NetFront|Nintendo|WiiU/i.test(ua)) return true;
    if (!/Chrome\/|Chromium|CriOS|Firefox\/|FxiOS|Edg\//.test(ua)) return true;
    return false;
  }

  function showHint() {
    try { if (w.localStorage && localStorage.getItem(HINT_KEY) === '1') return; } catch (e) {}
    if (!suspicious()) return;
    if (document.getElementById('dpHint')) return;

    var bar = document.createElement('div');
    bar.id = 'dpHint';
    bar.style.cssText = [
      'position:fixed', 'left:0', 'right:0', 'top:0', 'z-index:9999',
      'background:rgba(22,26,32,.94)', 'color:#e8f1f8', 'font:13px/1.45 system-ui,-apple-system,sans-serif',
      'padding:8px 10px', 'display:flex', 'gap:8px', 'align-items:flex-start',
      'box-shadow:0 2px 10px rgba(0,0,0,.45)'
    ].join(';');

    var txt = document.createElement('div');
    txt.style.cssText = 'flex:1;min-width:0;';
    txt.innerHTML = '按键已改为<b>点一下走一步</b>、<b>双击同键锁定按住</b>（再点一下松开），不用长按。<br>'
      + '若长按仍弹出浏览器的复制/翻译菜单，那是浏览器自带的长按菜单，改用 <b>Chrome</b> 打开即可。';
    bar.appendChild(txt);

    var btn = document.createElement('button');
    btn.type = 'button';
    btn.textContent = '知道了';
    btn.style.cssText = [
      'flex:0 0 auto', 'background:#2a6df4', 'color:#fff', 'border:0', 'border-radius:6px',
      'padding:6px 12px', 'font:13px system-ui,sans-serif'
    ].join(';');
    btn.onclick = function () {
      try { if (w.localStorage) localStorage.setItem(HINT_KEY, '1'); } catch (e) {}
      if (bar.parentNode) bar.parentNode.removeChild(bar);
    };
    bar.appendChild(btn);

    (document.body || document.documentElement).appendChild(bar);

    // 这条是 fixed 贴顶的，会压住页面顶部的快捷条（全屏/布局/☰）。看完就够了，
    // 没人点也自己收：10 秒后移除，别让一次性提示长期占着操作区。
    setTimeout(function () {
      try { if (bar.parentNode) bar.parentNode.removeChild(bar); } catch (e) {}
    }, 10000);
  }

  w.DPTapHold = { bind: bind, hint: showHint, suspicious: suspicious };
})(window);
