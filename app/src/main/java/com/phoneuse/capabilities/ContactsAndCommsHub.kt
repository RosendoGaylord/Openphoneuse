package com.phoneuse.capabilities

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.phoneuse.screenintel.CrossScriptMatcher
import com.phoneuse.screenintel.SpokenNumberNormalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

@Serializable
data class ContactAliasEntry(
    val alias: String,
    val contactName: String,
    val phoneNumber: String,
)

/**
 * Local VIP Contact Aliases + `ACTION_DIAL` hub (zero restricted `READ_CONTACTS` / `CALL_PHONE`
 * permissions added to the manifest, keeping installs clean across OxygenOS / One UI / Play Protect).
 *
 * Uses [CrossScriptMatcher] so Bengali/Hindi/English spoken names resolve seamlessly to saved numbers,
 * feeding straight into `fast_whatsapp_message`, `fast_sms`, or `dial`.
 */
object ContactsAndCommsHub {
    private const val PREFS_NAME = "luimas_contact_aliases_prefs"
    private const val KEY_ALIASES = "aliases_json"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun canonicalAliasKey(raw: String): String =
        raw.trim().lowercase(Locale.ROOT).replace(Regex("""[^\p{L}\p{N}\u0980-\u09FF\u0900-\u097F]+"""), "")

    fun normalizePhone(raw: String): String {
        val fromWords = SpokenNumberNormalizer.extractPhoneDigits(raw)
        val candidate = if (fromWords.isNotBlank()) fromWords else raw.filter { it.isDigit() || it == '+' }
        return candidate.takeIf { Regex("""\+?[0-9]{6,15}""").matches(it) }.orEmpty()
    }

    fun listAliases(context: Context): List<ContactAliasEntry> {
        val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ALIASES, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<ContactAliasEntry>>(raw) }.getOrDefault(emptyList())
    }

    fun saveAlias(context: Context, alias: String, contactName: String, rawNumber: String): ContactAliasEntry? {
        val key = canonicalAliasKey(alias)
        val phone = normalizePhone(rawNumber)
        if (key.isBlank() || phone.isBlank()) return null
        val entry = ContactAliasEntry(key, contactName.trim().ifBlank { alias.trim() }, phone)
        val updated = listAliases(context).filterNot { it.alias == key } + entry
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ALIASES, json.encodeToString(updated)).apply()
        return entry
    }

    fun removeAlias(context: Context, alias: String): Boolean {
        val key = canonicalAliasKey(alias)
        val cur = listAliases(context)
        val next = cur.filterNot { it.alias == key }
        if (next.size == cur.size) return false
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ALIASES, json.encodeToString(next)).apply()
        return true
    }

    fun findContact(context: Context, query: String): ContactAliasEntry? {
        val clean = query.trim()
        if (clean.isBlank()) return null
        val asPhone = normalizePhone(clean)
        if (asPhone.length >= 7) {
            return ContactAliasEntry(canonicalAliasKey(asPhone), clean, asPhone)
        }
        val all = listAliases(context)
        if (all.isEmpty()) return null
        val key = canonicalAliasKey(clean)
        all.firstOrNull { it.alias == key || it.contactName.equals(clean, ignoreCase = true) }?.let { return it }
        val ranked = CrossScriptMatcher.rankCandidates(
            clean,
            all.map { it.alias to it.contactName },
            minScore = 0.65f,
        ).firstOrNull() ?: return null
        return all.firstOrNull { it.alias == ranked.id }
    }

    fun openDialer(context: Context, queryOrNumber: String): Pair<Boolean, String> {
        val match = findContact(context, queryOrNumber)
            ?: return false to "No saved contact or valid phone number found for '$queryOrNumber'."
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(match.phoneNumber)}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
        return ok to if (ok) "Opened dialer for ${match.contactName} (${match.phoneNumber})." else "Could not open dialer."
    }
}
