#!/bin/sh
# 打包「人体姿态母版」生成器 → app/src/main/assets/minigame/dp_pose.js
# 依赖：D:/workbuddy/长蛇贯气 的 node_modules 里已有 esbuild
GAME=/d/workbuddy/长蛇贯气
OUT=E:/DualPane/app/src/main/assets/minigame/dp_pose.js
"$GAME/node_modules/.bin/esbuild" "E:/DualPane/scripts/posegen/entry.ts" \
  --bundle --format=iife --global-name=DPPose --minify --target=es2017 \
  --outfile="$OUT" || exit 1
ls -l "$OUT"
