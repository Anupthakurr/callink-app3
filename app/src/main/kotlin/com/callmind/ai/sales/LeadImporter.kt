package com.callmind.ai.sales

import com.callmind.ai.telecom.SpamClassifier
import java.util.Locale

/**
 * Parses phone numbers and optional lead details from pasted text, `.csv`, `.txt`,
 * or `.vcf` vCard files. Automatically normalizes, deduplicates (by last-10-digit key),
 * flags invalid entries, and detects numbers on the local Spam list.
 */
object LeadImporter {
    const val MAX_IMPORT_BYTES = 5 * 1024 * 1024 // 5 MB limit for lead sheets
    const val MAX_LEADS_PER_IMPORT = 500

    val SUPPORTED_EXTENSIONS = setOf("csv", "txt", "vcf")

    data class ParsedLead(
        val name: String,
        val number: String,
        val matchKey: String,
        val note: String = "",
        val isSpam: Boolean = false,
    )

    data class ImportResult(
        val leads: List<ParsedLead>,
        val duplicateCount: Int,
        val invalidCount: Int,
        val spamCount: Int,
    )

    fun resolveExtension(fileName: String, mimeType: String? = null): String {
        val ext = fileName.trim().lowercase(Locale.US).substringAfterLast('.', "")
        if (ext in SUPPORTED_EXTENSIONS) return ext
        val mime = mimeType.orEmpty().lowercase(Locale.US).substringBefore(';').trim()
        return when (mime) {
            "text/csv", "application/csv", "text/comma-separated-values" -> "csv"
            "text/vcard", "text/x-vcard" -> "vcf"
            "text/plain" -> "txt"
            else -> ""
        }
    }

    fun parseFile(
        fileName: String,
        bytes: ByteArray,
        mimeType: String? = null,
        existingKeys: Set<String> = emptySet(),
        spamKeys: Set<String> = emptySet(),
    ): ImportResult {
        if (bytes.isEmpty()) throw IllegalArgumentException("File is empty.")
        if (bytes.size > MAX_IMPORT_BYTES) throw IllegalArgumentException("File exceeds 5 MB limit.")
        val ext = resolveExtension(fileName, mimeType)
        if (ext.isEmpty()) {
            throw IllegalArgumentException("Upload a .csv, .txt, or .vcf file (export Excel/Sheets as CSV).")
        }
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        return when (ext) {
            "vcf" -> parseVcf(text, existingKeys, spamKeys)
            "csv" -> parseCsv(text, existingKeys, spamKeys)
            else -> parseFreeText(text, existingKeys, spamKeys)
        }
    }

    /**
     * Parses pasted lines: plain numbers, comma/semicolon-separated numbers,
     * `Name, Number`, `Name - Number`, `Number, Name`, or pasted CSV columns.
     */
    fun parseFreeText(
        raw: String,
        existingKeys: Set<String> = emptySet(),
        spamKeys: Set<String> = emptySet(),
    ): ImportResult {
        val cleaned = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (cleaned.isEmpty()) return ImportResult(emptyList(), 0, 0, 0)
        val lines = cleaned.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // If it looks like multi-column CSV with a header row, route to CSV parser
        val firstLower = lines.first().lowercase(Locale.US)
        if (lines.size >= 2 && lines.first().contains(',') && HEADER_KEYWORDS.any { firstLower.contains(it) }) {
            return parseCsv(cleaned, existingKeys, spamKeys)
        }

        val collector = LeadCollector(existingKeys, spamKeys)
        for (line in lines) {
            if (collector.leads.size >= MAX_LEADS_PER_IMPORT) break
            // Handle semicolon/pipe/tab/comma multi-number lines (e.g. "9876543210, 9811122233")
            val parts = splitSimpleLine(line)
            if (parts.isEmpty()) continue
            val allPhoneLike = parts.size > 1 && parts.all { extractPhone(it) != null }
            if (allPhoneLike) {
                parts.forEach { collector.add(name = "", rawNumber = it, note = "") }
                continue
            }
            if (parts.size == 1) {
                // Could be "Rahul Sharma - +91 98765 43210" or "Rahul Sharma +919876543210"
                val match = INLINE_PHONE_REGEX.find(line)
                if (match != null) {
                    val num = match.value.trim()
                    val name = line.removeRange(match.range)
                        .trim(' ', '-', '—', ':', ',', ';', '|', '\t', '(', ')')
                    collector.add(name = name, rawNumber = num, note = "")
                } else {
                    collector.invalidCount++
                }
                continue
            }
            val phoneIdx = parts.indexOfFirst { extractPhone(it) != null }
            if (phoneIdx < 0) {
                collector.invalidCount++
                continue
            }
            val num = parts[phoneIdx]
            val others = parts.filterIndexed { idx, _ -> idx != phoneIdx }.map { it.trim() }.filter { it.isNotEmpty() }
            val name = others.firstOrNull().orEmpty()
            val note = others.drop(1).joinToString(" · ")
            collector.add(name = name, rawNumber = num, note = note)
        }
        return collector.build()
    }

