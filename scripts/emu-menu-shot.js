// 打开主菜单并截图，核对复古内核的菜单是不是中文（配合 emu-devserver.js 用）。
//   node scripts/emu-menu-shot.js [core]
const path = require('path');
const puppeteer = require(path.join(__dirname, '..', '.tools', 'pptr', 'node_modules', 'puppeteer-core'));

const CORE = process.argv[2] || 'fceumm';
const PORT = process.env.DP_PORT || '8099';
const ROM = CORE === 'snes9x' ? 'test-sfc' : 'test-nes';
const URL = 'http://127.0.0.1:' + PORT + '/emu/ejs-player.html?id=' + ROM + '&c=' + CORE;
const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe';
const SHOT = path.join(__dirname, '..', 'build', 'testroms', 'menu-' + CORE + '.png');

(async () => {
  const browser = await puppeteer.launch({
    executablePath: EDGE, headless: 'new',
    args: ['--no-sandbox', '--disable-gpu', '--autoplay-policy=no-user-gesture-required'],
  });
  const page = await browser.newPage();
  await page.setViewport({ width: 1000, height: 700 });
  await page.goto(URL, { waitUntil: 'domcontentloaded', timeout: 30000 });

  // 等内核起（有 core options 说明起来了），再等菜单球出现
  await page.waitForFunction(() => window.__dpCoreOpts !== undefined || !!window.EJS_emulator, { timeout: 100000 });
  await new Promise((r) => setTimeout(r, 3000));

  // 先亮出菜单栏（默认在桌面上是隐藏的），再点开设置
  await page.evaluate(() => {
    const t = document.querySelector('.ejs_menu_button[style*="display"]') || document.querySelector('.ejs_menu_button');
    if (t) { t.style.display = ''; t.style.opacity = '1'; t.click(); }
  });
  await new Promise((r) => setTimeout(r, 1500));

  const text = await page.evaluate(() => {
    const m = document.querySelector('.ejs_settings_parent');
    return m ? (m.innerText || '').trim() : '(没找到菜单)';
  });
  await page.screenshot({ path: SHOT });
  await browser.close();

  console.log('--- 菜单文本 ---');
  console.log(text.split('\n').filter(Boolean).slice(0, 60).join('\n'));
  console.log('截图:', SHOT);
})().catch((e) => { console.error('异常:', e.message); process.exit(2); });
