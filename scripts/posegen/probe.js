var PROBE = (() => {
  var __defProp = Object.defineProperty;
  var __getOwnPropDesc = Object.getOwnPropertyDescriptor;
  var __getOwnPropNames = Object.getOwnPropertyNames;
  var __hasOwnProp = Object.prototype.hasOwnProperty;
  var __export = (target, all) => {
    for (var name in all)
      __defProp(target, name, { get: all[name], enumerable: true });
  };
  var __copyProps = (to, from, except, desc) => {
    if (from && typeof from === "object" || typeof from === "function") {
      for (let key of __getOwnPropNames(from))
        if (!__hasOwnProp.call(to, key) && key !== except)
          __defProp(to, key, { get: () => from[key], enumerable: !(desc = __getOwnPropDesc(from, key)) || desc.enumerable });
    }
    return to;
  };
  var __toCommonJS = (mod) => __copyProps(__defProp({}, "__esModule", { value: true }), mod);

  // E:/DualPane/scripts/posegen/probe.ts
  var probe_exports = {};
  __export(probe_exports, {
    probe: () => probe
  });

  // minigame/src/levels/pose/rig.ts
  var DEG = Math.PI / 180;
  function rotate(dx, dy, deg) {
    const a = deg * DEG;
    const c = Math.cos(a);
    const s = Math.sin(a);
    return { x: dx * c - dy * s, y: dx * s + dy * c };
  }
  function buildChain(c, overrides = {}) {
    const out = [];
    let x = c.root.x;
    let y = c.root.y;
    let acc = 0;
    for (let i = 0; i < c.bones.length; i++) {
      acc += c.bend[i] + (overrides[i] ?? 0);
      const b = c.bones[i];
      const step = rotate(b.dx, b.dy, acc);
      const gapOff = b.gapX || b.gapY ? rotate(b.gapX ?? 0, b.gapY ?? 0, acc) : { x: 0, y: 0 };
      const sx = x + gapOff.x;
      const sy = y + gapOff.y;
      const ex = sx + step.x;
      const ey = sy + step.y;
      out.push({ x1: sx, y1: sy, x2: ex, y2: ey, r: b.r, part: b.part, solid: b.solid });
      for (const grp of c.extras ?? []) {
        if (grp.after !== i) continue;
        for (const eb of grp.bones) {
          const off = rotate(eb.gapX ?? 0, eb.gapY ?? 0, acc);
          const st = rotate(eb.dx, eb.dy, acc);
          const ax = ex + off.x;
          const ay = ey + off.y;
          out.push({ x1: ax, y1: ay, x2: ax + st.x, y2: ay + st.y, r: eb.r, part: eb.part, solid: eb.solid });
        }
      }
      x = ex;
      y = ey;
    }
    return out;
  }
  var ARM_CHAIN = {
    root: { x: 15, y: 25.5 },
    bones: [
      // 三角肌：垫圆肩头，让上臂不像根棍子直接插进躯干
      { dx: -1.4, dy: 4, r: 3.1, part: "shoulderL" },
      // 上臂：略外张。起点缩进三角肌 1.2 格，腋下才会裂开一条缝
      { dx: -1, dy: 15.5, r: 3, part: "armUL", gapX: -1.2 },
      // 肘：比上臂粗，做出「关节鼓包」
      { dx: -0.4, dy: 3, r: 3.2, part: "elbowL", gapX: 0.4 },
      // 前臂：往下外撇，好跟骨盆拉开空档
      { dx: -1.2, dy: 6, r: 2.6, part: "armLL" },
      // 腕：细一档，才有"收腰→鼓出"的对比
      { dx: -1.7, dy: 3, r: 2, part: "handL" },
      // 掌：球状鼓起。起点比腕末端再往下 3 格，掌心才不会被腕吃掉
      { dx: 0, dy: 2, r: 3.2, part: "handL", gapY: 3 }
    ],
    bend: [0, 0, 0, 0, 0, 0],
    extras: [
      {
        after: 5,
        bones: [
          // 指根横梁：把掌底压平，给四根手指一个平整的起点
          { dx: 2, dy: 0, r: 2.3, part: "handL", gapX: -1, gapY: 2 },
          // 四根手指：1 格宽、1 格缝、实心（看得出是手但走不进去）
          { dx: 0, dy: 5, r: 0.4, part: "handL", solid: true, gapX: -3, gapY: 4 },
          { dx: 0, dy: 5, r: 0.4, part: "handL", solid: true, gapX: -1, gapY: 4 },
          { dx: 0, dy: 5, r: 0.4, part: "handL", solid: true, gapX: 1, gapY: 4 },
          { dx: 0, dy: 5, r: 0.4, part: "handL", solid: true, gapX: 3, gapY: 4 },
          // 拇指：掌根外侧斜出的一根短棒 —— "这是个手掌"的关键证据
          { dx: -1.6, dy: 2.2, r: 1.1, part: "handL", solid: true, gapX: -3.3, gapY: -3 }
        ]
      }
    ]
  };
  var LEG_CHAIN = {
    root: { x: 19.2, y: 49 },
    bones: [
      // 髋：略粗于大腿，形成胯部外扩
      { dx: -0.2, dy: 5, r: 3.7, part: "hipL" },
      { dx: -0.6, dy: 17, r: 3.6, part: "legUL" },
      // 膝：比大腿更粗，成明显鼓包，否则整条腿是根直棍
      { dx: -0.2, dy: 4, r: 3.9, part: "kneeL" },
      { dx: -0.4, dy: 13, r: 2.9, part: "legLL" },
      // 踝
      { dx: -0.1, dy: 2, r: 2.4, part: "footL" },
      // 足：向前（-x）伸出的一横
      { dx: -3.5, dy: 0.9, r: 2.1, part: "footL", gapX: -0.2, gapY: 0.5 }
    ],
    bend: [0, 0, 0, 0, 0, 0],
    extras: [
      {
        after: 5,
        bones: [
          // 足尖：实心，纯装饰
          { dx: -1.2, dy: 0, r: 1.1, part: "footL", solid: true, gapX: -0.6, gapY: 0 }
        ]
      }
    ]
  };
  var TORSO_SEGMENTS = [
    { x1: 24, y1: 8, x2: 24, y2: 14, r: 5.4, part: "head" },
    { x1: 24, y1: 19, x2: 24, y2: 21, r: 2.9, part: "neck" },
    { x1: 18, y1: 26, x2: 30, y2: 26, r: 4.2, part: "torso" },
    { x1: 24, y1: 33, x2: 24, y2: 33, r: 8, part: "torso" },
    { x1: 24, y1: 43, x2: 24, y2: 43, r: 6.2, part: "torso" },
    { x1: 24, y1: 49, x2: 24, y2: 49, r: 7, part: "torso" }
  ];

  // minigame/src/levels/pose/poses.ts
  function mirror(segs, cols) {
    const swap = {
      shoulderL: "shoulderR",
      armUL: "armUR",
      elbowL: "elbowR",
      armLL: "armLR",
      handL: "handR",
      hipL: "hipR",
      legUL: "legUR",
      kneeL: "kneeR",
      legLL: "legLR",
      footL: "footR"
    };
    return segs.map((s) => ({
      ...s,
      x1: cols - s.x1,
      x2: cols - s.x2,
      part: swap[s.part] ?? s.part
    }));
  }
  var REF_COLS = 48;
  var REF_ROWS = 96;
  var SIDE_SQUASH = 0.56;
  var SIDE_DEPTH_SHIFT = 2.4;
  var POSE_MARGIN = 5;
  function place(segs) {
    const sx = (POSE_COLS - REF_COLS) / 2;
    const sy = (POSE_ROWS - REF_ROWS) / 2;
    return segs.map((s) => ({ ...s, x1: s.x1 + sx, y1: s.y1 + sy, x2: s.x2 + sx, y2: s.y2 + sy }));
  }
  function toSide(segs) {
    const cx = REF_COLS / 2;
    return segs.map((s) => {
      const near = /R$/.test(s.part) ? 1 : /L$/.test(s.part) ? -1 : 0;
      const shift = near * SIDE_DEPTH_SHIFT;
      return {
        ...s,
        x1: cx + (s.x1 - cx) * SIDE_SQUASH + shift,
        x2: cx + (s.x2 - cx) * SIDE_SQUASH + shift,
        depth: near
      };
    });
  }
  function rawSegments(p) {
    const torso = (p.torsoShift ? TORSO_SEGMENTS.map((s) => ({
      ...s,
      x1: s.x1 + p.torsoShift.x,
      y1: s.y1 + p.torsoShift.y,
      x2: s.x2 + p.torsoShift.x,
      y2: s.y2 + p.torsoShift.y
    })) : TORSO_SEGMENTS).map((s) => ({ ...s, depth: 0 }));
    let segs = [
      ...torso,
      ...buildChain(ARM_CHAIN, p.armL ?? {}),
      ...mirror(buildChain(ARM_CHAIN, p.armR ?? {}), REF_COLS),
      ...buildChain(LEG_CHAIN, p.legL ?? {}),
      ...mirror(buildChain(LEG_CHAIN, p.legR ?? {}), REF_COLS)
    ];
    if (p.view === "side") segs = toSide(segs);
    return segs;
  }
  function buildPose(p) {
    return {
      id: p.id,
      name: p.name,
      cols: POSE_COLS,
      rows: POSE_ROWS,
      segments: place(rawSegments(p))
    };
  }
  var POSE_PRESETS = [
    { id: "standing", name: "\u7AD9\u59FF\xB7\u5782\u624B", view: "front" },
    // —— 经典武术 / 太极动作母版（12 式）——
    // 全部 front 视角，沿用 rig 的零位体型（肩/髋在躯干上），只拧关节角。
    // 关节下标：肩=1、肘=3、髋=1、膝=3（见 JOINT）；正值=顺屏顺时针=肢体抬离躯干。
    {
      id: "yema",
      name: "\u91CE\u9A6C\u5206\u9B03",
      view: "front",
      legL: { 1: 52, 3: -28 },
      legR: { 1: 22, 3: 16 },
      armL: { 1: 78, 3: 52 },
      armR: { 1: -12, 3: 60 }
    },
    {
      id: "baihe",
      name: "\u767D\u9E64\u4EAE\u7FC5",
      view: "front",
      legL: { 1: 82, 3: 86 },
      legR: {},
      armL: { 1: 120, 3: -28 },
      armR: { 1: 58, 3: 64 }
    },
    {
      id: "yipman",
      name: "\u53F6\u95EE\u8E72",
      view: "front",
      legL: { 1: 34, 3: -34 },
      legR: { 1: 34, 3: -34 },
      armL: { 1: 46, 3: 100 },
      armR: { 1: 46, 3: 100 }
    },
    {
      id: "gongbu",
      name: "\u5F13\u6B65\u51B2\u62F3",
      view: "front",
      legL: { 1: 56, 3: -30 },
      legR: { 1: 20, 3: 22 },
      armL: { 1: 92, 3: 4 },
      armR: { 1: -52, 3: 100 }
    },
    {
      id: "mabu",
      name: "\u9A6C\u6B65",
      view: "front",
      legL: { 1: 46, 3: -46 },
      legR: { 1: 46, 3: -46 },
      armL: { 1: 86, 3: 8 },
      armR: { 1: 86, 3: 8 }
    },
    {
      id: "yunshou",
      name: "\u4E91\u624B",
      view: "front",
      legL: { 1: 30, 3: -20 },
      legR: { 1: 30, 3: -20 },
      armL: { 1: 122, 3: 40 },
      armR: { 1: 18, 3: 82 }
    },
    {
      id: "danbian",
      name: "\u5355\u97AD",
      view: "front",
      legL: { 1: 46, 3: -46 },
      legR: { 1: 46, 3: -46 },
      armL: { 1: 90, 3: 0 },
      armR: { 1: 40, 3: 112 }
    },
    {
      id: "pubu",
      name: "\u4EC6\u6B65",
      view: "front",
      legL: { 1: 84, 3: -12 },
      legR: { 1: 30, 3: -26 },
      armL: { 1: -22, 3: 130 },
      armR: { 1: 60, 3: 58 }
    },
    {
      id: "xubu",
      name: "\u865A\u6B65",
      view: "front",
      legL: { 1: 70, 3: -12 },
      legR: { 1: 18, 3: 28 },
      armL: { 1: 44, 3: 100 },
      armR: { 1: 44, 3: 100 }
    },
    {
      id: "lantail",
      name: "\u63FD\u96C0\u5C3E",
      view: "front",
      torsoShift: { x: 0, y: 4 },
      legL: { 1: 34, 3: -30 },
      legR: { 1: 34, 3: -30 },
      armL: { 1: 44, 3: 92 },
      armR: { 1: 44, 3: 92 }
    },
    {
      id: "daojuan",
      name: "\u5012\u5377\u80B1",
      view: "front",
      legL: { 1: 40, 3: -24 },
      legR: { 1: 24, 3: 16 },
      armL: { 1: -28, 3: 102 },
      armR: { 1: 28, 3: 60 }
    },
    {
      id: "louxi",
      name: "\u6402\u819D\u62D7\u6B65",
      view: "front",
      legL: { 1: 56, 3: -30 },
      legR: { 1: 20, 3: 22 },
      armL: { 1: -22, 3: 122 },
      armR: { 1: 30, 3: 70 }
    }
  ];
  function measureCanvas() {
    let hx = 0;
    let hy = 0;
    for (const p of POSE_PRESETS) {
      let x0 = Infinity;
      let y0 = Infinity;
      let x1 = -Infinity;
      let y1 = -Infinity;
      for (const s of rawSegments(p)) {
        x0 = Math.min(x0, Math.min(s.x1, s.x2) - s.r);
        x1 = Math.max(x1, Math.max(s.x1, s.x2) + s.r);
        y0 = Math.min(y0, Math.min(s.y1, s.y2) - s.r);
        y1 = Math.max(y1, Math.max(s.y1, s.y2) + s.r);
      }
      hx = Math.max(hx, REF_COLS / 2 - x0, x1 - REF_COLS / 2);
      hy = Math.max(hy, REF_ROWS / 2 - y0, y1 - REF_ROWS / 2);
    }
    return {
      cols: 2 * Math.ceil(hx + POSE_MARGIN),
      rows: 2 * Math.ceil(hy + POSE_MARGIN)
    };
  }
  var CANVAS = measureCanvas();
  var POSE_COLS = CANVAS.cols;
  var POSE_ROWS = CANVAS.rows;
  var POSES = POSE_PRESETS.map(buildPose);

  // E:/DualPane/scripts/posegen/probe.ts
  function probe() {
    return { n: POSES.length, cols: POSE_COLS, rows: POSE_ROWS, ids: POSES.map((p) => p.id) };
  }
  return __toCommonJS(probe_exports);
})();
