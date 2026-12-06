package com.nuvio.app.features.aitranslate

import com.nuvio.app.features.addons.httpGetTextWithHeaders
import com.nuvio.app.features.addons.httpRequestRaw
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal sealed interface AiTranslationPopupState {
    data object Hidden : AiTranslationPopupState

    data class Downloading(
        val sourceLabel: String,
    ) : AiTranslationPopupState

    data class Translating(
        val completedChunks: Int,
        val totalChunks: Int,
        val livePreviewActive: Boolean,
        val sourceLabel: String,
    ) : AiTranslationPopupState

    data class Completed(
        val cueCount: Int,
        val fromCache: Boolean,
    ) : AiTranslationPopupState

    data class Error(
        val message: String,
    ) : AiTranslationPopupState
}

internal object AiSubtitleTranslatorEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val json = Json { ignoreUnknownKeys = true }

    private val _popupState = MutableStateFlow<AiTranslationPopupState>(AiTranslationPopupState.Hidden)
    val popupState: StateFlow<AiTranslationPopupState> = _popupState.asStateFlow()

    private var activeJob: Job? = null
    private var dismissJob: Job? = null

    private const val CHUNK_SIZE = 45
    private const val CONTEXT_OVERLAP = 3
    private const val MAX_CONCURRENCY = 3
    private const val PROMPT_VERSION = "nuvio-native-my-v1"

    fun isMalayLanguage(lang: String?): Boolean {
        val norm = lang?.trim()?.lowercase().orEmpty()
        return norm == "ms" || norm == "msa" || norm == "may" || norm == "ms-my" || norm == "malay"
    }

    fun cancelActive(hidePopup: Boolean = true) {
        activeJob?.cancel()
        activeJob = null
        dismissJob?.cancel()
        dismissJob = null
        if (hidePopup) {
            _popupState.value = AiTranslationPopupState.Hidden
        }
    }

    fun dismissPopup() {
        dismissJob?.cancel()
        _popupState.value = AiTranslationPopupState.Hidden
    }

    /**
     * Immediately translates ANY selected subtitle track (from SubDL, OpenSubtitles, etc.)
     * into natural Malaysian Bahasa Melayu:
     * 1. Checks disk cache first (instant <10ms load).
     * 2. Translates the chunk at [currentPositionMs] FIRST (~2-4s) and loads BM immediately!
     * 3. Continues translating forward to end + remaining scenes concurrently until 100% done,
     *    hot-swapping updated subtitle files seamlessly and persisting 100% result to disk cache.
     */
    fun translateAndAttach(
        sourceUrl: String,
        sourceLabel: String,
        sourceHeaders: Map<String, String>,
        currentPositionMs: Long,
        onAttachSubtitleUri: (fileUri: String) -> Unit,
        onFallbackOriginal: () -> Unit,
    ) {
        AiSubtitlePreferencesRepository.ensureLoaded()
        val settings = AiSubtitlePreferencesRepository.settings.value
        if (!settings.enabled || !settings.isConfigured) {
            onFallbackOriginal()
            return
        }

        cancelActive(hidePopup = false)
        activeJob = scope.launch {
            try {
                val ext = guessSubtitleExtension(sourceUrl)
                val cacheKey = stableHashHex(
                    "$sourceUrl|${settings.provider.id}|${settings.model}|$PROMPT_VERSION",
                )

                // 1. Instant disk cache hit
                val cachedUri = AiSubtitlePreferencesRepository.readCachedSubtitleUri(cacheKey, ext)
                if (cachedUri != null) {
                    onAttachSubtitleUri(cachedUri)
                    _popupState.value = AiTranslationPopupState.Completed(
                        cueCount = 0,
                        fromCache = true,
                    )
                    scheduleAutoDismiss(2400L)
                    return@launch
                }

                // 2. Download selected upstream subtitle track (SubDL, OpenSubtitles, etc.)
                _popupState.value = AiTranslationPopupState.Downloading(sourceLabel)
                val rawBody = httpGetTextWithHeaders(url = sourceUrl, headers = sourceHeaders)
                val parsed = parseNativeSubtitle(rawBody, ext)
                if (parsed.cues.isEmpty()) {
                    _popupState.value = AiTranslationPopupState.Error(
                        "Fail sari kata kosong atau format tidak disokong.",
                    )
                    onFallbackOriginal()
                    scheduleAutoDismiss(4500L)
                    return@launch
                }

                val chunks = buildContextualChunks(parsed.cues, CHUNK_SIZE, CONTEXT_OVERLAP)
                val totalChunks = chunks.size

                // Prioritize the chunk containing the user's current video position FIRST!
                val anchorChunkIdx = findChunkIndexForPosition(chunks, currentPositionMs)
                val orderedIndices = buildList {
                    add(anchorChunkIdx)
                    for (i in (anchorChunkIdx + 1) until totalChunks) add(i)
                    for (i in (anchorChunkIdx - 1) downTo 0) add(i)
                }

                val translatedByCue = mutableMapOf<Int, String>()
                var completedCount = 0

                _popupState.value = AiTranslationPopupState.Translating(
                    completedChunks = 0,
                    totalChunks = totalChunks,
                    livePreviewActive = false,
                    sourceLabel = sourceLabel,
                )

                // 3. Translate anchor chunk (user's current scene!) FIRST so BM appears in ~2-4 seconds
                val firstChunk = chunks[anchorChunkIdx]
                val firstMap = translateChunkWithRetry(
                    chunk = firstChunk,
                    format = parsed.format,
                    settings = settings,
                )
                translatedByCue.putAll(firstMap)
                completedCount = 1

                val initialSerialized = serializeNativeSubtitle(parsed, translatedByCue)
                val partialKey = "${cacheKey}_part"
                val initialUri = AiSubtitlePreferencesRepository.writeSubtitleFile(
                    cacheKey = if (totalChunks == 1) cacheKey else partialKey,
                    ext = parsed.format,
                    content = initialSerialized,
                )
                if (initialUri != null) {
                    onAttachSubtitleUri(initialUri)
                }

                if (totalChunks == 1) {
                    _popupState.value = AiTranslationPopupState.Completed(
                        cueCount = parsed.cues.size,
                        fromCache = false,
                    )
                    scheduleAutoDismiss(2800L)
                    return@launch
                }

                _popupState.value = AiTranslationPopupState.Translating(
                    completedChunks = completedCount,
                    totalChunks = totalChunks,
                    livePreviewActive = true,
                    sourceLabel = sourceLabel,
                )

                // 4. Translate ALL remaining chunks concurrently until 100% complete
                val semaphore = Semaphore(MAX_CONCURRENCY)
                val mutex = kotlinx.coroutines.sync.Mutex()
                val remaining = orderedIndices.drop(1)
                var lastAttachedCompleted = 1

                remaining.map { idx ->
                    async {
                        semaphore.withPermit {
                            val chunk = chunks[idx]
                            val chunkResult = translateChunkWithRetry(
                                chunk = chunk,
                                format = parsed.format,
                                settings = settings,
                            )
                            var shouldHotReload = false
                            var snapshotText: String? = null
                            var currentDone = 0
                            mutex.withLock {
                                translatedByCue.putAll(chunkResult)
                                completedCount += 1
                                currentDone = completedCount
                                if (currentDone - lastAttachedCompleted >= 2 && currentDone < totalChunks) {
                                    lastAttachedCompleted = currentDone
                                    shouldHotReload = true
                                    snapshotText = serializeNativeSubtitle(parsed, translatedByCue)
                                }
                            }
                            _popupState.value = AiTranslationPopupState.Translating(
                                completedChunks = currentDone,
                                totalChunks = totalChunks,
                                livePreviewActive = true,
                                sourceLabel = sourceLabel,
                            )
                            if (shouldHotReload && snapshotText != null) {
                                val updatedUri = AiSubtitlePreferencesRepository.writeSubtitleFile(
                                    cacheKey = "${cacheKey}_p$currentDone",
                                    ext = parsed.format,
                                    content = snapshotText!!,
                                )
                                if (updatedUri != null) {
                                    onAttachSubtitleUri(updatedUri)
                                }
                            }
                        }
                    }
                }.awaitAll()

                // 5. Persist final 100% translated Bahasa Melayu file to permanent disk cache & hot-swap cleanly
                val finalSerialized = serializeNativeSubtitle(parsed, translatedByCue)
                val finalUri = AiSubtitlePreferencesRepository.writeSubtitleFile(
                    cacheKey = cacheKey,
                    ext = parsed.format,
                    content = finalSerialized,
                )
                if (finalUri != null) {
                    onAttachSubtitleUri(finalUri)
                }

                _popupState.value = AiTranslationPopupState.Completed(
                    cueCount = parsed.cues.size,
                    fromCache = false,
                )
                scheduleAutoDismiss(3000L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeMsg = redactKey(e.message ?: "Terjemahan AI gagal.", settings.apiKey)
                _popupState.value = AiTranslationPopupState.Error(safeMsg)
                onFallbackOriginal()
                scheduleAutoDismiss(5500L)
            }
        }
    }

    suspend fun testConnection(settings: AiSubtitleSettings): Pair<Boolean, String> {
        if (!settings.isConfigured) {
            return false to "Sila masukkan API key terlebih dahulu."
        }
        return try {
            val reply = callLlmProvider(
                settings = settings,
                systemPrompt = "Return valid JSON only: {\"ok\":true}",
                userPrompt = "Ping",
                maxTokens = 24,
            )
            val ok = reply.contains("ok", ignoreCase = true)
            if (ok) {
                true to "Berjaya disambung ke ${settings.model}!"
            } else {
                true to "Disambung ke ${settings.model}"
            }
        } catch (e: Exception) {
            false to redactKey(e.message ?: "Gagal menyambung", settings.apiKey)
        }
    }

    private fun scheduleAutoDismiss(delayMs: Long) {
        dismissJob?.cancel()
        dismissJob = scope.launch {
            delay(delayMs)
            _popupState.value = AiTranslationPopupState.Hidden
        }
    }

    private suspend fun translateChunkWithRetry(
        chunk: NativeChunk,
        format: String,
        settings: AiSubtitleSettings,
    ): Map<Int, String> {
        var lastErr: Exception? = null
        for (attempt in 0..2) {
            try {
                val raw = callLlmProvider(
                    settings = settings,
                    systemPrompt = buildMalaySystemPrompt(format),
                    userPrompt = buildChunkUserJson(chunk),
                    maxTokens = (chunk.targets.size * 110).coerceIn(1800, 8192),
                )
                return parseTranslationJson(raw, chunk.targets)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                val retryable = e.message?.contains("429") == true ||
                    e.message?.contains("50") == true ||
                    e.message?.contains("timeout", ignoreCase = true) == true
                if (!retryable || attempt == 2) throw e
                delay(800L * (1 shl attempt))
            }
        }
        throw lastErr ?: IllegalStateException("Translation chunk failed")
    }

    private suspend fun callLlmProvider(
        settings: AiSubtitleSettings,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
    ): String {
        val apiKey = settings.apiKey.trim()
        val model = settings.model.trim().ifEmpty {
            if (settings.provider == AiTranslateProvider.GEMINI) "gemini-2.5-flash" else "gpt-4o-mini"
        }

        return when (settings.provider) {
            AiTranslateProvider.GEMINI -> {
                val isVertexKey = apiKey.startsWith("AQ.")
                val base = settings.baseUrl.trim().trimEnd('/').ifEmpty {
                    if (isVertexKey) {
                        "https://aiplatform.googleapis.com/v1/publishers/google"
                    } else {
                        "https://generativelanguage.googleapis.com/v1beta"
                    }
                }
                val modelPath = if (model.startsWith("models/")) model else "models/$model"
                val headers = mutableMapOf("Content-Type" to "application/json")
                val url = if (isVertexKey) {
                    "$base/$modelPath:generateContent?key=${encodeQueryParam(apiKey)}"
                } else {
                    headers["x-goog-api-key"] = apiKey
                    "$base/$modelPath:generateContent"
                }

                val payload = buildJsonObject {
                    put("systemInstruction", buildJsonObject {
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", systemPrompt) })
                        })
                    })
                    put("contents", buildJsonArray {
                        add(buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray {
                                add(buildJsonObject { put("text", userPrompt) })
                            })
                        })
                    })
                    put("generationConfig", buildJsonObject {
                        put("temperature", 0.25)
                        put("maxOutputTokens", maxTokens)
                        put("responseMimeType", "application/json")
                        if (model.contains("gemini-2.5-flash", ignoreCase = true)) {
                            put("thinkingConfig", buildJsonObject { put("thinkingBudget", 0) })
                        }
                    })
                    put("safetySettings", buildJsonArray {
                        for (cat in listOf(
                            "HARM_CATEGORY_HARASSMENT",
                            "HARM_CATEGORY_HATE_SPEECH",
                            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                            "HARM_CATEGORY_DANGEROUS_CONTENT",
                        )) {
                            add(buildJsonObject {
                                put("category", cat)
                                put("threshold", "BLOCK_NONE")
                            })
                        }
                    })
                }.toString()

                val res = httpRequestRaw(
                    method = "POST",
                    url = url,
                    headers = headers,
                    body = payload,
                    maxResponseBodyBytes = 4 * 1024 * 1024,
                )
                if (res.status !in 200..299) {
                    val detail = extractErrorMessage(res.body) ?: "HTTP ${res.status}"
                    throw IllegalStateException("Gemini (${res.status}): $detail")
                }
                val root = json.parseToJsonElement(res.body).jsonObject
                val parts = root["candidates"]?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray
                parts?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalStateException("Gemini memulangkan respons kosong.")
            }

            AiTranslateProvider.OPENAI_COMPATIBLE -> {
                val inferredBase = when {
                    apiKey.startsWith("github_pat_") || apiKey.startsWith("ghp_") || apiKey.startsWith("gho_") ->
                        "https://models.github.ai/inference"
                    apiKey.startsWith("gsk_") -> "https://api.groq.com/openai/v1"
                    apiKey.startsWith("sk-or-") -> "https://openrouter.ai/api/v1"
                    else -> "https://api.openai.com/v1"
                }
                val base = settings.baseUrl.trim().trimEnd('/').ifEmpty { inferredBase }
                val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

                val payload = buildJsonObject {
                    put("model", model)
                    put("temperature", 0.25)
                    put("max_tokens", maxTokens)
                    put("response_format", buildJsonObject { put("type", "json_object") })
                    put("messages", buildJsonArray {
                        add(buildJsonObject {
                            put("role", "system")
                            put("content", systemPrompt)
                        })
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", userPrompt)
                        })
                    })
                }.toString()

                val res = httpRequestRaw(
                    method = "POST",
                    url = endpoint,
                    headers = mapOf(
                        "Content-Type" to "application/json",
                        "Authorization" to "Bearer $apiKey",
                    ),
                    body = payload,
                    maxResponseBodyBytes = 4 * 1024 * 1024,
                )
                if (res.status !in 200..299) {
                    val detail = extractErrorMessage(res.body) ?: "HTTP ${res.status}"
                    throw IllegalStateException("AI API (${res.status}): $detail")
                }
                val root = json.parseToJsonElement(res.body).jsonObject
                root["choices"]?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonObject
                    ?.get("content")?.jsonPrimitive?.contentOrNull
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalStateException("AI API memulangkan respons kosong.")
            }
        }
    }

    private fun buildMalaySystemPrompt(format: String): String =
        """
        Anda ialah pengarah lokalisasi sari kata profesional Malaysia (standard Netflix Malaysia / pawagam Malaysia).
        Terjemahkan sari kata dari apa jua bahasa sumber ke dalam Bahasa Melayu (Malaysia) yang semula jadi, santai/tepat mengikut konteks, dan beremosi.

        PERATURAN WAJIB BAHASA MELAYU MALAYSIA:
        1. Guna Bahasa Melayu Malaysia semula jadi — JANGAN guna bahasa kaku atau terjemahan literal perkataan demi perkataan.
        2. DILARANG KERAS guna perkataan Indonesia seperti: nggak, gak, banget, kayak, gimana, gue, lo, ngomong, bikin, rumah sakit, kantor, mobil, udah, doang, beneran, cowok, cewek, ngapain, sih, dong, deh, kok, kalian, polisi, telepon. Guna padanan Malaysia: tak/tidak, sangat/betul, macam, macam mana, aku/kau atau saya/awak, cakap, buat, hospital, pejabat, kereta, dah/sudah, je/sahaja, betul ke, lelaki/perempuan, buat apa, korang, polis, telefon.
        3. Kekalkan konsistensi kata ganti nama & hierarki watak (kawan rapat: aku/kau, sopan: saya/awak, formal/ketua/orang tua: saya/tuan/puan/encik/abang/kakak/pak cik).
        4. Terjemahkan peribahasa, slanga, sindiran, jenaka, ugutan, dan kesan bunyi ([...], (...)) dengan makna & impak emosi sebenar.
        5. Kekalkan semua tag gaya (${format.uppercase()}: <i>, <b>, {\an8}, {\i1}, \N, tanda sempang dialog "- ").
        6. JANGAN gabung, pecah, atau langkau mana-mana baris cue.

        Pulangkan JSON sah SAHAJA tanpa teks lain:
        {"translations":[{"id":<nombor id tepat>,"text":"<teks Bahasa Melayu>"}]}
        """.trimIndent()

    private fun buildChunkUserJson(chunk: NativeChunk): String =
        buildJsonObject {
            put("previousContextReadOnly", buildJsonArray {
                chunk.prev.forEach { cue ->
                    add(buildJsonObject {
                        put("id", cue.index)
                        put("text", cue.text)
                    })
                }
            })
            put("targetCuesToTranslate", buildJsonArray {
                chunk.targets.forEach { cue ->
                    add(buildJsonObject {
                        put("id", cue.index)
                        put("text", cue.text)
                    })
                }
            })
            put("followingContextReadOnly", buildJsonArray {
                chunk.next.forEach { cue ->
                    add(buildJsonObject {
                        put("id", cue.index)
                        put("text", cue.text)
                    })
                }
            })
        }.toString()

    private fun parseTranslationJson(raw: String, targets: List<NativeCue>): Map<Int, String> {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        val slice = if (start >= 0 && end > start) cleaned.substring(start, end + 1) else cleaned

        val root = json.parseToJsonElement(slice).jsonObject
        val arr: JsonArray = root["translations"]?.jsonArray ?: JsonArray(emptyList())
        val map = mutableMapOf<Int, String>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val id = obj["id"]?.jsonPrimitive?.intOrNull
                ?: obj["id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                ?: continue
            val text = obj["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            map[id] = text
        }
        // Keep original text for any cue omitted by model so cue count & timestamps always remain valid
        for (cue in targets) {
            if (!map.containsKey(cue.index)) {
                map[cue.index] = cue.text
            }
        }
        return map
    }

    private fun extractErrorMessage(body: String): String? =
        runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                ?: root["message"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()

    private fun redactKey(msg: String, key: String): String {
        var clean = msg
        if (key.length >= 6) clean = clean.replace(key, "[REDACTED]")
        return clean.take(220)
    }

    private fun encodeQueryParam(value: String): String =
        buildString {
            for (ch in value) {
                if (ch.isLetterOrDigit() || ch in "-_.~") append(ch)
                else {
                    val bytes = ch.toString().encodeToByteArray()
                    for (b in bytes) {
                        append('%')
                        append((b.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
                    }
                }
            }
        }
}

// --- Lightweight format-preserving subtitle parser/serializer for SRT, WebVTT, ASS/SSA ---

private data class NativeCue(
    val index: Int,
    val id: String,
    val startTime: String,
    val endTime: String,
    val startMs: Long,
    val settings: String?,
    val assPrefix: String?,
    val text: String,
)

private sealed interface NativeAssRecord {
    data class Raw(val line: String) : NativeAssRecord
    data class Dialogue(val cueIndex: Int) : NativeAssRecord
}

private data class NativeParsedSubtitle(
    val format: String, // "srt" | "vtt" | "ass" | "ssa"
    val header: String,
    val assLines: List<NativeAssRecord> = emptyList(),
    val cues: List<NativeCue>,
)

private data class NativeChunk(
    val prev: List<NativeCue>,
    val targets: List<NativeCue>,
    val next: List<NativeCue>,
)

private fun guessSubtitleExtension(url: String): String {
    val clean = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
        clean.endsWith(".vtt") || clean.endsWith(".webvtt") -> "vtt"
        clean.endsWith(".ass") -> "ass"
        clean.endsWith(".ssa") -> "ssa"
        else -> "srt"
    }
}

private val srtTimingRegex =
    Regex("""^(\d{1,2}:\d{2}:\d{2}[,.]\d{1,3})\s*-->\s*(\d{1,2}:\d{2}:\d{2}[,.]\d{1,3})(.*)$""")
private val vttTimingRegex =
    Regex("""^((?:\d{1,2}:)?\d{2}:\d{2}\.\d{1,3})\s*-->\s*((?:\d{1,2}:)?\d{2}:\d{2}\.\d{1,3})(.*)$""")

private fun parseTimeMs(raw: String): Long {
    val clean = raw.trim()
    val hms = Regex("""^(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})$""").matchEntire(clean)
    if (hms != null) {
        val h = hms.groupValues[1].toLong()
        val m = hms.groupValues[2].toLong()
        val s = hms.groupValues[3].toLong()
        val ms = hms.groupValues[4].padEnd(3, '0').toLong()
        return ((h * 60 + m) * 60 + s) * 1000L + ms
    }
    val msOnly = Regex("""^(\d{2}):(\d{2})[,.](\d{1,3})$""").matchEntire(clean)
    if (msOnly != null) {
        val m = msOnly.groupValues[1].toLong()
        val s = msOnly.groupValues[2].toLong()
        val ms = msOnly.groupValues[3].padEnd(3, '0').toLong()
        return (m * 60 + s) * 1000L + ms
    }
    val ass = Regex("""^(\d+):(\d{2}):(\d{2})\.(\d{1,2})$""").matchEntire(clean)
    if (ass != null) {
        val h = ass.groupValues[1].toLong()
        val m = ass.groupValues[2].toLong()
        val s = ass.groupValues[3].toLong()
        val cs = ass.groupValues[4].padEnd(2, '0').toLong()
        return ((h * 60 + m) * 60 + s) * 1000L + cs * 10L
    }
    return 0L
}

private fun parseNativeSubtitle(raw: String, extHint: String): NativeParsedSubtitle {
    val text = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
    val trimmed = text.trimStart()
    val format = when {
        trimmed.startsWith("WEBVTT", ignoreCase = true) -> "vtt"
        trimmed.contains("[Script Info]", ignoreCase = true) ||
            Regex("""(?m)^Dialogue:\s*\d+,""").containsMatchIn(trimmed) ->
            if (trimmed.contains("[V4 Styles]", ignoreCase = true) &&
                !trimmed.contains("[V4+ Styles]", ignoreCase = true)
            ) "ssa" else "ass"
        else -> extHint
    }

    return when (format) {
        "vtt" -> parseNativeVtt(text)
        "ass", "ssa" -> parseNativeAss(text, format)
        else -> parseNativeSrt(text)
    }
}

private fun parseNativeSrt(text: String): NativeParsedSubtitle {
    val lines = text.split('\n')
    val cues = mutableListOf<NativeCue>()
    var i = 0
    while (i < lines.size) {
        while (i < lines.size && lines[i].isBlank()) i++
        if (i >= lines.size) break
        var cueId = ""
        var timingIdx = i
        if (!srtTimingRegex.matches(lines[i].trim())) {
            if (i + 1 < lines.size && srtTimingRegex.matches(lines[i + 1].trim())) {
                cueId = lines[i].trim()
                timingIdx = i + 1
            } else {
                i++
                continue
            }
        }
        val m = srtTimingRegex.matchEntire(lines[timingIdx].trim()) ?: run {
            i = timingIdx + 1
            continue
        }
        val start = m.groupValues[1]
        val end = m.groupValues[2]
        val settings = m.groupValues[3].trim().takeIf { it.isNotEmpty() }
        val body = mutableListOf<String>()
        var j = timingIdx + 1
        while (j < lines.size && lines[j].isNotBlank()) {
            if (j + 1 < lines.size && lines[j].trim().all(Char::isDigit) && srtTimingRegex.matches(lines[j + 1].trim())) {
                break
            }
            if (srtTimingRegex.matches(lines[j].trim())) break
            body.add(lines[j])
            j++
        }
        val idx = cues.size + 1
        cues.add(
            NativeCue(
                index = idx,
                id = cueId.ifEmpty { idx.toString() },
                startTime = start,
                endTime = end,
                startMs = parseTimeMs(start),
                settings = settings,
                assPrefix = null,
                text = body.joinToString("\n"),
            ),
        )
        i = j
    }
    return NativeParsedSubtitle(format = "srt", header = "", cues = cues)
}

private fun parseNativeVtt(text: String): NativeParsedSubtitle {
    val blocks = text.split(Regex("""\n{2,}"""))
    val headers = mutableListOf<String>()
    val cues = mutableListOf<NativeCue>()
    var seenCue = false

    for (rawBlock in blocks) {
        val block = rawBlock.trimEnd()
        if (block.isBlank()) continue
        val lines = block.split('\n')
        val first = lines[0].trim()
        if (!seenCue && (first.startsWith("WEBVTT", true) || first.startsWith("STYLE", true) ||
                first.startsWith("REGION", true) || first.startsWith("NOTE", true))
        ) {
            headers.add(block)
            continue
        }
        if (first.startsWith("NOTE", true) || first.startsWith("STYLE", true)) continue

        var cueId = ""
        val timingIdx = when {
            vttTimingRegex.matches(first) -> 0
            lines.size >= 2 && vttTimingRegex.matches(lines[1].trim()) -> {
                cueId = first
                1
            }
            else -> {
                if (!seenCue) headers.add(block)
                continue
            }
        }
        val m = vttTimingRegex.matchEntire(lines[timingIdx].trim()) ?: continue
        seenCue = true
        val start = m.groupValues[1]
        val end = m.groupValues[2]
        val settings = m.groupValues[3].trim().takeIf { it.isNotEmpty() }
        val idx = cues.size + 1
        cues.add(
            NativeCue(
                index = idx,
                id = cueId.ifEmpty { idx.toString() },
                startTime = start,
                endTime = end,
                startMs = parseTimeMs(start),
                settings = settings,
                assPrefix = null,
                text = lines.drop(timingIdx + 1).joinToString("\n"),
            ),
        )
    }
    return NativeParsedSubtitle(
        format = "vtt",
        header = if (headers.isNotEmpty()) headers.joinToString("\n\n") else "WEBVTT",
        cues = cues,
    )
}

private fun parseNativeAss(text: String, format: String): NativeParsedSubtitle {
    val lines = text.split('\n')
    val records = mutableListOf<NativeAssRecord>()
    val cues = mutableListOf<NativeCue>()
    var fields = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
    var inEvents = false

    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.equals("[Events]", ignoreCase = true)) {
            inEvents = true
            records.add(NativeAssRecord.Raw(line))
            continue
        }
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            inEvents = false
            records.add(NativeAssRecord.Raw(line))
            continue
        }
        if (inEvents && trimmed.startsWith("Format:", ignoreCase = true)) {
            fields = trimmed.substringAfter(':').split(',').map { it.trim().lowercase() }
            records.add(NativeAssRecord.Raw(line))
            continue
        }
        if (inEvents && trimmed.startsWith("Dialogue:", ignoreCase = true)) {
            val colonIdx = line.indexOf(':')
            val descriptor = line.substring(0, colonIdx + 1)
            val rest = line.substring(colonIdx + 1)
            val space = if (rest.startsWith(" ")) " " else ""
            val payload = if (space.isNotEmpty()) rest.substring(1) else rest
            val textCol = fields.indexOf("text").takeIf { it >= 0 } ?: 9
            val parts = mutableListOf<String>()
            var cursor = 0
            for (col in 0 until textCol) {
                val comma = payload.indexOf(',', cursor)
                if (comma < 0) break
                parts.add(payload.substring(cursor, comma))
                cursor = comma + 1
            }
            if (parts.size == textCol) {
                val startIdx = fields.indexOf("start").takeIf { it >= 0 } ?: 1
                val endIdx = fields.indexOf("end").takeIf { it >= 0 } ?: 2
                val start = parts.getOrNull(startIdx)?.trim() ?: "0:00:00.00"
                val end = parts.getOrNull(endIdx)?.trim() ?: "0:00:00.00"
                val prefix = "$descriptor$space${parts.joinToString(",")},"
                val idx = cues.size + 1
                cues.add(
                    NativeCue(
                        index = idx,
                        id = idx.toString(),
                        startTime = start,
                        endTime = end,
                        startMs = parseTimeMs(start),
                        settings = null,
                        assPrefix = prefix,
                        text = payload.substring(cursor),
                    ),
                )
                records.add(NativeAssRecord.Dialogue(idx))
                continue
            }
        }
        records.add(NativeAssRecord.Raw(line))
    }
    return NativeParsedSubtitle(format = format, header = "", assLines = records, cues = cues)
}

