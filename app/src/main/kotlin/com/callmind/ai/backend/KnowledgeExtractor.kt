package com.callmind.ai.backend

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil
import kotlin.math.max

/**
 * Extracts, normalizes, and tokenizes business documents (`.pdf`, `.docx`, `.txt`, `.md`, `.csv`, `.json`)
 * directly on the device for zero-latency injection into Gemini Live's `systemInstruction`.
 */
object KnowledgeExtractor {
    const val MAX_FILE_BYTES = 10 * 1024 * 1024 // 10 MB raw upload ceiling
    const val MAX_DOC_CHARS = 200_000          // Single-document normalized text cap
    const val MAX_GROUND_TOKENS = 60_000       // Total grounded memory budget across enabled docs
    const val MAX_GROUND_CHARS = 240_000       // Companion character cap (~60k tokens)

    val SUPPORTED_EXTENSIONS = setOf("pdf", "docx", "txt", "md", "csv", "json")

    @Volatile
    private var pdfBoxReady = false

    data class ExtractedDocument(
        val ext: String,
        val text: String,
        val charCount: Int,
        val tokenCount: Int,
        val wordCount: Int,
        val truncated: Boolean,
    )

    data class TokenizationResult(
        val tokens: List<String>,
        val wordCount: Int,
        val estimatedLlmTokens: Int,
    )

    data class GroundedContext(
        val text: String,
        val enabledCount: Int,
        val totalChars: Int,
        val totalTokens: Int,
        val truncated: Boolean,
    )

    fun initPdfBox(context: Context) {
        if (pdfBoxReady) return
        runCatching {
            PDFBoxResourceLoader.init(context.applicationContext)
            pdfBoxReady = true
        }
    }

    fun resolveExtension(fileName: String, mimeType: String? = null): String {
        val cleanName = fileName.trim().lowercase(Locale.US)
        val dotExt = cleanName.substringAfterLast('.', "")
        if (dotExt in SUPPORTED_EXTENSIONS) return dotExt
        val mime = mimeType.orEmpty().lowercase(Locale.US).substringBefore(';').trim()
        return when (mime) {
            "application/pdf" -> "pdf"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            "text/markdown", "text/x-markdown" -> "md"
            "text/csv", "application/csv", "text/comma-separated-values" -> "csv"
            "application/json", "text/json" -> "json"
            "text/plain" -> "txt"
            else -> ""
        }
    }

    fun extract(
        fileName: String,
        bytes: ByteArray,
        mimeType: String? = null,
        pdfOverride: ((ByteArray) -> String)? = null,
    ): ExtractedDocument {
        if (bytes.isEmpty()) {
            throw IllegalArgumentException("File is empty.")
        }
        if (bytes.size > MAX_FILE_BYTES) {
            throw IllegalArgumentException("File exceeds ${MAX_FILE_BYTES / (1024 * 1024)} MB limit.")
        }
        val ext = resolveExtension(fileName, mimeType)
        if (ext.isEmpty()) {
            throw IllegalArgumentException(
                "Unsupported file type. Upload .pdf, .docx, .txt, .md, .csv, or .json.",
            )
        }

        val rawText = when (ext) {
            "txt", "md" -> decodeUtf8(bytes)
            "csv" -> extractCsv(decodeUtf8(bytes))
            "json" -> extractJson(decodeUtf8(bytes))
            "docx" -> extractDocx(bytes)
            "pdf" -> pdfOverride?.invoke(bytes) ?: extractPdf(bytes)
            else -> throw IllegalArgumentException("Unsupported format: .$ext")
        }

        var normalized = normalizeText(rawText)
        if (normalized.isBlank()) {
            throw IllegalArgumentException(
                if (ext == "pdf") {
                    "No selectable text found in this PDF. Upload a text-based PDF (scanned image PDFs need OCR first)."
                } else {
                    "No readable text could be extracted from this file."
                },
            )
        }

        val truncated = normalized.length > MAX_DOC_CHARS
        if (truncated) {
            normalized = truncateCleanly(normalized, MAX_DOC_CHARS)
        }

        val tokenized = tokenize(normalized)
        return ExtractedDocument(
            ext = ext,
            text = normalized,
            charCount = normalized.length,
            tokenCount = tokenized.estimatedLlmTokens,
            wordCount = tokenized.wordCount,
            truncated = truncated,
        )
    }

