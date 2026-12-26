package com.raytunes.rom

/**
 * The real Subaru bootloader's memory map for the SH72543/SH72544 (WRX FA20DIT) ECUs, in
 * absolute addresses — not the 0-based addressing the ROM FILE uses (see SubaruChecksum.kt's
 * RomLayout, which is relative to the start of the flash dump). See read_write.txt for where
 * this came from.
 *
 * [absoluteStart] + an offset can legitimately exceed 0xFFFFFFFF and WRAP, for [ROM_CODE_2MB]
 * and [ROM_CODE_2_5MB]: the SH-2A's internal flash is mirrored at both 0xFFF84000+ and
 * 0x00000000+, so the ROM/CODE region genuinely spans across the 32-bit boundary (e.g. for
 * ROM_CODE_2MB, block 59 of 253 wraps to address 0x00000000 and continues from there — both
 * addresses hit the same physical flash cells). [addressFor] does this wraparound correctly
 * (plain 32-bit truncation); don't compute addresses by hand without it.
 *
 * This wraparound is the chip's documented behavior per the source notes, not confirmed by a
 * real CAN capture of a full ROM/CODE write — if a real write stalls partway through block 59,
 * this is the first place to double-check.
 */
enum class FlashRegion(
    val flashId: Int,
    val absoluteStart: Long,
    /** Confirmed from the source material's MemoryRange(start, endExclusive) constructors. */
    val size: Int,
    /** Whether this region's blocks must go through [FlashBlockCipher] before TransferRequest. */
    val encrypted: Boolean,
) {
    /** The protected bootloader itself. Never write this unless you know exactly why. */
    BOOTLOADER(flashId = 0xFF, absoluteStart = 0xFFF84000L, size = 0x6000, encrypted = true),

    /** 2015-2018 (SH72543), 253 blocks. ROM-file offset 0x6000 == absolute 0xFFF8A000. */
    ROM_CODE_2MB(flashId = 0x00, absoluteStart = 0xFFF8A000L, size = 0x1FA000, encrypted = true),

    /** 2019-2021 MT (SH72544), 317 blocks. */
    ROM_CODE_2_5MB(flashId = 0x00, absoluteStart = 0xFFF8A000L, size = 0x27A000, encrypted = true),

    /** Plaintext — no SSM4 encryption needed or applied. Doesn't wrap (well inside 32-bit range). */
    EEPROM(flashId = 0xE0, absoluteStart = 0x80100000L, size = 0x20000, encrypted = false),
    ;

    /** The absolute address for a byte [offset] into this region, wrapping past 0xFFFFFFFF if needed. */
    fun addressFor(offset: Int): Int = (absoluteStart + offset).toInt()
}

/** Write block size the real bootloader expects: 8192 bytes (0x2000) per transaction. */
const val SUBARU_FLASH_BLOCK_SIZE = 0x2000

/**
 * Where the ROM/CODE region's absolute addressing lines up with the ROM FILE's own 0-based
 * addressing (RomLayout, Sum16Checksum): absolute = ROM_CODE's addressFor(fileOffset - 0x6000).
 * ROM file offset 0x6000 is where RomLayouts.FA20DIT_HITACHI_2MB's checksum coverage starts, and
 * it's also absolute 0xFFF8A000 per write_areas.txt.
 */
fun romFileOffsetToAbsolute(region: FlashRegion, fileOffset: Int): Int = region.addressFor(fileOffset - 0x6000)

/**
 * The 4 bytes at ROM-file offset 0x6000 (absolute 0xFFF8A000) as they appear in the ENCRYPTED
 * form the bootloader is sent (and as another tool's ROM captures start). This is the SSM4 encryption of
 * [SUBARU_SH72543_ID_PLAINTEXT]; verified against a real capture and `encrypt(55 55 FF FF)`.
 * An SSM memory read returns the flash as the CPU sees it, i.e. the plaintext form.
 */
val SUBARU_SH72543_ID_BYTES = byteArrayOf(0xF1.toByte(), 0x35, 0xFA.toByte(), 0x11)

/**
 * The same 4 bytes as the flash actually holds them: every one of 10 real 2015–2018 stock ROMs
 * has 55 55 FF FF at 0x6000, and so does the decrypted 2020 ROM. An SSM read of 0x6000 on a real
 * SH72543/SH72544 returns this. Check it BEFORE writing — if it doesn't match, the key material
 * here is for different silicon.
 */
val SUBARU_SH72543_ID_PLAINTEXT = byteArrayOf(0x55, 0x55, 0xFF.toByte(), 0xFF.toByte())
