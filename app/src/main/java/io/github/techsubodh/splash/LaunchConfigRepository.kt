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
)

/**
 * Lightweight server-driven launch configuration repository using built-in
 * [HttpsURLConnection] (no extra HTTP client dependency) and Gson (already
 * bundled in the app).
 *
 * Full Java interop via `@JvmStatic` / `@JvmOverloads`.
 */
object LaunchConfigRepository {

    const val REMOTE_LAUNCH_CONFIG_URL =
        "https://raw.githubusercontent.com/tech-subodh/SB_Manager/main/data/launch-config.json"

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

            val presetId = json.str("activePresetId", "cinema-iris")
            val themeId = json.str("activeThemeId", "cyan-iris")
            val appTitle = json.str("appTitle", "SB Manager").take(40)
            val subtitle = json.str("subtitle", "Smart Files & APK Tools").take(60)
            val mask = json.str("mask", "squircle")
            val showBackground = json.bool("showBackground", true)
            val globalExit = json.bool("showExitTransition", true)

            val colorsObj = json.obj("colors")
            val colors = LaunchColors(
                background = safeHex(colorsObj?.strOrNull("background"), "#01e0ee"),
                folder = safeHex(colorsObj?.strOrNull("folder"), "#474747"),
                grayCard = safeHex(colorsObj?.strOrNull("grayCard"), "#d4d4d4"),
                coralCard = safeHex(colorsObj?.strOrNull("coralCard"), "#ff8a65"),
                bug = safeHex(colorsObj?.strOrNull("bug"), "#5b85fa"),
                ink = safeHex(colorsObj?.strOrNull("ink"), "#ffffff"),
            )

            var splashStartBg = "#121820"
            var splashFloodBg = "#01E0EE"
            var splashFinalBg = "#0D171E"
            var textPrimary = "#F8FAFC"
            var textMuted = "#7DD3FC"
            var accentRing = "#01E0EE"
            var statusBarDark = false

            val themes = json.get("themes")?.takeIf(JsonElement::isJsonArray)?.asJsonArray
            if (themes != null) {
                for (el in themes) {
                    val t = el.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: continue
                    if (t.strOrNull("id") == themeId) {
                        splashStartBg = safeHex(t.strOrNull("splashStartBg"), splashStartBg)
                        splashFloodBg = safeHex(t.strOrNull("splashFloodBg"), splashFloodBg)
                        splashFinalBg = safeHex(t.strOrNull("splashFinalBg"), splashFinalBg)
                        textPrimary = safeHex(t.strOrNull("textPrimary"), textPrimary)
                        textMuted = safeHex(t.strOrNull("textMuted"), textMuted)
                        accentRing = safeHex(t.strOrNull("accentRing"), accentRing)
                        statusBarDark = t.bool("statusBarDark", false)
                        break
                    }
                }
            }

            var durationMs = 1250L
            var overshoot = 1.45f
            var sheenEnabled = true
            var orbitArcEnabled = true
            var irisEnabled = true
            var blinkEnabled = true
            var wordmarkEnabled = true
            var shadowEnabled = true
            var exitEnabled = globalExit
            var speed = 1f

            val presets = json.get("presets")?.takeIf(JsonElement::isJsonArray)?.asJsonArray
            if (presets != null) {
                for (el in presets) {
                    val p = el.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: continue
                    if (p.strOrNull("id") == presetId) {
                        durationMs = p.long("durationMs", 1250L).coerceIn(500L, 3500L)
                        val params = p.obj("params")
                        if (params != null) {
                            overshoot = params.double("overshoot", 1.45).toFloat().coerceIn(0.5f, 2.5f)
                            sheenEnabled = params.bool("sheenEnabled", true)
                            orbitArcEnabled = params.bool("orbitArcEnabled", true)
                            irisEnabled = params.bool("irisEnabled", true)
                            blinkEnabled = params.bool("blinkEnabled", true)
                            wordmarkEnabled = params.bool("wordmarkEnabled", true)
                            shadowEnabled = params.bool("shadowEnabled", true)
                            exitEnabled = globalExit && params.bool("exitEnabled", true)
                            speed = params.double("speed", 1.0).toFloat().coerceIn(0.5f, 2.5f)
                        }
                        break
                    }
                }
            }

            RemoteLaunchConfig(
                activePresetId = presetId,
                activeThemeId = themeId,
                appTitle = appTitle,
                subtitle = subtitle,
                splashStartBg = splashStartBg,
                splashFloodBg = splashFloodBg,
                splashFinalBg = splashFinalBg,
                textPrimary = textPrimary,
                textMuted = textMuted,
                accentRing = accentRing,
                statusBarDark = statusBarDark,
                durationMs = durationMs,
                overshoot = overshoot,
                sheenEnabled = sheenEnabled,
                orbitArcEnabled = orbitArcEnabled,
                irisEnabled = irisEnabled,
                blinkEnabled = blinkEnabled,
                wordmarkEnabled = wordmarkEnabled,
                shadowEnabled = shadowEnabled,
                exitEnabled = exitEnabled,
                showBackground = showBackground,
                mask = mask,
                speed = speed,
                colors = colors,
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
