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
        assertEquals(
            "https://gen-lang-client-0974920371.web.app/launch-config.json",
            LaunchConfigRepository.REMOTE_LAUNCH_CONFIG_URL,
        )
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
        assertEquals("1.0.0", cfg.version)
        assertEquals("2026-12-26T09:00:00.000Z", cfg.updatedAt)
        assertEquals("cinema-iris", cfg.activePresetId)
        assertEquals("cyan-iris", cfg.activeThemeId)
        assertEquals("SB Manager", cfg.appTitle)
        assertEquals("Smart Files & APK Tools", cfg.subtitle)
        assertEquals("squircle", cfg.mask)
        assertTrue(cfg.showBackground)
        assertTrue(cfg.showExitTransition)
        assertEquals("#121820", cfg.splashStartBg)
        assertEquals("#01E0EE", cfg.splashFloodBg)
        assertEquals("#0D171E", cfg.splashFinalBg)
        assertEquals("#F8FAFC", cfg.textPrimary)
        assertEquals("#7DD3FC", cfg.textMuted)
        assertEquals("#01E0EE", cfg.accentRing)
        assertFalse(cfg.statusBarDark)
        assertEquals(1250L, cfg.durationMs)
        assertEquals(1.45f, cfg.overshoot, 0.001f)
        assertTrue(cfg.sheenEnabled)
        assertTrue(cfg.orbitArcEnabled)
        assertTrue(cfg.irisEnabled)
        assertTrue(cfg.blinkEnabled)
        assertTrue(cfg.wordmarkEnabled)
        assertTrue(cfg.shadowEnabled)
        assertTrue(cfg.exitEnabled)
        assertEquals("#01e0ee", cfg.colors.background)
        assertEquals("#ff8a65", cfg.colors.coralCard)
        assertEquals("#5b85fa", cfg.colors.bug)
        assertEquals(3, cfg.themes.size)
        assertEquals(6, cfg.presets.size)
    }

    @Test
    fun parsesLiveFirebaseHostingSchema() {
        val liveSample = """
            {
              "version": "1.0.0",
              "updatedAt": "2026-12-25T18:40:00.000Z",
              "appTitle": "SB Studio",
              "subtitle": "Smart Files & Debug",
              "activePresetId": "cinema-iris",
              "activeThemeId": "obsidian-pro",
              "mask": "squircle",
              "showBackground": true,
              "showExitTransition": true,
              "colors": {
                "background": "#01e0ee",
                "folder": "#474747",
                "grayCard": "#d4d4d4",
                "coralCard": "#ff8a65",
                "bug": "#5b85fa",
                "ink": "#ffffff"
              },
              "themes": [
                {
                  "id": "obsidian-pro",
                  "name": "Obsidian Pro",
                  "splashStartBg": "#0A0E14",
                  "splashFloodBg": "#0B1A26",
                  "splashFinalBg": "#0D1117",
                  "textPrimary": "#F8FAFC",
                  "textMuted": "#94A3B8",
                  "accentRing": "#01E0EE",
                  "statusBarDark": false,
                  "appHeaderBg": "#161B22",
                  "appCanvasBg": "#0D1117",
                  "appCardBg": "#161B22",
                  "appCardBorder": "#262C36",
                  "appText": "#F0F6FC",
                  "appSubtext": "#8B949E"
                }
              ],
              "presets": [
                {
                  "id": "cinema-iris",
                  "enabled": true,
                  "name": "Signature Iris Launch",
                  "tag": "Best Pick",
                  "durationMs": 2100,
                  "recommendedTheme": "cyan-iris",
                  "params": {
                    "overshoot": 1.45,
                    "sheenEnabled": true,
                    "orbitArcEnabled": true,
                    "irisEnabled": true,
                    "blinkEnabled": true,
                    "wordmarkEnabled": true,
                    "shadowEnabled": true,
                    "exitEnabled": true,
                    "loop": true,
                    "speed": 1
                  }
                }
              ]
            }
        """.trimIndent()

        val cfg = LaunchConfigRepository.parseSafe(liveSample)
        assertNotNull(cfg)
        cfg!!
        assertEquals("1.0.0", cfg.version)
        assertEquals("2026-12-25T18:40:00.000Z", cfg.updatedAt)
        assertEquals("SB Studio", cfg.appTitle)
        assertEquals("Smart Files & Debug", cfg.subtitle)
        assertEquals("cinema-iris", cfg.activePresetId)
        assertEquals("obsidian-pro", cfg.activeThemeId)
        assertEquals("squircle", cfg.mask)
        assertTrue(cfg.showBackground)
        assertTrue(cfg.showExitTransition)
        assertEquals("#0A0E14", cfg.splashStartBg)
        assertEquals("#0B1A26", cfg.splashFloodBg)
        assertEquals("#0D1117", cfg.splashFinalBg)
        assertEquals("#94A3B8", cfg.textMuted)
        assertEquals(2100L, cfg.durationMs)
        assertEquals(1, cfg.themes.size)
        assertEquals("Obsidian Pro", cfg.themes[0].name)
        assertEquals("#161B22", cfg.themes[0].appHeaderBg)
        assertEquals("#262C36", cfg.themes[0].appCardBorder)
        assertEquals(1, cfg.presets.size)
        assertEquals("Best Pick", cfg.presets[0].tag)
        assertTrue(cfg.presets[0].enabled)
        assertTrue(cfg.presets[0].params.loop)
        assertEquals(1f, cfg.presets[0].params.speed, 0.001f)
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