    /**
     * Deterministic lexical tokenizer plus conservative Gemini BPE token count estimate.
     */
    fun tokenize(text: String): TokenizationResult {
        if (text.isBlank()) return TokenizationResult(emptyList(), 0, 0)
        val tokens = TOKEN_REGEX.findAll(text).map { it.value }.toList()
        val wordCount = tokens.count { tok -> tok.any { it.isLetterOrDigit() } }
        val byWords = ceil(wordCount * 1.35).toInt()
        val byChars = ceil(text.length / 4.0).toInt()
        return TokenizationResult(
            tokens = tokens,
            wordCount = wordCount,
            estimatedLlmTokens = max(1, max(byWords, byChars)),
        )
    }

    /**
     * Assembles all enabled documents into one pre-formatted string held in memory for zero-latency
     * injection into Gemini Live's `systemInstruction` on call start.
     */
    fun buildGroundedContext(docs: List<KnowledgeDoc>): GroundedContext {
        val enabled = docs.filter { it.enabled && it.content.isNotBlank() }
        if (enabled.isEmpty()) {
            return GroundedContext("", 0, 0, 0, truncated = false)
        }

        val sb = StringBuilder()
        var totalTokens = 0
        var truncated = false
        var includedChars = 0

        for (doc in enabled) {
            val header = "=== DOCUMENT: ${doc.name} (${doc.ext.uppercase(Locale.US)}) ===\n"
            val footer = "\n=== END DOCUMENT: ${doc.name} ===\n\n"
            val remainingChars = MAX_GROUND_CHARS - sb.length - header.length - footer.length
            val remainingTokens = MAX_GROUND_TOKENS - totalTokens

            if (remainingChars <= 120 || remainingTokens <= 30) {
                truncated = true
                break
            }

            val tokenCharLimit = remainingTokens * 4
            val allowedChars = minOf(remainingChars, tokenCharLimit)
            val body = if (doc.content.length > allowedChars) {
                truncated = true
                truncateCleanly(doc.content, allowedChars) + "\n[...truncated to fit ground memory budget...]"
            } else {
                doc.content
            }

            sb.append(header).append(body).append(footer)
            includedChars += body.length
            totalTokens += if (body.length == doc.content.length) {
                doc.tokenCount
            } else {
                tokenize(body).estimatedLlmTokens
            }
        }

        return GroundedContext(
            text = sb.toString().trim(),
            enabledCount = enabled.size,
            totalChars = includedChars,
            totalTokens = totalTokens,
            truncated = truncated,
        )
    }

