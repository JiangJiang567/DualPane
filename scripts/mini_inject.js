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
  function recordScore(ms, len) {
    var arr = loadScores();
    arr.push({ t: Math.floor(ms), l: len, d: Date.now() });
    arr.sort(function (a, b) { return b.t - a.t || b.l - a.l; });
    arr = arr.slice(0, MAX_SCORES);
    saveScores(arr);
    return arr;
  }

  /* ============================================================
   * 随机关卡构建
   * 生成器 generatePracticeSnake 已负责随机障碍 / 穴位 / 破坏物位置，
   * 这里再随机化「出生点 / 呼吸节奏」，并把终点挪到不可达处。
   * ============================================================ */
  var COLS = 20, ROWS = 20;

  function rnd(a, b) { return a + Math.floor(Math.random() * (b - a + 1)); }
  function pick(arr) { return arr[Math.floor(Math.random() * arr.length)]; }

  /** 本局呼吸节奏：1–3 组，组内宽度/重复/屏息随机，吸气与呼气速度随机 */
  function buildRandomBreath() {
    var n = rnd(1, 3);
    var groups = [];
    var prevCell = 0;
    for (var i = 0; i < n; i++) {
      var iw = rnd(1, 2);            // 吸气判定区宽度（2 更宽松）
      var ew = rnd(1, 2);            // 呼气判定区宽度
      var lo = 3 + iw;               // exhaleCell 合法下限
      var hi = 14 - ew;              // 合法上限（MAX_SCALE-1-ew）
      var cell = rnd(lo, hi);
      // 多组时让呼气位置逐组递进，节奏有变化但不会互相压死
      if (i > 0) cell = Math.max(cell, Math.min(hi, prevCell + rnd(1, 3)));
      prevCell = cell;
      groups.push({
        exhaleCell: cell,
        cycles: rnd(1, 2),
        inhaleWidth: iw,
        exhaleWidth: ew,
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
   * 构建一局随机关卡。
   * 关键：不带 endless 标记 → loadLevel 里 endlessMgr 为 null，没有任何随机负面状态；
   *       crossTier 传 false（startLevel 内部因无 artLevel 也判 false）。
   */
  function buildRandomLevel() {
    if (typeof window.__dpGenSnake !== 'function') return null;

    var obs = rnd(7, 14);     // 障碍数量（默认关卡 14，这里放宽）
    var cps = rnd(3, 6);      // 穴位数量
    var speed = rnd(3, 5);    // 蛇速（默认 5，放慢一档）

    var lvl = window.__dpGenSnake({ speed: speed, obstacles: obs, cpCount: cps });
    if (!lvl) return null;

    // ① 终点挪到墙内 → 蛇永远到不了，本局只比坚持时长，不会通关
    lvl.end = { x: 0, y: 0 };
    // ② 明确不是无尽关（防御性写法，生成器本身不带该字段）
    lvl.endless = false;
    // ③ full 模式：方向 + 呼吸双线都要生效（生成器默认 snake，会跳过呼吸判定）
    lvl.mode = 'full';
    lvl.name = '随机关 · 气贯长蛇';
    // ④ 本局呼吸节奏
    lvl.breath = buildRandomBreath();

    // ⑤ 随机出生点：自身与右侧两格必须是空地（蛇初始朝右）
    var blocked = {};
    var lists = [lvl.permanent || [], lvl.destructible || [], lvl.connectionPoints || []];
    for (var li = 0; li < lists.length; li++) {
      for (var k = 0; k < lists[li].length; k++) {
        var p = lists[li][k];
        blocked[p.x + ',' + p.y] = 1;
      }
    }
    var cands = [];
    for (var y = 2; y <= ROWS - 3; y++) {
      for (var x = 2; x <= COLS - 4; x++) {
        if (blocked[x + ',' + y]) continue;
        if (blocked[(x + 1) + ',' + y]) continue;
        if (blocked[(x + 2) + ',' + y]) continue;
        cands.push({ x: x, y: y });
      }
    }
    lvl.start = cands.length ? pick(cands) : { x: 2, y: 10 };

    lvl.__meta = { obstacles: obs, acupoints: cps, speed: speed, breathGroups: lvl.breath.groups.length };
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
    '<p><b>目标</b>：每局随机生成一张图和一套呼吸节奏，没有终点。撞墙/撞障/紊乱失控即结束，比谁坚持更久、身体更长。</p>',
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
        if (!pair[1]) { DP.start(); return; }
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

  /* ---------- 死亡结算：轮询 status（bus/startLevel 都是闭包私有变量，拿不到） ---------- */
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
    version: '1.1',
    start: function () {
      // 关闭可能开着的面板与上一局的失败遮罩
      closeMenu();
      scorePanel.classList.remove('show');
      helpPanel.classList.remove('show');
      hideGameOverlay();
      running = true;

      var lvl = null;
      try { lvl = buildRandomLevel(); } catch (e) { console.warn('[DP] 随机关卡构建失败', e); }

      if (lvl && typeof window.__dpStartLevel === 'function') {
        try {
          // skipManual：跳过秘籍手册；内部会 loadLevel(..., crossTier=false) + setMode('playing')
          window.__dpStartLevel(lvl, void 0, { skipManual: true });
          var m = lvl.__meta;
          if (m) showPop('本局：障碍 ' + m.obstacles + ' · 穴位 ' + m.acupoints + ' · 呼吸 ' + m.breathGroups + ' 组');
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
        endless: !!game.endless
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
