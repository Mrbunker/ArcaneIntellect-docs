package com.arcaneintellect.app.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.arcaneintellect.app.data.ai.AiLang
import com.arcaneintellect.app.data.ai.AiModelSelection
import com.arcaneintellect.app.data.ai.AiPrefs
import com.arcaneintellect.app.data.ai.AiTextStore
import com.arcaneintellect.app.data.ai.AiTranslateScheduler
import com.arcaneintellect.app.data.model.Track
import com.arcaneintellect.app.data.model.Work

/**
 * 标题 / 文件名译文解析的纯函数部分（设计稿 §6.4，可单测）。
 *
 * 规则：AI 总开关关闭、切到「原文」、或没有可用译文 → 原文；
 * 文件名 = 译文主体 + 原扩展名；「根目录」不翻。
 */
object AiTitleResolver {

    fun workTitle(work: Work, enabled: Boolean, showOriginal: Boolean, translation: String?): String {
        val original = stripEditionPrefix(work.title)
        if (!enabled || showOriginal || translation.isNullOrBlank()) return original
        return translation
    }

    fun fileName(name: String, enabled: Boolean, showOriginal: Boolean, translationBody: String?): String {
        if (!enabled || showOriginal || translationBody.isNullOrBlank()) return name
        val suffix = AiLang.splitSuffix(name).second.orEmpty()
        return translationBody + suffix
    }

    fun nodeName(node: Track, enabled: Boolean, showOriginal: Boolean, translationBody: String?): String =
        fileName(node.title, enabled, showOriginal, translationBody)

    fun folderName(name: String, enabled: Boolean, showOriginal: Boolean, translation: String?): String {
        if (name.isBlank() || name == "根目录") return name
        if (!enabled || showOriginal || translation.isNullOrBlank()) return name
        return translation
    }
}

/**
 * 作品标题译文（Feed / 搜索 / 收藏 / 下载列表的卡片与行）。
 * 组合时若缓存未命中则入队；译文到达后因 [AiTextStore.revision] 自增原地刷新。
 */
@Composable
fun rememberAiWorkTitle(work: Work): String {
    val enabled by AiPrefs.enabled.collectAsState()
    val showOriginal by AiPrefs.showOriginalTitles.collectAsState()
    val revision by AiTextStore.revision.collectAsState()
    val modelId = remember(revision, enabled) { AiModelSelection.translationModelId() }
    val dst = remember(work.id, work.title, enabled, showOriginal, revision, modelId) {
        if (!enabled || showOriginal || modelId.isBlank()) null else AiTextStore.titleOf(work, modelId)
    }
    LaunchedEffect(work.id, work.title, enabled, showOriginal, modelId) {
        if (enabled && !showOriginal && modelId.isNotBlank()) {
            runCatching { AiTranslateScheduler.requestTitle(work) }
        }
    }
    return AiTitleResolver.workTitle(work, enabled, showOriginal, dst)
}

/**
 * 首页卡片标题（Feed）译文：使用独立的「首页卡片标题」开关，
 * 与详情页 / 播放器的「自动翻译标题与文件名」分开控制。
 */
@Composable
fun rememberAiFeedTitle(work: Work): String {
    val enabled by AiPrefs.enabled.collectAsState()
    val feedEnabled by AiPrefs.autoTranslateFeed.collectAsState()
    val showOriginal by AiPrefs.showOriginalTitles.collectAsState()
    val revision by AiTextStore.revision.collectAsState()
    val modelId = remember(revision, enabled) { AiModelSelection.translationModelId() }
    val active = enabled && feedEnabled && !showOriginal && modelId.isNotBlank()
    val dst = remember(work.id, work.title, active, revision, modelId) {
        if (!active) null else AiTextStore.titleOf(work, modelId)
    }
    LaunchedEffect(work.id, work.title, active, modelId) {
        if (active) runCatching { AiTranslateScheduler.requestTitle(work, isFeed = true) }
    }
    return AiTitleResolver.workTitle(work, active, showOriginal, dst)
}

/** 文件树节点名译文（文件名保留原扩展名；文件夹译为文件夹名） */
@Composable
fun rememberAiNodeName(work: Work, node: Track): String {
    val enabled by AiPrefs.enabled.collectAsState()
    val showOriginal by AiPrefs.showOriginalTitles.collectAsState()
    val revision by AiTextStore.revision.collectAsState()
    val modelId = remember(revision, enabled) { AiModelSelection.translationModelId() }
    val key = node.path.ifBlank { node.title }
    val dst = remember(work.id, work.title, key, node.title, enabled, showOriginal, revision, modelId) {
        if (!enabled || showOriginal || modelId.isBlank()) null else AiTextStore.nameOf(work, key, node.title, modelId)
    }
    LaunchedEffect(work.id, work.title, key, node.title, enabled, showOriginal, modelId) {
        if (enabled && !showOriginal && modelId.isNotBlank()) {
            runCatching { AiTranslateScheduler.requestName(work, node) }
        }
    }
    return AiTitleResolver.nodeName(node, enabled, showOriginal, dst)
}

/** 智能播放列表分组名译文（来自文件夹名；「根目录」不翻） */
@Composable
fun rememberAiFolderName(work: Work, folderPath: String, folderName: String): String {
    val enabled by AiPrefs.enabled.collectAsState()
    val showOriginal by AiPrefs.showOriginalTitles.collectAsState()
    val revision by AiTextStore.revision.collectAsState()
    val modelId = remember(revision, enabled) { AiModelSelection.translationModelId() }
    val key = folderPath.ifBlank { folderName }
    val dst = remember(work.id, work.title, key, folderName, enabled, showOriginal, revision, modelId) {
        if (!enabled || showOriginal || modelId.isBlank()) {
            null
        } else {
            AiTextStore.nameOf(work, key, folderName, modelId)
        }
    }
    LaunchedEffect(work.id, work.title, key, folderName, enabled, showOriginal, modelId) {
        if (enabled && !showOriginal && modelId.isNotBlank()) {
            runCatching { AiTranslateScheduler.requestFolder(work, folderPath, folderName) }
        }
    }
    return AiTitleResolver.folderName(folderName, enabled, showOriginal, dst)
}
