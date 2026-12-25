package com.callmind.ai.telecom

import android.content.Context
import android.provider.CallLog
import android.provider.ContactsContract
import com.callmind.ai.backend.CallRecord
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * On-device phone contacts reader with deduplication, starred sorting, and search filtering.
 * Everything stays strictly inside the phone — zero contacts are uploaded to any server.
 */
object PhoneContacts {
    data class ContactEntry(
        val id: String,
        val name: String,
        val number: String,
        val normalizedNumber: String,
        val label: String,
        val starred: Boolean,
        val photoUri: String? = null,
    )

    data class RecentCallEntry(
        val key: String,
        val name: String,
        val number: String,
        val normalizedNumber: String,
        val callType: String, // "incoming" | "outgoing" | "missed" | "rejected" | "ai"
        val timestampMs: Long,
        val durationSec: Long,
        val isAiCall: Boolean = false,
        val photoUri: String? = null,
    )

    fun loadAll(context: Context): List<ContactEntry> {
        val resolver = context.contentResolver
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
            ContactsContract.CommonDataKinds.Phone.STARRED,
            ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
        )
        val raw = mutableListOf<ContactEntry>()
        val seenKeys = HashSet<String>()

        runCatching {
            resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.STARRED} DESC, ${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC",
            )?.use { c ->
                val idIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val nameIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY)
                val numIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val typeIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
                val labelIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
                val starIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.STARRED)
                val photoIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)

                while (c.moveToNext()) {
                    val number = if (numIdx >= 0 && !c.isNull(numIdx)) c.getString(numIdx).trim() else ""
                    if (number.isEmpty()) continue
                    val normalized = normalizePhone(number)
                    if (normalized.isEmpty()) continue
                    val name = (if (nameIdx >= 0 && !c.isNull(nameIdx)) c.getString(nameIdx).trim() else "")
                        .ifEmpty { number }
                    val dedupeKey = "${name.lowercase(Locale.US)}|${dedupeSuffix(normalized)}"
                    if (!seenKeys.add(dedupeKey)) continue

                    val id = if (idIdx >= 0 && !c.isNull(idIdx)) c.getString(idIdx) else number
                    val type = if (typeIdx >= 0 && !c.isNull(typeIdx)) c.getInt(typeIdx) else ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                    val customLabel = if (labelIdx >= 0 && !c.isNull(labelIdx)) c.getString(labelIdx) else null
                    val typeLabel = ContactsContract.CommonDataKinds.Phone.getTypeLabel(context.resources, type, customLabel)
                        ?.toString()
                        ?.takeIf { it.isNotBlank() } ?: "Phone"
                    val starred = starIdx >= 0 && !c.isNull(starIdx) && c.getInt(starIdx) == 1
                    val photoUri = if (photoIdx >= 0 && !c.isNull(photoIdx)) c.getString(photoIdx) else null

                    raw += ContactEntry(
                        id = id,
                        name = name,
                        number = number,
                        normalizedNumber = normalized,
                        label = typeLabel,
                        starred = starred,
                        photoUri = photoUri,
                    )
                }
            }
        }
        return raw.sortedWith(
            compareByDescending<ContactEntry> { it.starred }
                .thenBy { it.name.lowercase(Locale.US) },
        )
    }

    fun filter(
        contacts: List<ContactEntry>,
        query: String,
        starredOnly: Boolean = false,
    ): List<ContactEntry> {
        val base = if (starredOnly) contacts.filter { it.starred } else contacts
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return base
        val qDigits = q.filter { it.isDigit() }
        return base.filter { c ->
            c.name.lowercase(Locale.US).contains(q) ||
                c.number.lowercase(Locale.US).contains(q) ||
                (qDigits.isNotEmpty() && c.normalizedNumber.contains(qDigits))
        }
    }

    fun normalizePhone(raw: String): String =
        raw.filter { it.isDigit() || it == '+' }.trim()

    fun loadSystemCallLog(context: Context, contacts: List<ContactEntry>, limit: Int = 120): List<RecentCallEntry> {
        val bySuffix = contacts.associateBy { dedupeSuffix(it.normalizedNumber) }
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
        )
        val out = mutableListOf<RecentCallEntry>()
        runCatching {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                val idIdx = c.getColumnIndex(CallLog.Calls._ID)
                val numIdx = c.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIdx = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeIdx = c.getColumnIndex(CallLog.Calls.TYPE)
                val dateIdx = c.getColumnIndex(CallLog.Calls.DATE)
                val durIdx = c.getColumnIndex(CallLog.Calls.DURATION)
                while (c.moveToNext() && out.size < limit) {
                    val number = if (numIdx >= 0 && !c.isNull(numIdx)) c.getString(numIdx).trim() else ""
                    if (number.isEmpty()) continue
                    val normalized = normalizePhone(number)
                    val matched = bySuffix[dedupeSuffix(normalized)]
                    val cachedName = if (nameIdx >= 0 && !c.isNull(nameIdx)) c.getString(nameIdx).trim() else ""
                    val name = matched?.name ?: cachedName.ifEmpty { number }
                    val rawType = if (typeIdx >= 0 && !c.isNull(typeIdx)) c.getInt(typeIdx) else CallLog.Calls.OUTGOING_TYPE
                    val type = when (rawType) {
                        CallLog.Calls.INCOMING_TYPE -> "incoming"
                        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                        CallLog.Calls.MISSED_TYPE -> "missed"
                        CallLog.Calls.REJECTED_TYPE -> "rejected"
                        else -> "outgoing"
                    }
                    val ts = if (dateIdx >= 0 && !c.isNull(dateIdx)) c.getLong(dateIdx) else 0L
                    val dur = if (durIdx >= 0 && !c.isNull(durIdx)) c.getLong(durIdx).coerceAtLeast(0L) else 0L
                    val id = if (idIdx >= 0 && !c.isNull(idIdx)) c.getString(idIdx) else "$number-$ts"
                    out += RecentCallEntry(
                        key = "sys_$id",
                        name = name,
                        number = number,
                        normalizedNumber = normalized,
                        callType = type,
                        timestampMs = ts,
                        durationSec = dur,
                        photoUri = matched?.photoUri,
                    )
                }
            }
        }
        return out
    }

    /**
     * Merges Android system call log entries with GoCall.AI's SQLite calls, tagging AI calls
     * and avoiding duplicate rows for the same call within a 90-second window.
     */
    fun mergeRecents(
        systemLog: List<RecentCallEntry>,
        appCalls: List<CallRecord>,
        contacts: List<ContactEntry>,
    ): List<RecentCallEntry> {
        val bySuffix = contacts.associateBy { dedupeSuffix(it.normalizedNumber) }
        val realAppCalls = appCalls.filter { it.direction != "test" && it.remoteNumber.isNotBlank() }
        val result = systemLog.toMutableList()
        val matchedAppIds = HashSet<String>()

        for (i in result.indices) {
            val sys = result[i]
            val sysSuffix = dedupeSuffix(sys.normalizedNumber)
            val match = realAppCalls.firstOrNull { app ->
                app.id !in matchedAppIds &&
                    dedupeSuffix(normalizePhone(app.remoteNumber)) == sysSuffix &&
                    kotlin.math.abs(parseIsoMs(app.createdAt) - sys.timestampMs) <= 90_000L
            }
            if (match != null) {
                matchedAppIds.add(match.id)
                if (match.mode == "ai") {
                    result[i] = sys.copy(isAiCall = true)
                }
            }
        }

        for (app in realAppCalls) {
            if (app.id in matchedAppIds) continue
            val norm = normalizePhone(app.remoteNumber)
            val matched = bySuffix[dedupeSuffix(norm)]
            val ts = parseIsoMs(app.createdAt)
            val durSec = (app.recordingDurationMs / 1000L).coerceAtLeast(0L)
            val type = when {
                app.disconnectCause == "rejected" -> "rejected"
                app.disconnectCause == "missed" -> "missed"
                app.direction == "incoming" -> "incoming"
                else -> "outgoing"
            }
            result += RecentCallEntry(
                key = "app_${app.id}",
                name = matched?.name ?: app.remoteNumber,
                number = app.remoteNumber,
                normalizedNumber = norm,
                callType = type,
                timestampMs = ts,
                durationSec = durSec,
                isAiCall = app.mode == "ai",
                photoUri = matched?.photoUri,
            )
        }
        return result.sortedByDescending { it.timestampMs }
    }

    fun filterRecents(recents: List<RecentCallEntry>, query: String): List<RecentCallEntry> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return recents
        val qDigits = q.filter { it.isDigit() }
        return recents.filter { r ->
            r.name.lowercase(Locale.US).contains(q) ||
                r.number.lowercase(Locale.US).contains(q) ||
                (qDigits.isNotEmpty() && r.normalizedNumber.contains(qDigits))
        }
    }

    fun formatCallDuration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0L)
        if (s == 0L) return ""
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val rem = s % 60L
        return when {
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${rem}s"
            else -> "${rem}s"
        }
    }

    fun formatRecentTime(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (timestampMs <= 0L) return ""
        val diffSec = ((nowMs - timestampMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "Just now"
            diffSec < 3600L -> "${diffSec / 60L}m ago"
            diffSec < 86_400L -> TIME_ONLY_FMT.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))
            else -> DATE_TIME_FMT.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))
        }
    }

    private fun parseIsoMs(iso: String): Long =
        runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)

    private val TIME_ONLY_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm")

    fun initialsFor(name: String): String {
        val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "#"
        val first = parts.first().firstOrNull { it.isLetterOrDigit() } ?: return "#"
        if (parts.size == 1) return first.uppercaseChar().toString()
        val second = parts.last().firstOrNull { it.isLetterOrDigit() }
        return if (second != null) "${first.uppercaseChar()}${second.uppercaseChar()}" else first.uppercaseChar().toString()
    }

    private fun dedupeSuffix(normalized: String): String {
        val digits = normalized.filter { it.isDigit() }
        return if (digits.length >= 10) digits.takeLast(10) else digits
    }
}
