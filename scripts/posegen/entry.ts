/**
 * 文件：scripts/posegen/entry.ts
 * 职责：把《气贯长蛇》的「人体姿态母版」打包成一个独立小模块，供 Android 小游戏调用。
 *
 * 为什么单独打包：
 *   旧单文件 dist-web/game.html（10-30 版）里只带了 48×96 的站姿原型，
 *   没有 poses.ts 的 13 套母版，也没有 poseAcupoints 的部位锚定。
 *   这里直接引用游戏源码里的母版与光栅化代码，打包成 IIFE（window.DPPose），
 *   随 game.html 一起注入，不改动游戏本体任何逻辑。
 *
 * 打包命令（见 scripts/build_posegen.sh）：
 *   esbuild entry.ts --bundle --format=iife --global-name=DPPose --minify
 *          --outfile=app/src/main/assets/minigame/dp_pose.js
 */

import { POSES, getPose } from 'D:/workbuddy/长蛇贯气/minigame/src/levels/pose/poses';
import { rasterize } from 'D:/workbuddy/长蛇贯气/minigame/src/levels/pose/raster';
import { idx } from 'D:/workbuddy/长蛇贯气/minigame/src/levels/pose/types';

export interface BuildOpts {
  /** 指定母版 id；缺省随机挑一套。 */
  poseId?: string;
  /** 确定性随机种子（同种子同图，便于复现问题）。 */
  seed: number;
  /** 穴位个数：3~20，缺省在本区间随机。 */
  acupointCount?: number;
  /** 随机障碍密度（占体内空地的比例）；缺省在 0.02~0.07 之间随机。 */
  obstacleRate?: number;
  /** 蛇速。 */
  speed?: number;
  /** 呼吸配置，由调用方（注入层）传入随呼吸节奏。 */
  breath?: any;
}

export interface Vec2 {
  x: number;
  y: number;
}

export interface BuildResult {
  name: string;
  cols: number;
  rows: number;
  snakeSpeed: number;
  breath: any;
  mode: string;
  start: Vec2;
  end: Vec2;
  permanent: Vec2[];
  destructible: Vec2[];
  connectionPoints: { index: number; x: number; y: number }[];
  decor: Vec2[];
  food: any;
  poseId: string;
  fullBody: boolean;
  stats: {
    poseName: string;
    parts: number;
    acupoints: number;
    obstacles: number;
    rate: number;
    /** 起点到终点的体内步数（等价于「蛇身压住起点」所需的最小蛇长）。 */
    endDist: number;
  };
}