private fun serializeNativeSubtitle(
    parsed: NativeParsedSubtitle,
    translatedByCue: Map<Int, String>,
): String = when (parsed.format) {
    "vtt" -> {
        val body = parsed.cues.joinToString("\n\n") { cue ->
            val settings = cue.settings?.let { " $it" }.orEmpty()
            val timing = "${cue.startTime} --> ${cue.endTime}$settings"
            val text = translatedByCue[cue.index] ?: cue.text
            if (cue.id != cue.index.toString()) "${cue.id}\n$timing\n$text" else "$timing\n$text"
        }
        "${parsed.header.ifBlank { "WEBVTT" }}\n\n$body\n"
    }

    "ass", "ssa" -> {
        val cueMap = parsed.cues.associateBy { it.index }
        parsed.assLines.joinToString("\n") { rec ->
            when (rec) {
                is NativeAssRecord.Raw -> rec.line
                is NativeAssRecord.Dialogue -> {
                    val cue = cueMap[rec.cueIndex]
                    if (cue == null) "" else {
                        val txt = (translatedByCue[cue.index] ?: cue.text).replace("\n", "\\N")
                        "${cue.assPrefix.orEmpty()}$txt"
                    }
                }
            }
        }
    }

    else -> {
        parsed.cues.joinToString("\n\n") { cue ->
            val settings = cue.settings?.let { " $it" }.orEmpty()
            val text = translatedByCue[cue.index] ?: cue.text
            "${cue.id}\n${cue.startTime} --> ${cue.endTime}$settings\n$text"
        } + "\n"
    }
}

