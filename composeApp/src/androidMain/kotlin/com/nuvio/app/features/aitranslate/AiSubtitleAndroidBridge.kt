package com.nuvio.app.features.aitranslate

import android.content.Context
import java.io.File

internal object AiSubtitleAndroidBridge {
    private const val PREFS_NAME = "nuvio_ai_subtitle_translate"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_MODEL = "model"
    private const val KEY_BASE_URL = "base_url"
    private const val CACHE_DIR_NAME = "ai_bm_subtitles"

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

        AiSubtitlePreferencesRepository.installPersistence(
            load = {
                AiSubtitleSettings(
                    enabled = prefs.getBoolean(KEY_ENABLED, false),
                    provider = AiTranslateProvider.fromId(prefs.getString(KEY_PROVIDER, AiTranslateProvider.GEMINI.id)),
                    apiKey = prefs.getString(KEY_API_KEY, "").orEmpty(),
                    model = prefs.getString(KEY_MODEL, "gemini-2.5-flash").orEmpty().ifBlank { "gemini-2.5-flash" },
                    baseUrl = prefs.getString(KEY_BASE_URL, "").orEmpty(),
                )
            },
            save = { s ->
                prefs.edit()
                    .putBoolean(KEY_ENABLED, s.enabled)
                    .putString(KEY_PROVIDER, s.provider.id)
                    .putString(KEY_API_KEY, s.apiKey)
                    .putString(KEY_MODEL, s.model)
                    .putString(KEY_BASE_URL, s.baseUrl)
                    .apply()
            },
        )

        AiSubtitlePreferencesRepository.installFileStore(
            readCachedUri = { cacheKey, ext ->
                val file = File(cacheDir, "${sanitizeKey(cacheKey)}.${sanitizeExt(ext)}")
                if (file.exists() && file.length() > 0L) file.toURI().toString() else null
            },
            writeCachedFile = { cacheKey, ext, content ->
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val file = File(cacheDir, "${sanitizeKey(cacheKey)}.${sanitizeExt(ext)}")
                file.writeText(content, Charsets.UTF_8)
                file.toURI().toString()
            },
            clearCache = {
                val files = cacheDir.listFiles().orEmpty()
                var count = 0
                for (f in files) {
                    if (f.delete()) count++
                }
                count
            },
        )
    }

    private fun sanitizeKey(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)

    private fun sanitizeExt(raw: String): String =
        when (raw.lowercase()) {
            "vtt", "ass", "ssa" -> raw.lowercase()
            else -> "srt"
        }
}