/** 小型确定性随机数（mulberry32）：同种子可复现。 */
function mulberry32(seed: number): () => number {
  let a = seed >>> 0;
  return function () {
    a |= 0;
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** 与模板关一致的食物配置。 */
const FOOD = {
  largeChance: 0.15,
  largeGain: 5,
  smallGain: 1,
  timerMs: 8000,
  itemChance: 0.12,
  itemDurationMs: 15000,
};

/**
 * 生成一张「母版全身大地图」关卡。
 *
 * 规则（按用户 2026-11-29 定的口径）：
 *  - 地形 = 母版剪影：剪影外全是永久墙（岩壁），剪影内是空地（肉身）；
 *  - 起点 = 躯干重心附近随机一格（朝右两格必须空，蛇初始朝右）；
 *  - 终点 = 距起点「中段」的随机一格（不取最远端，方向也不固定），
 *    只把通关长度限制在可控区间，避免一局要走六七十步才够长；
 *  - 穴位 = 3~20 个随机，按「起点→终点」的体内距离分档取点，序号即距离升序，
 *    所以路线天然是从起点往终点推进，不会来回绕；允许分布在多个躯体部位；
 *  - 每个穴位**必定被可破坏障碍包住**（8 邻域封一圈，爆气才能破进去）；
 *  - 其余空地再按随机密度撒可破坏障碍，密度每局不同。
 *
 * 通关判定不在生成器里，由游戏本体负责：
 * 诸穴按序踩满 + 蛇身仍压着起点 + 蛇头进入终点格。
 */
export function build(opts: BuildOpts): BuildResult {
  const rng = mulberry32(opts.seed || 1);
  const rndInt = (min: number, max: number): number => min + Math.floor(rng() * (max - min + 1));
  const pick = <T,>(arr: T[]): T => arr[Math.floor(rng() * arr.length)];

  const pose = (opts.poseId && getPose(opts.poseId)) || pick(POSES);
  const r = rasterize(pose);
  const cols = pose.cols;
  const rows = pose.rows;
  const total = cols * rows;

  const isBody = (x: number, y: number): boolean => {
    if (x < 0 || y < 0 || x >= cols || y >= rows) return false;
    return r.inBody[idx(x, y, cols)] === 1;
  };
  const partAt = (x: number, y: number): string | null => {
    if (x < 0 || y < 0 || x >= cols || y >= rows) return null;
    return (r.partOf[idx(x, y, cols)] as string) || null;
  };

  // ---- 1) 地形：剪影外永久墙 + 剪影内 decor（肉身） ----
  const permanent: Vec2[] = [];
  const decor: Vec2[] = [];
  const bodyCells: Vec2[] = [];
  for (let y = 0; y < rows; y++) {
    for (let x = 0; x < cols; x++) {
      if (isBody(x, y)) {
        decor.push({ x, y });
        bodyCells.push({ x, y });
      } else {
        permanent.push({ x, y });
      }
    }
  }
  if (!bodyCells.length) throw new Error('[DPPose] 母版没有可走格: ' + pose.id);

  // ---- 2) 起点：躯干重心附近随机一格（自身朝右两格 + 上下必须空，蛇初始朝右） ----
  //
  // 以前是「取离重心最近的一格」，13 套母版里同一套永远同一出生点。
  // 现在先挑出合法格，再在「离重心不算远」的候选里随机 —— 每局落点略有出入，
  // 但仍在躯干中段，不会跑到手指/脚趾这种窄处开局。
  const torso = bodyCells.filter((c) => partAt(c.x, c.y) === 'torso');
  const pool = torso.length > 20 ? torso : bodyCells;
  const cx = cols / 2;
  const cy = rows * 0.42;
  const startOk: { c: Vec2; s: number }[] = [];
  for (const c of pool) {
    if (!isBody(c.x + 1, c.y) || !isBody(c.x + 2, c.y)) continue;
    if (!isBody(c.x, c.y + 1) || !isBody(c.x, c.y - 1)) continue;
    startOk.push({ c, s: -Math.hypot(c.x - cx, c.y - cy) });
  }
  if (!startOk.length) throw new Error('[DPPose] 躯干没有可用的出生格: ' + pose.id);
  const bestS = startOk.reduce((m, e) => Math.max(m, e.s), -Infinity);
  const startPool = startOk.filter((e) => e.s >= bestS - 8).map((e) => e.c);
  const start: Vec2 = startPool[Math.floor(rng() * startPool.length)];

  // ---- 2b) 体内距离场：从起点 BFS（只看永久岩壁，可破坏障碍不算墙） ----
  const dist = new Int32Array(total).fill(-1);
  {
    const qx: number[] = [start.x];
    const qy: number[] = [start.y];
    dist[idx(start.x, start.y, cols)] = 0;
    let qi = 0;
    const DX = [1, -1, 0, 0];
    const DY = [0, 0, 1, -1];
    while (qi < qx.length) {
      const cx = qx[qi];
      const cy = qy[qi];
      qi++;
      const d0 = dist[idx(cx, cy, cols)];
      for (let k = 0; k < 4; k++) {
        const nx = cx + DX[k];
        const ny = cy + DY[k];
        if (!isBody(nx, ny)) continue;
        const ni = idx(nx, ny, cols);
        if (dist[ni] >= 0) continue;
        dist[ni] = d0 + 1;
        qx.push(nx);
        qy.push(ny);
      }
    }
  }
  const distAt = (x: number, y: number): number => dist[idx(x, y, cols)];

  const key = (x: number, y: number): string => x + ',' + y;
  const used = new Set<string>();
  used.add(key(start.x, start.y));

  /** 该格落在体内、且 8 邻域至少 5 格也在体内 —— 否则贴着轮廓，封障圈会缺一大半 */
  const interior = (x: number, y: number): boolean => {
    let n = 0;
    for (let dy = -1; dy <= 1; dy++) {
      for (let dx = -1; dx <= 1; dx++) {
        if (dx === 0 && dy === 0) continue;
        if (isBody(x + dx, y + dy)) n++;
      }
    }
    return n >= 5;
  };

  // ---- 2c) 终点：距起点「中段」的随机一格 ----
  //
  // 【为什么不再取最远端】通关要「蛇身仍压着起点」，蛇长必须 ≥ 起点到终点的行程，
  // 取最远端等于每局都逼玩家养到 70~100 节，又长又闷。这里改成在可控区间里随机：
  // 方向不再固定（可能在头、手、腿、脚），长度也不会离谱。
  let maxDist = 0;
  for (const c of bodyCells) maxDist = Math.max(maxDist, distAt(c.x, c.y));
  if (maxDist < 24) throw new Error('[DPPose] 母版太小/不连通，无法放置终点: ' + pose.id);

  /** 通关长度区间（体内步数，约等于「压着起点」所需的最短蛇长）。 */
  const END_MIN = 30;
  const END_MAX = 58;
  const endHi = Math.min(maxDist, END_MAX);
  const endLo = Math.min(Math.max(END_MIN, Math.round(maxDist * 0.35)), endHi);
  const endTarget = endLo + Math.floor(rng() * (endHi - endLo + 1));

  /** 距离落在 target±band 的体内内部格，随机取一个 —— 同长度下方向每局不同。 */
  const pickEndAt = (target: number, band: number): Vec2 | null => {
    const ok: Vec2[] = [];
    for (const c of bodyCells) {
      if (c.x === start.x && c.y === start.y) continue;
      const d0 = distAt(c.x, c.y);
      if (d0 < target - band || d0 > target + band) continue;
      if (!interior(c.x, c.y)) continue;
      if (Math.abs(c.x - start.x) + Math.abs(c.y - start.y) < 10) continue;
      ok.push(c);
    }
    return ok.length ? ok[Math.floor(rng() * ok.length)] : null;
  };
  let endPick: Vec2 | null = null;
  for (let band = 5; !endPick && band <= maxDist; band *= 2) endPick = pickEndAt(endTarget, band);
  if (!endPick) throw new Error('[DPPose] 找不到合适的终点格: ' + pose.id);
  const end: Vec2 = endPick;
  const endDist = distAt(end.x, end.y);
  used.add(key(end.x, end.y));

  // ---- 3) 穴位：3~20 个，按「起点→终点」距离分档，序号即距离升序 ----
  //
  // 终点不再是最远端，气路短了之后 20 个穴在窄距离带里挤不下（彼此要隔开 MIN_GAP），
  // 所以个数先按「这条路上塞得下几个」收一收，再取随机值 —— 宁可少而散，不要挤成一堆。
  const MIN_GAP = 3; // 穴位之间至少隔 3 步，避免两个穴挤在一处
  const minD = 5;
  const maxD = Math.max(minD + 1, endDist - 4);
  const fitMax = Math.max(3, Math.floor((maxD - minD) / MIN_GAP) + 1);
  const want = Math.min(20, fitMax, Math.max(3, opts.acupointCount ?? rndInt(3, 20)));
  const cands = bodyCells.filter((c) => {
    const d0 = distAt(c.x, c.y);
    if (d0 < minD || d0 > maxD) return false;
    if (used.has(key(c.x, c.y))) return false;
    return interior(c.x, c.y);
  });

  const cps: { index: number; x: number; y: number }[] = [];
  const acceptable = (c: Vec2): boolean => {
    if (used.has(key(c.x, c.y))) return false;
    for (const p of cps) {
      if (Math.abs(p.x - c.x) + Math.abs(p.y - c.y) < MIN_GAP) return false;
    }
    return true;
  };
  const pickNear = (target: number, win: number): Vec2 | null => {
    const ok: Vec2[] = [];
    for (const c of cands) {
      if (Math.abs(distAt(c.x, c.y) - target) > win) continue;
      if (!acceptable(c)) continue;
      ok.push(c);
    }
    return ok.length ? ok[Math.floor(rng() * ok.length)] : null;
  };

  for (let k = 0; k < want; k++) {
    const t = want === 1 ? 0.5 : k / (want - 1);
    const target = minD + (maxD - minD) * t;
    const band = Math.max(3, (maxD - minD) / (want * 1.5));
    let c = pickNear(target, band);
    for (let w = 6; !c && w <= maxD - minD; w *= 2) c = pickNear(target, w);
    if (!c) continue;
    used.add(key(c.x, c.y));
    cps.push({ index: 0, x: c.x, y: c.y });
  }
  // 兜底：分档失败时补到 3 个
  for (let guard = 0; cps.length < 3 && guard < 600 && cands.length; guard++) {
    const c = cands[Math.floor(rng() * cands.length)];
    if (!acceptable(c)) continue;
    used.add(key(c.x, c.y));
    cps.push({ index: 0, x: c.x, y: c.y });
  }
  cps.sort((a, b) => distAt(a.x, a.y) - distAt(b.x, b.y));
  cps.forEach((p, i) => (p.index = i + 1));

  // ---- 4) 可破坏障碍：穴位必包围 + 全场随机密度 ----
  const destructible: Vec2[] = [];
  const obst = new Set<string>();
  const addObst = (x: number, y: number): void => {
    if (!isBody(x, y)) return;
    const k = key(x, y);
    if (obst.has(k) || used.has(k)) return;
    obst.add(k);
    destructible.push({ x, y });
  };

  // 4a) 每个穴位 8 邻域封一圈：想进去只能爆气破障
  for (const cp of cps) {
    for (let dy = -1; dy <= 1; dy++) {
      for (let dx = -1; dx <= 1; dx++) {
        if (dx === 0 && dy === 0) continue;
        addObst(cp.x + dx, cp.y + dy);
      }
    }
  }

  // 4b) 其余空地按随机密度撒（每局密度不同）；起点与终点周围留出可走空间
  const rate = opts.obstacleRate ?? 0.02 + rng() * 0.05;
  for (const c of bodyCells) {
    const k = key(c.x, c.y);
    if (used.has(k) || obst.has(k)) continue;
    if (Math.abs(c.x - start.x) <= 2 && Math.abs(c.y - start.y) <= 2) continue;
    if (Math.abs(c.x - end.x) <= 2 && Math.abs(c.y - end.y) <= 2) continue;
    if (rng() < rate) addObst(c.x, c.y);
  }

  const parts = Array.from(new Set(bodyCells.map((c) => partAt(c.x, c.y) || ''))).filter(Boolean);

  return {
    name: '母版·' + pose.name,
    cols,
    rows,
    snakeSpeed: opts.speed ?? 4,
    breath: opts.breath,
    mode: 'full',
    start,
    end,
    permanent,
    destructible,
    connectionPoints: cps,
    decor,
    food: FOOD,
    poseId: pose.id,
    fullBody: true,
    stats: {
      poseName: pose.name,
      parts: parts.length,
      acupoints: cps.length,
      obstacles: destructible.length,
      rate: Math.round(rate * 1000) / 1000,
      endDist,
    },
  };
}

/** 母版清单（调试/外部选择用）。 */
export const POSES_INFO = POSES.map((p) => ({ id: p.id, name: p.name }));

export const POSE_SIZE = { cols: POSES[0].cols, rows: POSES[0].rows };