    fun normalizeText(raw: String): String {
        if (raw.isEmpty()) return ""
        val unified = raw
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace('\u00A0', ' ')
            .replace(CONTROL_CHARS_REGEX, " ")
            .replace(KB_DELIMITER_REGEX, "[removed-tag]")
        val lines = unified.split('\n').map { line ->
            line.replace(HORIZONTAL_SPACE_REGEX, " ").trim()
        }
        val out = StringBuilder(unified.length)
        var blankStreak = 0
        for (line in lines) {
            if (line.isEmpty()) {
                blankStreak++
                if (blankStreak <= 1 && out.isNotEmpty()) out.append('\n')
            } else {
                blankStreak = 0
                out.append(line).append('\n')
            }
        }
        return out.toString().trim()
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        val sampleLen = minOf(bytes.size, 2048)
        var nullCount = 0
        for (i in 0 until sampleLen) {
            if (bytes[i] == 0.toByte()) nullCount++
        }
        if (nullCount > sampleLen / 10) {
            throw IllegalArgumentException("File appears to be binary, not plain UTF-8 text.")
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun extractCsv(raw: String): String {
        val rows = parseCsvRows(raw.removePrefix("\uFEFF"))
        if (rows.isEmpty()) return ""
        val nonEmpty = rows.filter { row -> row.any { it.isNotBlank() } }
        if (nonEmpty.isEmpty()) return ""
        val header = nonEmpty.first().map { it.trim() }
        if (nonEmpty.size == 1) return header.joinToString(" | ")
        val useKeyVal = header.size in 2..16 && header.any { it.isNotBlank() }
        val sb = StringBuilder()
        sb.append("Columns: ").append(header.joinToString(" | ")).append('\n')
        for (i in 1 until nonEmpty.size) {
            val row = nonEmpty[i]
            if (useKeyVal) {
                val pairs = row.mapIndexedNotNull { idx, value ->
                    val v = value.trim()
                    if (v.isEmpty()) null
                    else {
                        val k = header.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: "col${idx + 1}"
                        "$k: $v"
                    }
                }
                if (pairs.isNotEmpty()) sb.append("- ").append(pairs.joinToString(" | ")).append('\n')
            } else {
                sb.append(row.joinToString(" | ") { it.trim() }).append('\n')
            }
        }
        return sb.toString()
    }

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
                    '\r' -> {
                        if (i + 1 < input.length && input[i + 1] == '\n') i++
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

    private fun extractJson(raw: String): String {
        val trimmed = raw.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            when (val parsed = JSONTokener(trimmed).nextValue()) {
                is JSONObject -> parsed.toString(2)
                is JSONArray -> parsed.toString(2)
                else -> trimmed
            }
        }.getOrDefault(trimmed)
    }

    private fun extractDocx(bytes: ByteArray): String {
        val parts = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name.lowercase(Locale.US)
                if (
                    name == "word/document.xml" ||
                    (name.startsWith("word/header") && name.endsWith(".xml")) ||
                    (name.startsWith("word/footer") && name.endsWith(".xml"))
                ) {
                    parts[name] = readAllCapped(zis, 12 * 1024 * 1024)
                }
                zis.closeEntry()
            }
        }
        val docXml = parts["word/document.xml"]
            ?: throw IllegalArgumentException("Invalid .docx file (missing word/document.xml).")

        val ordered = buildList {
            parts.keys.filter { it.startsWith("word/header") }.sorted().forEach { add(parts[it]!!) }
            add(docXml)
            parts.keys.filter { it.startsWith("word/footer") }.sorted().forEach { add(parts[it]!!) }
        }
        return ordered.joinToString("\n\n") { extractWordXml(it) }
    }

    private fun extractWordXml(xmlBytes: ByteArray): String {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
        val out = StringBuilder()
        appendWordNode(doc.documentElement, out)
        return out.toString()
    }

    private fun appendWordNode(node: Node, out: StringBuilder) {
        if (node.nodeType == Node.ELEMENT_NODE) {
            val el = node as Element
            val local = el.localName ?: el.tagName.substringAfter(':')
            when (local) {
                "t" -> {
                    out.append(el.textContent.orEmpty())
                    return
                }
                "tab" -> {
                    out.append('\t')
                    return
                }
                "br", "cr" -> {
                    out.append('\n')
                    return
                }
                "tr" -> {
                    val cells = mutableListOf<String>()
                    val children = el.childNodes
                    for (i in 0 until children.length) {
                        val child = children.item(i)
                        if (child.nodeType == Node.ELEMENT_NODE) {
                            val cl = (child as Element).localName ?: child.tagName.substringAfter(':')
                            if (cl == "tc") {
                                val cellBuf = StringBuilder()
                                appendWordNode(child, cellBuf)
                                val cellText = cellBuf.toString().replace(Regex("\\s+"), " ").trim()
                                if (cellText.isNotEmpty()) cells.add(cellText)
                            }
                        }
                    }
                    if (cells.isNotEmpty()) out.append(cells.joinToString(" | ")).append('\n')
                    return
                }
                "p" -> {
                    val children = el.childNodes
                    for (i in 0 until children.length) appendWordNode(children.item(i), out)
                    out.append('\n')
                    return
                }
            }
        }
        val children = node.childNodes
        for (i in 0 until children.length) appendWordNode(children.item(i), out)
    }

    private fun extractPdf(bytes: ByteArray): String {
        if (pdfBoxReady) {
            return PDDocument.load(ByteArrayInputStream(bytes)).use { document ->
                if (document.isEncrypted) {
                    throw IllegalArgumentException("Password-protected PDFs are not supported.")
                }
                val stripper = PDFTextStripper().apply { sortByPosition = true }
                stripper.getText(document).orEmpty()
            }
        }
        return extractPdfFallback(bytes)
    }

