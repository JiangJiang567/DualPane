/**
 * 文件：scripts/posegen/entry.ts
 * 职责：把《气贯长蛇》的「人体姿态母版」打包成一个独立小模块，供 Android 小游戏调用。
 *
 * 【v2 · 2026-12-05 路线型生成器（小游戏定稿口径）】
 *   小游戏锁死「白鹤亮翅」一套母版 + 52 个固定穴位，按难度拼部位路线：
 *     简单 = 随机 1 个部位，5 穴
 *     普通 = 躯干 + 1 个部位，9 穴（躯干 4 + 部位 5）
 *     困难 = 躯干 + 2 个部位，11~13 穴
 *   编号从 0 开始：0 号 = 起点格，最大号 = 终点格，起终点各占一个穴位。
 *   杂质按难度给密度（简单 4% / 普通 8% / 困难 13%），并且路线走廊两侧留空，
 *   保证「按序踩穴」不会因为杂质把路堵死。
 *
 *   与 v1 的差别：不再随机挑母版、不再沿「起点→终点距离」撒点，
 *   而是按部位取穴 → 部位内最近邻排序 → 逐段 BFS 连成走廊 → 撒杂质。
 *
 * 打包命令（见 scripts/build_posegen.sh）：
 *   esbuild entry.ts --bundle --format=iife --global-name=DPPose --minify
 *          --outfile=app/src/main/assets/minigame/dp_pose.js
 */

import { POSES, getPose } from 'D:/workbuddy/长蛇贯气/minigame/src/levels/pose/poses';
import { rasterize } from 'D:/workbuddy/长蛇贯气/minigame/src/levels/pose/raster';
import { idx } from 'D:/workbuddy/长蛇贯气/minigame/src/levels/pose/types';

/** 小游戏唯一母版。 */
export const POSE_ID = 'baihe';

export type Tier = 'easy' | 'normal' | 'hard';

export interface BuildOpts {
  /** 确定性随机种子（同种子同图，便于复现问题）。 */
  seed: number;
  /** 难度档；缺省 normal。 */
  tier?: Tier;
  /** 兼容旧调用：指定母版（本版本固定白鹤亮翅，传了也只认 baihe）。 */
  poseId?: string;
  /** 兼容旧调用：穴位数（会被难度档覆盖）。 */
  acupointCount?: number;
  /** 覆盖杂质密度（占体内格比例）。 */
  obstacleRate?: number;
  /** 覆盖蛇速。 */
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
  connectionPoints: { index: number; x: number; y: number; acupoint?: string }[];
  decor: Vec2[];
  food: any;
  poseId: string;
  fullBody: boolean;
  stats: {
    poseName: string;
    tier: Tier;
    tierLabel: string;
    parts: string[];
    acupoints: number;
    obstacles: number;
    rate: number;
    /** 起点到终点的体内步数（等价于「蛇身压住起点」所需的最小蛇长）。 */
    endDist: number;
    /** 路线全程步数（各段最短路径之和），用于判断关卡是否过短/过绕。 */
    routeLen: number;
  };
}

/* ============================================================
 * 一、52 穴语料（白鹤亮翅 116×120 母版上的固定格坐标）
 *
 * 部位只分 6 组：头颈 / 躯干 / 左臂 / 右臂 / 左腿 / 右腿。
 * 坐标来自 docs/穴位布局-白鹤亮翅-52穴-v3.json，全部落在体内内部格
 * （上下左右四邻都在体内），全身最小曼哈顿间距 4。
 * ============================================================ */

type PartId = 'headNeck' | 'torso' | 'armL' | 'armR' | 'legL' | 'legR';

interface Acu {
  name: string;
  part: PartId;
  x: number;
  y: number;
}

