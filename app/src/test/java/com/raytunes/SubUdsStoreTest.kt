package com.raytunes

import com.raytunes.params.SubUdsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files

class SubUdsStoreTest {

    private class FakeMeta : SubUdsStore.MetaStorage {
        private val map = HashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value != null) map[key] = value else map.remove(key)
        }
        override fun clear() = map.clear()
    }

    private val builtInXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <logger>
          <protocols>
            <protocol id="SUBUDS">
              <ecuparams>
                <ecuparam id="J01" name="Engine Speed">
                  <ecu id="1111111111,2222222222">
                    <address length="2">0xF80000</address>
                  </ecu>
                  <conversions>
                    <conversion units="rpm" expr="x" format="0" storagetype="uint16" />
                  </conversions>
                </ecuparam>
              </ecuparams>
            </protocol>
          </protocols>
        </logger>
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private val overrideXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <logger>
          <protocols>
            <protocol id="SUBUDS">
              <ecuparams>
                <ecuparam id="J01" name="Engine Speed">
                  <ecu id="1111111111,2222222222,3333333333">
                    <address length="2">0xF80000</address>
                  </ecu>
                  <conversions>
                    <conversion units="rpm" expr="x" format="0" storagetype="uint16" />
                  </conversions>
                </ecuparam>
                <ecuparam id="J08" name="Manifold Relative Pressure">
                  <ecu id="3333333333,4444444444">
                    <address length="2">0xF80010</address>
                  </ecu>
                  <conversions>
                    <conversion units="psi" expr="x*0.01" format="0.00" storagetype="int16" />
                  </conversions>
                </ecuparam>
              </ecuparams>
            </protocol>
          </protocols>
        </logger>
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private fun newStore(): Pair<SubUdsStore, FakeMeta> {
        val dir = Files.createTempDirectory("subuds_store_test").toFile().also { it.deleteOnExit() }
        val meta = FakeMeta()
        return SubUdsStore(dir, meta) to meta
    }

    @Test
    fun fallsBackToBuiltInWhenNoOverrideExists() {
        val (store, _) = newStore()
        val loaded = store.load { builtInXml.inputStream() }
        assertEquals(1, loaded.params.size)
        assertEquals("J01", loaded.params.single().id)
        assertEquals(2, loaded.ecuCount)
        assertEquals(SubUdsStore.SOURCE_BUILT_IN, loaded.source)
        assertNull(loaded.updatedAt)
        assertFalse(loaded.hasOverride)
    }

    @Test
    fun fallsBackToBuiltInWhenOverrideFileIsCorrupt() {
        val (store, meta) = newStore()
        store.overrideFile.parentFile?.mkdirs()
        store.overrideFile.writeText("<html>502 Bad Gateway</html>")
        meta.put(SubUdsStore.KEY_SHA_DIT, "abc123")
        meta.put(SubUdsStore.KEY_UPDATED_AT, "2026-01-01 12:00")
        meta.put(SubUdsStore.KEY_SOURCE, SubUdsStore.SOURCE_GITHUB)

        val loaded = store.load { builtInXml.inputStream() }
        assertEquals(1, loaded.params.size)
        assertEquals(SubUdsStore.SOURCE_BUILT_IN, loaded.source)
        assertFalse(loaded.hasOverride)
    }

    @Test
    fun importBytesValidatesWritesAtomicallyAndOverridesBuiltIn() {
        val (store, meta) = newStore()
        meta.put(SubUdsStore.KEY_SHA_DIT, "oldsha")
        meta.put(SubUdsStore.KEY_UPDATED_AT, "2026-01-01 00:00")
        meta.put(SubUdsStore.KEY_SOURCE, SubUdsStore.SOURCE_GITHUB)

        val imported = store.importBytes(overrideXml)
        assertEquals(2, imported.params.size)
        assertEquals(4, imported.ecuCount)
        assertEquals(SubUdsStore.SOURCE_IMPORTED, imported.source)
        assertNotNull(imported.updatedAt)
        assertTrue(imported.hasOverride)
        assertTrue(store.overrideFile.isFile)
        assertNull(meta.get("subuds_sha")) // manual import clears GitHub SHA

        val reloaded = store.load { builtInXml.inputStream() }
        assertEquals(2, reloaded.params.size)
        assertEquals(4, reloaded.ecuCount)
        assertEquals(SubUdsStore.SOURCE_IMPORTED, reloaded.source)
        assertTrue(reloaded.hasOverride)
    }

    @Test
    fun importBytesRejectsInvalidXmlWithoutCorruptingExistingOverride() {
        val (store, _) = newStore()
        store.importBytes(overrideXml)
        val originalContent = store.overrideFile.readBytes()

        for (bad in listOf(
            ByteArray(0),
            "not xml at all".toByteArray(),
            "<logger><protocols/></logger>".toByteArray(), // valid XML, zero ecuparams
        )) {
            try {
                store.importBytes(bad)
                fail("Expected IllegalArgumentException for invalid XML")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        // Existing valid override must be completely untouched.
        assertTrue(store.overrideFile.readBytes().contentEquals(originalContent))
        val loaded = store.load { builtInXml.inputStream() }
        assertEquals(2, loaded.params.size)
        assertTrue(loaded.hasOverride)
    }

    @Test
    fun resetToBuiltInDeletesOverrideClearsMetaAndRestoresBuiltIn() {
        val (store, meta) = newStore()
        store.importBytes(overrideXml)
        assertTrue(store.overrideFile.exists())

        val restored = store.resetToBuiltIn { builtInXml.inputStream() }
        assertFalse(store.overrideFile.exists())
        assertNull(meta.get("subuds_source"))
        assertNull(meta.get("subuds_updated_at"))
        assertNull(meta.get("subuds_sha"))
        assertEquals(1, restored.params.size)
        assertEquals(2, restored.ecuCount)
        assertEquals(SubUdsStore.SOURCE_BUILT_IN, restored.source)
        assertNull(restored.updatedAt)
        assertFalse(restored.hasOverride)

        val reloaded = store.load { builtInXml.inputStream() }
        assertEquals(1, reloaded.params.size)
        assertFalse(reloaded.hasOverride)
    }

    @Test
    fun mergesH4naOverrideAlongsideBuiltInOrDitOverride() {
        val (store, meta) = newStore()
        store.h4naFile.parentFile?.mkdirs()
        store.h4naFile.writeBytes(overrideXml)
        meta.put(SubUdsStore.KEY_SOURCE, SubUdsStore.SOURCE_GITHUB)
        meta.put(SubUdsStore.KEY_UPDATED_AT, "2026-12-15 13:00")

        val loaded = store.load { builtInXml.inputStream() }
        assertEquals(3, loaded.params.size) // 1 built-in DIT + 2 H4NA
        assertEquals(4, loaded.ecuCount)
        assertTrue(loaded.hasOverride)
        assertEquals(SubUdsStore.SOURCE_GITHUB, loaded.source)

        val restored = store.resetToBuiltIn { builtInXml.inputStream() }
        assertFalse(store.h4naFile.exists())
        assertEquals(1, restored.params.size)
        assertFalse(restored.hasOverride)
    }

    @Test
    fun remoteSourcesPointToLoggerSubdirectoryInBothJengacatRepos() {
        assertEquals(2, SubUdsStore.REMOTE_SOURCES.size)
        assertTrue(SubUdsStore.REMOTE_SOURCES.any { it.apiUrl.endsWith("Jengacat/subaru-dit-defs/contents/logger/DIT_Logger_SUBUDS.xml") })
        assertTrue(SubUdsStore.REMOTE_SOURCES.any { it.apiUrl.endsWith("Jengacat/subaru-h4na-defs/contents/logger/H4NA_Logger_SUBUDS.xml") })
    }

    @Test
    fun allowedGitHubUrlValidationAcceptsOnlyHttpsGitHubHosts() {
        assertTrue(SubUdsStore.isAllowedGitHubUrl("https://raw.githubusercontent.com/Jengacat/subaru-dit-defs/main/logger/DIT_Logger_SUBUDS.xml"))
        assertTrue(SubUdsStore.isAllowedGitHubUrl("https://raw.githubusercontent.com/Jengacat/subaru-h4na-defs/main/logger/H4NA_Logger_SUBUDS.xml"))
        assertTrue(SubUdsStore.isAllowedGitHubUrl("https://github.com/Jengacat/subaru-dit-defs/raw/main/logger/DIT_Logger_SUBUDS.xml"))
        assertFalse(SubUdsStore.isAllowedGitHubUrl("http://raw.githubusercontent.com/Jengacat/subaru-dit-defs/main/logger/DIT_Logger_SUBUDS.xml"))
        assertFalse(SubUdsStore.isAllowedGitHubUrl("https://evil.example.com/DIT_Logger_SUBUDS.xml"))
    }

    @Test
    fun bundledDitAndH4naAssetsParseAndMergeOutOfTheBox() {
        val ditAsset = java.io.File("src/main/assets/DIT_Logger_SUBUDS.xml")
        val h4naAsset = java.io.File("src/main/assets/H4NA_Logger_SUBUDS.xml")
        assertTrue("DIT asset missing at ${ditAsset.absolutePath}", ditAsset.isFile)
        assertTrue("H4NA asset missing at ${h4naAsset.absolutePath}", h4naAsset.isFile)

        val (store, _) = newStore()
        val loaded = store.load(
            openDitBuiltIn = { ditAsset.inputStream() },
            openH4naBuiltIn = { h4naAsset.inputStream() },
        )
        assertFalse(loaded.hasOverride)
        assertEquals(SubUdsStore.SOURCE_BUILT_IN, loaded.source)
        assertTrue("Expected > 50 merged DIT+H4NA params, got ${loaded.params.size}", loaded.params.size > 50)
        assertTrue("Expected > 200 merged ECU IDs, got ${loaded.ecuCount}", loaded.ecuCount > 200)
    }
}
