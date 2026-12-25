package com.dkapp.data.prefs

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppSettings(
    val preferredMtQuant: String = "Q8_0",
    val dkkToCnyRate: Double = 1.05,
    val asrThreads: Int = 4,
    val mtThreads: Int = 4,
    val idleMtThreads: Int = 6,
    val outdoorNoiseReduction: Boolean = false,
    val autoStartRecording: Boolean = true,
    val ttsAutoUnloadMinutes: Int = 5,
    val alertKeywordsRaw: String = "",
    val sourceLangCode: String = "da",
    val targetLangCode: String = "zh",
    val preferredDaAsr: String = "PIANISSIMO_DA",
    val preferredZhEnAsr: String = "XASR",
    val overlayFontSizeSp: Int = 16,
    val overlayDisplayMode: String = "BILINGUAL",
    val overlayAlphaPercent: Int = 83,
    val overlaySideHandleEnabled: Boolean = true,
    val overlayCardY: Int = 240,
    val overlayHandleY: Int = 1100,
    val overlayHandleSide: String = "RIGHT",
    val selfVoiceEnrolled: Boolean = false,
    val uiTheme: String = "TITANIUM",
    val uiLanguage: String = "zh",
    val appIcon: String = "MERMAID",
    val preferredRefine7bQuant: String = "AUTO",
    val overlayWidthPreset: String = "STANDARD",
    val overlayCardXPortrait: Int = -1,
    val overlayCardYPortrait: Int = -1,
    val overlayCardXLandscape: Int = -1,
    val overlayCardYLandscape: Int = -1
)

/**
 * 轻量本地配置持久化（离线汇率、Q8_0/Q4_K_M 默认量化偏好、M1 标定默认核数、自动开录与抗噪默认值）。
 */
