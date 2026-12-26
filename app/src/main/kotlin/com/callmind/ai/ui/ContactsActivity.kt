package com.callmind.ai.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.callmind.ai.R
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.telecom.PhoneContacts
import com.callmind.ai.telecom.SpamClassifier
import java.util.concurrent.Executors

/**
 * Full on-device contacts browser integrated with GoCall.AI.
 * Lets users search all phone contacts, select one for the dialer composer,
 * or immediately place a manual or AI call right from any row.
 */
class ContactsActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()

    private enum class FilterMode { ALL, STARRED, RECENTS, SPAM }

    private lateinit var countText: TextView
    private lateinit var searchInput: EditText
    private lateinit var clearSearch: ImageView
    private lateinit var filterAll: TextView
    private lateinit var filterStarred: TextView
    private lateinit var filterRecents: TextView
    private lateinit var filterSpam: TextView
    private lateinit var spamBanner: View
    private lateinit var spamSummaryText: TextView
    private lateinit var callLogBanner: View
    private lateinit var permissionCard: View
    private lateinit var grantButton: Button
    private lateinit var loadingRow: View
    private lateinit var loadingWave: VoicePulseView
    private lateinit var emptyText: TextView
    private lateinit var listView: ListView

    private var allContacts: List<PhoneContacts.ContactEntry> = emptyList()
    private var visibleContacts: List<PhoneContacts.ContactEntry> = emptyList()
    private var allRecents: List<PhoneContacts.RecentCallEntry> = emptyList()
    private var visibleRecents: List<PhoneContacts.RecentCallEntry> = emptyList()
    private var allSpam: List<SpamClassifier.SpamItem> = emptyList()
    private var visibleSpam: List<SpamClassifier.SpamItem> = emptyList()
    private var blockedKeys: Set<String> = emptySet()
    private var filterMode = FilterMode.ALL
    private var pendingCall: Triple<String, Boolean, String?>? = null

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = when (filterMode) {
            FilterMode.RECENTS -> visibleRecents.size
            FilterMode.SPAM -> visibleSpam.size
            else -> visibleContacts.size
        }

        override fun getItem(position: Int): Any = when (filterMode) {
            FilterMode.RECENTS -> visibleRecents[position]
            FilterMode.SPAM -> visibleSpam[position]
            else -> visibleContacts[position]
        }

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(this@ContactsActivity)
                .inflate(R.layout.item_contact_row, parent, false)
            val holder = (view.tag as? RowHolder) ?: RowHolder(view).also { view.tag = it }

            when (filterMode) {
                FilterMode.SPAM -> {
                    val item = visibleSpam[position]
                    bindAvatar(holder, item.name, item.photoUri)
                    holder.name.text = item.name
                    holder.star.visibility = View.GONE
                    bindSpamBadge(holder.spamBadge, isSpam = true)
                    val time = PhoneContacts.formatRecentTime(item.lastTimestampMs)
                    holder.number.text = if (time.isNotEmpty()) "${item.number}, $time" else item.number
                    holder.number.setTextColor(getColor(R.color.bad))
                    bindSpamButton(holder.spamButton, item.name, item.number, isSpam = true)
                    holder.aiButton.setOnClickListener { showAiCallDialog(item.name, item.number) }
                    holder.manualButton.setOnClickListener { placeContactCall(item.number, useAi = false, goal = null) }
                }
                FilterMode.RECENTS -> {
                    val entry = visibleRecents[position]
                    bindAvatar(holder, entry.name, entry.photoUri)
                    holder.name.text = if (entry.isAiCall) "${entry.name} (AI)" else entry.name
                    holder.star.visibility = View.GONE
                    val flagged = SpamClassifier.isSpam(entry.number, blockedKeys)
                    bindSpamBadge(holder.spamBadge, isSpam = flagged)
                    val direction = when (entry.callType) {
                        "incoming" -> "In"
                        "missed" -> "Missed"
                        "rejected" -> "Declined"
                        else -> "Out"
                    }
                    val dur = PhoneContacts.formatCallDuration(entry.durationSec)
                    val time = PhoneContacts.formatRecentTime(entry.timestampMs)
                    holder.number.text = buildString {
                        append(direction)
                        if (time.isNotEmpty()) append(", ").append(time)
                        if (dur.isNotEmpty()) append(", ").append(dur)
                        if (entry.name != entry.number) append(", ").append(entry.number)
                    }
                    holder.number.setTextColor(
                        getColor(
                            if (flagged || entry.callType == "missed" || entry.callType == "rejected") R.color.bad else R.color.muted,
                        ),
                    )
                    bindSpamButton(holder.spamButton, entry.name, entry.number, isSpam = flagged)
                    holder.aiButton.setOnClickListener { showAiCallDialog(entry.name, entry.number) }
                    holder.manualButton.setOnClickListener { placeContactCall(entry.number, useAi = false, goal = null) }
                }
                else -> {
                    val entry = visibleContacts[position]
                    bindAvatar(holder, entry.name, entry.photoUri)
                    holder.name.text = entry.name
                    holder.star.visibility = if (entry.starred) View.VISIBLE else View.GONE
                    val flagged = SpamClassifier.isSpam(entry.number, blockedKeys)
                    bindSpamBadge(holder.spamBadge, isSpam = flagged)
                    holder.number.text = "${entry.number}, ${entry.label}"
                    holder.number.setTextColor(getColor(if (flagged) R.color.bad else R.color.muted))
                    bindSpamButton(holder.spamButton, entry.name, entry.number, isSpam = flagged)
                    holder.aiButton.setOnClickListener { showAiCallDialog(entry.name, entry.number) }
                    holder.manualButton.setOnClickListener { placeContactCall(entry.number, useAi = false, goal = null) }
                }
            }
            return view
        }
    }

    private fun bindSpamBadge(badge: TextView, isSpam: Boolean) {
        if (isSpam) {
            badge.visibility = View.VISIBLE
            badge.text = "Spam"
            badge.setTextColor(getColor(R.color.bad))
            badge.setBackgroundResource(R.drawable.bg_chip)
            badge.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.bad_bg))
        } else {
            badge.visibility = View.GONE
        }
    }

    private fun bindSpamButton(btn: Button, name: String, number: String, isSpam: Boolean) {
        btn.text = if (isSpam) "Not spam" else "Mark spam"
        btn.setTextColor(getColor(if (isSpam) R.color.live_text else R.color.bad))
        btn.setOnClickListener {
            if (isSpam) {
                SpamClassifier.unmarkSpam(this, number)
                toast("Removed $name from spam")
            } else {
                SpamClassifier.markSpam(this, number)
                toast("Marked $name as spam")
            }
            refreshSpamListOnly()
        }
    }

    private fun bindAvatar(holder: RowHolder, name: String, photoUri: String?) {
        holder.avatarText.text = PhoneContacts.initialsFor(name)
        if (!photoUri.isNullOrBlank()) {
            val applied = runCatching {
                holder.avatarImage.setImageURI(Uri.parse(photoUri))
                holder.avatarImage.drawable != null
            }.getOrDefault(false)
            holder.avatarImage.visibility = if (applied) View.VISIBLE else View.GONE
            holder.avatarText.visibility = if (applied) View.GONE else View.VISIBLE
        } else {
            holder.avatarImage.visibility = View.GONE
            holder.avatarText.visibility = View.VISIBLE
        }
    }

    private class RowHolder(root: View) {
        val avatarText: TextView = root.findViewById(R.id.contactAvatarText)
        val avatarImage: ImageView = root.findViewById(R.id.contactAvatarImage)
        val name: TextView = root.findViewById(R.id.contactNameText)
        val spamBadge: TextView = root.findViewById(R.id.contactSpamBadge)
        val star: ImageView = root.findViewById(R.id.contactStarBadge)
        val number: TextView = root.findViewById(R.id.contactNumberText)
        val aiButton: Button = root.findViewById(R.id.contactAiCallButton)
        val manualButton: Button = root.findViewById(R.id.contactManualCallButton)
        val spamButton: Button = root.findViewById(R.id.contactMarkSpamButton)
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        ThemeHelper.applyActivityOverride(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CallMindBackend.initialize(this)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.activity_contacts)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            view.setPadding(dp(16) + bars.left, dp(12) + bars.top, dp(16) + bars.right, dp(12) + bars.bottom)
            insets
        }

        countText = findViewById(R.id.contactsCountText)
        searchInput = findViewById(R.id.contactsSearchInput)
        clearSearch = findViewById(R.id.contactsClearSearch)
        filterAll = findViewById(R.id.contactsFilterAll)
        filterStarred = findViewById(R.id.contactsFilterStarred)
        filterRecents = findViewById(R.id.contactsFilterRecents)
        filterSpam = findViewById(R.id.contactsFilterSpam)
        spamBanner = findViewById(R.id.contactsSpamBanner)
        spamSummaryText = findViewById(R.id.contactsSpamSummaryText)
        findViewById<Button>(R.id.contactsAddSpamButton).setOnClickListener { showReportSpamDialog() }
        callLogBanner = findViewById(R.id.contactsCallLogBanner)
        findViewById<Button>(R.id.contactsGrantCallLogButton).setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG), REQ_READ_CALL_LOG)
        }
        permissionCard = findViewById(R.id.contactsPermissionCard)
        grantButton = findViewById(R.id.contactsGrantButton)
        loadingRow = findViewById(R.id.contactsLoadingRow)
        loadingWave = findViewById<VoicePulseView>(R.id.contactsLoadingWave).apply {
            compact = true
            energy = 0.8f
        }
        emptyText = findViewById(R.id.contactsEmptyText)
        listView = findViewById(R.id.contactsListView)
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            val (name, number) = when (filterMode) {
                FilterMode.RECENTS -> {
                    val r = visibleRecents.getOrNull(position) ?: return@setOnItemClickListener
                    r.name to r.number
                }
                FilterMode.SPAM -> {
                    val s = visibleSpam.getOrNull(position) ?: return@setOnItemClickListener
                    s.name to s.number
                }
                else -> {
                    val c = visibleContacts.getOrNull(position) ?: return@setOnItemClickListener
                    c.name to c.number
                }
            }
            setResult(
                RESULT_OK,
                Intent()
                    .putExtra(EXTRA_NAME, name)
                    .putExtra(EXTRA_NUMBER, number),
            )
            finish()
        }

        findViewById<Button>(R.id.contactsBackButton).setOnClickListener { finish() }
        clearSearch.setOnClickListener { searchInput.setText("") }
        filterAll.setOnClickListener { setFilter(FilterMode.ALL) }
        filterStarred.setOnClickListener { setFilter(FilterMode.STARRED) }
        filterRecents.setOnClickListener { setFilter(FilterMode.RECENTS) }
        filterSpam.setOnClickListener { setFilter(FilterMode.SPAM) }
        grantButton.setOnClickListener { requestContactsPermissionOrSettings() }

        searchInput.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    clearSearch.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    applyFilter()
                }
            },
        )
    }

    override fun onResume() {
        super.onResume()
        if (filterMode == FilterMode.RECENTS || filterMode == FilterMode.SPAM) {
            loadData()
        } else if (hasContactsPermission()) {
            permissionCard.visibility = View.GONE
            loadData()
        } else {
            showPermissionState()
        }
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun hasContactsPermission(): Boolean =
        checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private fun hasCallLogPermission(): Boolean =
        checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    private fun showPermissionState() {
        loadingRow.visibility = View.GONE
        emptyText.visibility = View.GONE
        listView.visibility = View.GONE
        callLogBanner.visibility = View.GONE
        permissionCard.visibility = View.VISIBLE
        countText.text = "Permission required"
    }

    private fun requestContactsPermissionOrSettings() {
        if (hasContactsPermission()) {
            loadData()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_READ_CONTACTS)
    }

    private fun loadData() {
        permissionCard.visibility = View.GONE
        emptyText.visibility = View.GONE
        if (allContacts.isEmpty() && allRecents.isEmpty() && allSpam.isEmpty()) {
            listView.visibility = View.GONE
            loadingRow.visibility = View.VISIBLE
        }
        countText.text = when (filterMode) {
            FilterMode.RECENTS -> "Loading call history..."
            FilterMode.SPAM -> "Loading spam list..."
            else -> "Loading contacts..."
        }
        val canReadContacts = hasContactsPermission()
        val canReadLog = hasCallLogPermission()
        val blocked = SpamClassifier.getBlockedSet(this)
        io.execute {
            val loadedContacts = if (canReadContacts) PhoneContacts.loadAll(this) else emptyList()
            val sysLog = if (canReadLog) PhoneContacts.loadSystemCallLog(this, loadedContacts, 150) else emptyList()
            val appCalls = CallMindBackend.listCalls(120)
            val mergedRecents = PhoneContacts.mergeRecents(sysLog, appCalls, loadedContacts)
            val spamList = SpamClassifier.buildSpamList(loadedContacts, mergedRecents, blocked)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                blockedKeys = blocked
                allContacts = loadedContacts
                allRecents = mergedRecents
                allSpam = spamList
                loadingRow.visibility = View.GONE
                applyFilter()
            }
        }
    }

    private fun refreshSpamListOnly() {
        blockedKeys = SpamClassifier.getBlockedSet(this)
        allSpam = SpamClassifier.buildSpamList(allContacts, allRecents, blockedKeys)
        applyFilter()
    }

    private fun setFilter(mode: FilterMode) {
        filterMode = mode
        listOf(
            filterAll to (mode == FilterMode.ALL),
            filterStarred to (mode == FilterMode.STARRED),
            filterRecents to (mode == FilterMode.RECENTS),
            filterSpam to (mode == FilterMode.SPAM),
        ).forEach { (view, selected) ->
            view.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_tonal)
            val textColor = when {
                selected -> R.color.accent
                view === filterSpam -> R.color.bad
                else -> R.color.ink
            }
            view.setTextColor(getColor(textColor))
        }
        if (mode == FilterMode.RECENTS || mode == FilterMode.SPAM) {
            permissionCard.visibility = View.GONE
            if (allRecents.isEmpty() && allSpam.isEmpty()) loadData() else applyFilter()
        } else if (!hasContactsPermission()) {
            showPermissionState()
        } else {
            applyFilter()
        }
    }

    private fun applyFilter() {
        val q = searchInput.text?.toString().orEmpty()
        filterSpam.text = if (allSpam.isNotEmpty()) "Spam (${allSpam.size})" else "Spam"

        if (filterMode == FilterMode.SPAM) {
            permissionCard.visibility = View.GONE
            callLogBanner.visibility = View.GONE
            spamBanner.visibility = View.VISIBLE
            spamSummaryText.text = if (allSpam.size == 1) "1 number marked as spam" else "${allSpam.size} numbers marked as spam"
            visibleSpam = SpamClassifier.filterSpam(allSpam, q)
            adapter.notifyDataSetChanged()
            countText.text = when {
                allSpam.isEmpty() -> "No spam numbers saved"
                q.isNotBlank() -> "${visibleSpam.size} of ${allSpam.size} spam numbers"
                else -> "${allSpam.size} spam numbers"
            }
            emptyText.text = if (allSpam.isEmpty()) {
                "No numbers marked as spam yet.\nTap Mark spam on any contact or call."
            } else {
                "No spam numbers match \"$q\"."
            }
            emptyText.visibility = if (visibleSpam.isEmpty()) View.VISIBLE else View.GONE
            listView.visibility = if (visibleSpam.isEmpty()) View.GONE else View.VISIBLE
            return
        }
        spamBanner.visibility = View.GONE

        if (filterMode == FilterMode.RECENTS) {
            permissionCard.visibility = View.GONE
            callLogBanner.visibility = if (hasCallLogPermission()) View.GONE else View.VISIBLE
            visibleRecents = PhoneContacts.filterRecents(allRecents, q)
            adapter.notifyDataSetChanged()
            countText.text = when {
                allRecents.isEmpty() -> "No recent calls yet"
                q.isNotBlank() -> "${visibleRecents.size} of ${allRecents.size} recent calls"
                else -> "${allRecents.size} recent calls"
            }
            emptyText.text = if (allRecents.isEmpty()) "No call history found yet." else "No calls match \"$q\"."
            emptyText.visibility = if (visibleRecents.isEmpty()) View.VISIBLE else View.GONE
            listView.visibility = if (visibleRecents.isEmpty()) View.GONE else View.VISIBLE
            return
        }
        callLogBanner.visibility = View.GONE
        if (!hasContactsPermission()) return
        val starredOnly = filterMode == FilterMode.STARRED
        visibleContacts = PhoneContacts.filter(allContacts, q, starredOnly)
        adapter.notifyDataSetChanged()
        countText.text = when {
            allContacts.isEmpty() -> "No contacts on this phone"
            q.isNotBlank() || starredOnly -> "${visibleContacts.size} of ${allContacts.size} contacts"
            else -> "${allContacts.size} contacts on this phone"
        }
        emptyText.text = when {
            allContacts.isEmpty() -> "No phone numbers found in your Contacts app."
            starredOnly && q.isBlank() -> "No starred contacts yet."
            else -> "No contacts match \"$q\"."
        }
        emptyText.visibility = if (visibleContacts.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (visibleContacts.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showReportSpamDialog() {
        val input = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_field)
            hint = "+91 98765 43210"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setTextColor(getColor(R.color.ink))
            setHintTextColor(getColor(R.color.hint))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
            addView(input)
        }
        AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle("Add spam number")
            .setMessage("Saved locally on this phone and badged across Contacts and Call history.")
            .setView(box)
            .setPositiveButton("Mark spam") { _, _ ->
                val raw = input.text.toString().trim()
                if (SpamClassifier.matchKey(raw).isEmpty()) {
                    toast("Enter a valid phone number")
                } else {
                    SpamClassifier.markSpam(this, raw)
                    refreshSpamListOnly()
                    toast("Marked $raw as spam")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAiCallDialog(name: String, number: String) {
        if (!CallMindBackend.settings().geminiConfigured) {
            toast("Add your Gemini API key in Config first")
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }
        val input = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_field)
            hint = "What should GoCall.AI say or ask?"
            textSize = 14f
            setTextColor(getColor(R.color.ink))
            setHintTextColor(getColor(R.color.hint))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minLines = 2
            maxLines = 4
            val existingGoal = intent.getStringExtra(EXTRA_INITIAL_GOAL).orEmpty()
            if (existingGoal.isNotBlank()) setText(existingGoal)
        }
        val presets = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        listOf(
            "Book table" to "Ask to book a table for 2 tonight at 8 PM and confirm the booking.",
            "Reminder" to "Politely remind $name about our meeting tomorrow at 10 AM.",
            "Callback" to "Let $name know I called and ask when is a good time to call back.",
        ).forEach { (label, prompt) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 12f
                setBackgroundResource(R.drawable.bg_chip_tonal)
                setTextColor(getColor(R.color.ink))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) }
                setOnClickListener { input.setText(prompt) }
            }
            presets.addView(chip)
        }
        box.addView(input)
        box.addView(presets)

        AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle("AI call: $name")
            .setMessage(number)
            .setView(box)
            .setPositiveButton("Start AI call") { _, _ ->
                val goal = input.text.toString().trim().takeIf { it.isNotEmpty() }
                placeContactCall(number, useAi = true, goal = goal)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun placeContactCall(number: String, useAi: Boolean, goal: String?) {
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            pendingCall = Triple(number, useAi, goal)
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE), REQ_CALL_PHONE)
            return
        }
        CallMindBackend.placeCall(number, useAi, goal) { ok, _, err ->
            runOnUiThread {
                if (ok) {
                    finish()
                } else {
                    toast(err ?: "Could not place call")
                }
            }
        }
    }

    @Deprecated("Minimal permission callback without AndroidX")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_READ_CONTACTS -> {
                if (granted) {
                    loadData()
                } else if (!shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS)) {
                    AlertDialog.Builder(this, R.style.Cm_Dialog)
                        .setTitle("Enable Contacts permission")
                        .setMessage("Open App Info -> Permissions -> Contacts and select Allow so GoCall.AI can display your contacts.")
                        .setPositiveButton("Open App Info") { _, _ ->
                            runCatching {
                                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                            }
                        }
                        .setNegativeButton("Close", null)
                        .show()
                } else {
                    toast("Contacts permission is needed to browse contacts")
                }
            }
            REQ_READ_CALL_LOG -> {
                loadData()
                if (!granted) toast("Call Log denied — showing GoCall.AI call history only")
            }
            REQ_CALL_PHONE -> {
                val p = pendingCall
                pendingCall = null
                if (granted && p != null) placeContactCall(p.first, p.second, p.third)
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        const val EXTRA_NAME = "contact_name"
        const val EXTRA_NUMBER = "contact_number"
        const val EXTRA_INITIAL_GOAL = "initial_goal"
        private const val REQ_READ_CONTACTS = 3001
        private const val REQ_CALL_PHONE = 3002
        private const val REQ_READ_CALL_LOG = 3003
    }
}
