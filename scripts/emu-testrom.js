// 造最小测试 ROM：给「复古内核」链路（/emu → ejs-player → EJS 核心）做无设备回归用。
// 只求内核能 retro_load_game 成功、进到主循环，画面是黑屏，不追求能玩。
//   node scripts/emu-testrom.js  → 写 build/testroms/emu-test.nes 与 emu-test.sfc
const fs = require('fs');
const path = require('path');

const outDir = path.join(__dirname, '..', 'build', 'testroms');
fs.mkdirSync(outDir, { recursive: true });

// ---- NES：iNES mapper 0，16KB PRG + 8KB CHR ----
function nes() {
  const PRG = 16384, CHR = 8192;
  const buf = Buffer.alloc(16 + PRG + CHR);
  buf.write('NES\x1A', 0, 'binary');
  buf[4] = 1;          // PRG 16KB
  buf[5] = 1;          // CHR 8KB
  buf[6] = 0;          // flags6：水平镜像、无 trainer、mapper 低 4 位 = 0
  buf[7] = 0;
  const prg = 16;
  // SEI; CLD; LDX #$FF; TXS; JMP $ （原地死循环，等复位/中断）
  const code = [0x78, 0xD8, 0xA2, 0xFF, 0x9A, 0x4C, 0x00, 0x80];
  for (let i = 0; i < code.length; i++) buf[prg + i] = code[i];
  // 向量：NMI / RESET / IRQ 都指回 0x8000
  const vec = prg + PRG - 6;
  for (let i = 0; i < 3; i++) {
    buf[vec + i * 2] = 0x00;
    buf[vec + i * 2 + 1] = 0x80;
  }
  return buf;              // CHR 全 0 = 全透明图案
}

// ---- SFC：LoROM 32KB，带一个合法的 LoROM 头（让 Snes9x 认成 LoROM）----
function sfc() {
  const SIZE = 32768;
  const buf = Buffer.alloc(SIZE);
  const h = 0x7FC0;
  buf.write('DPTEST', h, 'binary');        // 标题 21 字节
  buf[h + 0x15] = 0x20;                    // 映射模式：LoROM
  buf[h + 0x16] = 0x00;                    // 卡带类型
  buf[h + 0x17] = 0x07;                    // ROM 大小 128KB（按最小算）
  buf[h + 0x18] = 0x00;
  buf[h + 0x19] = 0x01;                    // 版本
  buf[h + 0x1A] = 0x33;                    // 补码校验（Snes9x 不强制，但给个像样的）
  // 复位向量放在 LoROM 的 $FFFC，即文件内 0x7FFC；指向 0x8000
  buf[0x7FFC] = 0x00;
  buf[0x7FFD] = 0x80;
  // 0x8000 处放一个死循环：SEI; JMP $
  buf[0] = 0x78;
  buf[1] = 0x4C;
  buf[2] = 0x00;
  buf[3] = 0x80;
  return buf;
}

const files = [
  ['emu-test.nes', nes()],
  ['emu-test.sfc', sfc()],
];
for (const [name, data] of files) {
  const p = path.join(outDir, name);
  fs.writeFileSync(p, data);
  console.log(name, data.length, 'B →', p);
}