export const ACU52: Acu[] = [
  // 头颈 9：头面 6 + 颈肩背 3
  { name: '百会', part: 'headNeck', x: 58, y: 18 },
  { name: '印堂', part: 'headNeck', x: 58, y: 22 },
  { name: '人中', part: 'headNeck', x: 58, y: 26 },
  { name: '承浆', part: 'headNeck', x: 58, y: 30 },
  { name: '风池', part: 'headNeck', x: 61, y: 27 },
  { name: '颊车', part: 'headNeck', x: 55, y: 29 },
  { name: '天突', part: 'headNeck', x: 57, y: 33 },
  { name: '大椎', part: 'headNeck', x: 58, y: 36 },
  { name: '肩井', part: 'headNeck', x: 65, y: 36 },
  // 躯干 9：胸 4 + 腹 5
  { name: '中府', part: 'torso', x: 51, y: 40 },
  { name: '期门', part: 'torso', x: 51, y: 47 },
  { name: '中脘', part: 'torso', x: 58, y: 50 },
  { name: '神阙', part: 'torso', x: 58, y: 58 },
  { name: '关元', part: 'torso', x: 58, y: 62 },
  { name: '天枢', part: 'torso', x: 54, y: 58 },
  { name: '天枢', part: 'torso', x: 62, y: 58 },
  { name: '中府', part: 'torso', x: 65, y: 40 },
  { name: '期门', part: 'torso', x: 64, y: 47 },
  // 左臂 9（腋→手）
  { name: '极泉', part: 'armL', x: 47, y: 43 },
  { name: '肩髃', part: 'armL', x: 45, y: 40 },
  { name: '臂臑', part: 'armL', x: 38, y: 35 },
  { name: '少海', part: 'armL', x: 31, y: 31 },
  { name: '曲池', part: 'armL', x: 30, y: 28 },
  { name: '手三里', part: 'armL', x: 27, y: 29 },
  { name: '内关', part: 'armL', x: 19, y: 28 },
  { name: '外关', part: 'armL', x: 20, y: 25 },
  { name: '神门', part: 'armL', x: 15, y: 25 },
  // 右臂 9（腋→手）
  { name: '极泉', part: 'armR', x: 68, y: 42 },
  { name: '肩髃', part: 'armR', x: 74, y: 45 },
  { name: '臂臑', part: 'armR', x: 79, y: 45 },
  { name: '少海', part: 'armR', x: 88, y: 44 },
  { name: '曲池', part: 'armR', x: 89, y: 47 },
  { name: '手三里', part: 'armR', x: 93, y: 39 },
  { name: '内关', part: 'armR', x: 94, y: 42 },
  { name: '外关', part: 'armR', x: 98, y: 40 },
  { name: '神门', part: 'armR', x: 96, y: 36 },
  // 左腿 7（髋→足）
  { name: '环跳', part: 'legL', x: 53, y: 55 },
  { name: '血海', part: 'legL', x: 50, y: 62 },
  { name: '阴陵泉', part: 'legL', x: 43, y: 65 },
  { name: '阳陵泉', part: 'legL', x: 40, y: 66 },
  { name: '足三里', part: 'legL', x: 37, y: 65 },
  { name: '三阴交', part: 'legL', x: 29, y: 64 },
  { name: '昆仑', part: 'legL', x: 29, y: 60 },
  // 右腿 9（髋→足）
  { name: '环跳', part: 'legR', x: 61, y: 67 },
  { name: '血海', part: 'legR', x: 65, y: 75 },
  { name: '委中', part: 'legR', x: 62, y: 84 },
  { name: '阴陵泉', part: 'legR', x: 66, y: 86 },
  { name: '阳陵泉', part: 'legR', x: 61, y: 87 },
  { name: '足三里', part: 'legR', x: 62, y: 90 },
  { name: '承山', part: 'legR', x: 63, y: 95 },
  { name: '三阴交', part: 'legR', x: 65, y: 100 },
  { name: '昆仑', part: 'legR', x: 63, y: 102 },
];

const PART_LABEL: Record<PartId, string> = {
  headNeck: '头颈',
  torso: '躯干',
  armL: '左臂',
  armR: '右臂',
  legL: '左腿',
  legR: '右腿',
};

/** 难度档配置：部位数 / 穴位数 / 杂质密度 / 基础蛇速。 */
export const TIER_CFG: Record<Tier, {
  label: string;
  limbParts: number;
  cp: number;
  rate: number;
  speed: number;
}> = {
  easy: { label: '简单', limbParts: 1, cp: 5, rate: 0.04, speed: 4 },
  normal: { label: '普通', limbParts: 1, cp: 9, rate: 0.08, speed: 5 },
  hard: { label: '困难', limbParts: 2, cp: 12, rate: 0.13, speed: 6 },
};

