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
  /** 每个躯体部位放几个穴位（默认 2，1~3 合理）。 */
  acupointsPerPart?: number;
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
 *  - 地形 = 母版剪影：剪影外全是永久墙（岩壁），剪影内是空地（肉身），整体可走；
 *  - 穴位 = 每个躯体部位各放 2~3 个，彼此拉开距离，起点周围不放；
 *  - 每个穴位**必定被可破坏障碍包住**（8 邻域封一圈，爆气才能破进去）；
 *  - 其余空地再按随机密度撒可破坏障碍，密度每局不同；
 *  - 终点丢进墙里 → 本局无通关，只比坚持。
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

  // ---- 2) 起点：躯干中心附近，自身与右侧两格必须空（蛇初始朝右） ----
  const torso = bodyCells.filter((c) => partAt(c.x, c.y) === 'torso');
  const pool = torso.length > 20 ? torso : bodyCells;
  let start: Vec2 = pool[0];
  let bestScore = -1;
  for (const c of pool) {
    if (!isBody(c.x + 1, c.y) || !isBody(c.x + 2, c.y)) continue;
    if (!isBody(c.x, c.y + 1) || !isBody(c.x, c.y - 1)) continue;
    // 越靠近躯干重心越好
    const cx = cols / 2;
    const cy = rows * 0.42;
    const score = -Math.hypot(c.x - cx, c.y - cy);
    if (score > bestScore) {
      bestScore = score;
      start = c;
    }
  }

  // ---- 3) 穴位：按部位分组，每组放 2~3 个，彼此拉开 ≥5 格 ----
  const perPart = Math.max(1, Math.min(3, opts.acupointsPerPart ?? 2));
  const byPart = new Map<string, Vec2[]>();
  for (const c of bodyCells) {
    const p = partAt(c.x, c.y);
    if (!p) continue;
    const arr = byPart.get(p);
    if (arr) arr.push(c);
    else byPart.set(p, [c]);
  }

  const used = new Set<string>();
  const key = (x: number, y: number): string => x + ',' + y;
  used.add(key(start.x, start.y));

  const cps: { index: number; x: number; y: number }[] = [];
  const parts = Array.from(byPart.keys()).sort();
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
  for (const part of parts) {
    const cells = byPart.get(part) || [];
    if (cells.length < 10) continue;          // 太小的部位（颈、腕）不放
    // 大部位（躯干 / 大腿 / 上臂…）放 2 个，小部位（手、足、肘、膝）放 1 个：
    // 每个部位都有穴位，但不会因为「部位太多 × 每个 2 个」把整张图封成迷宫。
    const quota = cells.length >= 60 ? perPart : 1;
    let placed = 0;
    for (let guard = 0; placed < quota && guard < cells.length * 8; guard++) {
      const c = cells[Math.floor(rng() * cells.length)];
      if (used.has(key(c.x, c.y))) continue;
      if (!interior(c.x, c.y)) continue;
      if (Math.abs(c.x - start.x) <= 3 && Math.abs(c.y - start.y) <= 3) continue;
      let tooClose = false;
      for (const p of cps) {
        if (Math.abs(p.x - c.x) + Math.abs(p.y - c.y) < 5) { tooClose = true; break; }
      }
      if (tooClose) continue;
      used.add(key(c.x, c.y));
      cps.push({ index: cps.length + 1, x: c.x, y: c.y });
      placed++;
    }
  }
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

  // 4b) 其余空地按随机密度撒（每局密度不同）
  const rate = opts.obstacleRate ?? 0.02 + rng() * 0.05;
  for (const c of bodyCells) {
    const k = key(c.x, c.y);
    if (used.has(k) || obst.has(k)) continue;
    if (Math.abs(c.x - start.x) <= 2 && Math.abs(c.y - start.y) <= 2) continue;
    if (rng() < rate) addObst(c.x, c.y);
  }

  return {
    name: '母版·' + pose.name,
    cols,
    rows,
    snakeSpeed: opts.speed ?? 4,
    breath: opts.breath,
    mode: 'full',
    start,
    // 终点丢进墙里：本局无通关判定
    end: { x: 0, y: 0 },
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
    },
  };
}

/** 母版清单（调试/外部选择用）。 */
export const POSES_INFO = POSES.map((p) => ({ id: p.id, name: p.name }));

export const POSE_SIZE = { cols: POSES[0].cols, rows: POSES[0].rows };
