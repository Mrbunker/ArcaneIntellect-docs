package com.arcaneintellect.app.data.ai

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 本地 AI 偏好（SharedPreferences + StateFlow，风格同 PrivacyPrefs）。
 *
 * 默认值（设计稿 §11.2 / §14）：
 *  - 总开关默认开（没装模型时功能自然全部退回原文，不会打扰用户）；
 *  - 「总是显示原文」关；「自动翻译标题与文件名」开；「首页卡片标题（Feed）」开；「自动翻译字幕」开；
 *  - 「自动识别无字幕曲目」关；任一 ASR 模型安装完成自动打开，用户手动关闭过则不再自动打开；
 *  - 「仅 Wi-Fi 下自动识别」开；「仅 Wi-Fi 下载模型」开。
 *
 * 未初始化时也保持可用（内存态），便于 JVM 单测直接调用 [resetForTest]。
 */
object AiPrefs {

    private const val FILE = "arcaneintellect_ai_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SHOW_ORIGINAL = "show_original_titles"
    private const val KEY_AUTO_TITLES = "auto_translate_titles"
    private const val KEY_AUTO_FEED = "auto_translate_feed"
    private const val KEY_AUTO_LYRICS = "auto_translate_lyrics"
    private const val KEY_AUTO_ASR = "auto_asr"
    private const val KEY_AUTO_ASR_USER_OFF = "auto_asr_user_off"
    private const val KEY_AUTO_ASR_WIFI = "auto_asr_wifi_only"
    private const val KEY_WIFI_DOWNLOAD = "wifi_only_model_download"
    private const val KEY_TRANSLATION_MODEL = "translation_model_id"
    private const val KEY_ASR_MODEL = "asr_model_id"

    private var sp: SharedPreferences? = null

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** 总是显示原文（与详情页「原/译」按钮同一状态） */
    private val _showOriginalTitles = MutableStateFlow(false)
    val showOriginalTitles: StateFlow<Boolean> = _showOriginalTitles.asStateFlow()

    /** 自动翻译标题与文件名（详情页 / 播放器等非首页场景） */
    private val _autoTranslateTitles = MutableStateFlow(true)
    val autoTranslateTitles: StateFlow<Boolean> = _autoTranslateTitles.asStateFlow()

    /** 首页卡片标题（Feed）单独翻译开关 */
    private val _autoTranslateFeed = MutableStateFlow(true)
    val autoTranslateFeed: StateFlow<Boolean> = _autoTranslateFeed.asStateFlow()

    /** 自动翻译字幕（已有字幕文件与 ASR 字幕的逐行译文） */
    private val _autoTranslateLyrics = MutableStateFlow(true)
    val autoTranslateLyrics: StateFlow<Boolean> = _autoTranslateLyrics.asStateFlow()

    /** 自动识别无字幕曲目（默认关） */
    private val _autoAsr = MutableStateFlow(false)
    val autoAsr: StateFlow<Boolean> = _autoAsr.asStateFlow()

    /** 用户是否手动关闭过自动识别：关闭过则安装 ASR 模型不再自动打开 */
    private val _autoAsrUserOff = MutableStateFlow(false)
    val autoAsrUserOff: StateFlow<Boolean> = _autoAsrUserOff.asStateFlow()

    private val _autoAsrWifiOnly = MutableStateFlow(true)
    val autoAsrWifiOnly: StateFlow<Boolean> = _autoAsrWifiOnly.asStateFlow()

    private val _wifiOnlyModelDownload = MutableStateFlow(true)
    val wifiOnlyModelDownload: StateFlow<Boolean> = _wifiOnlyModelDownload.asStateFlow()

    private val _translationModelId = MutableStateFlow("")
    val translationModelId: StateFlow<String> = _translationModelId.asStateFlow()

    private val _asrModelId = MutableStateFlow("")
    val asrModelId: StateFlow<String> = _asrModelId.asStateFlow()

    const val TARGET_LANG: String = AiLang.TARGET_LANG