class AppPreferences internal constructor(
    private val prefs: SharedPreferences,
    private val forceDisableAutoStartRecording: Boolean = false
) {
    constructor(
        context: Context,
        forceDisableAutoStartRecording: Boolean = false
    ) : this(
        prefs = context.applicationContext.getSharedPreferences("dkapp_settings", Context.MODE_PRIVATE),
        forceDisableAutoStartRecording = forceDisableAutoStartRecording
    )

    val isAutoStartRecordingLockedOff: Boolean
        get() = forceDisableAutoStartRecording

    private val _settings = MutableStateFlow(readFromPrefs())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun current(): AppSettings = _settings.value

    fun setPreferredMtQuant(quant: String) {
        val normalized = normalizeMtQuant(quant)
        prefs.edit().putString(KEY_MT_QUANT, normalized).apply()
        _settings.value = _settings.value.copy(preferredMtQuant = normalized)
    }

    fun setDkkToCnyRate(rate: Double) {
        val valid = rate.coerceIn(0.1, 20.0)
        prefs.edit().putString(KEY_DKK_CNY_RATE_STR, valid.toString()).apply()
        _settings.value = _settings.value.copy(dkkToCnyRate = valid)
    }

    fun setAsrThreads(threads: Int) {
        val clamped = threads.coerceIn(1, 6)
        prefs.edit().putInt(KEY_ASR_THREADS, clamped).apply()
        _settings.value = _settings.value.copy(asrThreads = clamped)
    }

    fun setMtThreads(threads: Int) {
        val clamped = threads.coerceIn(1, 8)
        prefs.edit().putInt(KEY_MT_THREADS, clamped).apply()
        _settings.value = _settings.value.copy(mtThreads = clamped)
    }

    fun setIdleMtThreads(threads: Int) {
        val clamped = threads.coerceIn(1, 8)
        prefs.edit().putInt(KEY_IDLE_MT_THREADS, clamped).apply()
        _settings.value = _settings.value.copy(idleMtThreads = clamped)
    }

    fun setOutdoorNoiseReduction(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OUTDOOR_NR, enabled).apply()
        _settings.value = _settings.value.copy(outdoorNoiseReduction = enabled)
    }

    fun setAutoStartRecording(enabled: Boolean) {
        val effective = if (forceDisableAutoStartRecording) false else enabled
        prefs.edit().putBoolean(KEY_AUTO_START, effective).apply()
        _settings.value = _settings.value.copy(autoStartRecording = effective)
    }

    fun setAlertKeywordsRaw(raw: String) {
        prefs.edit().putString(KEY_ALERT_KEYWORDS, raw).apply()
        _settings.value = _settings.value.copy(alertKeywordsRaw = raw)
    }

    fun setLanguagePair(sourceCode: String, targetCode: String) {
        prefs.edit()
            .putString(KEY_SOURCE_LANG, sourceCode)
            .putString(KEY_TARGET_LANG, targetCode)
            .apply()
        _settings.value = _settings.value.copy(
            sourceLangCode = sourceCode,
            targetLangCode = targetCode
        )
    }

    fun setPreferredDaAsr(engine: String) {
        val norm = normalizeDaAsr(engine)
        prefs.edit().putString(KEY_PREFERRED_DA_ASR, norm).apply()
        _settings.value = _settings.value.copy(preferredDaAsr = norm)
    }

    fun setPreferredZhEnAsr(engine: String) {
        val norm = if (engine.equals("SENSEVOICE", ignoreCase = true)) "SENSEVOICE" else "XASR"
        prefs.edit().putString(KEY_PREFERRED_ZH_EN_ASR, norm).apply()
        _settings.value = _settings.value.copy(preferredZhEnAsr = norm)
    }

    fun setOverlayFontSizeSp(sp: Int) {
        val clamped = sp.coerceIn(13, 22)
        prefs.edit().putInt(KEY_OVERLAY_FONT_SP, clamped).apply()
        _settings.value = _settings.value.copy(overlayFontSizeSp = clamped)
    }

    fun setOverlayDisplayMode(mode: String) {
        val norm = if (mode.equals("TARGET_ONLY", ignoreCase = true)) "TARGET_ONLY" else "BILINGUAL"
        prefs.edit().putString(KEY_OVERLAY_DISPLAY_MODE, norm).apply()
        _settings.value = _settings.value.copy(overlayDisplayMode = norm)
    }

    fun setOverlayAlphaPercent(percent: Int) {
        val clamped = percent.coerceIn(65, 92)
        prefs.edit().putInt(KEY_OVERLAY_ALPHA_PCT, clamped).apply()
        _settings.value = _settings.value.copy(overlayAlphaPercent = clamped)
    }

    fun setOverlaySideHandleEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OVERLAY_SIDE_HANDLE, enabled).apply()
        _settings.value = _settings.value.copy(overlaySideHandleEnabled = enabled)
    }

    fun setOverlayCardY(yPx: Int) {
        val clamped = yPx.coerceAtLeast(40)
        prefs.edit().putInt(KEY_OVERLAY_CARD_Y, clamped).apply()
        _settings.value = _settings.value.copy(overlayCardY = clamped)
    }

    fun setOverlayHandlePosition(side: String, yPx: Int) {
        val normSide = if (side.equals("LEFT", ignoreCase = true)) "LEFT" else "RIGHT"
        val clampedY = yPx.coerceAtLeast(80)
        prefs.edit()
            .putString(KEY_OVERLAY_HANDLE_SIDE, normSide)
            .putInt(KEY_OVERLAY_HANDLE_Y, clampedY)
            .apply()
        _settings.value = _settings.value.copy(
            overlayHandleSide = normSide,
            overlayHandleY = clampedY
        )
    }

    fun setSelfVoiceEnrolled(enrolled: Boolean) {
        prefs.edit().putBoolean(KEY_SELF_VOICE_ENROLLED, enrolled).apply()
        _settings.value = _settings.value.copy(selfVoiceEnrolled = enrolled)
    }

    fun setUiTheme(theme: String) {
        val norm = when {
            theme.equals("OBSIDIAN_GOLD", ignoreCase = true) -> "OBSIDIAN_GOLD"
            theme.equals("DAYLIGHT", ignoreCase = true) -> "DAYLIGHT"
            else -> "TITANIUM"
        }
        prefs.edit().putString(KEY_UI_THEME, norm).apply()
        _settings.value = _settings.value.copy(uiTheme = norm)
    }

    fun setUiLanguage(lang: String) {
        val norm = if (lang.equals("en", ignoreCase = true)) "en" else "zh"
        prefs.edit().putString(KEY_UI_LANGUAGE, norm).apply()
        _settings.value = _settings.value.copy(uiLanguage = norm)
    }

    fun setAppIcon(iconKey: String) {
        val norm = normalizeAppIconKey(iconKey)
        prefs.edit().putString(KEY_APP_ICON, norm).apply()
        _settings.value = _settings.value.copy(appIcon = norm)
    }

    fun setPreferredRefine7bQuant(quant: String) {
        val norm = normalizeRefine7bQuant(quant)
        prefs.edit().putString(KEY_REFINE_7B_QUANT, norm).apply()
        _settings.value = _settings.value.copy(preferredRefine7bQuant = norm)
    }

    fun setOverlayWidthPreset(preset: String) {
        val norm = normalizeOverlayWidthPreset(preset)
        prefs.edit().putString(KEY_OVERLAY_WIDTH_PRESET, norm).apply()
        _settings.value = _settings.value.copy(overlayWidthPreset = norm)
    }

    fun setOverlayCardPosition(isLandscape: Boolean, xPx: Int, yPx: Int) {
        val clampedX = xPx.coerceAtLeast(0)
        val clampedY = yPx.coerceAtLeast(0)
        if (isLandscape) {
            prefs.edit()
                .putInt(KEY_OVERLAY_CARD_X_LAND, clampedX)
                .putInt(KEY_OVERLAY_CARD_Y_LAND, clampedY)
                .apply()
            _settings.value = _settings.value.copy(
                overlayCardXLandscape = clampedX,
                overlayCardYLandscape = clampedY
            )
        } else {
            prefs.edit()
                .putInt(KEY_OVERLAY_CARD_X_PORT, clampedX)
                .putInt(KEY_OVERLAY_CARD_Y_PORT, clampedY)
                .apply()
            _settings.value = _settings.value.copy(
                overlayCardXPortrait = clampedX,
                overlayCardYPortrait = clampedY
            )
        }
    }

    fun resetOverlayCardPosition(isLandscape: Boolean) {
        if (isLandscape) {
            prefs.edit()
                .putInt(KEY_OVERLAY_CARD_X_LAND, -1)
                .putInt(KEY_OVERLAY_CARD_Y_LAND, -1)
                .apply()
            _settings.value = _settings.value.copy(
                overlayCardXLandscape = -1,
                overlayCardYLandscape = -1
            )
        } else {
            prefs.edit()
                .putInt(KEY_OVERLAY_CARD_X_PORT, -1)
                .putInt(KEY_OVERLAY_CARD_Y_PORT, -1)
                .apply()
            _settings.value = _settings.value.copy(
                overlayCardXPortrait = -1,
                overlayCardYPortrait = -1
            )
        }
    }

    private fun readFromPrefs(): AppSettings {
        val rateStr = prefs.getString(KEY_DKK_CNY_RATE_STR, null)
        val rate = rateStr?.toDoubleOrNull()
            ?: if (prefs.contains(KEY_DKK_CNY_RATE)) {
                kotlin.math.round(prefs.getFloat(KEY_DKK_CNY_RATE, 1.05f) * 100.0) / 100.0
            } else 1.05
        return AppSettings(
            preferredMtQuant = normalizeMtQuant(prefs.getString(KEY_MT_QUANT, "Q8_0")),
            dkkToCnyRate = rate,
            asrThreads = prefs.getInt(KEY_ASR_THREADS, 4).coerceIn(1, 6),
            mtThreads = prefs.getInt(KEY_MT_THREADS, 4).coerceIn(1, 8),
            idleMtThreads = prefs.getInt(KEY_IDLE_MT_THREADS, 6).coerceIn(1, 8),
            outdoorNoiseReduction = prefs.getBoolean(KEY_OUTDOOR_NR, false),
            autoStartRecording = if (forceDisableAutoStartRecording) false else prefs.getBoolean(KEY_AUTO_START, true),
            ttsAutoUnloadMinutes = prefs.getInt(KEY_TTS_UNLOAD_MIN, 5).coerceIn(1, 30),
            alertKeywordsRaw = prefs.getString(KEY_ALERT_KEYWORDS, "") ?: "",
            sourceLangCode = prefs.getString(KEY_SOURCE_LANG, "da") ?: "da",
            targetLangCode = prefs.getString(KEY_TARGET_LANG, "zh") ?: "zh",
            preferredDaAsr = normalizeDaAsr(prefs.getString(KEY_PREFERRED_DA_ASR, "PIANISSIMO_DA")),
            preferredZhEnAsr = prefs.getString(KEY_PREFERRED_ZH_EN_ASR, "XASR") ?: "XASR",
            overlayFontSizeSp = prefs.getInt(KEY_OVERLAY_FONT_SP, 16).coerceIn(13, 22),
            overlayDisplayMode = prefs.getString(KEY_OVERLAY_DISPLAY_MODE, "BILINGUAL") ?: "BILINGUAL",
            overlayAlphaPercent = prefs.getInt(KEY_OVERLAY_ALPHA_PCT, 83).coerceIn(65, 92),
            overlaySideHandleEnabled = prefs.getBoolean(KEY_OVERLAY_SIDE_HANDLE, true),
            overlayCardY = prefs.getInt(KEY_OVERLAY_CARD_Y, 240).coerceAtLeast(40),
            overlayHandleY = prefs.getInt(KEY_OVERLAY_HANDLE_Y, 1100).coerceAtLeast(80),
            overlayHandleSide = prefs.getString(KEY_OVERLAY_HANDLE_SIDE, "RIGHT") ?: "RIGHT",
            selfVoiceEnrolled = prefs.getBoolean(KEY_SELF_VOICE_ENROLLED, false),
            uiTheme = when (prefs.getString(KEY_UI_THEME, "TITANIUM")) {
                "OBSIDIAN_GOLD" -> "OBSIDIAN_GOLD"
                "DAYLIGHT" -> "DAYLIGHT"
                else -> "TITANIUM"
            },
            uiLanguage = if (prefs.getString(KEY_UI_LANGUAGE, "zh").equals("en", ignoreCase = true)) "en" else "zh",
            appIcon = normalizeAppIconKey(prefs.getString(KEY_APP_ICON, "MERMAID")),
            preferredRefine7bQuant = normalizeRefine7bQuant(prefs.getString(KEY_REFINE_7B_QUANT, "AUTO")),
            overlayWidthPreset = normalizeOverlayWidthPreset(prefs.getString(KEY_OVERLAY_WIDTH_PRESET, "STANDARD")),
            overlayCardXPortrait = prefs.getInt(KEY_OVERLAY_CARD_X_PORT, -1),
            overlayCardYPortrait = prefs.getInt(KEY_OVERLAY_CARD_Y_PORT, -1),
            overlayCardXLandscape = prefs.getInt(KEY_OVERLAY_CARD_X_LAND, -1),
            overlayCardYLandscape = prefs.getInt(KEY_OVERLAY_CARD_Y_LAND, -1)
        )
    }

    private fun normalizeAppIconKey(raw: String?): String = when (raw?.uppercase()) {
        "GUARD", "ANDERSEN", "PH_LAMP", "NYHAVN", "SWAN", "VIKING", "MERMAID" -> raw.uppercase()
        else -> "MERMAID"
    }

    companion object {
        fun normalizeDaAsr(raw: String?): String =
            if (raw.equals("PARAKEET_110M_FP32", ignoreCase = true)) "PARAKEET_110M_FP32" else "PIANISSIMO_DA"

        fun normalizeMtQuant(raw: String?): String = when (raw?.trim()?.uppercase()) {
            "Q4_K_M" -> "Q4_K_M"
            "IQ4_NL" -> "IQ4_NL"
            "IQ4_XS" -> "IQ4_XS"
            else -> "Q8_0"
        }

        fun normalizeRefine7bQuant(raw: String?): String = when (raw?.trim()?.uppercase()) {
            "Q4_K_M" -> "Q4_K_M"
            "Q6_K" -> "Q6_K"
            "Q8_0" -> "Q8_0"
            "IQ2" -> "IQ2"
            else -> "AUTO"
        }

        fun normalizeOverlayWidthPreset(raw: String?): String =
            if (raw.equals("CINEMA", ignoreCase = true)) "CINEMA" else "STANDARD"

        private const val KEY_MT_QUANT = "preferred_mt_quant"
        private const val KEY_DKK_CNY_RATE = "dkk_to_cny_rate"
        private const val KEY_DKK_CNY_RATE_STR = "dkk_to_cny_rate_str"
        private const val KEY_ASR_THREADS = "asr_threads"
        private const val KEY_MT_THREADS = "mt_threads"
        private const val KEY_IDLE_MT_THREADS = "idle_mt_threads"
        private const val KEY_OUTDOOR_NR = "outdoor_noise_reduction"
        private const val KEY_AUTO_START = "auto_start_recording"
        private const val KEY_TTS_UNLOAD_MIN = "tts_auto_unload_minutes"
        private const val KEY_ALERT_KEYWORDS = "alert_keywords_raw"
        private const val KEY_SOURCE_LANG = "source_lang_code"
        private const val KEY_TARGET_LANG = "target_lang_code"
        private const val KEY_PREFERRED_DA_ASR = "preferred_da_asr"
        private const val KEY_PREFERRED_ZH_EN_ASR = "preferred_zh_en_asr"
        private const val KEY_OVERLAY_FONT_SP = "overlay_font_size_sp"
        private const val KEY_OVERLAY_DISPLAY_MODE = "overlay_display_mode"
        private const val KEY_OVERLAY_ALPHA_PCT = "overlay_alpha_percent"
        private const val KEY_OVERLAY_SIDE_HANDLE = "overlay_side_handle_enabled"
        private const val KEY_OVERLAY_CARD_Y = "overlay_card_y"
        private const val KEY_OVERLAY_HANDLE_Y = "overlay_handle_y"
        private const val KEY_OVERLAY_HANDLE_SIDE = "overlay_handle_side"
        private const val KEY_SELF_VOICE_ENROLLED = "self_voice_enrolled"
        private const val KEY_UI_THEME = "ui_theme"
        private const val KEY_UI_LANGUAGE = "ui_language"
        private const val KEY_APP_ICON = "app_icon"
        private const val KEY_REFINE_7B_QUANT = "preferred_refine_7b_quant"
        private const val KEY_OVERLAY_WIDTH_PRESET = "overlay_width_preset"
        private const val KEY_OVERLAY_CARD_X_PORT = "overlay_card_x_portrait"
        private const val KEY_OVERLAY_CARD_Y_PORT = "overlay_card_y_portrait"
        private const val KEY_OVERLAY_CARD_X_LAND = "overlay_card_x_landscape"
        private const val KEY_OVERLAY_CARD_Y_LAND = "overlay_card_y_landscape"
    }
}
