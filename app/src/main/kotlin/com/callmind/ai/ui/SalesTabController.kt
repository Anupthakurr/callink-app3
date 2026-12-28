package com.callmind.ai.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.callmind.ai.R
import com.callmind.ai.audio.CallAudioBridge
import com.callmind.ai.audio.CallRecorder
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.backend.KnowledgeExtractor
import com.callmind.ai.sales.LeadImporter
import com.callmind.ai.sales.SalesLead
import com.callmind.ai.sales.SalesQueueManager
import com.callmind.ai.sales.SalesQueueSnapshot
import com.callmind.ai.telecom.PhoneContacts
import com.callmind.ai.telecom.SpamClassifier
import com.callmind.ai.update.RemoteConfigManager
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.ExecutorService

/**
 * Self-contained UI controller for the Sales campaign tab (`tabSales`).
 * Keeps MainActivity uncluttered while reusing existing backend, document extraction,
 * contact lookup, and design system components.
 */
class SalesTabController(
    private val activity: Activity,
    private val root: View,
    private val io: ExecutorService,
    private val onRequestCallPhone: () -> Unit,
    private val onRequestOpenConfig: () -> Unit,
) : SalesQueueManager.Listener {

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var metricsText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var primaryButton: Button
    private lateinit var runningControlsRow: View
    private lateinit var skipButton: Button
    private lateinit var callNowButton: Button
    private lateinit var stopButton: Button

    private lateinit var schemeDocsContainer: LinearLayout
    private lateinit var schemeDocsEmpty: TextView
    private lateinit var uploadSchemeBtn: Button
    private lateinit var schemeLoadingRow: View
    private lateinit var includeGlobalKbSwitch: Switch

    private lateinit var pitchInput: EditText
    private lateinit var delayInput: EditText
    private lateinit var skipSpamSwitch: Switch

    private lateinit var pasteInput: EditText
    private lateinit var addPastedBtn: Button
    private lateinit var uploadLeadsBtn: Button
    private lateinit var pickContactsBtn: Button

    private lateinit var queueEmpty: TextView
    private lateinit var queueContainer: LinearLayout
    private lateinit var retryFailedBtn: Button
    private lateinit var clearQueueBtn: Button

    private var uploadingScheme = false
    private var uploadingLeads = false

    fun bind() {
        statusDot = root.findViewById(R.id.salesStatusDot)
        statusText = root.findViewById(R.id.salesStatusText)
        metricsText = root.findViewById(R.id.salesMetricsText)
        progressBar = root.findViewById(R.id.salesProgressBar)
        primaryButton = root.findViewById(R.id.salesPrimaryButton)
        runningControlsRow = root.findViewById(R.id.salesRunningControlsRow)
        skipButton = root.findViewById(R.id.salesSkipButton)
        callNowButton = root.findViewById(R.id.salesCallNowButton)
        stopButton = root.findViewById(R.id.salesStopButton)

        schemeDocsContainer = root.findViewById(R.id.salesSchemeDocsContainer)
        schemeDocsEmpty = root.findViewById(R.id.salesSchemeDocsEmpty)
        uploadSchemeBtn = root.findViewById(R.id.salesUploadSchemeButton)
        schemeLoadingRow = root.findViewById(R.id.salesSchemeLoadingRow)
        includeGlobalKbSwitch = root.findViewById(R.id.salesIncludeGlobalKbSwitch)

        pitchInput = root.findViewById(R.id.salesPitchInput)
        delayInput = root.findViewById(R.id.salesDelayInput)
        skipSpamSwitch = root.findViewById(R.id.salesSkipSpamSwitch)

        pasteInput = root.findViewById(R.id.salesPasteInput)
        addPastedBtn = root.findViewById(R.id.salesAddPastedButton)
        uploadLeadsBtn = root.findViewById(R.id.salesUploadLeadsButton)
        pickContactsBtn = root.findViewById(R.id.salesPickContactsButton)

        queueEmpty = root.findViewById(R.id.salesQueueEmpty)
        queueContainer = root.findViewById(R.id.salesQueueContainer)
        retryFailedBtn = root.findViewById(R.id.salesRetryFailedButton)
        clearQueueBtn = root.findViewById(R.id.salesClearQueueButton)

        // Restore campaign preferences
        pitchInput.setText(SalesQueueManager.pitchGoal(activity))
        delayInput.setText(SalesQueueManager.delaySec(activity).toString())
        skipSpamSwitch.isChecked = SalesQueueManager.skipSpam(activity)
        includeGlobalKbSwitch.isChecked = SalesQueueManager.includeGlobalKb(activity)

        root.findViewById<VoicePulseView>(R.id.salesSchemeLoadingWave).apply {
            compact = true
            energy = 0.85f
        }

        skipSpamSwitch.setOnCheckedChangeListener { _, checked ->
            SalesQueueManager.setSkipSpam(activity, checked)
        }
        includeGlobalKbSwitch.setOnCheckedChangeListener { _, checked ->
            SalesQueueManager.setIncludeGlobalKb(activity, checked)
        }

        uploadSchemeBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf(
                        "application/pdf",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "text/plain",
                        "text/markdown",
                        "text/csv",
                        "application/json",
                    ),
                )
            }
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQ_PICK_SCHEME_DOC)
        }

        uploadLeadsBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf(
                        "text/csv",
                        "text/comma-separated-values",
                        "application/csv",
                        "text/plain",
                        "text/vcard",
                        "text/x-vcard",
                    ),
                )
            }
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQ_PICK_LEADS_FILE)
        }

        addPastedBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val raw = pasteInput.text.toString()
            if (raw.isBlank()) {
                toast("Paste one or more phone numbers first")
                return@setOnClickListener
            }
            val result = LeadImporter.parseFreeText(
                raw = raw,
                existingKeys = SalesQueueManager.existingMatchKeys(),
                spamKeys = SpamClassifier.getBlockedSet(activity),
            )
            confirmAndAddImport(result, clearPasteBox = true)
        }

        pickContactsBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            openContactsMultiPicker()
        }

        primaryButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            persistCampaignInputs()
            val snap = SalesQueueManager.snapshot()
            when (snap.state) {
                SalesQueueSnapshot.STATE_RUNNING, SalesQueueSnapshot.STATE_WAITING -> SalesQueueManager.pause()
                else -> startQueue()
            }
        }
        skipButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            SalesQueueManager.skipCurrent()
        }
        callNowButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            SalesQueueManager.dialNextNow()
        }
        stopButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.REJECT)
            SalesQueueManager.stop()
        }
        retryFailedBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val count = SalesQueueManager.retryRetryableLeads()
            toast(if (count > 0) "Re-queued $count leads" else "No retryable leads")
        }
        clearQueueBtn.setOnClickListener {
            if (SalesQueueManager.snapshot().totalCount == 0) return@setOnClickListener
            AlertDialog.Builder(activity, R.style.Cm_Dialog)
                .setTitle("Clear sales queue?")
                .setMessage("Stops calling if active and removes all queued leads. Call logs and recordings stay saved.")
                .setPositiveButton("Clear") { _, _ -> SalesQueueManager.clearQueue() }
                .setNegativeButton("Cancel", null)
                .show()
        }

        renderSchemeDocs()
        onSalesQueueChanged(SalesQueueManager.snapshot())
    }

    fun onStart() {
        SalesQueueManager.addListener(this)
    }

    fun onStop() {
        persistCampaignInputs()
        SalesQueueManager.removeListener(this)
    }

    fun refresh() {
        renderSchemeDocs()
        onSalesQueueChanged(SalesQueueManager.snapshot())
    }

    fun handleActivityResult(requestCode: Int, data: Intent?): Boolean {
        val uri = data?.data ?: return false
        return when (requestCode) {
            REQ_PICK_SCHEME_DOC -> {
                handlePickedSchemeUri(uri)
                true
            }
            REQ_PICK_LEADS_FILE -> {
                handlePickedLeadsUri(uri)
                true
            }
            else -> false
        }
    }

    private fun startQueue() {
        if (!RemoteConfigManager.isSalesEnabled(activity)) {
            toast("Sales campaigns are currently disabled by remote config.")
            return
        }
        if (!CallMindBackend.settings().geminiConfigured) {
            toast("Add your Gemini API key in Config first")
            onRequestOpenConfig()
            return
        }
        if (activity.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            onRequestCallPhone()
            return
        }
        if (SalesQueueManager.snapshot().pendingCount == 0) {
            toast("Add phone numbers to the queue first")
            return
        }
        if (CallAudioBridge.status(activity) != CallAudioBridge.Status.READY) {
            toast("Note: Call audio helper isn't ready — set it up so AI can speak on calls.")
        }
        val err = SalesQueueManager.start(activity)
        if (err != null) toast(err)
    }

    private fun persistCampaignInputs() {
        if (!::pitchInput.isInitialized) return
        SalesQueueManager.setPitchGoal(activity, pitchInput.text.toString())
        val delay = delayInput.text.toString().toIntOrNull() ?: SalesQueueManager.DEFAULT_DELAY_SEC
        SalesQueueManager.setDelaySec(activity, delay)
    }

    override fun onSalesQueueChanged(snapshot: SalesQueueSnapshot) {
        activity.runOnUiThread {
            if (!::statusText.isInitialized || activity.isFinishing) return@runOnUiThread
            val active = snapshot.state == SalesQueueSnapshot.STATE_RUNNING || snapshot.state == SalesQueueSnapshot.STATE_WAITING
            val dotColor = when (snapshot.state) {
                SalesQueueSnapshot.STATE_RUNNING -> R.color.live
                SalesQueueSnapshot.STATE_WAITING -> R.color.ring
                SalesQueueSnapshot.STATE_PAUSED -> R.color.muted
                SalesQueueSnapshot.STATE_DONE -> R.color.accent
                else -> R.color.muted
            }
            statusDot.backgroundTintList = ColorStateList.valueOf(activity.getColor(dotColor))
            statusText.text = when (snapshot.state) {
                SalesQueueSnapshot.STATE_RUNNING -> snapshot.lastMessage ?: "Calling..."
                SalesQueueSnapshot.STATE_WAITING -> "Next call in ${snapshot.nextCallInSec}s"
                SalesQueueSnapshot.STATE_PAUSED -> snapshot.lastMessage ?: "Queue paused"
                SalesQueueSnapshot.STATE_DONE -> "Queue finished"
                else -> if (snapshot.pendingCount > 0) "Ready to call" else "Add numbers to start"
            }
            metricsText.text = "${snapshot.doneCount}/${snapshot.totalCount} done, ${snapshot.interestedCount} interested, ${snapshot.pendingCount} queued"
            progressBar.max = snapshot.totalCount.coerceAtLeast(1)
            progressBar.progress = snapshot.doneCount

            when (snapshot.state) {
                SalesQueueSnapshot.STATE_RUNNING, SalesQueueSnapshot.STATE_WAITING -> {
                    primaryButton.text = "Pause queue"
                    primaryButton.setBackgroundResource(R.drawable.btn_tonal)
                    primaryButton.setTextColor(activity.getColor(R.color.ink))
                }
                SalesQueueSnapshot.STATE_PAUSED -> {
                    primaryButton.text = if (snapshot.pendingCount > 0) "Resume queue" else "Start queue"
                    primaryButton.setBackgroundResource(R.drawable.btn_ai)
                    primaryButton.setTextColor(activity.getColor(R.color.on_accent))
                }
                else -> {
                    primaryButton.text = "Start queue"
                    primaryButton.setBackgroundResource(R.drawable.btn_ai)
                    primaryButton.setTextColor(activity.getColor(R.color.on_accent))
                }
            }
            runningControlsRow.visibility = if (active) View.VISIBLE else View.GONE
            callNowButton.visibility = if (snapshot.state == SalesQueueSnapshot.STATE_WAITING) View.VISIBLE else View.GONE

            renderQueueList(snapshot)
        }
    }

    private fun renderSchemeDocs() {
        val docs = CallMindBackend.listSalesSchemeDocs()
        val fmt = NumberFormat.getIntegerInstance(Locale.US)
        schemeLoadingRow.visibility = if (uploadingScheme) View.VISIBLE else View.GONE
        uploadSchemeBtn.isEnabled = !uploadingScheme
        uploadSchemeBtn.text = if (uploadingScheme) "Extracting..." else "Upload scheme doc"
        schemeDocsEmpty.visibility = if (docs.isEmpty() && !uploadingScheme) View.VISIBLE else View.GONE
        schemeDocsContainer.removeAllViews()
        for (doc in docs) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(0, dp(8), 0, dp(8))
            }
            row.addView(
                TextView(activity).apply {
                    text = doc.ext.uppercase(Locale.US)
                    textSize = 10f
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                    setTextColor(activity.getColor(R.color.accent))
                    setBackgroundResource(R.drawable.bg_step_icon)
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                },
            )
            val info = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                    marginEnd = dp(8)
                }
            }
            info.addView(
                TextView(activity).apply {
                    text = doc.name
                    textSize = 13f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                    setTextColor(activity.getColor(R.color.ink))
                },
            )
            info.addView(
                TextView(activity).apply {
                    text = "${CallRecorder.formatSize(doc.sizeBytes)}, ~${fmt.format(doc.tokenCount)} tokens"
                    textSize = 12f
                    setTextColor(activity.getColor(R.color.muted))
                },
            )
            val removeBtn = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                setBackgroundResource(R.drawable.bg_ripple_row)
                isClickable = true
                isFocusable = true
                contentDescription = "Remove ${doc.name}"
                addView(
                    ImageView(activity).apply {
                        setImageResource(R.drawable.ic_close)
                        imageTintList = ColorStateList.valueOf(activity.getColor(R.color.muted))
                        layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                    },
                )
                setOnClickListener {
                    SalesQueueManager.deleteSchemeDocument(doc.id)
                    renderSchemeDocs()
                }
            }
            row.addView(info)
            row.addView(removeBtn)
            schemeDocsContainer.addView(row)
            schemeDocsContainer.addView(divider())
        }
    }

    private fun renderQueueList(snapshot: SalesQueueSnapshot) {
        queueContainer.removeAllViews()
        queueEmpty.visibility = if (snapshot.leads.isEmpty()) View.VISIBLE else View.GONE
        val hasRetryable = snapshot.leads.any { SalesLead.isRetryable(it.status) }
        retryFailedBtn.isEnabled = hasRetryable
        retryFailedBtn.alpha = if (hasRetryable) 1f else 0.5f
        clearQueueBtn.isEnabled = snapshot.leads.isNotEmpty()
        clearQueueBtn.alpha = if (snapshot.leads.isNotEmpty()) 1f else 0.5f

        snapshot.leads.forEachIndexed { idx, lead ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setBackgroundResource(R.drawable.bg_ripple_row)
                isClickable = lead.callId != null
                isFocusable = lead.callId != null
                setPadding(dp(4), dp(10), 0, dp(10))
                if (lead.callId != null) {
                    setOnClickListener {
                        activity.startActivity(
                            Intent(activity, CallDetailActivity::class.java)
                                .putExtra(CallDetailActivity.EXTRA_CALL_ID, lead.callId),
                        )
                    }
                }
            }
            val info = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            info.addView(
                TextView(activity).apply {
                    text = lead.displayTitle
                    textSize = 14f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    fontFeatureSettings = "tnum"
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                    setTextColor(activity.getColor(R.color.ink))
                },
            )
            val meta = buildString {
                if (lead.name.isNotBlank()) append(lead.number)
                if (lead.note.isNotBlank()) {
                    if (isNotEmpty()) append(", ")
                    append(lead.note)
                }
            }
            if (meta.isNotEmpty()) {
                info.addView(
                    TextView(activity).apply {
                        text = meta
                        textSize = 12f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(activity.getColor(R.color.muted))
                    },
                )
            }
            if (!lead.summary.isNullOrBlank()) {
                info.addView(
                    TextView(activity).apply {
                        text = lead.summary
                        textSize = 12f
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(2), 0, 0)
                        setTextColor(activity.getColor(R.color.ink))
                    },
                )
            }

            val badgeColor = when (lead.status) {
                SalesLead.STATUS_INTERESTED -> R.color.live_text
                SalesLead.STATUS_CALLING, SalesLead.STATUS_CALLBACK -> R.color.accent
                SalesLead.STATUS_NO_ANSWER, SalesLead.STATUS_FAILED, SalesLead.STATUS_DO_NOT_CALL -> R.color.bad
                else -> R.color.muted
            }
            val badgeBg = when (lead.status) {
                SalesLead.STATUS_INTERESTED -> R.color.live_bg
                SalesLead.STATUS_CALLING, SalesLead.STATUS_CALLBACK -> R.color.accent_soft
                SalesLead.STATUS_NO_ANSWER, SalesLead.STATUS_FAILED, SalesLead.STATUS_DO_NOT_CALL -> R.color.bad_bg
                else -> R.color.soft
            }
            val badge = TextView(activity).apply {
                text = SalesLead.statusLabel(lead.status)
                textSize = 11f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setTextColor(activity.getColor(badgeColor))
                setBackgroundResource(R.drawable.bg_chip)
                backgroundTintList = ColorStateList.valueOf(activity.getColor(badgeBg))
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }

            val removeBtn = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(44))
                setBackgroundResource(R.drawable.bg_ripple_row)
                isClickable = lead.status != SalesLead.STATUS_CALLING
                alpha = if (lead.status == SalesLead.STATUS_CALLING) 0.25f else 1f
                contentDescription = "Remove ${lead.displayTitle}"
                addView(
                    ImageView(activity).apply {
                        setImageResource(R.drawable.ic_close)
                        imageTintList = ColorStateList.valueOf(activity.getColor(R.color.muted))
                        layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
                    },
                )
                setOnClickListener {
                    if (lead.status != SalesLead.STATUS_CALLING) {
                        SalesQueueManager.deleteLead(lead.id)
                    }
                }
            }

            row.addView(info)
            row.addView(badge)
            row.addView(removeBtn)
            queueContainer.addView(row)
            if (idx < snapshot.leads.lastIndex) queueContainer.addView(divider())
        }
    }

    private fun handlePickedSchemeUri(uri: Uri) {
        uploadingScheme = true
        renderSchemeDocs()
        val displayName = queryDisplayName(uri) ?: "scheme.txt"
        val mime = runCatching { activity.contentResolver.getType(uri) }.getOrNull()
        io.execute {
            runCatching {
                val bytes = readUriCapped(uri, KnowledgeExtractor.MAX_FILE_BYTES)
                SalesQueueManager.addSchemeDocument(displayName, bytes, mime)
            }.onSuccess { doc ->
                activity.runOnUiThread {
                    uploadingScheme = false
                    renderSchemeDocs()
                    toast("Scheme loaded: ${doc.name}")
                }
            }.onFailure { err ->
                activity.runOnUiThread {
                    uploadingScheme = false
                    renderSchemeDocs()
                    toast(err.message ?: "Could not extract scheme document")
                }
            }
        }
    }

    private fun handlePickedLeadsUri(uri: Uri) {
        if (uploadingLeads) return
        uploadingLeads = true
        uploadLeadsBtn.isEnabled = false
        uploadLeadsBtn.text = "Reading..."
        val displayName = queryDisplayName(uri) ?: "leads.csv"
        val mime = runCatching { activity.contentResolver.getType(uri) }.getOrNull()
        val existing = SalesQueueManager.existingMatchKeys()
        val spamKeys = SpamClassifier.getBlockedSet(activity)
        io.execute {
            runCatching {
                val bytes = readUriCapped(uri, com.callmind.ai.sales.LeadImporter.MAX_IMPORT_BYTES)
                LeadImporter.parseFile(displayName, bytes, mime, existing, spamKeys)
            }.onSuccess { result ->
                activity.runOnUiThread {
                    uploadingLeads = false
                    uploadLeadsBtn.isEnabled = true
                    uploadLeadsBtn.text = "Upload CSV/TXT"
                    confirmAndAddImport(result, clearPasteBox = false)
                }
            }.onFailure { err ->
                activity.runOnUiThread {
                    uploadingLeads = false
                    uploadLeadsBtn.isEnabled = true
                    uploadLeadsBtn.text = "Upload CSV/TXT"
                    toast(err.message ?: "Could not read phone numbers file")
                }
            }
        }
    }

    private fun openContactsMultiPicker() {
        if (activity.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            toast("Allow Contacts permission from the Contacts screen first")
            activity.startActivity(Intent(activity, ContactsActivity::class.java))
            return
        }
        io.execute {
            val contacts = PhoneContacts.loadAll(activity)
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                if (contacts.isEmpty()) {
                    toast("No contacts found on this phone")
                    return@runOnUiThread
                }
                val labels = contacts.map { "${it.name} (${it.number})" }.toTypedArray()
                val checked = BooleanArray(contacts.size)
                AlertDialog.Builder(activity, R.style.Cm_Dialog)
                    .setTitle("Add from contacts")
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setPositiveButton("Add selected") { _, _ ->
                        val raw = contacts.filterIndexed { idx, _ -> checked[idx] }
                            .joinToString("\n") { "${it.name}, ${it.number}" }
                        if (raw.isNotEmpty()) {
                            val result = LeadImporter.parseFreeText(
                                raw,
                                SalesQueueManager.existingMatchKeys(),
                                SpamClassifier.getBlockedSet(activity),
                            )
                            confirmAndAddImport(result, clearPasteBox = false)
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun confirmAndAddImport(result: LeadImporter.ImportResult, clearPasteBox: Boolean) {
        if (result.leads.isEmpty()) {
            toast("No new valid numbers (${result.duplicateCount} duplicates, ${result.invalidCount} invalid).")
            return
        }
        val summary = buildString {
            append("${result.leads.size} new number(s) ready to add.")
            if (result.duplicateCount > 0) append("\n• ${result.duplicateCount} duplicate(s) skipped")
            if (result.invalidCount > 0) append("\n• ${result.invalidCount} invalid line(s) ignored")
            if (result.spamCount > 0) append("\n• ${result.spamCount} on your Spam list (auto-skipped if toggle is on)")
        }
        AlertDialog.Builder(activity, R.style.Cm_Dialog)
            .setTitle("Add to sales queue?")
            .setMessage(summary)
            .setPositiveButton("Add ${result.leads.size}") { _, _ ->
                val added = SalesQueueManager.addParsedLeads(result.leads)
                if (clearPasteBox) pasteInput.setText("")
                toast("Added $added number(s) to queue")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun readUriCapped(uri: Uri, maxBytes: Int): ByteArray {
        val stream = activity.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open selected file.")
        return stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > maxBytes) {
                    throw IllegalArgumentException("File exceeds ${maxBytes / (1024 * 1024)} MB limit.")
                }
            }
            out.toByteArray()
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun divider(): View = View(activity).apply {
        setBackgroundColor(activity.getColor(R.color.line))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()

    companion object {
        const val REQ_PICK_SCHEME_DOC = 2010
        const val REQ_PICK_LEADS_FILE = 2011
    }
}
