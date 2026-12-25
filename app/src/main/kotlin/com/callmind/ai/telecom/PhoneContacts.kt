package com.callmind.ai.telecom

import android.content.Context
import android.provider.ContactsContract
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