    fun parseCsv(
        raw: String,
        existingKeys: Set<String> = emptySet(),
        spamKeys: Set<String> = emptySet(),
    ): ImportResult {
        val rows = parseCsvRows(raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n'))
            .filter { row -> row.any { it.isNotBlank() } }
        if (rows.isEmpty()) return ImportResult(emptyList(), 0, 0, 0)

        val firstRow = rows.first().map { it.trim() }
        val looksLikeHeader = firstRow.any { cell ->
            val low = cell.lowercase(Locale.US)
            HEADER_KEYWORDS.any { low == it || low.contains(it) }
        } && firstRow.none { extractPhone(it) != null }

        val headers = if (looksLikeHeader) firstRow else emptyList()
        val dataRows = if (looksLikeHeader) rows.drop(1) else rows
        if (dataRows.isEmpty()) return ImportResult(emptyList(), 0, 0, 0)

        val colCount = dataRows.maxOf { it.size }
        val phoneCol = detectPhoneColumn(headers, dataRows, colCount)
        val nameCol = detectNameColumn(headers, phoneCol)

        val collector = LeadCollector(existingKeys, spamKeys)
        for (row in dataRows) {
            if (collector.leads.size >= MAX_LEADS_PER_IMPORT) break
            val rawNum = row.getOrNull(phoneCol)?.trim().orEmpty()
            val fallbackNum = if (extractPhone(rawNum) != null) rawNum else row.firstOrNull { extractPhone(it) != null }.orEmpty()
            if (fallbackNum.isBlank()) {
                collector.invalidCount++
                continue
            }
            val name = if (nameCol >= 0) row.getOrNull(nameCol)?.trim().orEmpty() else ""
            val notes = buildList {
                for (i in row.indices) {
                    if (i == phoneCol || i == nameCol) continue
                    val value = row[i].trim()
                    if (value.isEmpty() || value == fallbackNum) continue
                    val header = headers.getOrNull(i)?.trim().orEmpty()
                    add(if (header.isNotEmpty()) "$header: $value" else value)
                }
            }.joinToString(", ")
            collector.add(name = name, rawNumber = fallbackNum, note = notes)
        }
        return collector.build()
    }

    fun parseVcf(
        raw: String,
        existingKeys: Set<String> = emptySet(),
        spamKeys: Set<String> = emptySet(),
    ): ImportResult {
        val collector = LeadCollector(existingKeys, spamKeys)
        val cards = raw.replace("\r\n", "\n").replace('\r', '\n').split("END:VCARD", ignoreCase = true)
        for (card in cards) {
            if (collector.leads.size >= MAX_LEADS_PER_IMPORT) break
            var name = ""
            var phone = ""
            for (line in card.lines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("FN:", ignoreCase = true) || trimmed.startsWith("FN;", ignoreCase = true)) {
                    name = trimmed.substringAfter(':').trim()
                } else if (
                    phone.isBlank() &&
                    (trimmed.startsWith("TEL:", ignoreCase = true) || trimmed.startsWith("TEL;", ignoreCase = true))
                ) {
                    phone = trimmed.substringAfter(':').trim()
                }
            }
            if (phone.isNotBlank()) {
                collector.add(name = name, rawNumber = phone, note = "")
            }
        }
        return collector.build()
    }

