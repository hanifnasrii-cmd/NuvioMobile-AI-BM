package com.nuvio.app.features.aitranslate

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class AiTranslateProvider(val id: String, val displayName: String) {
    GEMINI("gemini", "Google Gemini API"),
    OPENAI_COMPATIBLE("openai-compatible", "OpenAI-Compatible (GitHub / Groq / OpenRouter / OpenAI)"),
    ;

    companion object {
        fun fromId(raw: String?): AiTranslateProvider =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) } ?: GEMINI
    }
}

internal data class AiSubtitleSettings(
    val enabled: Boolean = false,
    val provider: AiTranslateProvider = AiTranslateProvider.GEMINI,
    val apiKey: String = "",
    val model: String = "gemini-2.5-flash",
    val baseUrl: String = "",
) {
    val isConfigured: Boolean
        get() = apiKey.trim().isNotEmpty()

    val maskedApiKey: String
        get() {
            val trimmed = apiKey.trim()
            if (trimmed.isEmpty()) return "Belum ditetapkan"
            if (trimmed.length <= 8) return "••••••••"
            return "${trimmed.take(4)}••••${trimmed.takeLast(4)}"
        }
}

internal object AiSubtitlePreferencesRepository {
    private val _settings = MutableStateFlow(AiSubtitleSettings())
    val settings: StateFlow<AiSubtitleSettings> = _settings.asStateFlow()

    private var loaded = false
    private var loadFn: (() -> AiSubtitleSettings)? = null
    private var saveFn: ((AiSubtitleSettings) -> Unit)? = null

    private var readCacheFileFn: ((cacheKey: String, ext: String) -> String?)? = null
    private var writeCacheFileFn: ((cacheKey: String, ext: String, content: String) -> String?)? = null
    private var clearCacheFilesFn: (() -> Int)? = null

    fun installPersistence(
        load: () -> AiSubtitleSettings,
        save: (AiSubtitleSettings) -> Unit,
    ) {
        loadFn = load
        saveFn = save
        loaded = true
        _settings.value = load()
    }

    fun installFileStore(
        readCachedUri: (cacheKey: String, ext: String) -> String?,
        writeCachedFile: (cacheKey: String, ext: String, content: String) -> String?,
        clearCache: () -> Int,
    ) {
        readCacheFileFn = readCachedUri
        writeCacheFileFn = writeCachedFile
        clearCacheFilesFn = clearCache
    }

    fun ensureLoaded() {
        if (!loaded) {
            loadFn?.let { _settings.value = it() }
            loaded = true
        }
    }

    fun update(transform: (AiSubtitleSettings) -> AiSubtitleSettings) {
        ensureLoaded()
        val updated = transform(_settings.value)
        _settings.value = updated
        saveFn?.invoke(updated)
    }

    fun setEnabled(enabled: Boolean) = update { it.copy(enabled = enabled) }

    fun readCachedSubtitleUri(cacheKey: String, ext: String): String? =
        readCacheFileFn?.invoke(cacheKey, ext)

    fun writeSubtitleFile(cacheKey: String, ext: String, content: String): String? =
        writeCacheFileFn?.invoke(cacheKey, ext, content)

    fun clearDiskCache(): Int = clearCacheFilesFn?.invoke() ?: 0
}
