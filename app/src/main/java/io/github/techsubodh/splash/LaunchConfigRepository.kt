package io.github.techsubodh.splash

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** Brand palette colors used by [SbLaunchOverlayView]. */
data class LaunchColors(
    val background: String = "#01e0ee",
    val folder: String = "#474747",
    val grayCard: String = "#d4d4d4",
    val coralCard: String = "#ff8a65",
    val bug: String = "#5b85fa",
    val ink: String = "#ffffff",
)

/** Theme entry from the remote/bundled `launch-config.json` schema. */
data class LaunchTheme(
    val id: String,
    val name: String = "",
    val nameHi: String = "",
    val subtitleHi: String = "",
    val splashStartBg: String = "#121820",
    val splashFloodBg: String = "#01E0EE",
    val splashFinalBg: String = "#0D171E",
    val textPrimary: String = "#F8FAFC",
    val textMuted: String = "#7DD3FC",
    val accentRing: String = "#01E0EE",
    val statusBarDark: Boolean = false,
    val appHeaderBg: String = "#0F1A22",
    val appCanvasBg: String = "#0B1218",
    val appCardBg: String = "#142029",
    val appCardBorder: String = "#1E313E",
    val appText: String = "#F1F5F9",
    val appSubtext: String = "#94A3B8",
)

/** Animation preset parameters from the remote/bundled `launch-config.json` schema. */
data class LaunchPresetParams(
    val overshoot: Float = 1.45f,
    val sheenEnabled: Boolean = true,
    val orbitArcEnabled: Boolean = true,
    val irisEnabled: Boolean = true,
    val blinkEnabled: Boolean = true,
    val wordmarkEnabled: Boolean = true,
    val shadowEnabled: Boolean = true,
    val exitEnabled: Boolean = true,
    val loop: Boolean = false,
    val speed: Float = 1f,
)

/** Preset entry from the remote/bundled `launch-config.json` schema. */
data class LaunchPreset(
    val id: String,
    val enabled: Boolean = true,
    val name: String = "",
    val nameHi: String = "",
    val tag: String = "",
    val durationMs: Long = 1250L,
    val recommendedTheme: String = "cyan-iris",
    val descriptionHi: String = "",
    val useCaseHi: String = "",
    val params: LaunchPresetParams = LaunchPresetParams(),
)

/** Resolved launch preset + theme configuration loaded from cache, asset, or remote JSON. */
data class RemoteLaunchConfig(
    val activePresetId: String,
    val activeThemeId: String,
    val appTitle: String,
    val subtitle: String,
    val splashStartBg: String,
    val splashFloodBg: String,
    val splashFinalBg: String,
    val textPrimary: String,
    val textMuted: String,
    val accentRing: String,
    val statusBarDark: Boolean,
    val durationMs: Long,
    val overshoot: Float,
    val sheenEnabled: Boolean,
    val orbitArcEnabled: Boolean,
    val irisEnabled: Boolean,
    val blinkEnabled: Boolean,
    val wordmarkEnabled: Boolean,
    val shadowEnabled: Boolean,
    val exitEnabled: Boolean,
    val showBackground: Boolean,
    val mask: String,
    val speed: Float,
    val colors: LaunchColors,
    val version: String = "1.0.0",
    val updatedAt: String = "",
    val showExitTransition: Boolean = true,
    val themes: List<LaunchTheme> = emptyList(),
    val presets: List<LaunchPreset> = emptyList(),
)

/**
 * Lightweight server-driven launch configuration repository using built-in
 * [HttpsURLConnection] (no Firebase SDK or extra HTTP client dependency) and
 * Gson (already bundled in the app).
 *
 * Full Java interop via `@JvmStatic` / `@JvmOverloads`.
 */
object LaunchConfigRepository {

    const val REMOTE_LAUNCH_CONFIG_URL =
        "https://gen-lang-client-0974920371.web.app/launch-config.json"

    private const val PREFS = "sb_launch_config_prefs"
    private const val KEY_JSON = "cached_launch_config_json"
    private const val MAX_BODY_CHARS = 131_072
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 4_000

