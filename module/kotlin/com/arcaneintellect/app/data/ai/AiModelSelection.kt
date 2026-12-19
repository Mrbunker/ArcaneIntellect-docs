package com.arcaneintellect.app.data.ai

/**
 * 当前生效的模型选择（下载/安装状态 → 实际使用的模型 id）。
 *
 * 规则：
 *  - 优先用用户在设置页点选的模型（[AiPrefs.translationModelId] / [AiPrefs.asrModelId]）；
 *  - 它未安装时退回该类目录的默认模型（若已安装）；
 *  - 再退回任意已安装的目录模型；
 *  - 翻译模型最后退回本地导入的 GGUF。
 */
object AiModelSelection {

    fun translationModelId(): String = runCatching {
        val preferred = AiPrefs.translationModelId.value
        if (preferred.isNotBlank() && AiModelStore.isInstalledIdCached(preferred)) return preferred
        val defaultSpec = AiModelCatalog.defaultOf(AiModelKind.TRANSLATION)
        if (defaultSpec != null && AiModelStore.isInstalledCached(defaultSpec)) return defaultSpec.id
        AiModelStore.installedSpecsCached(AiModelKind.TRANSLATION).firstOrNull()?.id.orEmpty()
    }.getOrDefault("")

    fun asrModelId(): String = runCatching {
        val preferred = AiPrefs.asrModelId.value
        if (preferred.isNotBlank() && AiModelStore.isInstalledIdCached(preferred)) return preferred
        val defaultSpec = AiModelCatalog.defaultOf(AiModelKind.ASR)
        if (defaultSpec != null && AiModelStore.isInstalledCached(defaultSpec)) return defaultSpec.id
        AiModelStore.installedSpecsCached(AiModelKind.ASR).firstOrNull()?.id.orEmpty()
    }.getOrDefault("")

    fun translationInstalled(): Boolean = translationModelId().isNotBlank()

    fun asrInstalled(): Boolean = asrModelId().isNotBlank()

    fun specOf(id: String): AiModelSpec? =
        AiModelCatalog.byId(id) ?: AiModelStore.importedSpecs().firstOrNull { it.id == id }

    /** 翻译是否被允许请求（总开关 + 模型就绪） */
    fun canTranslate(): Boolean = AiPrefs.enabled.value && translationInstalled()

    /** 标题/文件名自动翻译是否开启（总开关 + 模型 + 自动开关 + 未切到原文） */
    fun canAutoTranslateTitles(): Boolean =
        canTranslate() && AiPrefs.autoTranslateTitles.value && !AiPrefs.showOriginalTitles.value

    /** 首页卡片标题（Feed）是否开启（独立开关） */
    fun canAutoTranslateFeed(): Boolean =
        canTranslate() && AiPrefs.autoTranslateFeed.value && !AiPrefs.showOriginalTitles.value

    /** 字幕逐行翻译是否开启（总开关 + 模型 + 自动字幕 + 未切到原文） */
    fun canAutoTranslateLyrics(): Boolean =
        canTranslate() && AiPrefs.autoTranslateLyrics.value && !AiPrefs.showOriginalTitles.value
}
