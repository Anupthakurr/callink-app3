package com.callmind.ai.telecom

import android.content.Context
import java.util.Locale

/**
 * 100% on-device manual spam list.
 * Numbers are flagged ONLY when the user explicitly marks them as spam (no automatic heuristics).
 */
object SpamClassifier {
    data class SpamItem(
        val name: String,
        val number: String,
        val normalizedNumber: String,
        val lastTimestampMs: Long,
        val photoUri: String? = null,
    )

    private const val PREFS_NAME = "gocall_spam_prefs"
    private const val KEY_BLOCKED = "spam_numbers"

    fun getBlockedSet(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_BLOCKED, emptySet()).orEmpty().toSet()

    fun isSpam(rawNumber: String, blockedKeys: Set<String>): Boolean {
        val key = matchKey(rawNumber)
        return key.isNotEmpty() && key in blockedKeys
    }

    fun markSpam(context: Context, rawNumber: String) {
        val key = matchKey(rawNumber)
        if (key.isEmpty()) return
        val blocked = getBlockedSet(context).toMutableSet().apply { add(key) }
        prefs(context).edit().putStringSet(KEY_BLOCKED, blocked).apply()
    }

    fun unmarkSpam(context: Context, rawNumber: String) {
        val key = matchKey(rawNumber)
        if (key.isEmpty()) return
        val blocked = getBlockedSet(context).toMutableSet().apply { remove(key) }
        prefs(context).edit().putStringSet(KEY_BLOCKED, blocked).apply()
    }

    /** Returns only numbers explicitly marked as spam by the user. */
    fun buildSpamList(
        contacts: List<PhoneContacts.ContactEntry>,
        recents: List<PhoneContacts.RecentCallEntry>,
        blockedKeys: Set<String>,
    ): List<SpamItem> {
        if (blockedKeys.isEmpty()) return emptyList()
        val contactsByKey = contacts.associateBy { matchKey(it.number) }
        val recentsByKey = recents.groupBy { matchKey(it.number) }

        return blockedKeys.filter { it.isNotEmpty() }.map { key ->
            val contact = contactsByKey[key]
            val calls = recentsByKey[key].orEmpty()
            val sampleNumber = calls.firstOrNull()?.number ?: contact?.number ?: key
            val displayName = contact?.name ?: calls.firstOrNull()?.name ?: sampleNumber
            SpamItem(
                name = displayName,
                number = sampleNumber,
                normalizedNumber = PhoneContacts.normalizePhone(sampleNumber),
                lastTimestampMs = calls.maxOfOrNull { it.timestampMs } ?: 0L,
                photoUri = contact?.photoUri,
            )
        }.sortedWith(
            compareByDescending<SpamItem> { it.lastTimestampMs }
                .thenBy { it.name.lowercase(Locale.US) },
        )
    }

    fun filterSpam(items: List<SpamItem>, query: String): List<SpamItem> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return items
        val qDigits = q.filter { it.isDigit() }
        return items.filter { item ->
            item.name.lowercase(Locale.US).contains(q) ||
                item.number.lowercase(Locale.US).contains(q) ||
                (qDigits.isNotEmpty() && item.normalizedNumber.contains(qDigits))
        }
    }

    fun matchKey(rawNumber: String): String {
        val digits = rawNumber.filter { it.isDigit() }
        return if (digits.length >= 10) digits.takeLast(10) else digits
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