    /** Extracts and cleans a phone number (7–15 digits, preserves leading `+`). */
    fun extractPhone(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val cleaned = trimmed.filter { it.isDigit() || it == '+' }
        val normalized = if (cleaned.startsWith('+')) {
            "+" + cleaned.drop(1).filter(Char::isDigit)
        } else {
            cleaned.filter(Char::isDigit)
        }
        val digits = normalized.filter(Char::isDigit)
        if (digits.length !in 7..15) return null
        // Avoid treating years/dates like 20260101 as phone numbers only when ambiguous?
        return normalized
    }

    private fun detectPhoneColumn(headers: List<String>, rows: List<List<String>>, colCount: Int): Int {
        headers.forEachIndexed { idx, h ->
            val low = h.lowercase(Locale.US)
            if (PHONE_HEADERS.any { low == it || low.contains(it) }) return idx
        }
        var bestCol = 0
        var bestScore = -1
        for (col in 0 until colCount) {
            val score = rows.take(25).count { row -> extractPhone(row.getOrNull(col).orEmpty()) != null }
            if (score > bestScore) {
                bestScore = score
                bestCol = col
            }
        }
        return bestCol
    }

    private fun detectNameColumn(headers: List<String>, phoneCol: Int): Int {
        headers.forEachIndexed { idx, h ->
            if (idx == phoneCol) return@forEachIndexed
            val low = h.lowercase(Locale.US)
            if (NAME_HEADERS.any { low == it || low.contains(it) }) return idx
        }
        if (headers.isEmpty()) {
            return if (phoneCol == 0) 1 else 0
        }
        return -1
    }

    private fun splitSimpleLine(line: String): List<String> = when {
        line.contains('\t') -> line.split('\t')
        line.contains(';') -> line.split(';')
        line.contains('|') -> line.split('|')
        line.contains(',') -> line.split(',')
        else -> listOf(line)
    }.map { it.trim() }.filter { it.isNotEmpty() }

    private fun parseCsvRows(input: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < input.length && input[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        row.add(field.toString())
                        field.setLength(0)
                    }
                    '\n' -> {
                        row.add(field.toString())
                        field.setLength(0)
                        rows.add(row)
                        row = mutableListOf()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            rows.add(row)
        }
        return rows
    }

    private class LeadCollector(existingKeys: Set<String>, private val spamKeys: Set<String>) {
        val leads = mutableListOf<ParsedLead>()
        private val seen = existingKeys.toMutableSet()
        var duplicateCount = 0
        var invalidCount = 0
        var spamCount = 0

        fun add(name: String, rawNumber: String, note: String) {
            val phone = extractPhone(rawNumber)
            if (phone == null) {
                invalidCount++
                return
            }
            val key = SpamClassifier.matchKey(phone)
            if (key.isEmpty()) {
                invalidCount++
                return
            }
            if (!seen.add(key)) {
                duplicateCount++
                return
            }
            val flagged = spamKeys.contains(key)
            if (flagged) spamCount++
            leads.add(
                ParsedLead(
                    name = name.trim().take(80),
                    number = phone,
                    matchKey = key,
                    note = note.trim().take(240),
                    isSpam = flagged,
                ),
            )
        }

        fun build(): ImportResult = ImportResult(leads, duplicateCount, invalidCount, spamCount)
    }

    private val PHONE_HEADERS = listOf("phone", "mobile", "number", "tel", "contact", "whatsapp", "cell")
    private val NAME_HEADERS = listOf("name", "customer", "lead", "client", "person", "full name", "fullname")
    private val HEADER_KEYWORDS = PHONE_HEADERS + NAME_HEADERS + listOf("city", "note", "notes", "plan", "scheme")
    private val INLINE_PHONE_REGEX = Regex("""(?:\+?\d[\d\s\-()]{5,18}\d)""")
}
