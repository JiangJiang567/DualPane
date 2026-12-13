// 复古内核 PC 回归：无设备情况下跑「/emu → ejs-player → EJS 核心」整条链路。
// 需要先起 scripts/emu-devserver.js，再：
//   node scripts/emu-regress.js [core]      core = fceumm | snes9x | mgba（默认 fceumm）
// 判据：不出现「网络错误」/「核心资产缺失」，且 EJS 给出 core options（说明核心真的 retro_load_game 成功）。
const path = require('path');
const puppeteer = require(path.join(__dirname, '..', '.tools', 'pptr', 'node_modules', 'puppeteer-core'));

const CORE = process.argv[2] || 'fceumm';
const PORT = process.env.DP_PORT || '8099';
const ROM = CORE === 'fceumm' ? 'test-nes' : (CORE === 'snes9x' ? 'test-sfc' : 'test-nes');
const URL = 'http://127.0.0.1:' + PORT + '/emu/ejs-player.html?id=' + ROM + '&c=' + CORE + '&dumpopts=1';
const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe';
const SHOT = path.join(__dirname, '..', 'build', 'testroms', 'regress-' + CORE + '.png');

(async () => {
  const browser = await puppeteer.launch({
    executablePath: EDGE,
    headless: 'new',
    args: ['--no-sandbox', '--disable-gpu', '--autoplay-policy=no-user-gesture-required'],
  });
  const page = await browser.newPage();
  await page.setViewport({ width: 1000, height: 700 });
  const errors = [];
  page.on('console', (m) => { if (m.type() === 'error') errors.push(m.text()); });
  page.on('pageerror', (e) => errors.push('pageerror: ' + e.message));
  page.on('requestfailed', (r) => errors.push('请求失败: ' + r.url() + ' ' + (r.failure() || {}).errorText));

  console.log('打开', URL);
  await page.goto(URL, { waitUntil: 'domcontentloaded', timeout: 30000 });

  // 等核心给选项（给 100 秒：解压 7z + 起 wasm 在 PC 上要一点时间）
  let opts = '';
  try {
    await page.waitForFunction(() => !!window.__dpCoreOpts, { timeout: 100000, polling: 500 });
    opts = await page.evaluate(() => window.__dpCoreOpts);
  } catch (e) {
    opts = '';
  }

  const panel = await page.evaluate(() => {
    const w = document.getElementById('wait');
    return w && w.style.display !== 'none' ? (w.textContent || '') : '';
  });

  await page.screenshot({ path: SHOT });
  await browser.close();

  const bad = /网络错误|核心资产缺失|加载失败/.test(panel);
  console.log('---');
  console.log('错误面板:', panel ? panel.split('\n')[0] : '(无)');
  console.log('核心选项条数:', opts ? opts.split('\n').filter(Boolean).length : 0);
  console.log('页面错误:', errors.length ? errors.slice(0, 3).join(' | ') : '(无)');
  console.log('截图:', SHOT);
  console.log('结论:', (!bad && opts) ? 'PASS（核心启动成功）' : 'FAIL');
  if (opts) {
    console.log('--- core options 原文 ---');
    console.log(opts);
  }
  process.exit((!bad && opts) ? 0 : 1);
})().catch((e) => { console.error('回归脚本异常:', e.message); process.exit(2); });
