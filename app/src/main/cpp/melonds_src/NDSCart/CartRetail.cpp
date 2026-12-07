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

#include "CartRetail.h"
#include "../NDS.h"
#include "../Utils.h"

// CartRetail: basic retail NDS cartridge (ROM + SRAM)

namespace melonDS
{
using Platform::Log;
using Platform::LogLevel;

namespace NDSCart
{

// SRAM TODO: emulate write delays???

// 【DualPane 0.1.161】存档芯片活动计数。
// 「游戏说无法保存」有两种完全不同的现场：一种是一个写命令都没发（游戏侧判定芯片异常），
// 另一种是发了但被 WriteEnable 状态丢掉。只看代码猜不出来，直接计数，探针里读出来即可。
u32 gDpFlashPageWrites = 0;
u32 gDpFlashErases = 0;
u32 gDpFlashWe = 0;
u32 gDpFlashRejected = 0;
u32 gDpFlashIdReads = 0;
// 【0.1.165】未知 FLASH 命令分命令计数（只用于限流，见 SRAMWrite_FLASH 的 default 分支）
u32 gDpFlashUnknown[256];

// 【DualPane 0.1.163】SPI 原始流量环 + 分命令计数。
// 宝可梦白2 是红外卡带（CartRetailIR），SPI 第一字节会被 IR 层当命令吃掉，只有 0x00 才把
// 后续字节透传给存档芯片。所以要回答的是「游戏到底发了什么」——是 0x00 前缀的直通命令，
// 还是直接把 0x06/0x02/0x9F 甩上总线（那样会被 IR 层吞掉，芯片永远收不到东西）。
// 环里每格：0x100 位记「是不是命令字节（SRAMPos==0）」，低 8 位是字节本身。
u16 gDpSpiRing[64];
u32 gDpSpiRingAt = 0;
u32 gDpSpiCmdCnt[256];       // 按命令字节统计（SRAMPos==0 时到达的字节）
u32 gDpSpiBytes = 0;         // 累计收发的字节数
u32 gDpSpiSel = 0;           // SPI 片选次数（一次完整事务一次）

void DpSpiRingPush(u8 val, bool isCmd)
{
    gDpSpiRing[gDpSpiRingAt & 63] = (u16)(val | (isCmd ? 0x100 : 0));
    gDpSpiRingAt++;
    gDpSpiBytes++;
}

// 【DualPane 0.1.164】成对记账：每个 SPI 事务记下「命令 + 前 8 个数据字节的 (发送, 返回)」。
// 0.1.163 只记了发送侧，所以白2 那次只能看出「发了 03/05 没发写擦」，看不出芯片到底回了什么。
// 有了返回侧就能分辨：
//   05 状态读回来的值不是 0 → 芯片状态位让游戏判死；
//   03 数据读回来全是 FF/00 → 地址算错或越界，读到的不是真存档；
//   命令一个字节都没到芯片（事务在 IR 层被吞） → 见 gDpIrSwallow。
struct DpSpiTxn
{
    u8 cmd;
    u8 len;        // 数据阶段字节数（不含命令字节），最多 255
    u8 tx[8];
    u8 rx[8];
};
DpSpiTxn gDpSpiTxn[16];
u32 gDpSpiTxnSeq = 0;   // 已开始的事务总数；当前事务下标 = (seq-1) & 15

void DpSpiTxnBegin()
{
    gDpSpiTxnSeq++;
    DpSpiTxn& t = gDpSpiTxn[(gDpSpiTxnSeq - 1) & 15];
    memset(&t, 0, sizeof(t));
    t.cmd = 0xFF;
}

void DpSpiTxnRecord(u8 tx, u8 rx, bool isCmd)
{
    if (!gDpSpiTxnSeq) return;
    DpSpiTxn& t = gDpSpiTxn[(gDpSpiTxnSeq - 1) & 15];
    if (isCmd) { t.cmd = tx; return; }
    if (t.len < 8)
    {
        t.tx[t.len] = tx;
        t.rx[t.len] = rx;
    }
    if (t.len < 255) t.len++;
}

CartRetail::CartRetail(const u8* rom, u32 len, u32 chipid, bool badDSiDump, ROMListEntry romparams, std::unique_ptr<u8[]>&& sram, u32 sramlen, void* userdata, melonDS::NDSCart::CartType type) :
    CartRetail(CopyToUnique(rom, len), len, chipid, badDSiDump, romparams, std::move(sram), sramlen, userdata, type)
{
}

CartRetail::CartRetail(std::unique_ptr<u8[]>&& rom, u32 len, u32 chipid, bool badDSiDump, ROMListEntry romparams, std::unique_ptr<u8[]>&& sram, u32 sramlen, void* userdata, melonDS::NDSCart::CartType type) :
    CartCommon(std::move(rom), len, chipid, badDSiDump, romparams, type, userdata)
{
    LenientAddressing = false;

    u32 savememtype = ROMParams.SaveMemType <= 10 ? ROMParams.SaveMemType : 0;
    constexpr int sramlengths[] =
    {
        0,
        512,
        8192, 65536, 128*1024,
        256*1024, 512*1024, 1024*1024,
        8192*1024, 16384*1024, 65536*1024
    };
    SRAMLength = sramlengths[savememtype];

    if (SRAMLength)
    {
        // If this cart should have any save data...
        if (sram && sramlen == SRAMLength)
        {
            // If we were given save data that already has the correct length...
            SRAM = std::move(sram);
        }
        else
        {
            // Copy in what we can, truncate the rest.
            SRAM = std::make_unique<u8[]>(SRAMLength);
            memset(SRAM.get(), 0xFF, SRAMLength);

            if (sram)
            {
                // If we have anything to copy, that is.
                memcpy(SRAM.get(), sram.get(), std::min(sramlen, SRAMLength));
            }
        }
    }

    switch (savememtype)
    {
    case 1: SRAMType = 1; break; // EEPROM, small
    case 2:
    case 3:
    case 4: SRAMType = 2; break; // EEPROM, regular
    case 5:
    case 6:
    case 7: SRAMType = 3; break; // FLASH
    case 8:
    case 9:
    case 10: SRAMType = 4; break; // NAND
    default: SRAMType = 0; break; // ...whatever else
    }
}

CartRetail::~CartRetail() = default;
// std::unique_ptr cleans up the SRAM and ROM

void CartRetail::Reset()
{
    CartCommon::Reset();

    SRAMPos = 0;
    SRAMCmd = 0;
    SRAMAddr = 0;
    SRAMStatus = 0;

    SRAMSaveAddr = 0;
    SRAMSaveLen = 0;
}

void CartRetail::DoSavestate(Savestate* file)
{
    CartCommon::DoSavestate(file);

    // we reload the SRAM contents.
    // it should be the same file, but the contents may change

    u32 oldlen = SRAMLength;

    file->Var32(&SRAMLength);
    if (SRAMLength != oldlen)
    {
        Log(LogLevel::Warn, "savestate: VERY BAD!!!! SRAM LENGTH DIFFERENT. %d -> %d\n", oldlen, SRAMLength);
        Log(LogLevel::Warn, "oh well. loading it anyway. adsfgdsf\n");

        SRAM = SRAMLength ? std::make_unique<u8[]>(SRAMLength) : nullptr;
    }
    if (SRAMLength)
    {
        file->VarArray(SRAM.get(), SRAMLength);
    }

    // SPI status shito

    file->Var32(&SRAMPos);
    file->Var8(&SRAMCmd);
    file->Var32(&SRAMAddr);
    file->Var8(&SRAMStatus);

    file->Var32(&SRAMSaveAddr);
    file->Var32(&SRAMSaveLen);

    if ((!file->Saving) && SRAM)
        Platform::WriteNDSSave(SRAM.get(), SRAMLength, 0, SRAMLength, UserData);
}

void CartRetail::SetSaveMemory(const u8* savedata, u32 savelen)
{
    if (!SRAM) return;

    u32 len = std::min(savelen, SRAMLength);
    memcpy(SRAM.get(), savedata, len);
    Platform::WriteNDSSave(savedata, len, 0, len, UserData);
}

void CartRetail::SPISelect()
{
    SRAMPos = 0;
    gDpSpiSel++;   // 【DualPane 0.1.163】一次完整事务的开头
    DpSpiTxnBegin();   // 【DualPane 0.1.164】
}

void CartRetail::SPIRelease()
{
    if ((SRAMStatus & (1<<1)) && (SRAMSaveLen > 0))
    {
        Platform::WriteNDSSave(SRAM.get(), SRAMLength,
                               SRAMSaveAddr & (SRAMLength-1),
                               SRAMSaveLen & (SRAMLength-1),
                               UserData);

        SRAMStatus &= ~(1<<1);
        SRAMSaveAddr = 0;
        SRAMSaveLen = 0;
    }
}

u8 CartRetail::SPITransmitReceive(u8 val)
{
    // 【DualPane 0.1.163】先记账再干活：SRAMPos==0 的这一字节才是命令字节。
    {
        const bool isCmd = (SRAMPos == 0);
        DpSpiRingPush(val, isCmd);
        if (isCmd) gDpSpiCmdCnt[val]++;
    }

    if (SRAMType == 0) return 0;

    u8 ret = 0xFF;
    const bool wasCmd = (SRAMPos == 0);

    if (SRAMPos == 0)
    {
        // handle generic commands with no parameters
        switch (val)
        {
        case 0x04: // write disable
            SRAMStatus &= ~(1<<1);
            DpSpiTxnRecord(val, 0, true);   // 【0.1.164】这两个命令不递增 SRAMPos，单独记
            return 0;
        case 0x06: // write enable
            SRAMStatus |= (1<<1);
            gDpFlashWe++;
            DpSpiTxnRecord(val, 0, true);
            return 0;

        default:
            SRAMCmd = val;
            SRAMAddr = 0;
            break;
        }
    }
    else
    {
        switch (SRAMType)
        {
            case 1: ret = SRAMWrite_EEPROMTiny(val); break;
            case 2: ret = SRAMWrite_EEPROM(val); break;
            case 3: ret = SRAMWrite_FLASH(val); break;
            default: break;
        }
    }

    SRAMPos++;
    DpSpiTxnRecord(val, ret, wasCmd);
    return ret;
}

u8 CartRetail::SRAMWrite_EEPROMTiny(u8 val)
{
    switch (SRAMCmd)
    {
    case 0x01: // write status register
        // TODO: WP bits should be nonvolatile!
        if (SRAMPos == 1)
            SRAMStatus = (SRAMStatus & 0x01) | (val & 0x0C);
        return 0;

    case 0x05: // read status register
        return SRAMStatus | 0xF0;

    case 0x02: // write low
    case 0x0A: // write high
        if (SRAMPos < 2)
        {
            SRAMAddr = val;
            SRAMSaveAddr = SRAMAddr + ((SRAMCmd==0x0A)?0x100:0);
            SRAMSaveLen = 0;
        }
        else
        {
            // TODO: implement WP bits!
            // TODO: restrict writing to 16-byte page
            if (SRAMStatus & (1<<1))
            {
                SRAM[(SRAMAddr + ((SRAMCmd==0x0A)?0x100:0)) & 0x1FF] = val;
                SRAMSaveLen++;
            }
            SRAMAddr++;
        }
        return 0;

    case 0x03: // read low
    case 0x0B: // read high
        if (SRAMPos < 2)
        {
            SRAMAddr = val;
            return 0;
        }
        else
        {
            u8 ret = SRAM[(SRAMAddr + ((SRAMCmd==0x0B)?0x100:0)) & 0x1FF];
            SRAMAddr++;
            return ret;
        }

    case 0x9F: // read JEDEC ID
        return 0xFF;

    default:
        if (SRAMPos == 1)
            Log(LogLevel::Warn, "unknown tiny EEPROM save command %02X\n", SRAMCmd);
        return 0xFF;
    }
}

u8 CartRetail::SRAMWrite_EEPROM(u8 val)
{
    u32 addrsize = 2;
    if (SRAMLength > 65536) addrsize++;

    switch (SRAMCmd)
    {
    case 0x01: // write status register
        // TODO: WP bits should be nonvolatile!
        if (SRAMPos == 1)
            SRAMStatus = (SRAMStatus & 0x01) | (val & 0x0C);
        return 0;

    case 0x05: // read status register
        return SRAMStatus;

    case 0x02: // write
        if (SRAMPos <= addrsize)
        {
            SRAMAddr <<= 8;
            SRAMAddr |= val;
            SRAMSaveAddr = SRAMAddr;
            SRAMSaveLen = 0;
        }
        else
        {
            // TODO: implement WP bits
            // TODO: restrict writing to page based on EEPROM size
            // except for FRAM????
            if (SRAMStatus & (1<<1))
            {
                SRAM[SRAMAddr & (SRAMLength-1)] = val;
                SRAMSaveLen++;
                gDpFlashPageWrites++;
            }
            else gDpFlashRejected++;
            SRAMAddr++;
        }
        return 0;

    case 0x03: // read
        if (SRAMPos <= addrsize)
        {
            SRAMAddr <<= 8;
            SRAMAddr |= val;
            return 0;
        }
        else
        {
            // TODO: size limit!!
            u8 ret = SRAM[SRAMAddr & (SRAMLength-1)];
            SRAMAddr++;
            return ret;
        }

    case 0x9F: // read JEDEC ID
        // TODO: GBAtek implies it's not always all FF (FRAM)
        return 0xFF;

    default:
        if (SRAMPos == 1)
            Log(LogLevel::Warn, "unknown EEPROM save command %02X\n", SRAMCmd);
        return 0xFF;
    }
}

u8 CartRetail::SRAMWrite_FLASH(u8 val)
{
    // FLASH TODO: write support is done wrong!

    switch (SRAMCmd)
    {
    case 0x05: // read status register
        return SRAMStatus;

    case 0x02: // page program
        if (SRAMPos <= 3)
        {
            SRAMAddr <<= 8;
            SRAMAddr |= val;
            SRAMSaveAddr = SRAMAddr;
            SRAMSaveLen = 0;
        }
        else
        {
            if (SRAMStatus & (1<<1))
            {
                // CHECKME: should it be &=~val ??
                SRAM[SRAMAddr & (SRAMLength-1)] = 0;
                SRAMSaveLen++;
                gDpFlashPageWrites++;
            }
            else gDpFlashRejected++;
            SRAMAddr++;
        }
        return 0;

    case 0x03: // read
        if (SRAMPos <= 3)
        {
            SRAMAddr <<= 8;
            SRAMAddr |= val;
            return 0;
        }
        else
        {
            u8 ret = SRAM[SRAMAddr & (SRAMLength-1)];
            SRAMAddr++;
            return ret;
        }

    case 0x0A: // page write
        if (SRAMPos <= 3)
        {
            SRAMAddr <<= 8;
            SRAMAddr |= val;
            SRAMSaveAddr = SRAMAddr;
            SRAMSaveLen = 0;
        }
        else
        {
            if (SRAMStatus & (1<<1))
            {
                SRAM[SRAMAddr & (SRAMLength-1)] = val;
                SRAMSaveLen++;
                gDpFlashPageWrites++;
            }
            else gDpFlashRejected++;
            SRAMAddr++;
        }
        return 0;

    case 0x0B: // fast read
        if (SRAMPos <= 3)
        {
            SRAMAddr <<= 8;
            SRAMAddr |= val;
            return 0;
        }
        else if (SRAMPos == 4)
        {
            // dummy byte
            return 0;
        }
        else
        {
            u8 ret = SRAM[SRAMAddr & (SRAMLength-1)];
            SRAMAddr++;
            return ret;
        }

    case 0x9F: // read JEDEC IC
        // GBAtek says it should be 0xFF. verify?
        return 0xFF;

    case 0xD8: // sector erase
        if (SRAMPos <= 3)
        {
            SRAMAddr <<= 8;
            SRAMAddr |= val;
            //SRAMFirstAddr = SRAMAddr;
            SRAMSaveAddr = SRAMAddr;
            SRAMSaveLen = 0;
        }
        if ((SRAMPos == 3) && (SRAMStatus & (1<<1)))
        {
            for (u32 i = 0; i < 0x10000; i++)
            {
                SRAM[SRAMAddr & (SRAMLength-1)] = 0;
                SRAMAddr++;
            }
            SRAMSaveLen = 0x10000;
            gDpFlashErases++;
        }
        return 0;

    case 0xDB: // page erase
        if (SRAMPos <= 3)
        {
            SRAMAddr <<= 8;
            SRAMAddr |= val;
            SRAMSaveAddr = SRAMAddr;
            SRAMSaveLen = 0;
        }
        if ((SRAMPos == 3) && (SRAMStatus & (1<<1)))
        {
            for (u32 i = 0; i < 0x100; i++)
            {
                SRAM[SRAMAddr & (SRAMLength-1)] = 0;
                SRAMAddr++;
            }
            SRAMSaveLen = 0x100;
            gDpFlashErases++;
        }
        return 0;

    default:
        // 【0.1.165】限流：以前每遇到一个未知命令就 Log 一行，白2 一轮刷了几千行
        // 「unknown FLASH save command 00」，把整份日志里有用的事件全挤掉了。
        // 现在只记前 8 次 + 每 1024 次记一条，计数照常累加。
        gDpFlashUnknown[SRAMCmd]++;
        if (gDpFlashUnknown[SRAMCmd] <= 8 || (gDpFlashUnknown[SRAMCmd] & 1023) == 0)
            Log(LogLevel::Warn, "unknown FLASH save command %02X (第 %u 次)\n",
                SRAMCmd, (unsigned)gDpFlashUnknown[SRAMCmd]);
        return 0xFF;
    }
}


}

}
