package com.dkapp.data.prefs

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppSettings(
    val preferredMtQuant: String = "Q8_0",
    val dkkToCnyRate: Double = 1.05,
    val asrThreads: Int = 4,
    val mtThreads: Int = 4,
    val outdoorNoiseReduction: Boolean = false,
    val autoStartRecording: Boolean = true,
    val ttsAutoUnloadMinutes: Int = 5,
    val alertKeywordsRaw: String = "",
    val sourceLangCode: String = "da",
    val targetLangCode: String = "zh",
    val preferredZhEnAsr: String = "XASR"
)

/**
 * 轻量本地配置持久化（离线汇率、Q8_0/Q4_K_M 默认量化偏好、M1 标定默认核数、自动开录与抗噪默认值）。
 */
class AppPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("dkapp_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readFromPrefs())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun current(): AppSettings = _settings.value

    fun setPreferredMtQuant(quant: String) {
        val normalized = if (quant.equals("Q4_K_M", ignoreCase = true)) "Q4_K_M" else "Q8_0"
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
        val clamped = threads.coerceIn(1, 6)
        prefs.edit().putInt(KEY_MT_THREADS, clamped).apply()
        _settings.value = _settings.value.copy(mtThreads = clamped)
    }

    fun setOutdoorNoiseReduction(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OUTDOOR_NR, enabled).apply()
        _settings.value = _settings.value.copy(outdoorNoiseReduction = enabled)
    }

    fun setAutoStartRecording(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START, enabled).apply()
        _settings.value = _settings.value.copy(autoStartRecording = enabled)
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

    fun setPreferredZhEnAsr(engine: String) {
        val norm = if (engine.equals("SENSEVOICE", ignoreCase = true)) "SENSEVOICE" else "XASR"
        prefs.edit().putString(KEY_PREFERRED_ZH_EN_ASR, norm).apply()
        _settings.value = _settings.value.copy(preferredZhEnAsr = norm)
    }

    private fun readFromPrefs(): AppSettings {
        val rateStr = prefs.getString(KEY_DKK_CNY_RATE_STR, null)
        val rate = rateStr?.toDoubleOrNull()
            ?: if (prefs.contains(KEY_DKK_CNY_RATE)) {
                kotlin.math.round(prefs.getFloat(KEY_DKK_CNY_RATE, 1.05f) * 100.0) / 100.0
            } else 1.05
        return AppSettings(
            preferredMtQuant = prefs.getString(KEY_MT_QUANT, "Q8_0") ?: "Q8_0",
            dkkToCnyRate = rate,
            asrThreads = prefs.getInt(KEY_ASR_THREADS, 4).coerceIn(1, 6),
            mtThreads = prefs.getInt(KEY_MT_THREADS, 4).coerceIn(1, 6),
            outdoorNoiseReduction = prefs.getBoolean(KEY_OUTDOOR_NR, false),
            autoStartRecording = prefs.getBoolean(KEY_AUTO_START, true),
            ttsAutoUnloadMinutes = prefs.getInt(KEY_TTS_UNLOAD_MIN, 5).coerceIn(1, 30),
            alertKeywordsRaw = prefs.getString(KEY_ALERT_KEYWORDS, "") ?: "",
            sourceLangCode = prefs.getString(KEY_SOURCE_LANG, "da") ?: "da",
            targetLangCode = prefs.getString(KEY_TARGET_LANG, "zh") ?: "zh",
            preferredZhEnAsr = prefs.getString(KEY_PREFERRED_ZH_EN_ASR, "XASR") ?: "XASR"
        )
    }

    companion object {
        private const val KEY_MT_QUANT = "preferred_mt_quant"
        private const val KEY_DKK_CNY_RATE = "dkk_to_cny_rate"
        private const val KEY_DKK_CNY_RATE_STR = "dkk_to_cny_rate_str"
        private const val KEY_ASR_THREADS = "asr_threads"
        private const val KEY_MT_THREADS = "mt_threads"
        private const val KEY_OUTDOOR_NR = "outdoor_noise_reduction"
        private const val KEY_AUTO_START = "auto_start_recording"
        private const val KEY_TTS_UNLOAD_MIN = "tts_auto_unload_minutes"
        private const val KEY_ALERT_KEYWORDS = "alert_keywords_raw"
        private const val KEY_SOURCE_LANG = "source_lang_code"
        private const val KEY_TARGET_LANG = "target_lang_code"
        private const val KEY_PREFERRED_ZH_EN_ASR = "preferred_zh_en_asr"
    }
}
