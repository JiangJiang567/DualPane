/*
 * 副屏画质三档（T10-2 / T10-3 / T10-4）
 *   pixel  = 整数倍最近邻 + 居中黑边（保真，像素画/文字最硬）
 *   smooth = 双线性（老行为，兜底）
 *   sharp  = 双线性 + 去块 + unsharp mask（SVG filter，仅 <img> 页可用）
 *
 * 只做"已收到像素"的重排与锐化，不增加信息；
 * 想真加细节，得让主机原生 2 倍抓帧（jni_3ds.cpp 的 f=2）。
 *
 * T10-4 顺序：先 feGaussianBlur 压掉 JPEG 8×8 块边界，再 feConvolveMatrix 提锐。
 * 反过来的话，块边界会被描成亮线——这是上一版留下的坑。
 */
(function () {
  var MODES = ['pixel', 'smooth', 'sharp'];
  var LABEL = { pixel: '像素', smooth: '平滑', sharp: '锐化' };
  // 锐度三档：去块 σ / unsharp 邻域权重 / 中心权重（中心 - 4*邻域 = 1，保亮度）
  var SHARPNESS = {
    weak:   { sigma: 0.30, w: 0.55 },
    mid:    { sigma: 0.45, w: 0.85 },
    strong: { sigma: 0.60, w: 1.20 }
  };
  var S_ORDER = ['weak', 'mid', 'strong'];
  var S_LABEL = { weak: '弱', mid: '中', strong: '强' };
  var KEY = 'dp.render';
  var KEY_S = 'dp.render.sharp';
  var STORE_MODE = false;      // 主机是否在发原生帧（send=1），像素档时才需要提示

  function stored() {
    try {
      var v = localStorage.getItem(KEY);
      return MODES.indexOf(v) >= 0 ? v : '';
    } catch (e) { return ''; }
  }

  function getSharpness() {
    try {
      var v = localStorage.getItem(KEY_S);
      return SHARPNESS[v] ? v : 'mid';
    } catch (e) { return 'mid'; }
  }

  function setSharpness(s) {
    if (!SHARPNESS[s]) return;
    try { localStorage.setItem(KEY_S, s); } catch (e) {}
    ensureFilter(true);
    applyAll();
    paintChip();
  }

  // 按机种给默认：3DS 走锐化，其余（NDS/像素画）走像素
  function autoFor(sids) {
    var s = (sids || []).join(',');
    return /^3ds\./.test(s) || s.indexOf(',3ds.') >= 0 ? 'sharp' : 'pixel';
  }

  /** 这一页有没有 <img> 可锐化（WebRTC 页是 canvas 直绘，锐化接不了） */
  function hasImg() {
    return targets().length > 0;
  }

  function getMode() {
    var m = stored() || window.__dpAutoMode || 'smooth';
    // 自动档在 canvas 页拿到 sharp 也没用，退到平滑（像素档在非整数放大下会很难看，
    // 想要的人自己点一下切过去）
    if (m === 'sharp' && !hasImg()) m = 'smooth';
    return m;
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

  // ---- 锐化滤镜（只在页面里注入一次，改强度时重写属性）----
  var blurEl = null, convEl = null;

  function ensureFilter(rebuild) {
    var ns = 'http://www.w3.org/2000/svg';
    if (!document.getElementById('dp-sharp')) {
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
      // 第一级：轻模糊去块（JPEG 8×8 边界先抹平，后面提锐才不会描边）
      blurEl = document.createElementNS(ns, 'feGaussianBlur');
      blurEl.setAttribute('in', 'SourceGraphic');
      blurEl.setAttribute('result', 'deblock');
      // 第二级：对去块结果做 unsharp（edgeMode 复制边缘，避免边框变暗）
      convEl = document.createElementNS(ns, 'feConvolveMatrix');
      convEl.setAttribute('in', 'deblock');
      convEl.setAttribute('order', '3 3');
      convEl.setAttribute('preserveAlpha', 'true');
      convEl.setAttribute('divisor', '1');
      convEl.setAttribute('edgeMode', 'duplicate');
      f.appendChild(blurEl);
      f.appendChild(convEl);
      svg.appendChild(f);
      document.body.appendChild(svg);
    }
    if (!blurEl || !convEl) {
      // 同一页面里被别处建过：拿引用再改属性
      var filter = document.getElementById('dp-sharp');
      if (filter) {
        blurEl = filter.querySelector('feGaussianBlur');
        convEl = filter.querySelector('feConvolveMatrix');
      }
    }
    if (!blurEl || !convEl) return;
    var s = SHARPNESS[getSharpness()];
    blurEl.setAttribute('stdDeviation', String(s.sigma));
    // 3×3 unsharp：中心 = 1 + 4w，四邻 = -w，和恒为 1（整体亮度不变）
    var w = s.w;
    convEl.setAttribute('kernelMatrix',
      '0 ' + (-w) + ' 0 ' + (-w) + ' ' + (1 + 4 * w) + ' ' + (-w) + ' 0 ' + (-w) + ' 0');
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
    ensureFilter(false);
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

  // ---- 页面上的小开关（不依赖各页原有 UI，注入悬浮 chip）----
  var chip = null;
  var chipS = null;

  function paintChip() {
    if (chip) {
      var imgTargets = targets().length;
      var m = getMode();
      var txt = '画质：' + LABEL[m];
      if (m === 'sharp') txt += '·' + S_LABEL[getSharpness()];
      // WebRTC 页是 canvas 直绘，锐化没接（见 T10-2 未做项），别让标签骗人
      if (m === 'sharp' && imgTargets === 0) txt += '(本页暂不支持)';
      if (m === 'pixel' && imgTargets > 0 && STORE_MODE) txt += '(1:1)';
      chip.textContent = txt;
    }
    if (chipS) {
      // 只有锐化档才给强度开关，别的档位显示出来只会碍事
      chipS.style.display = getMode() === 'sharp' ? 'block' : 'none';
      chipS.textContent = '锐度：' + S_LABEL[getSharpness()];
    }
  }

  function chipStyle(top) {
    return [
      'position:fixed', 'left:8px', 'top:' + top + 'px', 'z-index:40',
      'padding:6px 10px', 'border-radius:14px',
      'background:rgba(20,20,20,.72)', 'color:#eee',
      'border:1px solid rgba(255,255,255,.22)',
      'font:12px/1.2 -apple-system,system-ui,sans-serif',
      'pointer-events:auto', 'opacity:.9', 'display:none'
    ].join(';');
  }

  function buildChip() {
    if (chip || !document.body) return;
    chip = document.createElement('button');
    chip.id = 'dpRenderChip';
    chip.type = 'button';
    chip.style.cssText = chipStyle(8);
    chip.style.display = 'block';
    chip.addEventListener('click', function (ev) {
      ev.stopPropagation();
      cycle();
    });
    chip.addEventListener('pointerdown', function (ev) { ev.stopPropagation(); });
    document.body.appendChild(chip);

    // T10-4：强度小开关（仅锐化档显示），点一下 弱→中→强 循环
    chipS = document.createElement('button');
    chipS.id = 'dpRenderChipS';
    chipS.type = 'button';
    chipS.style.cssText = chipStyle(40);
    chipS.addEventListener('click', function (ev) {
      ev.stopPropagation();
      var i = S_ORDER.indexOf(getSharpness());
      setSharpness(S_ORDER[(i + 1) % S_ORDER.length]);
    });
    chipS.addEventListener('pointerdown', function (ev) { ev.stopPropagation(); });
    document.body.appendChild(chipS);

    paintChip();
  }

  // 主机发的是原生帧还是 2 倍，用来提示"像素档是不是真的 1:1"
  function refreshServerInfo() {
    return fetch('/api/perf').then(function (r) { return r.json(); }).then(function (j) {
      STORE_MODE = j && j.send === 1;
      if (window.__dpSrv) window.__dpSrv = j;
      return j;
    }).catch(function () { return null; });
  }

  /** T10-3：没手动选过就按机种给默认档（3DS → 锐化，NDS/小游戏 → 像素） */
  function autoPick(j) {
    if (stored()) return;
    var kernel = (j && j.kernel) || '';
    var is3ds = /3ds/i.test(kernel);
    window.__dpAutoMode = is3ds ? 'sharp' : 'pixel';
    applyAll();
    paintChip();
  }

  function boot() {
    buildChip();
    applyAll();
    refreshServerInfo().then(autoPick);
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
    SHARPNESS: SHARPNESS,
    getMode: getMode,
    setMode: setMode,
    cycle: cycle,
    applyAll: applyAll,
    autoFor: autoFor,
    getSharpness: getSharpness,
    setSharpness: setSharpness,
    nativeSend: function () { return STORE_MODE; }
  };
})();
