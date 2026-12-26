package io.github.techsubodh.splash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LaunchConfigRepositoryTest {

    @Test
    fun parsesSyncedLaunchConfigJsonFiles() {
        val dataFile = File("data/launch-config.json")
        val assetFile = File("app/src/main/assets/launch-config.json")
        assertTrue("data/launch-config.json must exist", dataFile.exists())
        assertTrue("app/src/main/assets/launch-config.json must exist", assetFile.exists())
        val dataRaw = dataFile.readText()
        val assetRaw = assetFile.readText()
        assertEquals("data and assets launch-config.json must stay synced", dataRaw, assetRaw)

        val cfg = LaunchConfigRepository.parseSafe(dataRaw)
        assertNotNull(cfg)
        cfg!!
        assertEquals("cinema-iris", cfg.activePresetId)
        assertEquals("cyan-iris", cfg.activeThemeId)
        assertEquals("SB Manager", cfg.appTitle)
        assertEquals("Smart Files & APK Tools", cfg.subtitle)
        assertEquals("#121820", cfg.splashStartBg)
        assertEquals("#01E0EE", cfg.splashFloodBg)
        assertEquals("#F8FAFC", cfg.textPrimary)
        assertEquals("#01E0EE", cfg.accentRing)
        assertFalse(cfg.statusBarDark)
        assertEquals(1250L, cfg.durationMs)
        assertEquals(1.45f, cfg.overshoot, 0.001f)
        assertTrue(cfg.sheenEnabled)
        assertTrue(cfg.orbitArcEnabled)
        assertTrue(cfg.irisEnabled)
        assertTrue(cfg.blinkEnabled)
        assertTrue(cfg.wordmarkEnabled)
        assertTrue(cfg.exitEnabled)
        assertEquals("#01e0ee", cfg.colors.background)
        assertEquals("#ff8a65", cfg.colors.coralCard)
        assertEquals("#5b85fa", cfg.colors.bug)
    }

    @Test
    fun switchesThemeAndPresetAndRespectsToggles() {
        val raw = """
            {
              "activePresetId": "android-splash",
              "activeThemeId": "studio-day",
              "showExitTransition": true,
              "themes": [
                {
                  "id": "studio-day",
                  "splashStartBg": "#F4F9FB",
                  "splashFloodBg": "#01E0EE",
                  "textPrimary": "#0F172A",
                  "accentRing": "#0891B2",
                  "statusBarDark": true
                }
              ],
              "presets": [
                {
                  "id": "android-splash",
                  "durationMs": 950,
                  "params": {
                    "overshoot": 1.25,
                    "sheenEnabled": false,
                    "orbitArcEnabled": false,
                    "irisEnabled": true,
                    "blinkEnabled": true,
                    "wordmarkEnabled": true,
                    "exitEnabled": true
                  }
                }
              ]
            }
        """.trimIndent()

        val cfg = LaunchConfigRepository.parseSafe(raw)
        assertNotNull(cfg)
        cfg!!
        assertEquals("studio-day", cfg.activeThemeId)
        assertEquals("android-splash", cfg.activePresetId)
        assertEquals("#F4F9FB", cfg.splashStartBg)
        assertEquals("#0F172A", cfg.textPrimary)
        assertEquals("#0891B2", cfg.accentRing)
        assertTrue(cfg.statusBarDark)
        assertEquals(950L, cfg.durationMs)
        assertFalse(cfg.sheenEnabled)
        assertFalse(cfg.orbitArcEnabled)
        assertTrue(cfg.irisEnabled)
    }

    @Test
    fun sanitizesInvalidHexAndClampsOutOfRangeValues() {
        val raw = """
            {
              "activePresetId": "custom",
              "activeThemeId": "custom-theme",
              "appTitle": "${"A".repeat(80)}",
              "subtitle": "${"B".repeat(120)}",
              "colors": {
                "background": "javascript:alert(1)",
                "folder": "#123"
              },
              "themes": [
                {
                  "id": "custom-theme",
                  "splashStartBg": "not-a-color",
                  "accentRing": "#00FFAA88"
                }
              ],
              "presets": [
                {
                  "id": "custom",
                  "durationMs": 99999,
                  "params": {
                    "overshoot": 9.9,
                    "speed": 0.01
                  }
                }
              ]
            }
        """.trimIndent()

        val cfg = LaunchConfigRepository.parseSafe(raw)
        assertNotNull(cfg)
        cfg!!
        assertEquals(40, cfg.appTitle.length)
        assertEquals(60, cfg.subtitle.length)
        assertEquals("#01e0ee", cfg.colors.background)
        assertEquals("#474747", cfg.colors.folder)
        assertEquals("#121820", cfg.splashStartBg)
        assertEquals("#00FFAA88", cfg.accentRing)
        assertEquals(3500L, cfg.durationMs)
        assertEquals(2.5f, cfg.overshoot, 0.001f)
        assertEquals(0.5f, cfg.speed, 0.001f)
    }

    @Test
    fun rejectsMalformedEmptyNullOrOversizedJson() {
        assertNull(LaunchConfigRepository.parseSafe(null))
        assertNull(LaunchConfigRepository.parseSafe(""))
        assertNull(LaunchConfigRepository.parseSafe("   "))
        assertNull(LaunchConfigRepository.parseSafe("{not valid json"))
        assertNull(LaunchConfigRepository.parseSafe("[]"))
        assertNull(LaunchConfigRepository.parseSafe("\"hello\""))
        assertNull(LaunchConfigRepository.parseSafe("{\"x\":\"${"z".repeat(131_073)}\"}"))

        val fallback = LaunchConfigRepository.defaultConfig()
        assertEquals("cinema-iris", fallback.activePresetId)
        assertEquals("cyan-iris", fallback.activeThemeId)
        assertEquals(1250L, fallback.durationMs)
    }
}
