package com.raytunes

import com.raytunes.rom.RomImportResult
import com.raytunes.rom.RomImporter
import com.raytunes.rom.RomLayouts
import com.raytunes.rom.RomMetadata
import com.raytunes.rom.RomMetadataStore
import com.raytunes.rom.SUBARU_SH72543_ID_BYTES
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RomMetadataStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun roundTripsLabelsNotesAndSpecialCharactersWithoutTouchingRomBin() {
        val dir = tmp.newFolder("roms")
        val romBin = File(dir, "ROM_LF9G002T_2026-12-15.bin")
        val originalBytes = byteArrayOf(0x55, 0x55, 0xFF.toByte(), 0xFF.toByte(), 0x12, 0x34)
        romBin.writeBytes(originalBytes)

        val store = RomMetadataStore(File(dir, "rom_metadata.tsv"))
        store.save(
            romBin.name,
            RomMetadata(
                label = "Stock Backup",
                notes = "Line 1\nLine 2\twith\\slash",
                vin = "JF1VA1C63L9825173",
                vehicleName = "2020 Subaru WRX",
                calId = "LF9G002T",
            ),
        )

        val loaded = store.loadAll()[romBin.name]!!
        assertEquals("Stock Backup", loaded.label)
        assertEquals("Line 1\nLine 2\twith\\slash", loaded.notes)
        assertEquals("JF1VA1C63L9825173", loaded.vin)
        assertEquals("2020 Subaru WRX", loaded.vehicleName)
        assertEquals("LF9G002T", loaded.calId)

        // Updating label & notes preserves VIN / vehicleName / calId and never touches the .bin file.
        val updated = store.updateLabelAndNotes(romBin.name, "Stage 1 93 Oct", "Grimmspeed intake + 3-port")
        assertEquals("Stage 1 93 Oct", updated[romBin.name]?.label)
        assertEquals("Grimmspeed intake + 3-port", updated[romBin.name]?.notes)
        assertEquals("JF1VA1C63L9825173", updated[romBin.name]?.vin)
        assertArrayEquals(originalBytes, romBin.readBytes())

        // Removing deletes metadata entry cleanly.
        val afterRemove = store.remove(romBin.name)
        assertNull(afterRemove[romBin.name])
    }

    @Test
    fun groupsRomsByVinWithConnectedCarFirstAndUnassignedLast() {
        val dir = tmp.newFolder("roms_group")
        val wrx1 = File(dir, "wrx_stock.bin")
        val brz1 = File(dir, "brz_stock.bin")
        val wrx2 = File(dir, "wrx_stage1.bin")
        val old1 = File(dir, "imported_map.bin")
        val files = listOf(old1, brz1, wrx2, wrx1)

        val meta = mapOf(
            wrx1.name to RomMetadata(label = "Stock Backup", vin = "JF1VA1C63L9825173", vehicleName = "2020 Subaru WRX"),
            wrx2.name to RomMetadata(label = "Stage 1", vin = "JF1VA1C63L9825173", vehicleName = "2020 Subaru WRX"),
            brz1.name to RomMetadata(label = "Stock Backup", vin = "JF1ZCAC10F9600123", vehicleName = "2015 Subaru BRZ"),
        )

        val groups = RomMetadataStore.groupByCar(files, meta, connectedVin = "jf1va1c63l9825173")
        assertEquals(3, groups.size)

        // Connected WRX car comes first.
        assertTrue(groups[0].isCurrentCar)
        assertEquals("JF1VA1C63L9825173", groups[0].vin)
        assertEquals(listOf(wrx2, wrx1), groups[0].files)
        assertTrue(groups[0].title.contains("2020 Subaru WRX"))
        assertTrue(groups[0].title.contains("825173"))

        // Other car (BRZ) comes second.
        assertFalse(groups[1].isCurrentCar)
        assertEquals("JF1ZCAC10F9600123", groups[1].vin)
        assertEquals(listOf(brz1), groups[1].files)

        // Unassigned / imported ROM comes last.
        assertFalse(groups[2].isCurrentCar)
        assertNull(groups[2].vin)
        assertEquals(listOf(old1), groups[2].files)
    }

    @Test
    fun importsValidWrxRomDeduplicatesNamesAndRejectsInvalidFiles() {
        val dir = tmp.newFolder("roms_import")
        val store = RomMetadataStore(File(dir, "rom_metadata.tsv"))

        // Build a valid 2.5 MB WRX ROM image with markers, CalID, and valid checksum.
        val rom = ByteArray(RomLayouts.FA20DIT_HITACHI_2_5MB.size) { 0xFF.toByte() }
        fun putWord(at: Int, v: Int) { rom[at] = (v shr 8).toByte(); rom[at + 1] = v.toByte() }
        putWord(0x6000, 0x5555)
        putWord(0x27FFF2, 0xAAAA)
        putWord(0x27FFE0, 0x5AA5)
        putWord(0x27FFE2, 0x5AA5)
        "LF9G002T".toByteArray(Charsets.US_ASCII).copyInto(rom, 0x20010)
        RomLayouts.FA20DIT_HITACHI_2_5MB.checksum.fix(rom)

        val res1 = RomImporter.importBytes(rom, "Stage1 93oct!.bin", dir, store)
        assertTrue(res1 is RomImportResult.Imported)
        val imp1 = res1 as RomImportResult.Imported
        assertEquals("Stage1_93oct.bin", imp1.file.name)
        assertEquals("LF9G002T", imp1.calId)
        assertEquals(true, imp1.checksumValid)
        assertArrayEquals(rom, imp1.file.readBytes())
        assertEquals("Imported Tune", store.loadAll()[imp1.file.name]?.label)

        // Importing the same filename again never overwrites the first copy.
        val res2 = RomImporter.importBytes(rom, "Stage1 93oct!.bin", dir, store)
        assertTrue(res2 is RomImportResult.Imported)
        assertEquals("Stage1_93oct_2.bin", (res2 as RomImportResult.Imported).file.name)

        // Rejects encrypted third-party ROMs.
        val enc = rom.copyOf()
        SUBARU_SH72543_ID_BYTES.copyInto(enc, 0x6000)
        val encRes = RomImporter.importBytes(enc, "cobb_map.bin", dir, store)
        assertTrue(encRes is RomImportResult.Rejected)

        // Rejects wrong-size / non-ROM files.
        val junkRes = RomImporter.importBytes("not a rom".toByteArray(), "notes.txt", dir, store)
        assertTrue(junkRes is RomImportResult.Rejected)

        // Accepts 1.25 MB BRZ ROM.
        val brzRes = RomImporter.importBytes(ByteArray(0x140000), "brz_stock.bin", dir, store)
        assertTrue(brzRes is RomImportResult.Imported)
    }
}