    /**
     * Lightweight fallback PDF text extractor for uncompressed and FlateDecode content streams
     * (used in pure JVM unit tests or if PDFBox resource loading is unavailable).
     */
    internal fun extractPdfFallback(bytes: ByteArray): String {
        val latin = String(bytes, Charsets.ISO_8859_1)
        val out = StringBuilder()
        var pos = 0
        while (pos < latin.length) {
            val streamMarker = latin.indexOf("stream", pos)
            if (streamMarker < 0) break
            var dataStart = streamMarker + 6
            if (dataStart < latin.length && latin[dataStart] == '\r') dataStart++
            if (dataStart < latin.length && latin[dataStart] == '\n') dataStart++
            val endMarker = latin.indexOf("endstream", dataStart)
            if (endMarker < 0) break

            val dictStart = (streamMarker - 512).coerceAtLeast(0)
            val dictSlice = latin.substring(dictStart, streamMarker)
            val rawSlice = bytes.copyOfRange(dataStart, endMarker)
            val content = if (dictSlice.contains("/FlateDecode")) {
                runCatching {
                    InflaterInputStream(ByteArrayInputStream(rawSlice)).use { inf ->
                        String(readAllCapped(inf, 4 * 1024 * 1024), Charsets.ISO_8859_1)
                    }
                }.getOrDefault("")
            } else {
                String(rawSlice, Charsets.ISO_8859_1)
            }
            if (content.contains("BT") && content.contains("ET")) {
                extractTextFromPdfContentStream(content, out)
            }
            pos = endMarker + 9
        }
        return out.toString()
    }

    private fun extractTextFromPdfContentStream(stream: String, out: StringBuilder) {
        var i = 0
        while (i < stream.length) {
            val bt = stream.indexOf("BT", i)
            if (bt < 0) break
            val et = stream.indexOf("ET", bt + 2)
            if (et < 0) break
            val block = stream.substring(bt + 2, et)
            var j = 0
            while (j < block.length) {
                when (block[j]) {
                    '(' -> {
                        val (text, next) = readPdfLiteralString(block, j)
                        if (text.isNotEmpty()) out.append(text)
                        j = next
                    }
                    '\n', '\r' -> {
                        if (out.isNotEmpty() && out.last() != '\n' && out.last() != ' ') out.append(' ')
                        j++
                    }
                    else -> {
                        if (block.startsWith("Td", j) || block.startsWith("TD", j) || block.startsWith("T*", j)) {
                            if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
                            j += 2
                        } else {
                            j++
                        }
                    }
                }
            }
            if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
            i = et + 2
        }
    }

    private fun readPdfLiteralString(s: String, start: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var depth = 0
        var i = start
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (val next = s[i + 1]) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    '(', ')', '\\' -> sb.append(next)
                    else -> sb.append(next)
                }
                i += 2
                continue
            }
            if (ch == '(') {
                if (depth > 0) sb.append(ch)
                depth++
            } else if (ch == ')') {
                depth--
                if (depth == 0) return sb.toString() to (i + 1)
                sb.append(ch)
            } else {
                sb.append(ch)
            }
            i++
        }
        return sb.toString() to s.length
    }

    private fun readAllCapped(input: java.io.InputStream, capBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < capBytes) {
            val n = input.read(buf, 0, minOf(buf.size, capBytes - out.size()))
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun truncateCleanly(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val slice = text.substring(0, maxChars)
        val lastNl = slice.lastIndexOf('\n')
        val lastSpace = slice.lastIndexOf(' ')
        return when {
            lastNl > maxChars * 0.8 -> slice.substring(0, lastNl).trimEnd()
            lastSpace > maxChars * 0.8 -> slice.substring(0, lastSpace).trimEnd()
            else -> slice.trimEnd()
        }
    }

    private val CONTROL_CHARS_REGEX = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]")
    private val KB_DELIMITER_REGEX = Regex("</?\\s*BUSINESS_KNOWLEDGE_BASE\\s*>", RegexOption.IGNORE_CASE)
    private val HORIZONTAL_SPACE_REGEX = Regex("[\\t ]+")
    private val TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+(?:['’.-][\\p{L}\\p{N}]+)*|[$₹€£¥%]+|[^\\s\\p{L}\\p{N}]+")
}
