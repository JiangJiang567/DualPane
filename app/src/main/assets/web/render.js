/*
 * 副屏画质三档（T10-2 / T10-3）
 *   pixel  = 整数倍最近邻 + 居中黑边（保真，像素画/文字最硬）
 *   smooth = 双线性（老行为，兜底）
 *   sharp  = 双线性 + unsharp mask（SVG feConvolveMatrix，仅 <img> 页可用）
 *
 * 只做"已收到像素"的重排与锐化，不增加信息；
 * 想真加细节，得让主机原生 2 倍抓帧（jni_3ds.cpp 的 f=2）。
 */
(function () {
  var MODES = ['pixel', 'smooth', 'sharp'];
  var LABEL = { pixel: '像素', smooth: '平滑', sharp: '锐化' };
  var KEY = 'dp.render';
  var STORE_MODE = false;      // 主机是否在发原生帧（send=1），像素档时才需要提示

  function stored() {
    try {
      var v = localStorage.getItem(KEY);
      return MODES.indexOf(v) >= 0 ? v : '';
    } catch (e) { return ''; }
  }

  // 按机种给默认：3DS 走锐化，其余（NDS/像素画）走像素
  function autoFor(sids) {
    var s = (sids || []).join(',');
    return /^3ds\./.test(s) || s.indexOf(',3ds.') >= 0 ? 'sharp' : 'pixel';
  }

  function getMode() {
    return stored() || window.__dpAutoMode || 'smooth';
  }

  function setMode(m) {
    if (MODES.indexOf(m) < 0) return;
    try { localStorage.setItem(KEY, m); } catch (e) {}
    applyAll();
    paintChip();
  }

  function cycle() {
    var i = MODES.indexOf(getMode());
    setMode(MODES[(i + 1) % MODES.length]);
    return LABEL[getMode()];
  }

  // ---- 锐化滤镜（只在页面里注入一次）----
  function ensureFilter() {
    if (document.getElementById('dp-sharp')) return;
    var ns = 'http://www.w3.org/2000/svg';
    var svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('width', '0');
    svg.setAttribute('height', '0');
    svg.style.position = 'absolute';
    svg.style.pointerEvents = 'none';
    var f = document.createElementNS(ns, 'filter');
    f.setAttribute('id', 'dp-sharp');
    f.setAttribute('x', '0');
    f.setAttribute('y', '0');
    f.setAttribute('width', '100%');
    f.setAttribute('height', '100%');
    f.setAttribute('color-interpolation-filters', 'sRGB');
    var k = document.createElementNS(ns, 'feConvolveMatrix');
    // 3×3 unsharp：中心 5、四邻 -1；edgeMode 复制边缘，避免边框变暗
    k.setAttribute('order', '3 3');
    k.setAttribute('preserveAlpha', 'true');
    k.setAttribute('kernelMatrix', '0 -1 0 -1 5 -1 0 -1 0');
    k.setAttribute('divisor', '1');
    k.setAttribute('edgeMode', 'duplicate');
    f.appendChild(k);
    svg.appendChild(f);
    document.body.appendChild(svg);
  }

  function isVideo(el) {
    return el && (el.tagName === 'VIDEO');
  }

  function resetInline(el) {
    el.style.width = '';
    el.style.height = '';
    el.style.maxWidth = '';
    el.style.maxHeight = '';
    el.style.objectFit = '';
    el.style.margin = '';
    el.style.filter = '';
    el.style.imageRendering = '';
    el.style.willChange = '';
  }

  function applyTo(el, mode) {
    if (!el) return;
    var nw = el.naturalWidth || el.videoWidth || 0;
    var nh = el.naturalHeight || el.videoHeight || 0;
    resetInline(el);
    if (mode === 'pixel') {
      el.style.imageRendering = 'pixelated';
      if (!nw || !nh) return;
      // 先量"没被我改过"的可用框
      var bw = el.clientWidth || 0, bh = el.clientHeight || 0;
      if (bw < 8 || bh < 8) return;
      var k = Math.min(bw / nw, bh / nh);
      k = k >= 1 ? Math.floor(k) : k;              // ≥1 取整数倍，留黑边；<1 只能缩
      el.style.width = Math.round(nw * k) + 'px';
      el.style.height = Math.round(nh * k) + 'px';
      el.style.maxWidth = 'none';
      el.style.maxHeight = 'none';
      el.style.objectFit = 'fill';
      el.style.margin = 'auto';
    } else if (mode === 'sharp') {
      // <video> 走 SVG 滤镜在部分内核上会掉帧，这里只对图片开
      if (isVideo(el)) { el.style.imageRendering = 'auto'; return; }
      el.style.imageRendering = 'auto';
      el.style.filter = 'url(#dp-sharp)';
      el.style.willChange = 'filter';
    } else {
      el.style.imageRendering = 'auto';
    }
  }

  function targets() {
    var out = [];
    var list = document.querySelectorAll('#screen, #bottomImg, [data-dp-screen]');
    for (var i = 0; i < list.length; i++) out.push(list[i]);
    return out;
  }

  function applyAll() {
    ensureFilter();
    var m = getMode();
    targets().forEach(function (el) {
      // 页面自己藏起来的那块别动（display:none 时量不到框，改了反而乱）
      if (el.offsetParent === null && el.style.display === 'none') return;
      applyTo(el, m);
    });
    if (window.DPRenderHooks && typeof window.DPRenderHooks.onApply === 'function') {
      try { window.DPRenderHooks.onApply(m); } catch (e) {}
    }
  }

  // ---- 页面上的小开关（不依赖各页原有 UI，注入一个悬浮 chip）----
  var chip = null;
  function paintChip() {
    if (!chip) return;
    var imgTargets = targets().length;
    var m = getMode();
    var txt = '画质：' + LABEL[m];
    // WebRTC 页是 canvas 直绘，锐化没接（见 T10-2 未做项），别让标签骗人
    if (m === 'sharp' && imgTargets === 0) txt += '(本页暂不支持)';
    if (m === 'pixel' && imgTargets > 0 && STORE_MODE) txt += '(1:1)';
    chip.textContent = txt;
  }

  function buildChip() {
    if (chip || !document.body) return;
    chip = document.createElement('button');
    chip.id = 'dpRenderChip';
    chip.type = 'button';
    chip.style.cssText = [
      'position:fixed', 'left:8px', 'top:8px', 'z-index:40',
      'padding:6px 10px', 'border-radius:14px',
      'background:rgba(20,20,20,.72)', 'color:#eee',
      'border:1px solid rgba(255,255,255,.22)',
      'font:12px/1.2 -apple-system,system-ui,sans-serif',
      'pointer-events:auto', 'opacity:.9'
    ].join(';');
    chip.addEventListener('click', function (ev) {
      ev.stopPropagation();
      cycle();
    });
    chip.addEventListener('pointerdown', function (ev) { ev.stopPropagation(); });
    document.body.appendChild(chip);
    paintChip();
  }

  // 主机发的是原生帧还是 2 倍，用来提示"像素档是不是真的 1:1"
  function refreshServerInfo() {
    fetch('/api/perf').then(function (r) { return r.json(); }).then(function (j) {
      STORE_MODE = j && j.send === 1;
      if (window.__dpSrv) window.__dpSrv = j;
    }).catch(function () {});
  }

  function boot() {
    buildChip();
    applyAll();
    refreshServerInfo();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
  window.addEventListener('resize', function () { setTimeout(applyAll, 120); });
  window.addEventListener('orientationchange', function () { setTimeout(applyAll, 350); });
  // 页面切单/双屏、换源之后 img 尺寸会变，低频补一次（不跟帧率抢）
  setInterval(applyAll, 1500);

  window.DPRender = {
    MODES: MODES,
    LABEL: LABEL,
    getMode: getMode,
    setMode: setMode,
    cycle: cycle,
    applyAll: applyAll,
    autoFor: autoFor,
    nativeSend: function () { return STORE_MODE; }
  };
})();