    private val HEX_RE = Regex("^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sb-launch-config").apply { isDaemon = true }
    }

    /** Reads the cached remote JSON, falling back to `assets/launch-config.json`, then defaults. */
    @JvmStatic
    fun readLocal(context: Context): RemoteLaunchConfig {
        val prefs = try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Exception) {
            null
        }
        val cached = prefs?.getString(KEY_JSON, null)
        if (!cached.isNullOrBlank()) {
            parseSafe(cached)?.let { return it }
        }
        return try {
            val assetText = context.assets.open("launch-config.json")
                .bufferedReader()
                .use { it.readText() }
            parseSafe(assetText) ?: defaultConfig()
        } catch (_: Exception) {
            defaultConfig()
        }
    }

    /** Fetches the latest remote HTTPS JSON asynchronously for the next cold start. */
    @JvmStatic
    @JvmOverloads
    fun refreshFromRemote(
        context: Context,
        httpsUrl: String = REMOTE_LAUNCH_CONFIG_URL,
    ) {
        if (!httpsUrl.startsWith("https://")) return
        val appContext = context.applicationContext
        executor.execute {
            var conn: HttpsURLConnection? = null
            try {
                conn = (URL(httpsUrl).openConnection() as HttpsURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
                    setRequestProperty("Pragma", "no-cache")
                    setRequestProperty("Expires", "0")
                    setRequestProperty("Accept", "application/json")
                }
                if (conn.responseCode !in 200..299) return@execute
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                if (body.length > MAX_BODY_CHARS) return@execute
                if (parseSafe(body) != null) {
                    appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_JSON, body)
                        .apply()
                }
            } catch (_: Exception) {
                // Keep cached/local fallback silently
            } finally {
                conn?.disconnect()
            }
        }
    }

    /**
     * Parses raw launch-config JSON safely with hex validation and numeric clamping.
     * Pure JVM-safe (no Android framework dependencies) so unit tests exercise the exact code path.
     */
    @JvmStatic
    fun parseSafe(raw: String?): RemoteLaunchConfig? {
        if (raw.isNullOrBlank() || raw.length > MAX_BODY_CHARS) return null
        return try {
            val rootEl = JsonParser.parseString(raw)
            if (!rootEl.isJsonObject) return null
            val json = rootEl.asJsonObject

            val version = json.str("version", "1.0.0").take(32)
            val updatedAt = json.str("updatedAt", "").take(64)
            val presetId = json.str("activePresetId", "cinema-iris")
            val themeId = json.str("activeThemeId", "cyan-iris")
            val appTitle = json.str("appTitle", "SB Manager").take(40)
            val subtitle = json.str("subtitle", "Smart Files & APK Tools").take(60)
            val mask = json.str("mask", "squircle")
            val showBackground = json.bool("showBackground", true)
            val showExitTransition = json.bool("showExitTransition", true)

            val colorsObj = json.obj("colors")
            val colors = LaunchColors(
                background = safeHex(colorsObj?.strOrNull("background"), "#01e0ee"),
                folder = safeHex(colorsObj?.strOrNull("folder"), "#474747"),
                grayCard = safeHex(colorsObj?.strOrNull("grayCard"), "#d4d4d4"),
                coralCard = safeHex(colorsObj?.strOrNull("coralCard"), "#ff8a65"),
                bug = safeHex(colorsObj?.strOrNull("bug"), "#5b85fa"),
                ink = safeHex(colorsObj?.strOrNull("ink"), "#ffffff"),
            )

            val parsedThemes = ArrayList<LaunchTheme>()
            val themesArr = json.get("themes")?.takeIf(JsonElement::isJsonArray)?.asJsonArray
            if (themesArr != null) {
                for (el in themesArr) {
                    val t = el.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: continue
                    val id = t.strOrNull("id")?.takeIf { it.isNotBlank() } ?: continue
                    parsedThemes.add(
                        LaunchTheme(
                            id = id,
                            name = t.str("name", ""),
                            nameHi = t.str("nameHi", ""),
                            subtitleHi = t.str("subtitleHi", ""),
                            splashStartBg = safeHex(t.strOrNull("splashStartBg"), "#121820"),
                            splashFloodBg = safeHex(t.strOrNull("splashFloodBg"), "#01E0EE"),
                            splashFinalBg = safeHex(t.strOrNull("splashFinalBg"), "#0D171E"),
                            textPrimary = safeHex(t.strOrNull("textPrimary"), "#F8FAFC"),
                            textMuted = safeHex(t.strOrNull("textMuted"), "#7DD3FC"),
                            accentRing = safeHex(t.strOrNull("accentRing"), "#01E0EE"),
                            statusBarDark = t.bool("statusBarDark", false),
                            appHeaderBg = safeHex(t.strOrNull("appHeaderBg"), "#0F1A22"),
                            appCanvasBg = safeHex(t.strOrNull("appCanvasBg"), "#0B1218"),
                            appCardBg = safeHex(t.strOrNull("appCardBg"), "#142029"),
                            appCardBorder = safeHex(t.strOrNull("appCardBorder"), "#1E313E"),
                            appText = safeHex(t.strOrNull("appText"), "#F1F5F9"),
                            appSubtext = safeHex(t.strOrNull("appSubtext"), "#94A3B8"),
                        ),
                    )
                }
            }

            val activeTheme = parsedThemes.firstOrNull { it.id == themeId }

            val parsedPresets = ArrayList<LaunchPreset>()
            val presetsArr = json.get("presets")?.takeIf(JsonElement::isJsonArray)?.asJsonArray
            if (presetsArr != null) {
                for (el in presetsArr) {
                    val p = el.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: continue
                    val id = p.strOrNull("id")?.takeIf { it.isNotBlank() } ?: continue
                    val paramsObj = p.obj("params")
                    val params = LaunchPresetParams(
                        overshoot = (paramsObj?.double("overshoot", 1.45) ?: 1.45)
                            .toFloat()
                            .coerceIn(0.5f, 2.5f),
                        sheenEnabled = paramsObj?.bool("sheenEnabled", true) ?: true,
                        orbitArcEnabled = paramsObj?.bool("orbitArcEnabled", true) ?: true,
                        irisEnabled = paramsObj?.bool("irisEnabled", true) ?: true,
                        blinkEnabled = paramsObj?.bool("blinkEnabled", true) ?: true,
                        wordmarkEnabled = paramsObj?.bool("wordmarkEnabled", true) ?: true,
                        shadowEnabled = paramsObj?.bool("shadowEnabled", true) ?: true,
                        exitEnabled = paramsObj?.bool("exitEnabled", true) ?: true,
                        loop = paramsObj?.bool("loop", false) ?: false,
                        speed = (paramsObj?.double("speed", 1.0) ?: 1.0)
                            .toFloat()
                            .coerceIn(0.5f, 2.5f),
                    )
                    parsedPresets.add(
                        LaunchPreset(
                            id = id,
                            enabled = p.bool("enabled", true),
                            name = p.str("name", ""),
                            nameHi = p.str("nameHi", ""),
                            tag = p.str("tag", ""),
                            durationMs = p.long("durationMs", 1250L).coerceIn(500L, 3500L),
                            recommendedTheme = p.str("recommendedTheme", "cyan-iris"),
                            descriptionHi = p.str("descriptionHi", ""),
                            useCaseHi = p.str("useCaseHi", ""),
                            params = params,
                        ),
                    )
                }
            }

            val activePreset = parsedPresets.firstOrNull { it.id == presetId }
            val activeParams = activePreset?.params ?: LaunchPresetParams()

            RemoteLaunchConfig(
                activePresetId = presetId,
                activeThemeId = themeId,
                appTitle = appTitle,
                subtitle = subtitle,
                splashStartBg = activeTheme?.splashStartBg ?: "#121820",
                splashFloodBg = activeTheme?.splashFloodBg ?: "#01E0EE",
                splashFinalBg = activeTheme?.splashFinalBg ?: "#0D171E",
                textPrimary = activeTheme?.textPrimary ?: "#F8FAFC",
                textMuted = activeTheme?.textMuted ?: "#7DD3FC",
                accentRing = activeTheme?.accentRing ?: "#01E0EE",
                statusBarDark = activeTheme?.statusBarDark ?: false,
                durationMs = activePreset?.durationMs ?: 1250L,
                overshoot = activeParams.overshoot,
                sheenEnabled = activeParams.sheenEnabled,
                orbitArcEnabled = activeParams.orbitArcEnabled,
                irisEnabled = activeParams.irisEnabled,
                blinkEnabled = activeParams.blinkEnabled,
                wordmarkEnabled = activeParams.wordmarkEnabled,
                shadowEnabled = activeParams.shadowEnabled,
                exitEnabled = showExitTransition && activeParams.exitEnabled,
                showBackground = showBackground,
                mask = mask,
                speed = activeParams.speed,
                colors = colors,
                version = version,
                updatedAt = updatedAt,
                showExitTransition = showExitTransition,
                themes = parsedThemes,
                presets = parsedPresets,
            )
        } catch (_: Exception) {
            null
        }
    }

    @JvmStatic
    fun defaultConfig(): RemoteLaunchConfig = RemoteLaunchConfig(
        activePresetId = "cinema-iris",
        activeThemeId = "cyan-iris",
        appTitle = "SB Manager",
        subtitle = "Smart Files & APK Tools",
        splashStartBg = "#121820",
        splashFloodBg = "#01E0EE",
        splashFinalBg = "#0D171E",
        textPrimary = "#F8FAFC",
        textMuted = "#7DD3FC",
        accentRing = "#01E0EE",
        statusBarDark = false,
        durationMs = 1250L,
        overshoot = 1.45f,
        sheenEnabled = true,
        orbitArcEnabled = true,
        irisEnabled = true,
        blinkEnabled = true,
        wordmarkEnabled = true,
        shadowEnabled = true,
        exitEnabled = true,
        showBackground = true,
        mask = "squircle",
        speed = 1f,
        colors = LaunchColors(),
        version = "1.0.0",
        updatedAt = "",
        showExitTransition = true,
        themes = emptyList(),
        presets = emptyList(),
    )

    private fun safeHex(value: String?, fallback: String): String =
        if (value != null && HEX_RE.matches(value.trim())) value.trim() else fallback

    private fun JsonObject.strOrNull(key: String): String? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null
    }

    private fun JsonObject.str(key: String, fallback: String): String =
        strOrNull(key)?.takeIf { it.isNotEmpty() } ?: fallback

    private fun JsonObject.bool(key: String, fallback: Boolean): Boolean {
        val el = get(key) ?: return fallback
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) el.asBoolean else fallback
    }

    private fun JsonObject.long(key: String, fallback: Long): Long {
        val el = get(key) ?: return fallback
        return try {
            if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asLong else fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun JsonObject.double(key: String, fallback: Double): Double {
        val el = get(key) ?: return fallback
        return try {
            if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asDouble else fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? {
        val el = get(key) ?: return null
        return if (el.isJsonObject) el.asJsonObject else null
    }
}
