/* 【0.1.322】屏幕常亮：副屏设备长时间没人摸，系统就按自己的省电设置熄屏，
 * 画面直接黑掉（「仅显示副屏」那档尤其明显，因为本来就没有按键可摸）。
 *
 * 两层：
 *  1) navigator.wakeLock.request('screen') —— 只有 HTTPS / localhost 这类安全上下文才给。
 *     副屏走的是 http://<主机IP>:8080，浏览器会直接拒绝，所以它只是「有就用一下」，
 *     不能当作主方案。
 *  2) 落回 NoSleep 那套：播一个 1×1 的极短静音 webm 循环，浏览器认为有媒体在播就不熄屏。
 *     受 autoplay 策略限制，必须由用户手势启动 → 首次 pointerdown / keydown 里才 play。
 *
 * 都失败就把状态挂出来（window.DPKeepAwake.state = 'unavailable'），页面可以显示
 * 「常亮：不可用」，别让人以为开了却还是黑屏。
 *
 * 局限（写清楚，免得当成 bug）：厂商 ROM / 车机自己做的强制熄屏、省电模式，
 * 页面没有权限去改，只能在系统设置里关。
 */
(function () {
  'use strict';

  var LS = 'dp_keepawake';
  var SRC_WEBM = '/asset/keepawake.webm';
  var SRC_MP4 = '/asset/keepawake.mp4';

  var state = 'idle';   // idle / lock / video / unavailable
  var enabled = true;
  try {
    var v = localStorage.getItem(LS);
    if (v === '0') enabled = false;
  } catch (_) {}
  var wakeLock = null;
  var video = null;
  var started = false;

  function setState(s) {
    state = s;
    if (window.DPKeepAwake && window.DPKeepAwake.onstate) {
      try { window.DPKeepAwake.onstate(s); } catch (_) {}
    }
  }

  function hasWakeLock() {
    return !!(navigator.wakeLock && navigator.wakeLock.request);
  }

  function requestLock() {
    if (!hasWakeLock() || document.visibilityState !== 'visible') return;
    try {
      navigator.wakeLock.request('screen').then(function (l) {
        wakeLock = l;
        setState('lock');
        l.addEventListener('release', function () {
          wakeLock = null;
          // 用户切走/锁屏后浏览器会自己 release，回来再要一次
          if (enabled && document.visibilityState === 'visible') setTimeout(requestLock, 300);
        });
      }).catch(function () {
        // 非安全上下文（http）走到这里：交给视频兜底
        playVideo();
      });
    } catch (_) {
      playVideo();
    }
  }

  function ensureVideo() {
    if (video) return video;
    video = document.createElement('video');
    video.setAttribute('muted', '');
    video.muted = true;
    video.setAttribute('playsinline', '');
    video.setAttribute('webkit-playsinline', '');
    video.setAttribute('loop', '');
    video.loop = true;
    video.setAttribute('preload', 'auto');
    video.setAttribute('aria-hidden', 'true');
    // 不能 display:none / 移出屏幕：浏览器会当作「不可见」而不播
    video.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;opacity:0.01;' +
      'pointer-events:none;z-index:-1;';
    var s1 = document.createElement('source');
    s1.src = SRC_WEBM;
    s1.type = 'video/webm';
    video.appendChild(s1);
    // 老 WebView / 部分播放器只认 H.264 mp4，挂第二个源当兜底（浏览器自己挑一个能吃的）
    var s2 = document.createElement('source');
    s2.src = SRC_MP4;
    s2.type = 'video/mp4';
    video.appendChild(s2);
    (document.body || document.documentElement).appendChild(video);
    return video;
  }

  function playVideo() {
    if (state === 'video') return;
    var el = ensureVideo();
    var p = el.play();
    if (p && p.then) {
      p.then(function () { setState('video'); })
       .catch(function () { setState('unavailable'); });
    } else {
      // 老浏览器返回 undefined：只能乐观放行，状态栏不会骗人，标成 video 但没承诺
      setState('video');
    }
  }

  function stopVideo() {
    if (video) {
      try { video.pause(); } catch (_) {}
    }
  }

  function enable() {
    enabled = true;
    try { localStorage.setItem(LS, '1'); } catch (_) {}
    if (hasWakeLock()) requestLock(); else playVideo();
  }

  function disable() {
    enabled = false;
    try { localStorage.setItem(LS, '0'); } catch (_) {}
    if (wakeLock) {
      try { wakeLock.release(); } catch (_) {}
      wakeLock = null;
    }
    stopVideo();
    setState('idle');
  }

  /** 用户手势里调；已经开过就直接返回（autoplay 只认第一次手势） */
  function arm() {
    if (!enabled || started) return;
    started = true;
    if (hasWakeLock()) requestLock(); else playVideo();
  }

  function onGesture() { arm(); }

  if (document.addEventListener) {
    document.addEventListener('pointerdown', onGesture, true);
    document.addEventListener('touchstart', onGesture, true);
    document.addEventListener('keydown', onGesture, true);
    document.addEventListener('visibilitychange', function () {
      if (!enabled) return;
      if (document.visibilityState !== 'visible') return;
      if (hasWakeLock()) { requestLock(); return; }
      // 回来时浏览器可能已经把视频暂停了，重新 play 一次（这次不再需要手势）
      if (state === 'video' || state === 'unavailable') playVideo();
    }, false);
  }

  window.DPKeepAwake = {
    get state() { return state; },
    get enabled() { return enabled; },
    /** 页面可以挂这个回调，把状态显示到抽屉里 */
    onstate: null,
    enable: enable,
    disable: disable,
    toggle: function () { if (enabled) disable(); else enable(); }
  };
})();
