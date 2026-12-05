/* ============================================================
 * DualPane 彩蛋小游戏精简包装（注入到旧单文件 game.html 末尾）
 * 原则：不改原游戏任何玩法逻辑，只做四件事：
 *   1) 开始界面只留「开始游戏」+「成绩排行」+「玩法说明」
 *   2) 每局随机生成普通关（非无尽）：
 *      · 呼吸节奏随机（组数 / 宽度 / 屏息 / 每格秒数）
 *      · 障碍与穴位数量、位置随机
 *      · 出生点随机（保证右侧有通路）
 *      · 终点放在墙内（不可达）→ 永不通关，只比坚持时长 + 长度
 *      · 不带 endless 标记 → 不创建 EndlessManager，无随机负面状态
 *   3) status === 'lost' 时把成绩写入本地排行榜，并通知 Android（DP.onResult）
 *   4) 暴露 window.DP 桥：start/pause/dir/breath/burst/boost/getState/getScores
 * 虚拟键与实体手柄的映射由 Android 侧调用这些桥方法完成。
 * ============================================================ */
(function () {
  'use strict';
  if (!window.__game) { console.warn('[DP] __game 未就绪，精简包装中止'); return; }
  var game = window.__game;
  var SCORE_KEY = 'dualpane_minigame_scores_v1';
  var MAX_SCORES = 10;
  var running = false;

  /* ---------- 成绩排行榜（localStorage） ---------- */
  function loadScores() {
    try {
      var raw = localStorage.getItem(SCORE_KEY);
      var arr = raw ? JSON.parse(raw) : [];
      return Array.isArray(arr) ? arr : [];
    } catch (e) { return []; }
  }
  function saveScores(arr) {
    try { localStorage.setItem(SCORE_KEY, JSON.stringify(arr)); } catch (e) {}
  }
  function fmtTime(ms) {
    var s = Math.floor(ms / 1000);
    var m = Math.floor(s / 60);
    return (m > 0 ? m + '分' : '') + (s % 60) + '秒';
  }

  /* ============================================================
   * 随机关卡构建
   * 生成器 generatePracticeSnake 已负责随机障碍 / 穴位 / 破坏物位置，
   * 这里再随机化「出生点 / 呼吸节奏」，并把终点挪到不可达处。
   * ============================================================ */
  var COLS = 20, ROWS = 20;

  function rnd(a, b) { return a + Math.floor(Math.random() * (b - a + 1)); }
  function pick(arr) { return arr[Math.floor(Math.random() * arr.length)]; }

  /**
   * 本局呼吸节奏：**组数 1–9 随机**，呼气判定区从浅到深升序推进。
   *
   * 每组各自随机宽度/循环次数/是否屏息；先定所有组的宽度，再取它们的**公共合法区间**
   * （exhaleCell 必须满足 3+吸气宽 ≤ cell ≤ 14−呼气宽），在其中铺开，
   * 这样组序一定单调、不会被归一化夹成「忽深忽浅」。
   */
  function buildRandomBreath() {
    var n = rnd(1, 9);
    var widths = [];
    var lo = 4, hi = 13;
    var i;
    for (i = 0; i < n; i++) {
      var w = { iw: rnd(1, 2), ew: rnd(1, 2) };
      widths.push(w);
      lo = Math.max(lo, 3 + w.iw);
      hi = Math.min(hi, 14 - w.ew);
    }
    if (hi < lo) hi = lo;

    var groups = [];
    var prev = lo;
    for (i = 0; i < n; i++) {
      var t = n === 1 ? Math.random() : i / (n - 1);
      var jitter = n === 1 ? 0 : (Math.random() * 2 - 1) * Math.max(0.6, 2.5 / n);
      var cell = Math.round(lo + t * (hi - lo) + jitter);
      cell = Math.max(lo, Math.min(hi, cell));
      cell = Math.max(cell, prev);   // 非递减：节奏只往深处推，不来回跳
      prev = cell;
      groups.push({
        exhaleCell: cell,
        cycles: rnd(1, 2),
        inhaleWidth: widths[i].iw,
        exhaleWidth: widths[i].ew,
        hold: Math.random() < 0.2,   // 偶尔加一次屏息
        holdDuration: rnd(2, 3)
      });
    }
    return {
      // 秒/格：数值越小越快越难。默认 1.0/0.9，这里整体偏慢一些
      inhaleSecPerCell: rnd(85, 135) / 100,
      exhaleSecPerCell: rnd(80, 125) / 100,
      startCell: 2,
      groups: groups
    };
  }

  /** 隐藏原版死亡遮罩（重开/重玩前调用） */
  function hideGameOverlay() {
    var ov = document.getElementById('overlay');
    if (ov) ov.classList.add('hidden');
  }

  /**
   * 构建一局随机关卡 —— 0.1.86 起用「人体母版大地图」，0.1.87 起改回可通关。
   *
   * 用 scripts/posegen 打包出来的 window.DPPose（母版 poses.ts + 光栅 raster.ts）：
   *  - 地形 = 母版剪影：剪影外全是岩壁，剪影内是肉身空地，整张 116×120 全身图；
   *  - 终点 = 体内离起点最远的格（多在头顶或远端足端），**可正常通关**；
   *  - 穴位 = 3~20 个随机，按「起点→终点」体内距离分档，序号升序（不绕路）；
   *  - 每个穴位**必被可破坏障碍封一圈**（8 邻域），想进去只能爆气破障；
   *  - 其余空地再按随机密度撒可破坏障碍（每局不同）；
   *  - 通关判定在游戏本体：诸穴按序踩满 + 蛇身仍压着起点 + 蛇头进入终点格。
   *
   * 不带 endless 标记 → loadLevel 里 endlessMgr 为 null，没有任何随机负面状态。
   */
  /** 兜底：母版生成器没打包进来时，退回原来的 20×20 随机关（保证一定能开局） */
  function buildLegacyLevel() {
    if (typeof window.__dpGenSnake !== 'function') return null;
    var lvl = window.__dpGenSnake({ speed: rnd(3, 5), obstacles: rnd(7, 14), cpCount: rnd(3, 6) });
    if (!lvl) return null;
    lvl.endless = false;
    lvl.mode = 'full';
    lvl.breath = buildRandomBreath();
    return lvl;
  }

  function buildRandomLevel(tier) {
    if (!window.DPPose || typeof window.DPPose.build !== 'function') return buildLegacyLevel();

    tier = tier || 'normal';
    var seed = (Date.now() ^ Math.floor(Math.random() * 1e9)) >>> 0;
    // 2026-12-05 定稿：固定「白鹤亮翅」母版 + 52 穴语料，按难度拼部位，
    // 0 号起点、末号终点，杂质密度随档位提升。
    var lvl = window.DPPose.build({ seed: seed, tier: tier });
    if (!lvl) return null;

    // 呼吸节奏每局随机（1~9 组；方向 + 呼吸双线都要生效）
    lvl.breath = buildRandomBreath();
    lvl.mode = 'full';
    lvl.endless = false;
    lvl.__meta = {
      obstacles: (lvl.destructible || []).length,
      acupoints: (lvl.connectionPoints || []).length,
      speed: lvl.snakeSpeed,
      breathGroups: lvl.breath.groups.length,
      pose: lvl.stats ? lvl.stats.poseName : '',
      tier: lvl.stats ? lvl.stats.tier : tier,
      tierLabel: lvl.stats ? lvl.stats.tierLabel : '',
      parts: lvl.stats && lvl.stats.parts ? lvl.stats.parts.join('+') : '',
      rate: lvl.stats ? lvl.stats.rate : 0,
      endDist: lvl.stats ? lvl.stats.endDist : 0,
      routeLen: lvl.stats ? lvl.stats.routeLen : 0
    };
    return lvl;
  }

  /* ---------- 注入样式：隐藏无关入口，保证全屏适配 ---------- */
  var style = document.createElement('style');
  style.textContent = [
    '#start-practice,#start-secondary,#start-notice{display:none!important;}',
    /* 原游戏的「练功房」按钮：本作只留自己的一套入口，彻底屏蔽 */
    '#start-play{display:none!important;}',
    /* 秘籍手册 / 路线页的按钮一并屏蔽（开局直接 skipManual） */
    '#mb-actions{display:none!important;}',
    '#overlay-next{display:none!important;}',
    '#rotate-overlay{display:none!important;}',
    '#start-main{margin:24px 0 8px!important;}',
    '#start-play{font-size:24px!important;padding:18px 56px!important;}',
    '.dp-panel{position:fixed;inset:0;z-index:9999;background:rgba(6,12,10,.96);',
    ' display:none;flex-direction:column;align-items:center;justify-content:flex-start;',
    ' padding:5vh 6vw;box-sizing:border-box;overflow-y:auto;color:#eafff3;font-family:inherit;}',
    '.dp-panel.show{display:flex;}',
    '.dp-panel h2{font-size:26px;margin:0 0 16px;color:#f0c060;}',
    '.dp-list{width:100%;max-width:560px;}',
    '.dp-row{display:flex;justify-content:space-between;padding:10px 14px;margin:5px 0;',
    ' background:#14241d;border:1px solid #2c4a72;border-radius:10px;font-size:17px;}',
    '.dp-row.head{background:#1a2c24;color:#f0c060;font-weight:700;}',
    '.dp-rank{width:42px;color:#f0c060;}',
    '.dp-close,.dp-mini-btn{margin-top:20px;padding:12px 40px;font-size:19px;',
    ' background:#2fae74;color:#eafff3;border:none;border-radius:10px;}',
    '.dp-help{width:100%;max-width:620px;line-height:1.9;font-size:16px;color:#cfe8db;}',
    '.dp-help b{color:#f0c060;}',
    '.dp-hint{font-size:13px;color:#8fb5a2;margin-top:8px;text-align:center;}',
    '.dp-score-pop{position:fixed;left:50%;top:8%;transform:translateX(-50%);z-index:9998;',
    ' background:rgba(20,36,29,.94);border:1px solid #f0c060;border-radius:12px;',
    ' padding:12px 24px;font-size:20px;color:#f0c060;display:none;}'
  ].join('');
  document.head.appendChild(style);

  /* ============================================================
   * 0.1.86 界面重做：全屏母版大地图 + 体温计式呼吸细条
   *
   * 只改「显示」，不碰任何判定：
   *  1) 顶部 HUD 整条隐藏（计时/紊乱/长度/返回/静音的文字与按钮全不要），
   *     只在屏幕最上沿留一条 3px 高的紊乱值细线（绿→黄→红），不占版面；
   *  2) 底部原生控制区（十字 / 爆气 / 疾行 / 加减速）与触屏爆气层全部隐藏，
   *     方向与 A/B/X 由 App 虚拟键经 DP.press() 接管；
   *  3) 左窗从 320×320 呼吸盘压成 40px 竖条：只画轨道、吸气/呼气判定区、
   *     上下死亡线、呼吸光球，一个字都不写；
   *  4) 右窗画布按显示尺寸改 backing size 铺满，否则 600×600 被 CSS 拉伸会把格子压歪。
   * ============================================================ */
  var style2 = document.createElement('style');
  style2.textContent = [
    'html,body{height:100%!important;margin:0!important;overflow:hidden!important;}',
    '#app{height:100%!important;padding:0!important;margin:0!important;gap:0!important;',
    ' display:flex!important;flex-direction:column!important;}',
    /* 顶部 HUD 整条去掉 */
    '#hud{display:none!important;}',
    /* 原生控制区 / 触屏爆气层 / 编辑器工具条：App 虚拟键接管 */
    '#controls,#touch-layer,#editor-tools{display:none!important;}',
    /* 原呼吸盘 / 呼吸按钮 / 呼吸提示：换自绘细条 */
    '#breath-canvas,#btn-breath,#breath-tip{display:none!important;}',
    '#stage{flex:1 1 auto!important;display:flex!important;flex-direction:row!important;',
    ' gap:0!important;padding:0!important;margin:0!important;min-height:0!important;',
    ' align-items:stretch!important;}',
    '#left{flex:0 0 40px!important;width:40px!important;max-width:40px!important;min-width:40px!important;',
    ' padding:0!important;margin:0!important;position:relative!important;display:block!important;',
    ' background:#08120e!important;border:0!important;}',
    '#right{flex:1 1 auto!important;min-width:0!important;padding:0!important;',
    ' margin:0!important;position:relative!important;display:block!important;}',
    '#game-canvas{width:100%!important;height:100%!important;max-width:none!important;',
    ' max-height:none!important;display:block!important;border-radius:0!important;}',
    '#dp-flow{position:absolute!important;left:0!important;top:0!important;',
    ' width:100%!important;height:100%!important;display:block!important;}',
    '#dp-disorder-line{position:fixed;left:0;top:0;height:3px;width:0;z-index:9000;',
    ' pointer-events:none;background:#3ddc97;opacity:0;',
    ' transition:width .18s linear,background .3s linear,opacity .3s linear;}'
  ].join('');
  document.head.appendChild(style2);

  var flowBox = document.getElementById('left');
  var flowCv = document.createElement('canvas');
  flowCv.id = 'dp-flow';
  if (flowBox) flowBox.appendChild(flowCv);
  var fctx = flowCv.getContext('2d');

  var dline = document.createElement('div');
  dline.id = 'dp-disorder-line';
  document.body.appendChild(dline);

  function dpr() { return Math.min(2, window.devicePixelRatio || 1); }

  /** 右窗画布：backing size 跟随显示尺寸。渲染器按 canvas.width 算格子，必须自己同步。 */
  function fitGameCanvas() {
    var right = document.getElementById('right');
    var c = document.getElementById('game-canvas');
    if (!right || !c) return;
    var r = right.getBoundingClientRect();
    if (r.width < 8 || r.height < 8) return;
    // 母版大地图每帧要遍历上万格墙，画布分辨率封顶 1.5 倍，够清晰又不掉帧
    var d = Math.min(1.5, dpr());
    var w = Math.max(1, Math.round(r.width * d));
    var h = Math.max(1, Math.round(r.height * d));
    if (c.width !== w || c.height !== h) { c.width = w; c.height = h; }
  }

  function fitFlow() {
    if (!flowBox) return;
    var r = flowBox.getBoundingClientRect();
    if (r.width < 4 || r.height < 4) return;
    var d = dpr();
    var w = Math.max(1, Math.round(r.width * d));
    var h = Math.max(1, Math.round(r.height * d));
    if (flowCv.width !== w || flowCv.height !== h) { flowCv.width = w; flowCv.height = h; }
  }

  function roundRect(c, x, y, w, h, r) {
    var rr = Math.min(r, w / 2, h / 2);
    c.beginPath();
    c.moveTo(x + rr, y);
    c.lineTo(x + w - rr, y);
    c.quadraticCurveTo(x + w, y, x + w, y + rr);
    c.lineTo(x + w, y + h - rr);
    c.quadraticCurveTo(x + w, y + h, x + w - rr, y + h);
    c.lineTo(x + rr, y + h);
    c.quadraticCurveTo(x, y + h, x, y + h - rr);
    c.lineTo(x, y + rr);
    c.quadraticCurveTo(x, y, x + rr, y);
    c.closePath();
  }

  /**
   * 呼吸细条：只有四层信息 —— 轨道、吸气判定区（青）、呼气判定区（绿）、
   * 上下死亡线（红）、当前气息光球。判定逻辑仍在原游戏里，这里只读 breath 状态。
   */
  function drawFlow() {
    var b = game && game.breath;
    if (!fctx || !b || !b.config) return;
    var W = flowCv.width, H = flowCv.height;
    if (W < 4 || H < 4) return;
    var d = dpr();
    fctx.clearRect(0, 0, W, H);

    var cfg = b.config;
    var trackW = Math.max(6 * d, W * 0.5);
    var x0 = (W - trackW) / 2;
    var topY = 6 * d;
    var botY = H - 6 * d;
    var span = botY - topY;
    if (span < 20) return;

    var iz = cfg.inhaleZone || { cell: 2, width: 2 };
    var ez = cfg.exhaleZone || { cell: 7, width: 2 };
    var maxScale = Math.max(
      typeof cfg.burstLimit === 'number' ? cfg.burstLimit : 12,
      iz.cell + iz.width, ez.cell + ez.width, 1) + 1;
    function yAt(p) { return botY - (p / maxScale) * span; }

    // 轨道
    fctx.fillStyle = 'rgba(10,22,17,0.95)';
    roundRect(fctx, x0, topY, trackW, span, trackW / 2);
    fctx.fill();
    fctx.strokeStyle = 'rgba(61,220,151,0.20)';
    fctx.lineWidth = Math.max(1, d);
    roundRect(fctx, x0 + 0.5, topY + 0.5, trackW - 1, span - 1, trackW / 2);
    fctx.stroke();

    // 判定区
    function zone(z, stroke, fill) {
      if (!z) return;
      var yb = yAt(z.cell);
      var yt = yAt(z.cell + z.width);
      var hh = Math.max(3 * d, yb - yt);
      fctx.fillStyle = fill;
      roundRect(fctx, x0, yt, trackW, hh, Math.min(4 * d, trackW / 2));
      fctx.fill();
      fctx.strokeStyle = stroke;
      fctx.lineWidth = Math.max(1.5, 1.5 * d);
      roundRect(fctx, x0 + 1, yt + 1, trackW - 2, Math.max(2, hh - 2), Math.min(4 * d, trackW / 2));
      fctx.stroke();
    }
    var holding = false;
    try { holding = !!(b.isHoldMode && b.isHoldMode()); } catch (e) {}
    zone(iz, '#4fc3f7', 'rgba(79,195,247,0.24)');
    if (!holding) zone(ez, '#3ddc97', 'rgba(61,220,151,0.22)');

    // 上下死亡线
    fctx.strokeStyle = 'rgba(224,90,79,0.85)';
    fctx.lineWidth = Math.max(1.5, 1.6 * d);
    var lims = [cfg.burstLimit, cfg.floorLimit];
    for (var li = 0; li < lims.length; li++) {
      if (typeof lims[li] !== 'number') continue;
      var ly = Math.max(topY, Math.min(botY, yAt(lims[li])));
      fctx.beginPath();
      fctx.moveTo(x0 - trackW * 0.35, ly);
      fctx.lineTo(x0 + trackW + trackW * 0.35, ly);
      fctx.stroke();
    }

    // 气息光球
    var pos = typeof b.pos === 'number' ? b.pos : 0;
    pos = Math.max(0, Math.min(maxScale, pos));
    var cy = Math.max(topY, Math.min(botY, yAt(pos)));
    var cx = x0 + trackW / 2;
    var rr = Math.max(3 * d, trackW * 0.3);
    var col = b.holding ? '#3ddc97' : '#4fc3f7';
    var grd = fctx.createRadialGradient(cx, cy, 0, cx, cy, rr * 2.6);
    grd.addColorStop(0, col);
    grd.addColorStop(0.45, 'rgba(120,220,255,0.35)');
    grd.addColorStop(1, 'rgba(0,0,0,0)');
    fctx.fillStyle = grd;
    fctx.beginPath();
    fctx.arc(cx, cy, rr * 2.6, 0, Math.PI * 2);
    fctx.fill();
    fctx.fillStyle = '#ffffff';
    fctx.beginPath();
    fctx.arc(cx, cy, rr * 0.7, 0, Math.PI * 2);
    fctx.fill();
  }

  /** 紊乱值细线：0 时透明，越乱越长，13 起转黄、20 转红。 */
  function drawDisorder() {
    var v = 0;
    try { v = game.disorder ? (game.disorder.value || 0) : 0; } catch (e) { v = 0; }
    var p = Math.max(0, Math.min(1, v / 20));
    dline.style.width = (p * 100).toFixed(1) + '%';
    dline.style.background = v < 13 ? '#3ddc97' : (v < 20 ? '#ffc85a' : '#e05a4f');
    dline.style.opacity = v <= 0 ? '0' : '1';
  }

  var tickNo = 0;
  function tick() {
    // 尺寸同步每 15 帧一次即可（每帧读 getBoundingClientRect 会触发重排）
    if (tickNo++ % 15 === 0) { fitGameCanvas(); fitFlow(); }
    drawFlow();
    drawDisorder();
    requestAnimationFrame(tick);
  }
  fitGameCanvas();
  fitFlow();
  tick();
  window.addEventListener('resize', function () { fitGameCanvas(); fitFlow(); });
  if (window.ResizeObserver && flowBox) {
    new ResizeObserver(function () { fitGameCanvas(); fitFlow(); }).observe(flowBox);
  }

  /* ---------- 自定义面板：排行榜 / 玩法说明 ---------- */
  function mkPanel(id, title, innerHTML) {
    var p = document.createElement('div');
    p.id = id;
    p.className = 'dp-panel';
    var h = document.createElement('h2');
    h.textContent = title;
    p.appendChild(h);
    var box = document.createElement('div');
    box.innerHTML = innerHTML;
    p.appendChild(box);
    var btn = document.createElement('button');
    btn.className = 'dp-close';
    btn.textContent = '返回';
    btn.addEventListener('click', function () { p.classList.remove('show'); });
    p.appendChild(btn);
    document.body.appendChild(p);
    return p;
  }
  var scorePanel = mkPanel('dp-scores', '通关排行', '<div class="dp-list" id="dp-score-list"></div>');

  /* ---------- 难度选择面板（2026-12-05 定稿：白鹤亮翅单母版 · 三档） ---------- */
  var TIER_LIST = [
    { tier: 'easy', label: '简单', desc: '随机 1 个部位 · 5 个穴位 · 杂质最少' },
    { tier: 'normal', label: '普通', desc: '躯干 + 1 个部位 · 9 个穴位 · 杂质中等' },
    { tier: 'hard', label: '困难', desc: '躯干 + 2 个部位 · 11~13 个穴位 · 杂质最多' }
  ];
  var diffInner = '<div class="dp-list">';
  for (var ti = 0; ti < TIER_LIST.length; ti++) {
    diffInner += '<div class="dp-row" id="dp-tier-' + TIER_LIST[ti].tier + '" '
      + 'style="flex-direction:column;align-items:flex-start;cursor:pointer;'
      + 'border-color:#2fae74;background:#14241d;">'
      + '<span style="font-size:19px;color:#f0c060;font-weight:700;">' + TIER_LIST[ti].label + '</span>'
      + '<span style="font-size:13px;color:#9fc7b4;margin-top:4px;">' + TIER_LIST[ti].desc + '</span>'
      + '</div>';
  }
  diffInner += '</div><div class="dp-hint">穴位编号从 0 开始：0 号就是起点，最大号是终点</div>';
  var diffPanel = mkPanel('dp-diff', '选择难度', diffInner);
  for (var tj = 0; tj < TIER_LIST.length; tj++) {
    (function (tier) {
      var el = document.getElementById('dp-tier-' + tier);
      if (el) el.addEventListener('click', function () { DP.start(tier); });
    })(TIER_LIST[tj].tier);
  }
  var helpPanel = mkPanel('dp-help', '玩法说明', [
    '<div class="dp-help">',
    '<p><b>地图</b>：固定「白鹤亮翅」全身图，52 个经穴按部位分六组。开局先选难度：简单随机 1 个部位、普通躯干 + 1 个部位、困难躯干 + 2 个部位，再从部位里抽穴、按路线串起来。</p>',
    '<p><b>编号</b>：穴位从 <b>0</b> 号开始，0 号就是起点，最大号是终点；起终点本身也各占一个穴位。</p>',
    '<p><b>通关</b>：按序踩完全部穴位点亮终点，且**蛇身仍压着起点**、蛇头进入终点格才算通关。蛇尾离开起点时终点会熄灭，吃食变长可以把起点重新接上。</p>',
    '<p><b>排行</b>：只记通关，用时越短排名越高。</p>',
    '<p><b>双线操作</b>：左手走位，右手跟节奏——</p>',
    '<p>　· <b>方向</b>：十字键 / 摇杆 / WASD</p>',
    '<p>　· <b>呼吸</b>：按住「呼吸」键，在判定区内松开；命中降紊乱，失误涨紊乱</p>',
    '<p>　· <b>爆气</b>：进入加速窗口，可撞碎可破坏障碍（每格削身长，代价是紊乱 +5）</p>',
    '<p>　· <b>疾行</b>：按住以最快速度移动，松开恢复</p>',
    '<p>　· <b>暂停</b>：Start 键暂停/继续</p>',
    '<p><b>紊乱</b>：命中呼吸 −1、失误 +1、爆气 +5。越乱蛇速越飘，到 13 会方向全反，到 20 走火入魔。</p>',
    '<p><b>穴位</b>：身体碰到穴位（发光图标）会激活，刷出大食物，吃到一次 +5 节。大食物只从穴位出。</p>',
    '<p><b>道具</b>：场上随机刷新「加速 / 减速 / 免疫」，吃到即时生效。</p>',
    '<p><b>每局随机</b>：呼吸组数与宽窄、障碍与穴位分布、出生点都会变；没有额外的随机负面状态。</p>',
    '<p class="dp-hint">本作纯属虚构游戏设定，别照着练。累了就停。</p>',
    '</div>'
  ].join(''));

  /* ---------- 上屏游戏菜单：十字移光标 / A 确定 / B 返回 ---------- */
  var menuOpen = 'none';          // none | main | help | scores
  var menuIdx = 0;
  var MENU_ITEMS = ['继续游戏', '玩法说明', '成绩排行'];

  var menuPanel = document.createElement('div');
  menuPanel.className = 'dp-panel';
  menuPanel.id = 'dp-menu';
  var menuTitle = document.createElement('h2');
  menuTitle.textContent = '游戏菜单';
  menuPanel.appendChild(menuTitle);
  var menuList = document.createElement('div');
  menuList.className = 'dp-list';
  menuPanel.appendChild(menuList);
  var menuHint = document.createElement('div');
  menuHint.className = 'dp-hint';
  menuHint.textContent = '十字键移动 · A 确定 · B 返回 · Start 关闭';
  menuPanel.appendChild(menuHint);
  document.body.appendChild(menuPanel);

  function renderMenu() {
    var html = '';
    for (var i = 0; i < MENU_ITEMS.length; i++) {
      var on = i === menuIdx;
      html += '<div class="dp-row" style="'
        + (on ? 'border-color:#f0c060;background:#20362a;' : '') + '">'
        + '<span style="color:' + (on ? '#f0c060' : '#cfe8db') + '">'
        + (on ? '▶ ' : '　') + MENU_ITEMS[i] + '</span></div>';
    }
    menuList.innerHTML = html;
  }

  function closeMenu() {
    menuOpen = 'none';
    menuPanel.classList.remove('show');
    helpPanel.classList.remove('show');
    scorePanel.classList.remove('show');
    game.paused = false;
  }

  function menuToggle() {
    if (menuOpen === 'none') {
      menuOpen = 'main';
      menuIdx = 0;
      renderMenu();
      menuPanel.classList.add('show');
      game.paused = true;
    } else {
      closeMenu();
    }
  }

  function menuMove(d) {
    if (menuOpen !== 'main') return;
    if (d === 'up') menuIdx = (menuIdx + MENU_ITEMS.length - 1) % MENU_ITEMS.length;
    else if (d === 'down') menuIdx = (menuIdx + 1) % MENU_ITEMS.length;
    else return;
    renderMenu();
  }

  function menuConfirm() {
    if (menuOpen === 'main') {
      if (menuIdx === 0) {
        closeMenu();
      } else if (menuIdx === 1) {
        menuOpen = 'help';
        helpPanel.classList.add('show');
      } else {
        menuOpen = 'scores';
        renderScores();
        scorePanel.classList.add('show');
      }
    } else if (menuOpen === 'help' || menuOpen === 'scores') {
      menuOpen = 'main';
      helpPanel.classList.remove('show');
      scorePanel.classList.remove('show');
      renderMenu();
    }
  }

  function menuBack() {
    if (menuOpen === 'main') {
      closeMenu();
    } else if (menuOpen === 'help' || menuOpen === 'scores') {
      menuOpen = 'main';
      helpPanel.classList.remove('show');
      scorePanel.classList.remove('show');
    }
  }

  var pop = document.createElement('div');
  pop.className = 'dp-score-pop';
  document.body.appendChild(pop);  function showPop(text) {
    pop.textContent = text;
    pop.style.display = 'block';
    clearTimeout(showPop._t);
    showPop._t = setTimeout(function () { pop.style.display = 'none'; }, 3200);
  }

  function renderScores() {
    var arr = loadScores();
    var html = '<div class="dp-row head"><span>名次</span><span>用时</span><span>通关时间</span></div>';
    if (!arr.length) {
      html += '<div class="dp-row"><span colspan="3" style="justify-content:center;color:#8fb5a2">还没有通关记录</span></div>';
    } else {
      arr.forEach(function (r, i) {
        var d = r.d ? new Date(r.d) : null;
        var ds = d ? (d.getMonth() + 1) + '-' + d.getDate() + ' ' +
          ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2) : '';
        html += '<div class="dp-row"><span class="dp-rank">' + (i + 1) + '</span>'
          + '<span>' + fmtTime(r.t) + '</span><span>' + ds + '</span></div>';
      });
    }
    document.getElementById('dp-score-list').innerHTML = html;
  }

  /* ---------- 开始界面精简：屏蔽原游戏全部入口（含「练功房」），只挂自己的三个按钮 ---------- */
  var startPlay = document.getElementById('start-play');
  if (startPlay) {
    // 原「练功房」按钮：CSS 已隐藏，这里再把点击也断掉，双保险
    startPlay.style.display = 'none';
    startPlay.onclick = function (e) {
      if (e && e.preventDefault) e.preventDefault();
      return false;
    };
  }
  // 追加自己的入口按钮到主按钮区
  var startMain = document.getElementById('start-main');
  if (startMain) {
    var bar = document.createElement('div');
    bar.style.cssText = 'display:flex;gap:14px;justify-content:center;margin-top:10px;';
    [['开始游戏', null], ['成绩排行', scorePanel], ['玩法说明', helpPanel]].forEach(function (pair) {
      var b = document.createElement('button');
      b.textContent = pair[0];
      b.className = 'dp-mini-btn';
      b.style.cssText = 'font-size:15px;padding:9px 22px;background:#1f4e79;';
      b.addEventListener('click', function () {
        if (!pair[1]) { diffPanel.classList.add('show'); return; }
        if (pair[1] === scorePanel) renderScores();
        pair[1].classList.add('show');
      });
      bar.appendChild(b);
    });
    startMain.appendChild(bar);
  }
  // 标题改名
  var t = document.getElementById('start-title');
  if (t) t.textContent = '气贯长蛇 · 彩蛋';

  /* ---------- 结算：轮询 status（bus/startLevel 都是闭包私有变量，拿不到） ---------- */
  function onGameLost() {
    if (!running) return;
    running = false;
    var ms = game.timeMs || 0;
    var len = (game.snake && game.snake.length) || 0;
    showPop('未通关 · 坚持 ' + fmtTime(ms) + ' · 长度 ' + len + ' 节');
    try {
      if (window.DPBridge && window.DPBridge.onResult) {
        window.DPBridge.onResult(JSON.stringify({ timeMs: Math.floor(ms), length: len }));
      }
    } catch (e) {}
  }

  /**
   * 通关结算。判定条件由游戏本体 evaluateEnd 负责：
   *   诸穴按序踩满 + 蛇身仍压着起点 + 蛇头进入终点格。
   * 这里只把用时报给 Android 记榜，并压掉网页自带的「经验 / 下一关」遮罩
   * （结算改用原生通关卡，避免两套 UI 打架）。
   */
  function onGameWin() {
    if (!running) return;
    running = false;
    var ms = game.timeMs || 0;
    var len = (game.snake && game.snake.length) || 0;
    showPop('通关！用时 ' + fmtTime(ms));
    try {
      if (window.DPBridge && window.DPBridge.onClear) {
        window.DPBridge.onClear(JSON.stringify({
          timeMs: Math.floor(ms),
          length: len,
          pose: (game.level && game.level.name) || ''
        }));
      }
    } catch (e) {}
    // 网页遮罩在蛇身消散后才出现（每节 90ms），持续压掉一段时间
    var tries = 0;
    var h = setInterval(function () {
      hideGameOverlay();
      if (++tries > 150) clearInterval(h);
    }, 200);
  }

  setInterval(function () {
    if (!running) return;
    if (game.status === 'winning' || game.status === 'won') onGameWin();
    else if (game.status === 'lost') onGameLost();
  }, 150);

  /* 诸穴踩满却把起点甩出体外：终点熄灭，给一次不打断的提示 */
  try {
    if (game.bus && game.bus.on) {
      game.bus.on('qi:startDetached', function () {
        showPop('蛇尾已离开起点，终点熄灭 · 吃食变长可以重新接上');
      });
    }
  } catch (e) {}

  /* ---------- Android 桥接对象 ---------- */
  var DP = {
    version: '1.1',
    start: function (tier) {
      // 关闭可能开着的面板与上一局的失败遮罩
      closeMenu();
      if (diffPanel) diffPanel.classList.remove('show');
      scorePanel.classList.remove('show');
      helpPanel.classList.remove('show');
      hideGameOverlay();
      running = true;

      var lvl = null;
      try { lvl = buildRandomLevel(tier); } catch (e) { console.warn('[DP] 随机关卡构建失败', e); }

      if (lvl && typeof window.__dpStartLevel === 'function') {
        try {
          // skipManual：跳过秘籍手册；内部会 loadLevel(..., crossTier=false) + setMode('playing')
          window.__dpStartLevel(lvl, void 0, { skipManual: true });
          window.__dpLevel = lvl;   // 调试/自检用：当前这一局的关卡数据

          // 进场身长：3~10 节随机。
          // 本作不看修炼等级（旧包默认按「初学乍练」只给 1 节，练过的人又给 7/12 节），
          // 这里统一覆盖成 3~10：先吃小食养身子，攒够 5 节以上才能爆气破障进去拿穴位奖励。
          var startLen = rnd(3, 10);
          try {
            var sn = game.snake;
            if (sn && sn.primeEntryGrowth) {
              sn.growthQueue = [];          // 丢掉 loadLevel 按档位预置的那段
              sn.primeEntryGrowth(startLen - 1);
            }
          } catch (e0) {}
          return 'ok';
        } catch (e) {
          console.warn('[DP] startLevel 失败', e);
        }
      }

      // 兜底：未导出生成器时退回原有无尽入口（不该走到这里）
      var btn = document.getElementById('start-endless');
      if (btn) btn.click();
      return 'ok';
    },
    pause: function () {
      var b = document.getElementById('btn-pause');
      if (b) b.click();
      return game.paused ? 'paused' : 'running';
    },
    dir: function (d) {
      if (['up', 'down', 'left', 'right'].indexOf(d) < 0) return 'bad';
      // 菜单打开时方向键只动光标，不转向
      if (menuOpen !== 'none') {
        menuMove(d);
        return 'menu';
      }
      game.inputDirection(d);
      return 'ok';
    },
    /**
     * 统一的按键入口（推荐虚拟手柄用这个）：
     * 菜单打开时 A=确定、B=返回、Start=关闭；菜单关闭时 A=呼吸、B=爆气、X=疾行、Start=开菜单。
     */
    press: function (btn, down) {
      if (menuOpen !== 'none') {
        if (down) {
          if (btn === 'A') menuConfirm();
          else if (btn === 'B') menuBack();
          else if (btn === 'start') closeMenu();
        }
        return 'menu';
      }
      if (btn === 'A') {
        if (down) DP.breathDown(); else DP.breathUp();
      } else if (btn === 'B') {
        if (down) DP.burst();
      } else if (btn === 'X') {
        DP.boost(!!down);
      } else if (btn === 'start') {
        if (down) menuToggle();
      }
      return 'game';
    },
    menuOpen: function () { return menuOpen !== 'none'; },
    breathDown: function () {
      // 倒计时阶段不抢跑；开始后第一次呼吸也要启动计时（否则只按呼吸不按方向会没成绩）
      if (game.phase === 'countdown') return 'wait';
      game.beginRun(true);
      game.breath.press();
      return 'ok';
    },
    breathUp: function () {
      game.breath.release();
      return 'ok';
    },
    burst: function () { game.triggerBurst(); return 'ok'; },
    boost: function (on) { game.setBoost(!!on); return 'ok'; },
    getState: function () {
      return JSON.stringify({
        running: running,
        paused: !!game.paused,
        timeMs: Math.floor(game.timeMs || 0),
        length: (game.snake && game.snake.length) || 0,
        disorder: game.disorder ? game.disorder.value : 0,
        phase: game.phase || '',
        status: game.status || '',
        endless: !!game.endless,
        endArmed: !!game.endActivated,
        cpDone: game.cpOrderCounter || 0
      });
    },
    getScores: function () { return JSON.stringify(loadScores()); },
    showHelp: function () { renderScores(); helpPanel.classList.add('show'); return 'ok'; },
    home: function () {
      running = false;
      scorePanel.classList.remove('show');
      helpPanel.classList.remove('show');
      location.reload();
      return 'ok';
    }
  };
  window.DP = DP;
  document.documentElement.dataset.dpReady = '1';

  // 原版「重新开始」按钮会重开同一张图，这里换成重新随机一局。
  // cloneNode 替换可清掉原有 addEventListener 监听。
  var ovRestart = document.getElementById('overlay-restart');
  if (ovRestart && ovRestart.parentNode) {
    var fresh = ovRestart.cloneNode(true);
    fresh.addEventListener('click', function (e) {
      e.preventDefault();
      DP.start();
    });
    ovRestart.parentNode.replaceChild(fresh, ovRestart);
  }
})();
