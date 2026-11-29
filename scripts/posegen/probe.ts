import { POSES, POSE_COLS, POSE_ROWS } from 'D:/workbuddy/长蛇贯气/minigame/src/levels/pose/poses';
export function probe() { return { n: POSES.length, cols: POSE_COLS, rows: POSE_ROWS, ids: POSES.map(p => p.id) }; }
