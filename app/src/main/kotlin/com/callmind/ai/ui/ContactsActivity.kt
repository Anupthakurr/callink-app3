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
import java.util.concurrent.Executors

/**
 * Full on-device contacts browser integrated with GoCall.AI.
 * Lets users search all phone contacts, select one for the dialer composer,
 * or immediately place a manual or AI call right from any row.
 */
class ContactsActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()

    private lateinit var countText: TextView
    private lateinit var searchInput: EditText
    private lateinit var clearSearch: TextView
    private lateinit var filterAll: TextView
    private lateinit var filterStarred: TextView
    private lateinit var permissionCard: View
    private lateinit var grantButton: Button
    private lateinit var loadingRow: View
    private lateinit var loadingWave: VoicePulseView
    private lateinit var emptyText: TextView
    private lateinit var listView: ListView

    private var allContacts: List<PhoneContacts.ContactEntry> = emptyList()
    private var visibleContacts: List<PhoneContacts.ContactEntry> = emptyList()
    private var starredOnly = false
    private var pendingCall: Triple<String, Boolean, String?>? = null

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = visibleContacts.size
        override fun getItem(position: Int): PhoneContacts.ContactEntry = visibleContacts[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(this@ContactsActivity)
                .inflate(R.layout.item_contact_row, parent, false)
            val holder = (view.tag as? RowHolder) ?: RowHolder(view).also { view.tag = it }
            val entry = visibleContacts[position]

            holder.name.text = entry.name
            holder.star.visibility = if (entry.starred) View.VISIBLE else View.GONE
            holder.number.text = "${entry.number} · ${entry.label}"
            holder.avatarText.text = PhoneContacts.initialsFor(entry.name)

            if (!entry.photoUri.isNullOrBlank()) {
                val applied = runCatching {
                    holder.avatarImage.setImageURI(Uri.parse(entry.photoUri))
                    holder.avatarImage.drawable != null
                }.getOrDefault(false)
                holder.avatarImage.visibility = if (applied) View.VISIBLE else View.GONE
                holder.avatarText.visibility = if (applied) View.GONE else View.VISIBLE
            } else {
                holder.avatarImage.visibility = View.GONE
                holder.avatarText.visibility = View.VISIBLE
            }

            holder.aiButton.setOnClickListener { showAiCallDialog(entry) }
            holder.manualButton.setOnClickListener { placeContactCall(entry.number, useAi = false, goal = null) }
            return view
        }
    }

    private class RowHolder(root: View) {
        val avatarText: TextView = root.findViewById(R.id.contactAvatarText)
        val avatarImage: ImageView = root.findViewById(R.id.contactAvatarImage)
        val name: TextView = root.findViewById(R.id.contactNameText)
        val star: TextView = root.findViewById(R.id.contactStarBadge)
        val number: TextView = root.findViewById(R.id.contactNumberText)
        val aiButton: Button = root.findViewById(R.id.contactAiCallButton)
        val manualButton: Button = root.findViewById(R.id.contactManualCallButton)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CallMindBackend.initialize(this)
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
            val entry = visibleContacts.getOrNull(position) ?: return@setOnItemClickListener
            setResult(
                RESULT_OK,
                Intent()
                    .putExtra(EXTRA_NAME, entry.name)
                    .putExtra(EXTRA_NUMBER, entry.number),
            )
            finish()
        }

        findViewById<Button>(R.id.contactsBackButton).setOnClickListener { finish() }
        clearSearch.setOnClickListener { searchInput.setText("") }
        filterAll.setOnClickListener { setFilter(starred = false) }
        filterStarred.setOnClickListener { setFilter(starred = true) }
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
        if (hasContactsPermission()) {
            permissionCard.visibility = View.GONE
            if (allContacts.isEmpty()) loadContacts()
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

    private fun showPermissionState() {
        loadingRow.visibility = View.GONE
        emptyText.visibility = View.GONE
        listView.visibility = View.GONE
        permissionCard.visibility = View.VISIBLE
        countText.text = "Permission required"
    }

    private fun requestContactsPermissionOrSettings() {
        if (hasContactsPermission()) {
            loadContacts()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_READ_CONTACTS)
    }

    private fun loadContacts() {
        permissionCard.visibility = View.GONE
        emptyText.visibility = View.GONE
        listView.visibility = View.GONE
        loadingRow.visibility = View.VISIBLE
        countText.text = "Loading contacts..."
        io.execute {
            val loaded = PhoneContacts.loadAll(this)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                allContacts = loaded
                loadingRow.visibility = View.GONE
                applyFilter()
            }
        }
    }

    private fun setFilter(starred: Boolean) {
        starredOnly = starred
        filterAll.setBackgroundResource(if (!starred) R.drawable.bg_chip_selected else R.drawable.bg_chip)
        filterAll.setTextColor(getColor(if (!starred) R.color.hero_ink else R.color.ink))
        filterStarred.setBackgroundResource(if (starred) R.drawable.bg_chip_selected else R.drawable.bg_chip)
        filterStarred.setTextColor(getColor(if (starred) R.color.hero_ink else R.color.ink))
        applyFilter()
    }

    private fun applyFilter() {
        if (!hasContactsPermission()) return
        val q = searchInput.text?.toString().orEmpty()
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

    private fun showAiCallDialog(entry: PhoneContacts.ContactEntry) {
        if (!CallMindBackend.settings().geminiConfigured) {
            toast("Add your Gemini API key in Config first")
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
        }
        val input = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_field)
            hint = "What should GoCall.AI say or ask?"
            textSize = 14f
            setTextColor(getColor(R.color.ink))
            setHintTextColor(getColor(R.color.hint))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minLines = 2
            maxLines = 4
            val existingGoal = intent.getStringExtra(EXTRA_INITIAL_GOAL).orEmpty()
            if (existingGoal.isNotBlank()) setText(existingGoal)
        }
        val presets = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        listOf(
            "Book table" to "Ask to book a table for 2 tonight at 8 PM and confirm the booking.",
            "Reminder" to "Politely remind ${entry.name} about our meeting tomorrow at 10 AM.",
            "Callback" to "Let ${entry.name} know I called and ask when is a good time to call back.",
        ).forEach { (label, prompt) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(getColor(R.color.ink))
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
                setOnClickListener { input.setText(prompt) }
            }
            presets.addView(chip)
        }
        box.addView(input)
        box.addView(presets)

        AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle("AI Call · ${entry.name}")
            .setMessage(entry.number)
            .setView(box)
            .setPositiveButton("Start AI Call") { _, _ ->
                val goal = input.text.toString().trim().takeIf { it.isNotEmpty() }
                placeContactCall(entry.number, useAi = true, goal = goal)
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
                    loadContacts()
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
    }
}