    fun init(context: Context) {
        if (sp != null) return
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        sp = prefs
        _enabled.value = prefs.getBoolean(KEY_ENABLED, true)
        _showOriginalTitles.value = prefs.getBoolean(KEY_SHOW_ORIGINAL, false)
        _autoTranslateTitles.value = prefs.getBoolean(KEY_AUTO_TITLES, true)
        _autoTranslateFeed.value = prefs.getBoolean(KEY_AUTO_FEED, true)
        _autoTranslateLyrics.value = prefs.getBoolean(KEY_AUTO_LYRICS, true)
        _autoAsr.value = prefs.getBoolean(KEY_AUTO_ASR, false)
        _autoAsrUserOff.value = prefs.getBoolean(KEY_AUTO_ASR_USER_OFF, false)
        _autoAsrWifiOnly.value = prefs.getBoolean(KEY_AUTO_ASR_WIFI, true)
        _wifiOnlyModelDownload.value = prefs.getBoolean(KEY_WIFI_DOWNLOAD, true)
        _translationModelId.value = prefs.getString(KEY_TRANSLATION_MODEL, "").orEmpty()
        _asrModelId.value = prefs.getString(KEY_ASR_MODEL, "").orEmpty()
    }

    /** 仅供单测：回到默认值并断开持久化 */
    internal fun resetForTest() {
        sp = null
        _enabled.value = true
        _showOriginalTitles.value = false
        _autoTranslateTitles.value = true
        _autoTranslateFeed.value = true
        _autoTranslateLyrics.value = true
        _autoAsr.value = false
        _autoAsrUserOff.value = false
        _autoAsrWifiOnly.value = true
        _wifiOnlyModelDownload.value = true
        _translationModelId.value = ""
        _asrModelId.value = ""
    }

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        persist { putBoolean(KEY_ENABLED, value) }
    }

    fun setShowOriginalTitles(value: Boolean) {
        _showOriginalTitles.value = value
        persist { putBoolean(KEY_SHOW_ORIGINAL, value) }
    }

    fun setAutoTranslateTitles(value: Boolean) {
        _autoTranslateTitles.value = value
        persist { putBoolean(KEY_AUTO_TITLES, value) }
    }

    fun setAutoTranslateFeed(value: Boolean) {
        _autoTranslateFeed.value = value
        persist { putBoolean(KEY_AUTO_FEED, value) }
    }

    fun setAutoTranslateLyrics(value: Boolean) {
        _autoTranslateLyrics.value = value
        persist { putBoolean(KEY_AUTO_LYRICS, value) }
    }

    /**
     * 切换「自动识别无字幕曲目」。
     * 用户手动关闭 → 记 `autoAsrUserOff = true`；手动打开 → 清除该标记。
     */
    fun setAutoAsr(value: Boolean) {
        _autoAsr.value = value
        _autoAsrUserOff.value = !value
        persist {
            putBoolean(KEY_AUTO_ASR, value)
            putBoolean(KEY_AUTO_ASR_USER_OFF, !value)
        }
    }

    /**
     * 任一 ASR 模型安装完成（下载或导入）时调用：
     * 用户没手动关闭过就自动打开「自动识别无字幕曲目」。
     */
    fun onAsrModelInstalled() {
        if (_autoAsrUserOff.value) return
        _autoAsr.value = true
        persist { putBoolean(KEY_AUTO_ASR, true) }
    }

    fun setAutoAsrWifiOnly(value: Boolean) {
        _autoAsrWifiOnly.value = value
        persist { putBoolean(KEY_AUTO_ASR_WIFI, value) }
    }

    fun setWifiOnlyModelDownload(value: Boolean) {
        _wifiOnlyModelDownload.value = value
        persist { putBoolean(KEY_WIFI_DOWNLOAD, value) }
    }

    fun setTranslationModel(id: String) {
        _translationModelId.value = id
        persist { putString(KEY_TRANSLATION_MODEL, id) }
    }

    fun setAsrModel(id: String) {
        _asrModelId.value = id
        persist { putString(KEY_ASR_MODEL, id) }
    }

    private fun persist(block: SharedPreferences.Editor.() -> Unit) {
        val prefs = sp ?: return
        runCatching { prefs.edit().apply(block).apply() }
    }
}
