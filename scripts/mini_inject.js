/* ============================================================
 * DualPane 彩蛋小游戏精简包装（注入到旧单文件 game.html 末尾）
 * 原则：不改原游戏任何逻辑，只做四件事：
 *   1) 开始界面只留「开始游戏」+「成绩排行」+「玩法说明」
 *   2) 点开始 → 直接进无尽模式（随机关卡、无通关、只统计坚持时长+长度）
 *   3) game:lose 时把成绩写入本地排行榜，并通知 Android（DP.onResult）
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
  function recordScore(ms, len) {
    var arr = loadScores();
    arr.push({ t: Math.floor(ms), l: len, d: Date.now() });
    arr.sort(function (a, b) { return b.t - a.t || b.l - a.l; });
    arr = arr.slice(0, MAX_SCORES);
    saveScores(arr);
    return arr;
  }

  /* ---------- 注入样式：隐藏无关入口，保证全屏适配 ---------- */
  var style = document.createElement('style');
  style.textContent = [
    '#start-practice,#start-secondary,#start-notice{display:none!important;}',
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
  var scorePanel = mkPanel('dp-scores', '坚持时间排行', '<div class="dp-list" id="dp-score-list"></div>');
  var helpPanel = mkPanel('dp-help', '玩法说明', [
    '<div class="dp-help">',
    '<p><b>目标</b>：无尽模式，没有终点。睡着/撞墙/紊乱失控即结束，比谁坚持更久、身体更长。</p>',
    '<p><b>双线操作</b>：左手控制方向走位，右手按住「呼吸」跟着节奏——</p>',
    '<p>　· <b>方向</b>：十字键 / 摇杆，也可按方向盘 WASD 或点屏幕方向键</p>',
    '<p>　· <b>呼吸</b>：按住「呼吸」键，松开要在判定区内；命中降紊乱，失误涨紊乱</p>',
    '<p>　· <b>爆气</b>：按「爆气」键进入加速窗口，可撞碎可破坏障碍（每格削身长）</p>',
    '<p>　· <b>疾行</b>：按住「疾行」键以最快速度移动，松开恢复</p>',
    '<p>　· <b>暂停</b>：Start 键暂停/继续</p>',
    '<p><b>紊乱</b>：命中呼吸 −1、失误 +1、爆气 +5。越乱蛇速越飘，到 13 会方向全反，到 20 走火入魔。</p>',
    '<p><b>穴位</b>：身体碰到穴位（发光图标）会激活，刷出大食物，吃到一次 +5 节。</p>',
    '<p><b>道具</b>：场上随机刷新「加速 / 减速 / 免疫」，吃到即时生效。</p>',
    '<p class="dp-hint">本作纯属虚构游戏设定，别照着练。累了就停。</p>',
    '</div>'
  ].join(''));

  var pop = document.createElement('div');
  pop.className = 'dp-score-pop';
  document.body.appendChild(pop);
  function showPop(text) {
    pop.textContent = text;
    pop.style.display = 'block';
    clearTimeout(showPop._t);
    showPop._t = setTimeout(function () { pop.style.display = 'none'; }, 3200);
  }

  function renderScores() {
    var arr = loadScores();
    var html = '<div class="dp-row head"><span>名次</span><span>坚持时间</span><span>长度</span></div>';
    if (!arr.length) {
      html += '<div class="dp-row"><span colspan="3" style="justify-content:center;color:#8fb5a2">还没有成绩，快去玩一局</span></div>';
    } else {
      arr.forEach(function (r, i) {
        html += '<div class="dp-row"><span class="dp-rank">' + (i + 1) + '</span>'
          + '<span>' + fmtTime(r.t) + '</span><span>' + r.l + ' 节</span></div>';
      });
    }
    document.getElementById('dp-score-list').innerHTML = html;
  }

  /* ---------- 开始界面精简：只留开始 / 成绩 / 说明 ---------- */
  var startPlay = document.getElementById('start-play');
  if (startPlay) {
    startPlay.textContent = '开始游戏';
    startPlay.onclick = function () { DP.start(); };
  }
  // 追加两个入口按钮到主按钮区
  var startMain = document.getElementById('start-main');
  if (startMain) {
    var bar = document.createElement('div');
    bar.style.cssText = 'display:flex;gap:14px;justify-content:center;margin-top:10px;';
    [['成绩排行', scorePanel], ['玩法说明', helpPanel]].forEach(function (pair) {
      var b = document.createElement('button');
      b.textContent = pair[0];
      b.className = 'dp-mini-btn';
      b.style.cssText = 'font-size:15px;padding:9px 22px;background:#1f4e79;';
      b.addEventListener('click', function () {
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

  /* ---------- 死亡结算：轮询 status（bus/endlessLevel 是闭包私有变量，拿不到） ---------- */
  function onGameLost() {
    if (!running) return;
    running = false;
    var ms = game.timeMs || 0;
    var len = (game.snake && game.snake.length) || 0;
    recordScore(ms, len);
    showPop('坚持 ' + fmtTime(ms) + ' · 长度 ' + len + ' 节');
    try {
      if (window.DPBridge && window.DPBridge.onResult) {
        window.DPBridge.onResult(JSON.stringify({ timeMs: Math.floor(ms), length: len }));
      }
    } catch (e) {}
  }
  setInterval(function () {
    if (running && game.status === 'lost') onGameLost();
  }, 200);

  /* ---------- Android 桥接对象 ---------- */
  var DP = {
    version: '1.0',
    start: function () {
      // 关闭可能开着的面板
      scorePanel.classList.remove('show');
      helpPanel.classList.remove('show');
      running = true;
      // 直接 click 无尽按钮（startLevel/endlessLevel 是闭包私有，click 会触发原绑定，最可靠）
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
      game.inputDirection(d);
      return 'ok';
    },
    breathDown: function () {
      game.beginRun(false);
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
        phase: game.phase || ''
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

  // 暴露内部函数给 DP（旧单文件里 startLevel/endlessLevel 是闭包内变量，需在原脚本尾部导出）
  // 若原脚本未导出，则 start() 走 btn.click() 兜底。
})();
