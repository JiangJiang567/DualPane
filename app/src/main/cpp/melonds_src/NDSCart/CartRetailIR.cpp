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
}

u8 CartRetailIR::SPITransmitReceive(u8 val)
{
    if (IRPos == 0)
    {
        IRCmd = val;
        IRPos++;
        // 【DualPane 0.1.163】按第一字节分类，看白2 走的是哪条路。
        if (val == 0x00) gDpIrPassThru++;
        else if (val == 0x08) gDpIrIdAsk++;
        else { gDpIrSwallowed++; gDpIrLastCmd = val; }
        return 0;
    }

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
    }

    IRPos++;
    return ret;
}


}

}