private fun buildContextualChunks(
    cues: List<NativeCue>,
    chunkSize: Int,
    overlap: Int,
): List<NativeChunk> {
    val chunks = mutableListOf<NativeChunk>()
    var start = 0
    while (start < cues.size) {
        val end = minOf(cues.size, start + chunkSize)
        chunks.add(
            NativeChunk(
                prev = cues.subList(maxOf(0, start - overlap), start),
                targets = cues.subList(start, end),
                next = cues.subList(end, minOf(cues.size, end + overlap)),
            ),
        )
        start = end
    }
    return chunks
}

private fun findChunkIndexForPosition(chunks: List<NativeChunk>, positionMs: Long): Int {
    if (positionMs <= 0L || chunks.isEmpty()) return 0
    for (i in chunks.indices) {
        val lastCue = chunks[i].targets.lastOrNull() ?: continue
        if (lastCue.startMs >= positionMs) return i
    }
    return 0
}

private fun stableHashHex(input: String): String {
    var h1 = 0x811c9dc5u
    var h2 = 0x9e3779b9u
    for (ch in input) {
        val c = ch.code.toUInt()
        h1 = (h1 xor c) * 0x01000193u
        h2 = (h2 xor (c + 0x7fu)) * 0x85ebca6bu
    }
    return h1.toString(16).padStart(8, '0') + h2.toString(16).padStart(8, '0')
}
