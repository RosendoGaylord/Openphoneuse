package com.phoneuse.tinyasr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

/**
 * Pure Kotlin catalog & resolver for Telegram **TinyASR** (Apache 2.0) offline speech packs.
 *
 * Featured on-demand packs: **English (`en`)**, **Hindi (`hi`)**, **Bengali (`bn`)**.
 * Plus all 30+ additional language packs parsed live from official `models.json` so users can
 * download, switch, and delete any language they want.
 */
object TinyAsrCatalog {
    const val SUPPORTED_LIB_VERSION = 10
    const val MODELS_JSON_URL = "https://raw.githubusercontent.com/dkaraush/tinyasr/main/models.json"
    private const val HF_BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models"

    const val VAD_FILE = "silero_vad.onnx"
    const val VAD_URL = "$HF_BASE/silero_vad.onnx.gz"
    const val VAD_BYTES = 1_936_861L

    const val LID_FILE = "tinylid.bin"
    const val LID_URL = "$HF_BASE/tinylid.bin.gz"
    const val LID_BYTES = 3_877_996L

    const val PARA_FILE = "tinypar.tpar"
    const val PARA_URL = "$HF_BASE/tinypar.tpar.gz"
    const val PARA_BYTES = 714_826L

    val FEATURED_CODES = listOf("en", "hi", "bn")

    data class ModelEntry(
        val languages: List<String>,
        val url: String,
        val version: Int,
        val approxBytes: Long = 35_000_000L,
    ) {
        val fileName: String
            get() = url.substringAfterLast('/').removeSuffix(".gz").ifBlank { "model.tzf" }
    }

    data class LanguagePack(
        val code: String,
        val displayName: String,
        val nativeHint: String,
        val model: ModelEntry,
        val featured: Boolean,
    )

    val DEFAULT_ENTRIES: List<ModelEntry> = listOf(
        ModelEntry(listOf("en", "ru", "uk"), "$HF_BASE/en-ru-uk.tzf.gz", 10, 33_400_935L),
        ModelEntry(listOf("hi", "hi-Deva", "mr", "mr-Deva", "ur"), "$HF_BASE/hi-mr-ur.tzf.gz", 10, 31_845_582L),
        ModelEntry(listOf("bn"), "$HF_BASE/bn.tzf.gz", 10, 35_834_382L),
        ModelEntry(listOf("gu", "pa", "si", "or", "as"), "$HF_BASE/gu-bn-pa-si-or-as.tzf.gz", 10, 38_290_793L),
        ModelEntry(listOf("ta", "te", "kn", "ml"), "$HF_BASE/ta-te-kn-ml.tzf.gz", 10, 38_749_394L),
        ModelEntry(listOf("es", "it", "pt"), "$HF_BASE/en-es-it-pt.tzf.gz", 10, 32_201_841L),
        ModelEntry(listOf("fr", "de"), "$HF_BASE/fr-de.tzf.gz", 10, 32_274_593L),
        ModelEntry(listOf("ar"), "$HF_BASE/ar.tzf.gz", 10, 31_288_180L),
        ModelEntry(listOf("zh-Hans", "zh-Hant"), "$HF_BASE/zh.tzf.gz", 10, 37_248_428L),
        ModelEntry(listOf("ja"), "$HF_BASE/ja.tzf.gz", 10, 38_764_152L),
        ModelEntry(listOf("ko"), "$HF_BASE/ko.tzf.gz", 10, 37_771_646L),
        ModelEntry(listOf("id", "ms"), "$HF_BASE/id-ms.tzf.gz", 10, 31_307_736L),
        ModelEntry(listOf("fa"), "$HF_BASE/fa.tzf.gz", 10, 35_815_690L),
    )

    private val NATIVE_HINTS = mapOf(
        "en" to "English (+ru/uk)",
        "hi" to "हिन्दी (+mr/ur)",
        "bn" to "বাংলা",
        "mr" to "मराठी",
        "ur" to "اردو",
        "gu" to "ગુજરાતી",
        "pa" to "ਪੰਜਾਬੀ",
        "ta" to "தமிழ்",
        "te" to "తెలుగు",
        "kn" to "ಕನ್ನಡ",
        "ml" to "മലയാളം",
        "as" to "অসমীয়া",
        "or" to "ଓଡ଼ିଆ",
        "si" to "සිංහල",
        "ar" to "العربية",
        "es" to "Español",
        "fr" to "Français",
        "de" to "Deutsch",
        "ja" to "日本語",
        "ko" to "한국어",
        "zh" to "中文",
        "ru" to "Русский",
    )

    private val HELPER_IDS = setOf("tinylid", "tinypar", "silero-vad")

    fun parseModelsJson(raw: String): List<ModelEntry> {
        val arr: JsonArray = runCatching { Json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val langs = obj["languages"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: return@mapNotNull null
            val url = obj["model"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            val version = obj["version"]?.jsonPrimitive?.intOrNull ?: 0
            val defaultSize = DEFAULT_ENTRIES.firstOrNull { it.url == url }?.approxBytes ?: 35_000_000L
            ModelEntry(langs, url, version, defaultSize)
        }
    }

    /** Exact `resolve()` algorithm from TinyASR `INTEGRATION.md`. */
    fun resolve(entries: List<ModelEntry>, libVersion: Int = SUPPORTED_LIB_VERSION): LinkedHashMap<String, ModelEntry> {
        val best = LinkedHashMap<String, ModelEntry>()
        for (e in entries) {
            if (e.version > libVersion) continue
            for (rawCode in e.languages) {
                val code = rawCode.trim().replace('_', '-').lowercase(Locale.ROOT)
                if (code in HELPER_IDS || code.isEmpty()) continue
                val existing = best[code]
                if (existing == null || e.version > existing.version) {
                    best[code] = e
                }
            }
        }
        return best
    }

    /** Builds the UI pack list: Featured (`en`, `hi`, `bn`) first, then all other base languages alphabetically. */
    fun buildPacks(entries: List<ModelEntry>, libVersion: Int = SUPPORTED_LIB_VERSION): List<LanguagePack> {
        val resolved = resolve(entries, libVersion)
        val seenBase = HashSet<String>()
        val packs = mutableListOf<LanguagePack>()

        fun addFor(code: String, featured: Boolean) {
            val entry = resolved[code] ?: return
            val base = code.substringBefore('-')
            if (!seenBase.add(base)) return
            val label = runCatching {
                Locale.forLanguageTag(base).getDisplayLanguage(Locale.ENGLISH).replaceFirstChar { it.titlecase(Locale.ENGLISH) }
            }.getOrNull()?.takeIf { it.isNotBlank() && it != base } ?: base.uppercase(Locale.ENGLISH)
            val hint = NATIVE_HINTS[base] ?: if (entry.languages.size > 1) {
                "Shared: ${entry.languages.take(4).joinToString("/")}"
            } else base.uppercase(Locale.ENGLISH)
            packs += LanguagePack(
                code = base,
                displayName = label,
                nativeHint = hint,
                model = entry,
                featured = featured,
            )
        }

        FEATURED_CODES.forEach { addFor(it, featured = true) }
        resolved.keys.sorted().forEach { addFor(it, featured = false) }
        return packs
    }

    /** Only delete a `.tzf` file if no other kept language code still maps to it. */
    fun canDeleteFile(
        targetFileName: String,
        installedCodes: Set<String>,
        removingCode: String,
        resolved: Map<String, ModelEntry>,
    ): Boolean {
        val remaining = installedCodes - removingCode.lowercase(Locale.ROOT)
        return remaining.none { resolved[it]?.fileName == targetFileName }
    }

    fun formatMb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
}