/** 与模板关一致的食物配置。 */
const FOOD = {
  largeChance: 0.15,
  largeGain: 5,
  smallGain: 1,
  timerMs: 8000,
  itemChance: 0.12,
  itemDurationMs: 15000,
};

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

const manh = (a: Vec2, b: Vec2): number => Math.abs(a.x - b.x) + Math.abs(a.y - b.y);

/* ============================================================
 * 二、生成主流程
 * ============================================================ */

export function build(opts: BuildOpts): BuildResult {
  const tier: Tier = opts.tier === 'easy' || opts.tier === 'hard' ? opts.tier : 'normal';
  const cfg = TIER_CFG[tier];
  const rng = mulberry32(opts.seed || 1);
  const rndInt = (min: number, max: number): number => min + Math.floor(rng() * (max - min + 1));
  const pick = <T,>(arr: readonly T[]): T => arr[Math.floor(rng() * arr.length)];

  const pose = getPose(POSE_ID) || POSES.find((p) => p.id === POSE_ID) || POSES[0];
  const r = rasterize(pose);
  const cols = pose.cols;
  const rows = pose.rows;
  const total = cols * rows;

  const isBody = (x: number, y: number): boolean => {
    if (x < 0 || y < 0 || x >= cols || y >= rows) return false;
    return r.inBody[idx(x, y, cols)] === 1;
  };
  const key = (x: number, y: number): string => x + ',' + y;

  const bodyCells: Vec2[] = [];
  const decor: Vec2[] = [];
  const permanent: Vec2[] = [];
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

  // 语料自检：52 个坐标必须都落在体内
  const corpus = ACU52.filter((a) => isBody(a.x, a.y));
  if (corpus.length < ACU52.length) {
    console.warn('[DPPose] 有穴位不在体内: ' + (ACU52.length - corpus.length));
  }

  // ---- 1) 按难度拼部位 ----
  const LIMBS: PartId[] = ['headNeck', 'armL', 'armR', 'legL', 'legR'];
  let parts: PartId[];
  if (tier === 'easy') {
    parts = [pick<PartId>(['torso', ...LIMBS])];
  } else {
    const a = pick(LIMBS);
    if (tier === 'normal') {
      parts = ['torso', a];
    } else {
      const b = pick(LIMBS.filter((p) => p !== a));
      parts = ['torso', a, b];
    }
  }

  // 各部位取几个穴：躯干先分 4（困难可降到 3），肢体把剩余名额均分
  const targetCp = tier === 'hard' ? rndInt(11, 13) : cfg.cp;
  const countFor = (part: PartId): number => {
    if (parts.length === 1) return targetCp;
    if (part === 'torso') {
      const limbs = parts.length - 1;
      const perLimb = Math.floor((targetCp - 3) / limbs);
      return Math.max(3, targetCp - perLimb * limbs);
    }
    const limbs = parts.length - 1;
    const torsoCount = Math.max(3, targetCp - Math.floor((targetCp - 3) / limbs) * limbs);
    const remain = targetCp - torsoCount;
    // 剩余名额在多个肢体间均分，多出来的给第一个
    const idxInLimbs = parts.filter((p) => p !== 'torso').indexOf(part);
    const base = Math.floor(remain / limbs);
    const extra = remain - base * limbs;
    return base + (idxInLimbs < extra ? 1 : 0);
  };

  /** 部位内按「最大化最小间距」挑 k 个穴（先随机一个，再逐个取离已选最远的）。 */
  const selectPoints = (part: PartId, k: number): Acu[] => {
    const pool = corpus.filter((a) => a.part === part);
    if (pool.length <= k) return pool.slice();
    const chosen: Acu[] = [pool[Math.floor(rng() * pool.length)]];
    while (chosen.length < k) {
      let best: Acu | null = null;
      let bestD = -1;
      for (const c of pool) {
        if (chosen.indexOf(c) >= 0) continue;
        let d = Infinity;
        for (const s of chosen) d = Math.min(d, manh(c, s));
        if (d > bestD) {
          bestD = d;
          best = c;
        }
      }
      if (!best) break;
      chosen.push(best);
    }
    return chosen;
  };

  /** 一组穴按最近邻串成路线（从离 from 最近的那个开始）。 */
  const orderChain = (pts: Acu[], from: Vec2): Acu[] => {
    const rest = pts.slice();
    if (!rest.length) return [];
    let cur = rest.reduce((a, b) => (manh(b, from) < manh(a, from) ? b : a));
    const out: Acu[] = [cur];
    rest.splice(rest.indexOf(cur), 1);
    while (rest.length) {
      const nx = rest.reduce((a, b) => (manh(b, cur) < manh(a, cur) ? b : a));
      out.push(nx);
      rest.splice(rest.indexOf(nx), 1);
      cur = nx;
    }
    return out;
  };

  const cx = cols / 2;
  const cy = rows * 0.42;
  let cursor: Vec2 = { x: Math.round(cx), y: Math.round(cy) };
  let chain: Acu[] = [];
  const orderedParts: PartId[] = [];

  // 躯干先走，肢体按「入口离上一段末端最近」排序
  const rest = parts.filter((p) => p !== 'torso');
  if (parts.indexOf('torso') >= 0) orderedParts.push('torso');
  while (rest.length) {
    const entryOf = (p: PartId): number => {
      const pool = corpus.filter((a) => a.part === p);
      return pool.length ? Math.min(...pool.map((a) => manh(a, cursor))) : 1e9;
    };
    rest.sort((a, b) => entryOf(a) - entryOf(b));
    orderedParts.push(rest.shift() as PartId);
  }

  for (const part of orderedParts) {
    const k = countFor(part);
    const seg = orderChain(selectPoints(part, k), cursor);
    if (!seg.length) continue;
    chain = chain.concat(seg);
    cursor = { x: seg[seg.length - 1].x, y: seg[seg.length - 1].y };
  }
  if (chain.length < 3) throw new Error('[DPPose] 穴位不足，无法成局');

  // ---- 2) 走向：起点必须能朝右走两格（引擎开局朝右），同时优先让起点→终点够远 ----
  const DIR = [1, -1, 0, 0];
  const DIRY = [0, 0, 1, -1];
  const bfsFrom = (s: Vec2): Int32Array => {
    const d = new Int32Array(total).fill(-1);
    const qx: number[] = [s.x];
    const qy: number[] = [s.y];
    d[idx(s.x, s.y, cols)] = 0;
    let qi = 0;
    while (qi < qx.length) {
      const x0 = qx[qi];
      const y0 = qy[qi];
      qi++;
      const d0 = d[idx(x0, y0, cols)];
      for (let k = 0; k < 4; k++) {
        const nx = x0 + DIR[k];
        const ny = y0 + DIRY[k];
        if (!isBody(nx, ny)) continue;
        const ni = idx(nx, ny, cols);
        if (d[ni] >= 0) continue;
        d[ni] = d0 + 1;
        qx.push(nx);
        qy.push(ny);
      }
    }
    return d;
  };

  const rightOk = (p: Vec2): boolean => isBody(p.x + 1, p.y) && isBody(p.x + 2, p.y);
  const spanOf = (arr: Acu[]): number => {
    const s = arr[0];
    const e = arr[arr.length - 1];
    if (!rightOk(s)) return -1;
    const d = bfsFrom({ x: s.x, y: s.y });
    return d[idx(e.x, e.y, cols)];
  };
  {
    const fwd = spanOf(chain);
    const revChain = chain.slice().reverse();
    const rev = spanOf(revChain);
    if (rev > fwd) chain = revChain;
    if (Math.max(fwd, rev) < 24) {
      // 两端都太近（同一片区域绕圈）：从别处起头，尽量把起终点拉远
      let bestAt = -1;
      let bestSpan = -1;
      for (let i = 1; i < chain.length - 1; i++) {
        const rot = chain.slice(i).concat(chain.slice(0, i));
        const sp = spanOf(rot);
        if (sp > bestSpan) {
          bestSpan = sp;
          bestAt = i;
        }
      }
      if (bestAt > 0 && bestSpan > Math.max(fwd, rev)) {
        chain = chain.slice(bestAt).concat(chain.slice(0, bestAt));
      }
    }
  }

  const start: Vec2 = { x: chain[0].x, y: chain[0].y };
  const end: Vec2 = { x: chain[chain.length - 1].x, y: chain[chain.length - 1].y };

  // ---- 3) 路线走廊：相邻两穴的最短路径（沿途格全部保留为可走） ----
  const corridor = new Set<string>();
  let routeLen = 0;
  for (const p of chain) corridor.add(key(p.x, p.y));
  for (let i = 0; i < chain.length - 1; i++) {
    const a = chain[i];
    const b = chain[i + 1];
    const d = bfsFrom({ x: a.x, y: a.y });
    const steps = d[idx(b.x, b.y, cols)];
    if (steps < 0) throw new Error('[DPPose] 两穴之间不连通: ' + a.name + '→' + b.name);
    routeLen += steps;
    // 回溯路径
    let cur: Vec2 = { x: b.x, y: b.y };
    corridor.add(key(cur.x, cur.y));
    while (cur.x !== a.x || cur.y !== a.y) {
      const d0 = d[idx(cur.x, cur.y, cols)];
      let next: Vec2 | null = null;
      for (let k = 0; k < 4; k++) {
        const nx = cur.x + DIR[k];
        const ny = cur.y + DIRY[k];
        if (!isBody(nx, ny)) continue;
        if (d[idx(nx, ny, cols)] === d0 - 1) {
          next = { x: nx, y: ny };
          break;
        }
      }
      if (!next) break;
      cur = next;
      corridor.add(key(cur.x, cur.y));
    }
  }

  // 走廊两侧各留 1 格（蛇身有宽度，贴着的杂质会让判定格被挤死）
  const forbidden = new Set<string>(corridor);
  for (const k of corridor) {
    const [sx, sy] = k.split(',').map(Number);
    for (let dy = -1; dy <= 1; dy++) {
      for (let dx = -1; dx <= 1; dx++) forbidden.add(key(sx + dx, sy + dy));
    }
  }
  // 穴位四邻也空出来（保证踩得到、也方便回头补序）
  for (const p of chain) {
    for (let k = 0; k < 4; k++) forbidden.add(key(p.x + DIR[k], p.y + DIRY[k]));
  }
  forbidden.add(key(start.x, start.y));
  forbidden.add(key(end.x, end.y));

  // ---- 4) 杂质：按难度密度撒，避开走廊 ----
  const rate = opts.obstacleRate ?? cfg.rate;
  const destructible: Vec2[] = [];
  for (const c of bodyCells) {
    if (forbidden.has(key(c.x, c.y))) continue;
    if (rng() < rate) destructible.push({ x: c.x, y: c.y });
  }

  // 起点到终点的体内步数（BFS，可破坏杂质不算墙，只算永久岩壁）
  const dStart = bfsFrom(start);
  const endDist0 = dStart[idx(end.x, end.y, cols)];
  const endDist = endDist0 > 0 ? endDist0 : routeLen;

  const cps = chain.map((p, i) => ({ index: i, x: p.x, y: p.y, acupoint: p.name }));

  const usedParts = Array.from(new Set(chain.map((p) => p.part)));
  return {
    name: '白鹤亮翅 · ' + cfg.label,
    cols,
    rows,
    snakeSpeed: opts.speed ?? cfg.speed,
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
      tier,
      tierLabel: cfg.label,
      parts: usedParts.map((p) => PART_LABEL[p]),
      acupoints: cps.length,
      obstacles: destructible.length,
      rate: Math.round(rate * 1000) / 1000,
      endDist,
      routeLen,
    },
  };
}

/** 母版清单（调试/外部选择用；本版本小游戏固定白鹤亮翅）。 */
export const POSES_INFO = POSES.map((p) => ({ id: p.id, name: p.name }));

export const POSE_SIZE = { cols: POSES[0].cols, rows: POSES[0].rows };

/** 难度清单（UI 用）。 */
export const TIERS: { tier: Tier; label: string; desc: string }[] = [
  { tier: 'easy', label: '简单', desc: '随机 1 个部位 · 5 穴' },
  { tier: 'normal', label: '普通', desc: '躯干 + 1 个部位 · 9 穴' },
  { tier: 'hard', label: '困难', desc: '躯干 + 2 个部位 · 11~13 穴' },
];
