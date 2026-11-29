# -*- coding: utf-8 -*-
"""
重建 app/src/main/assets/minigame/game.html

从《气贯长蛇》原始单文件 dist-web/game.html 重新生成，做两处注入：
  1) 在原 IIFE 尾部导出 startLevel / generatePracticeSnake / generatePracticeBreath
     （只导出，不改任何原有逻辑；供随机关卡构建器调用）
  2) 在 </body> 前注入 scripts/mini_inject.js（DualPane 精简包装）

可重复执行，不会叠加注入。
用法：python scripts/rebuild_minigame.py
"""
import io
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = r'D:/workbuddy/长蛇贯气/dist-web/game.html'
INJ = os.path.join(HERE, 'mini_inject.js')
DST = os.path.normpath(os.path.join(HERE, '..', 'app', 'src', 'main', 'assets', 'minigame', 'game.html'))


def main():
    if not os.path.exists(SRC):
        sys.stderr.write('原始 game.html 不存在: %s\n' % SRC)
        return 1

    with io.open(SRC, encoding='utf-8') as f:
        html = f.read()
    with io.open(INJ, encoding='utf-8') as f:
        js = f.read()

    # ---- 1) 导出闭包内函数 ----
    anchor = 'document.documentElement.dataset.booted = "1";'
    if html.count(anchor) != 1:
        sys.stderr.write('导出锚点出现 %d 次，预期 1 次，中止\n' % html.count(anchor))
        return 1
    export = (
        anchor + '\n'
        '  /* DualPane：导出随机关卡所需的闭包内函数（仅导出，不改动原有逻辑） */\n'
        '  window.__dpStartLevel = startLevel;\n'
        '  window.__dpGenSnake = generatePracticeSnake;\n'
        '  window.__dpGenBreath = generatePracticeBreath;\n'
        '  /* 0.1.86：编辑器里的「生成人体」模板（体外岩壁 / 体内空腔），供小游戏大地图调用 */\n'
        '  window.__dpGenBody = generateBodyLevel;'
    )
    html = html.replace(anchor, export, 1)

    # ---- 2) 注入「人体母版」生成器（scripts/build_posegen.sh 产出）----
    posegen = os.path.normpath(os.path.join(HERE, '..', 'app', 'src', 'main', 'assets',
                                           'minigame', 'dp_pose.js'))
    block = ''
    if os.path.exists(posegen):
        with io.open(posegen, encoding='utf-8') as f:
            pose_js = f.read()
        block += ('\n<script>\n/* DualPane pose master map (built from game src/levels/pose) */\n'
                  + pose_js + '\n</script>\n')
    else:
        sys.stderr.write('警告：%s 不存在，跳过母版生成器（小游戏会退回原随机关）\n' % posegen)

    # ---- 3) 注入包装脚本 ----
    if html.count('</body>') != 1:
        sys.stderr.write('</body> 出现 %d 次，预期 1 次，中止\n' % html.count('</body>'))
        return 1
    block += '\n<script>\n/* DualPane minigame shell */\n' + js + '\n</script>\n'
    html = html.replace('</body>', block + '</body>', 1)

    out_dir = os.path.dirname(DST)
    if not os.path.isdir(out_dir):
        os.makedirs(out_dir)

    with io.open(DST, 'w', encoding='utf-8', newline='\n') as f:
        f.write(html)

    print('built: %s' % DST)
    print('size: %d bytes' % len(html.encode('utf-8')))
    print('exports: __dpStartLevel=%d, shell=%d' % (html.count('__dpStartLevel'), html.count('DualPane minigame shell')))
    return 0


if __name__ == '__main__':
    sys.exit(main())
