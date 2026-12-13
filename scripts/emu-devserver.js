// 复古内核（/emu）本地假服务：把 APK 里那套 web 资源直接端出来，再挂一个测试 ROM。
// 用途：手机不在时也能在 PC 浏览器/无头浏览器里把「/emu → ejs-player → EJS 核心」整条链路跑一遍。
//   node scripts/emu-devserver.js [port]   （默认 8099）
// 与真机服务端的差别：没有 /api/emu/roms、没有推流、没有鉴权；只覆盖复古内核这条线。
const http = require('http');
const fs = require('fs');
const path = require('path');

const ROOT = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'webemu');
const ROMS = {
  'test-nes': { file: path.join(__dirname, '..', 'build', 'testroms', 'emu-test.nes'), type: 'application/octet-stream' },
  'test-sfc': { file: path.join(__dirname, '..', 'build', 'testroms', 'emu-test.sfc'), type: 'application/octet-stream' },
};
const PORT = parseInt(process.argv[2] || '8099', 10);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.wasm': 'application/wasm',
  '.css': 'text/css; charset=utf-8',
  '.data': 'application/octet-stream',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
  '.txt': 'text/plain; charset=utf-8',
  '.md': 'text/plain; charset=utf-8',
};

function send(res, code, body, type) {
  res.writeHead(code, {
    'Content-Type': type || 'text/plain; charset=utf-8',
    'Cache-Control': 'no-store',
    'Access-Control-Allow-Origin': '*',
  });
  res.end(body);
}

const srv = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');
  const p = decodeURIComponent(url.pathname);
  const method = req.method === 'HEAD' ? 'HEAD' : 'GET';

  if (p === '/health') return send(res, 200, 'ok');

  // ROM：EJS 会先 HEAD 再 GET，两条都回 200
  if (p.startsWith('/rom/')) {
    const id = p.slice('/rom/'.length);
    const r = ROMS[id];
    if (!r || !fs.existsSync(r.file)) return send(res, 404, 'no such rom');
    const stat = fs.statSync(r.file);
    res.writeHead(200, {
      'Content-Type': r.type,
      'Content-Length': stat.size,
      'Accept-Ranges': 'none',
      'Cache-Control': 'no-store',
      'Access-Control-Allow-Origin': '*',
    });
    if (method === 'HEAD') return res.end();
    return res.end(fs.readFileSync(r.file));
  }

  // /emu/** → assets/webemu/**
  if (p === '/emu' || p === '/emu/') {
    const idx = path.join(ROOT, 'index.html');
    return send(res, 200, fs.readFileSync(idx), MIME['.html']);
  }
  if (p.startsWith('/emu/')) {
    const rel = p.slice('/emu/'.length);
    const f = path.join(ROOT, rel);
    if (!f.startsWith(ROOT)) return send(res, 403, 'forbidden');
    if (!fs.existsSync(f) || fs.statSync(f).isDirectory()) return send(res, 404, 'not found: ' + rel);
    const stat = fs.statSync(f);
    res.writeHead(200, {
      'Content-Type': MIME[path.extname(f).toLowerCase()] || 'application/octet-stream',
      'Content-Length': stat.size,
      'Cache-Control': 'no-store',
    });
    if (method === 'HEAD') return res.end();
    return res.end(fs.readFileSync(f));
  }

  send(res, 404, 'not found');
});

srv.listen(PORT, '127.0.0.1', () => {
  console.log('emu dev server: http://127.0.0.1:' + PORT + '/emu/ejs-player.html?id=test-nes&c=fceumm&dumpopts=1');
});
