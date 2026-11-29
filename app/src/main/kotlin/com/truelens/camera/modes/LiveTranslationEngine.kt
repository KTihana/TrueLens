package com.truelens.camera.modes

import android.graphics.RectF
import android.util.Log
import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class TranslatedTextBlock(
    val originalText: String,
    val translatedText: String,
    val normalizedBox: RectF
)

data class LiveTranslationState(
    val sourceLanguageCode: String,
    val sourceLanguageLabel: String,
    val targetLanguageCode: String,
    val targetLanguageLabel: String,
    val fullTranslatedText: String = "",
    val blocks: List<TranslatedTextBlock> = emptyList(),
    val isDownloadingModel: Boolean = false,
    val isSameLanguage: Boolean = false,
    val errorMessage: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class LanguageOption(
    val code: String,
    val shortCode: String,
    val displayName: String
)

/**
 * 100% On-Device In-App Live Camera Translation Engine powered by Google ML Kit
 * Language Identification + On-Device Translation (59 languages, zero browser redirects!).
 *
 * Automatically identifies foreign text in the viewfinder, downloads the compact on-device
 * translation model once in the background if needed, and streams live translated text blocks
 * + bounding boxes directly onto the TrueLens viewfinder & inspector sheet.
 */
class LiveTranslationEngine {

    private val languageIdentifier by lazy {
        val opts = LanguageIdentificationOptions.Builder()
            .setConfidenceThreshold(0.45f)
            .build()
        LanguageIdentification.getClient(opts)
    }

    private val translators = ConcurrentHashMap<String, Translator>()
    private val readyModels = ConcurrentHashMap.newKeySet<String>()
    private val downloadingModels = ConcurrentHashMap.newKeySet<String>()
    private val translationCache = LruCache<String, String>(96)
    private val requestSeq = AtomicLong(0L)

    companion object {
        private const val TAG = "TrueLensTranslate"

        val TARGET_LANGUAGES: List<LanguageOption> = listOf(
            LanguageOption(TranslateLanguage.ENGLISH, "EN", "English"),
            LanguageOption(TranslateLanguage.CROATIAN, "HR", "Hrvatski"),
            LanguageOption(TranslateLanguage.GERMAN, "DE", "Deutsch"),
            LanguageOption(TranslateLanguage.SPANISH, "ES", "Español"),
            LanguageOption(TranslateLanguage.FRENCH, "FR", "Français"),
            LanguageOption(TranslateLanguage.ITALIAN, "IT", "Italiano"),
            LanguageOption(TranslateLanguage.PORTUGUESE, "PT", "Português"),
            LanguageOption(TranslateLanguage.POLISH, "PL", "Polski"),
            LanguageOption(TranslateLanguage.DUTCH, "NL", "Nederlands"),
            LanguageOption(TranslateLanguage.TURKISH, "TR", "Türkçe"),
            LanguageOption(TranslateLanguage.RUSSIAN, "RU", "Русский"),
            LanguageOption(TranslateLanguage.JAPANESE, "JA", "日本語"),
            LanguageOption(TranslateLanguage.KOREAN, "KO", "한국어"),
            LanguageOption(TranslateLanguage.CHINESE, "ZH", "中文"),
            LanguageOption(TranslateLanguage.ARABIC, "AR", "العربية")
        )

        fun defaultTargetLanguage(): String {
            val sys = Locale.getDefault().language.lowercase(Locale.US)
            val mapped = TranslateLanguage.fromLanguageTag(sys)
            return mapped ?: TranslateLanguage.ENGLISH
        }

        fun languageShortLabel(code: String): String {
            return TARGET_LANGUAGES.firstOrNull { it.code == code }?.shortCode
                ?: code.uppercase(Locale.US).take(3)
        }

        fun languageDisplayName(code: String): String {
            return TARGET_LANGUAGES.firstOrNull { it.code == code }?.displayName
                ?: try {
                    Locale.forLanguageTag(code).displayLanguage.replaceFirstChar { it.uppercase() }
                } catch (_: Exception) {
                    code.uppercase(Locale.US)
                }
        }
    }

    /**
     * Automatically identifies the language of [detected] and translates both the full text
     * and every individual spatial [LiveTextBlock] into [targetLangCode] right inside the app!
     */
    fun translateDetectedText(
        detected: DetectedLiveText,
        targetLangCode: String,
        forceTranslateEvenIfSame: Boolean = false,
        onResult: (LiveTranslationState) -> Unit
    ) {
        val sample = detected.fullText.trim()
        if (sample.length < 3) return
        val reqId = requestSeq.incrementAndGet()
        val safeTarget = TranslateLanguage.fromLanguageTag(targetLangCode) ?: TranslateLanguage.ENGLISH

        languageIdentifier.identifyLanguage(sample.take(280))
            .addOnSuccessListener { rawCode ->
                if (reqId != requestSeq.get()) return@addOnSuccessListener
                val srcCode = if (rawCode == "und") null else TranslateLanguage.fromLanguageTag(rawCode)
                if (srcCode == null) {
                    // Could not confidently identify language (e.g., pure numbers/codes)
                    return@addOnSuccessListener
                }
                if (srcCode == safeTarget && !forceTranslateEvenIfSame) {
                    onResult(
                        LiveTranslationState(
                            sourceLanguageCode = srcCode,
                            sourceLanguageLabel = languageShortLabel(srcCode),
                            targetLanguageCode = safeTarget,
                            targetLanguageLabel = languageShortLabel(safeTarget),
                            fullTranslatedText = detected.fullText,
                            isSameLanguage = true
                        )
                    )
                    return@addOnSuccessListener
                }

                translateWithPair(
                    reqId = reqId,
                    detected = detected,
                    srcCode = srcCode,
                    targetCode = safeTarget,
                    onResult = onResult
                )
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Language ID failed: ${e.message}")
            }
    }

    private fun translateWithPair(
        reqId: Long,
        detected: DetectedLiveText,
        srcCode: String,
        targetCode: String,
        onResult: (LiveTranslationState) -> Unit
    ) {
        val pairKey = "${srcCode}_to_${targetCode}"
        val translator = translators.getOrPut(pairKey) {
            val opts = TranslatorOptions.Builder()
                .setSourceLanguage(srcCode)
                .setTargetLanguage(targetCode)
                .build()
            Translation.getClient(opts)
        }

        // Fast path: if already cached in memory and model ready, return immediately with ZERO flicker!
        val fullCacheKey = "$pairKey|${detected.fullText}"
        val cachedFull = translationCache.get(fullCacheKey)
        if (cachedFull != null && readyModels.contains(pairKey)) {
            val cachedBlocks = detected.blocks.mapNotNull { blk ->
                val tb = translationCache.get("$pairKey|${blk.text}") ?: return@mapNotNull null
                TranslatedTextBlock(blk.text, tb, blk.normalizedBox)
            }
            if (cachedBlocks.size == detected.blocks.size) {
                onResult(
                    LiveTranslationState(
                        sourceLanguageCode = srcCode,
                        sourceLanguageLabel = languageShortLabel(srcCode),
                        targetLanguageCode = targetCode,
                        targetLanguageLabel = languageShortLabel(targetCode),
                        fullTranslatedText = cachedFull,
                        blocks = cachedBlocks,
                        isDownloadingModel = false,
                        isSameLanguage = false
                    )
                )
                return
            }
        }

        if (!readyModels.contains(pairKey)) {
            onResult(
                LiveTranslationState(
                    sourceLanguageCode = srcCode,
                    sourceLanguageLabel = languageShortLabel(srcCode),
                    targetLanguageCode = targetCode,
                    targetLanguageLabel = languageShortLabel(targetCode),
                    isDownloadingModel = true
                )
            )
            if (downloadingModels.add(pairKey)) {
                val conditions = DownloadConditions.Builder().build() // Works on both Wi-Fi & mobile data!
                translator.downloadModelIfNeeded(conditions)
                    .addOnSuccessListener {
                        downloadingModels.remove(pairKey)
                        readyModels.add(pairKey)
                        executeBlockTranslations(reqId, pairKey, translator, detected, srcCode, targetCode, onResult)
                    }
                    .addOnFailureListener { e ->
                        downloadingModels.remove(pairKey)
                        Log.w(TAG, "Translation model download failed ($pairKey): ${e.message}")
                        onResult(
                            LiveTranslationState(
                                sourceLanguageCode = srcCode,
                                sourceLanguageLabel = languageShortLabel(srcCode),
                                targetLanguageCode = targetCode,
                                targetLanguageLabel = languageShortLabel(targetCode),
                                isDownloadingModel = false,
                                errorMessage = "Needs internet once to download ${languageShortLabel(srcCode)}→${languageShortLabel(targetCode)} pack"
                            )
                        )
                    }
            }
            return
        }

        executeBlockTranslations(reqId, pairKey, translator, detected, srcCode, targetCode, onResult)
    }

    private fun executeBlockTranslations(
        reqId: Long,
        pairKey: String,
        translator: Translator,
        detected: DetectedLiveText,
        srcCode: String,
        targetCode: String,
        onResult: (LiveTranslationState) -> Unit
    ) {
        val blocks = detected.blocks
        if (blocks.isEmpty()) {
            translator.translate(detected.fullText)
                .addOnSuccessListener { translated ->
                    translationCache.put("$pairKey|${detected.fullText}", translated)
                    if (reqId != requestSeq.get()) return@addOnSuccessListener
                    onResult(
                        LiveTranslationState(
                            sourceLanguageCode = srcCode,
                            sourceLanguageLabel = languageShortLabel(srcCode),
                            targetLanguageCode = targetCode,
                            targetLanguageLabel = languageShortLabel(targetCode),
                            fullTranslatedText = translated,
                            blocks = emptyList(),
                            isDownloadingModel = false
                        )
                    )
                }
            return
        }

        val results = arrayOfNulls<TranslatedTextBlock>(blocks.size)
        var remaining = blocks.size
        val lock = Any()

        fun finishIfDone() {
            val done: List<TranslatedTextBlock>?
            synchronized(lock) {
                remaining--
                done = if (remaining <= 0) results.filterNotNull() else null
            }
            if (done != null) {
                val combined = done.joinToString("\n") { it.translatedText }
                translationCache.put("$pairKey|${detected.fullText}", combined)
                if (reqId == requestSeq.get()) {
                    onResult(
                        LiveTranslationState(
                            sourceLanguageCode = srcCode,
                            sourceLanguageLabel = languageShortLabel(srcCode),
                            targetLanguageCode = targetCode,
                            targetLanguageLabel = languageShortLabel(targetCode),
                            fullTranslatedText = combined,
                            blocks = done,
                            isDownloadingModel = false
                        )
                    )
                }
            }
        }

        blocks.forEachIndexed { idx, blk ->
            val key = "$pairKey|${blk.text}"
            val cached = translationCache.get(key)
            if (cached != null) {
                results[idx] = TranslatedTextBlock(blk.text, cached, blk.normalizedBox)
                finishIfDone()
            } else {
                translator.translate(blk.text)
                    .addOnSuccessListener { out ->
                        translationCache.put(key, out)
                        results[idx] = TranslatedTextBlock(blk.text, out, blk.normalizedBox)
                        finishIfDone()
                    }
                    .addOnFailureListener {
                        results[idx] = TranslatedTextBlock(blk.text, blk.text, blk.normalizedBox)
                        finishIfDone()
                    }
            }
        }
    }

    fun release() {
        try { languageIdentifier.close() } catch (_: Exception) {}
        translators.values.forEach {
            try { it.close() } catch (_: Exception) {}
        }
        translators.clear()
    }
}
