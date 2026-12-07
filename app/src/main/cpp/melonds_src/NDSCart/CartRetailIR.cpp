/*
    Copyright 2016-2026 melonDS team

    This file is part of melonDS.

    melonDS is free software: you can redistribute it and/or modify it under
    the terms of the GNU General Public License as published by the Free
    Software Foundation, either version 3 of the License, or (at your option)
    any later version.

    melonDS is distributed in the hope that it will be useful, but WITHOUT ANY
    WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
    FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.

    You should have received a copy of the GNU General Public License along
    with melonDS. If not, see http://www.gnu.org/licenses/.
*/

#include "CartRetailIR.h"
#include "../NDS.h"
#include "../Utils.h"
#include <cstring>   // 【0.1.164】memset

// CartRetailIR: NDS cartridge with IR transceiver (Pokémon games)
// the IR transceiver is connected to the SPI interface, with a passthrough command for SRAM access

namespace melonDS
{
using Platform::Log;
using Platform::LogLevel;

namespace NDSCart
{

// 【DualPane 0.1.163】红外层记账：SPI 事务的第一字节被 IR 层吃掉当命令，
// 只有 IRCmd==0x00 才会把后续字节透传给存档芯片。白2 存档弹窗要回答的就是
// 「游戏发的是不是 0x00 前缀」——直接按第一字节分类计数。
u32 gDpIrPassThru = 0;   // 第一字节 0x00（直通，存档命令能到芯片）
u32 gDpIrIdAsk = 0;      // 第一字节 0x08（查红外模块 ID）
u32 gDpIrSwallowed = 0;  // 第一字节既不是 0x00 也不是 0x08（被 IR 层吞掉，芯片收不到）
u32 gDpIrLastCmd = 0;    // 最近一次被吞掉的第一字节，方便看游戏到底发了什么

// 【DualPane 0.1.164】被吞事务的前 4 个字节。
// 0.1.163 只知道「有 3732 次第一字节是 0x03 的事务被吞了」，但 0x03 到底是
// 一条没带 0x00 前缀的存档读命令（后面跟着 24 位地址），还是一段红外协议的载荷，
// 光看首字节分不出来。这里把被吞事务的前 4 个字节原样存下来：
// 若形如 03 <A2><A1><A0> 且拼出的地址 < 存档长度 → 就是存档读，IR 层判错了。
u8 gDpIrSwallow[8][4];
u8 gDpIrSwallowBad[8];   // 该事务的第一字节是否被吞（1=被吞，只有被吞的才值得打印）
u32 gDpIrTxn = 0;        // 事务序号，环下标 = txn & 7

// 【DualPane 0.1.165】直通兜底计数。
// 0.1.164 的探针抓到了铁证：白2 的「被吞事务前 4 字节」是 `03 07 F0 00` / `03 07 EA 00`
// / `05 00 00 00` —— 地址 0x07F000、0x07EA00 都落在 512KB 存档内，就是标准的 FLASH 读命令
// 加读状态寄存器，却被 IR 层当成红外命令整个吞掉，芯片一个字节都没收到，游戏只能报
// 「备份功能故障」。所以这里改成：只有 0x08（查红外 ID）仍按红外处理，其余第一字节一律
// 当 FLASH 命令直通给芯片。红外的真正数据本来就没实现（原来 ret 固定 0），
// 直通不会让红外更差，但能把存档救回来。
u32 gDpIrForwarded = 0;

CartRetailIR::CartRetailIR(const u8* rom, u32 len, u32 chipid, u32 irversion, bool badDSiDump, ROMListEntry romparams, std::unique_ptr<u8[]>&& sram, u32 sramlen, void* userdata) :
    CartRetailIR(CopyToUnique(rom, len), len, chipid, irversion, badDSiDump, romparams, std::move(sram), sramlen, userdata)
{
}

CartRetailIR::CartRetailIR(
    std::unique_ptr<u8[]>&& rom,
    u32 len,
    u32 chipid,
    u32 irversion,
    bool badDSiDump,
    ROMListEntry romparams,
    std::unique_ptr<u8[]>&& sram,
    u32 sramlen,
    void* userdata
) :
    CartRetail(std::move(rom), len, chipid, badDSiDump, romparams, std::move(sram), sramlen, userdata, CartType::RetailIR),
    IRVersion(irversion)
{
}

CartRetailIR::~CartRetailIR() = default;

void CartRetailIR::Reset()
{
    CartRetail::Reset();

    IRCmd = 0;
}

void CartRetailIR::DoSavestate(Savestate* file)
{
    CartRetail::DoSavestate(file);

    file->Var8(&IRCmd);
}

void CartRetailIR::SPISelect()
{
    CartRetail::SPISelect();
    IRPos = 0;
    // 【0.1.164】开一个新事务的字节槽
    gDpIrTxn++;
    memset(gDpIrSwallow[gDpIrTxn & 7], 0, 4);
    gDpIrSwallowBad[gDpIrTxn & 7] = 0;
}

u8 CartRetailIR::SPITransmitReceive(u8 val)
{
    u8* slot = gDpIrSwallow[gDpIrTxn & 7];   // 【0.1.164】当前事务的前 4 字节
    if (IRPos == 0)
    {
        IRCmd = val;
        IRPos++;
        slot[0] = val;
        // 【DualPane 0.1.163】按第一字节分类，看白2 走的是哪条路。
        if (val == 0x00) { gDpIrPassThru++; return 0; }
        if (val == 0x08) { gDpIrIdAsk++; return 0; }
        // 【DualPane 0.1.165】其余第一字节不再吞掉，直接当 FLASH 命令交给芯片。
        // 判据来自 0.1.164 的探针：被吞的都是 `03 + 24 位地址`（地址落在存档范围内）和 `05`。
        // 若哪天真的是红外数据，芯片那边只会回 0xFF/0（未知命令），跟原来返回 0 一样没用，
        // 不会比现在更糟。
        gDpIrSwallowed++;          // 保留原计数口径（有多少事务的第一字节不是 0x00/0x08）
        gDpIrForwarded++;
        gDpIrLastCmd = val;
        gDpIrSwallowBad[gDpIrTxn & 7] = 1;
        return CartRetail::SPITransmitReceive(val);
    }

    if (IRPos <= 3) slot[IRPos] = val;   // 【0.1.164】地址/数据前几个字节

    // TODO: emulate actual IR comm

    u8 ret = 0;   // 【DualPane 0.1.163】原来是未初始化的 u8，未知命令会返回栈上垃圾值
    switch (IRCmd)
    {
    case 0x00: // pass-through
        ret = CartRetail::SPITransmitReceive(val);
        break;

    case 0x08: // ID
        ret = 0xAA;
        break;

    default:   // 【0.1.165】直通兜底：存档芯片收得到 03/05/06/0A/9F 的后续字节
        ret = CartRetail::SPITransmitReceive(val);
        break;
    }

    IRPos++;
    return ret;
}


}

}
