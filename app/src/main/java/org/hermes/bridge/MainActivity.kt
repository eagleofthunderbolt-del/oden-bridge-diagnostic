package org.hermes.bridge

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.view.ContextThemeWrapper
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var monitoringButton: Button
    private lateinit var metadata: TextView
    private lateinit var captured: TextView
    private lateinit var nodeReport: TextView
    private lateinit var eventHistory: TextView
    private lateinit var eventSummary: TextView
    private lateinit var nightModeButton: Button
    private lateinit var heartbeatButton: Button
    private lateinit var quarantineButton: Button
    private lateinit var confirmDeliveryButton: Button
    private lateinit var rootLayout: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 28)
        }
        val title = TextView(this).apply {
            text = installedOdinVersionLabel(this@MainActivity)
            textSize = 22f
        }
        status = TextView(this).apply { textSize = 16f; setPadding(0, 18, 0, 12) }
        val explain = TextView(this).apply {
            text = "Odin monitors ChatGPT accessibility events but retains only explicit Odin action markers, exact context-handoff controls, and operational metadata needed for verification. Ordinary conversation text and full accessibility-node dumps are not stored. It accepts allowlisted DEVICE_TIME, DEVICE_STATUS, DIAGNOSTICS, and UPDATE_SELF actions, and checks that the composer is empty before sending. Exact result visibility does not prove which conversation is open, so Odin waits for you to visually verify the intended chat and explicitly attest delivery; this is a user assertion, not a server receipt. If you do not attest before the timeout, the result becomes UNKNOWN and is never resent. While ChatGPT is generating, Odin waits before processing action markers, switching chats, or sending. Promotional Astra/Pro banners are ignored. For context continuation, Odin never clicks Continue in a new chat, never clears the composer, and never switches conversations automatically. You must choose the new chat yourself; Odin will only restore a saved continuation after it detects the new conversation and an empty composer. Optional heartbeat messages are OFF by default. You can enable or disable them with the Heartbeat button; when enabled, Odin sends one every ten minutes only while ChatGPT is foregrounded, idle, and its composer is empty. Android may delay delivery while the service or app is inactive. Missing or disabled Send controls are retried conservatively while the exact generated draft remains unchanged; uncertain sends are never blindly repeated. Uncertain results are preserved for manual review in the quarantine archive. Copy a result before deleting its archived copy; replay protection remains permanent. If the archive is full, the active result stays in place and new actions remain blocked until you free space. It does not run shell commands or access arbitrary files. Network access is limited to explicit update checks. Pause stops monitoring."
            textSize = 14f
            setPadding(0, 0, 0, 12)
        }
        val refreshButton = Button(this).apply {
            text = "Refresh diagnostics"
            setOnClickListener { refreshDiagnostics(); Toast.makeText(this@MainActivity, "Diagnostics refreshed", Toast.LENGTH_SHORT).show() }
        }
        val settings = Button(this).apply {
            text = "Open Accessibility Settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        val updateButton = Button(this).apply {
            text = "Update Odin"
            setOnClickListener { clickedView ->
                clickedView.isEnabled = false
                (clickedView as Button).text = "Checking releases..."
                UpdateManager.checkForUpdate(this@MainActivity) { result ->
                    runOnUiThread {
                        clickedView.isEnabled = true
                        (clickedView as Button).text = "Update Odin"
                        Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_LONG).show()
                        if (result.updateReady) {
                            val installMessage = UpdateManager.installDownloadedUpdate(this@MainActivity)
                            Toast.makeText(this@MainActivity, installMessage, Toast.LENGTH_LONG).show()
                        }
                        refreshDiagnostics()
                    }
                }
            }
        }
        nightModeButton = Button(this).apply {
            setOnClickListener {
                val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
                val dark = !prefs.getBoolean("ui_dark_mode", false)
                prefs.edit().putBoolean("ui_dark_mode", dark).apply()
                applyUiTheme()
            }
        }
        monitoringButton = Button(this).apply {
            setOnClickListener { toggleMonitoring() }
        }
        heartbeatButton = Button(this).apply {
            setOnClickListener {
                val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
                val enabled = !prefs.getBoolean("heartbeat_enabled", false)
                prefs.edit().putBoolean("heartbeat_enabled", enabled).apply()
                sendBroadcast(Intent(ChatGptAccessibilityService.ACTION_HEARTBEAT_SETTING_CHANGED).setPackage(packageName))
                refreshDiagnostics()
                Toast.makeText(this@MainActivity,
                    if (enabled) "Heartbeat enabled" else "Heartbeat disabled",
                    Toast.LENGTH_SHORT).show()
            }
        }
        val copy = Button(this).apply {
            text = "Copy all diagnostic logs"
            setOnClickListener { copyAllLogs() }
        }
        quarantineButton = Button(this).apply {
            text = "Review uncertain results"
            setOnClickListener { showQuarantinedPayloads() }
        }
        confirmDeliveryButton = Button(this).apply {
            text = "No delivery awaiting confirmation"
            isEnabled = false
            setOnClickListener { showUserAttestedDeliveryConfirmation() }
        }
        val clear = Button(this).apply {
            text = "Clear logs…"
            setOnClickListener {
                AlertDialog.Builder(ContextThemeWrapper(this@MainActivity,
                    if (getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
                        .getBoolean("ui_dark_mode", false)) android.R.style.Theme_Material_Dialog_Alert
                    else android.R.style.Theme_Material_Light_Dialog_Alert))
                    .setTitle("Clear diagnostic history?")
                    .setMessage("This clears diagnostic logs and counters only. Pending actions, processed-action protection, monitoring state, and operational settings are preserved. Copy logs first if you need a record.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Clear") { _, _ ->
                        val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
                        val diagnosticKeys = arrayOf(
                            "latest_text", "latest_meta", "latest_nodes", "latest_capture_time",
                            "action_history", "event_history", "action_history_records",
                            "event_history_records", "service_connected_time",
                            "last_service_event_time", "last_chatgpt_event_time",
                            "last_other_event_time", "chatgpt_event_count", "other_event_count",
                            "capture_count", "duplicate_capture_count", "no_active_root_count",
                            "rejected_root_count"
                        )
                        val edit = prefs.edit()
                        diagnosticKeys.forEach { edit.remove(it) }
                        edit.apply()
                        metadata.text = "No diagnostic event captured yet."
                        captured.text = "Privacy mode: ordinary conversation text is not collected or stored."
                        nodeReport.text = "No node details captured yet."
                        eventHistory.text = "No accessibility events recorded yet."
                        eventSummary.text = "Counters reset."
                        refreshDiagnostics()
                    }
                    .show()
            }
        }

        val buttonGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 12)
        }
        fun addButtonRow(first: Button, second: Button) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val firstParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            firstParams.setMargins(0, 4, 6, 4)
            val secondParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            secondParams.setMargins(6, 4, 0, 4)
            row.addView(first, firstParams)
            row.addView(second, secondParams)
            buttonGrid.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        addButtonRow(monitoringButton, nightModeButton)
        addButtonRow(settings, updateButton)
        addButtonRow(heartbeatButton, refreshButton)
        addButtonRow(copy, clear)
        buttonGrid.addView(confirmDeliveryButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 4, 0, 4) })
        buttonGrid.addView(quarantineButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 4, 0, 4) })

        val metaTitle = sectionTitle("Latest capture diagnostics")
        metadata = bodyText()
        val textTitle = sectionTitle("Conversation text collection")
        captured = bodyText()
        val nodesTitle = sectionTitle("Accessibility node details")
        nodeReport = bodyText()
        eventSummary = bodyText()
        eventHistory = bodyText()

        rootLayout = layout
        layout.addView(title)
        layout.addView(status)
        layout.addView(explain)
        layout.addView(buttonGrid)
        layout.addView(sectionTitle("Background and event summary"))
        layout.addView(eventSummary)
        layout.addView(metaTitle)
        layout.addView(metadata)
        layout.addView(textTitle)
        layout.addView(captured)
        layout.addView(nodesTitle)
        layout.addView(nodeReport)
        layout.addView(sectionTitle("Recent accessibility event history (up to 200, with automatic retention)"))
        layout.addView(eventHistory)

        setContentView(ScrollView(this).apply { addView(layout) })
        applyUiTheme()
        refreshDiagnostics()
    }

    private fun showUserAttestedDeliveryConfirmation() {
        val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
        val requestId = prefs.getString("pending_action_id", null)
        val result = prefs.getString("pending_action_result", null)
        val identityDigest = prefs.getString("pending_action_identity_digest", null)
        val generation = prefs.getInt("pending_action_attempt_generation", -1)
        val submittedAt = prefs.getLong("pending_action_submit_time", 0L)
        val pendingTool = prefs.getString("pending_action_tool", "DEVICE_TIME") ?: "DEVICE_TIME"
        if (requestId.isNullOrBlank() || result.isNullOrBlank() ||
            identityDigest.isNullOrBlank() || generation <= 0 ||
            prefs.getString("pending_action_stage", null) != "SEND_ATTEMPTED" ||
            !isUserAttestationWithinTtl(
                submittedAt, System.currentTimeMillis(),
                ChatGptAccessibilityService.UNCERTAIN_ACTION_TTL_MS
            )
        ) {
            Toast.makeText(this, "There is no active delivery awaiting confirmation.", Toast.LENGTH_LONG).show()
            refreshDiagnostics()
            return
        }
        val ledger = try { OperationLedger(applicationContext) } catch (_: Exception) {
            Toast.makeText(this, "Permanent ledger unavailable. Confirmation is blocked.", Toast.LENGTH_LONG).show()
            return
        }
        val snapshot = ledger.snapshot(requestId)
        val valid = snapshot?.rootState == OperationRootState.ACTIVE &&
            snapshot.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION &&
            snapshot.identityDigest == identityDigest &&
            snapshot.attemptGeneration == generation &&
            ledger.matchesSavedResult(requestId, result)
        ledger.close()
        if (!valid) {
            Toast.makeText(this, "The active result no longer matches its durable attempt. Confirmation is blocked.", Toast.LENGTH_LONG).show()
            refreshDiagnostics()
            return
        }
        val digest = sha256Utf8Hex(result)
        val byteLength = result.toByteArray(Charsets.UTF_8).size
        AlertDialog.Builder(this)
            .setTitle("Confirm delivery in the intended chat")
            .setMessage(
                "Odin can see these exact bytes in the currently visible ChatGPT tree, but it cannot prove which conversation they belong to. " +
                    "Open the intended conversation yourself and visually verify the exact result below before confirming. " +
                    "This records a USER-ATTESTED delivery, not a system/server receipt. If you cannot verify it, close this dialog; the operation will remain pending and eventually become UNKNOWN without being resent.\n\n" +
                    "Request ID: " + requestId +
                    "\nAttempt generation: " + generation +
                    "\nResult bytes: " + byteLength +
                    "\nSHA-256: " + digest +
                    "\n\nExact result:\n" + result
            )
            .setPositiveButton("I verified it in the intended chat") { _, _ ->
                val latestId = prefs.getString("pending_action_id", null)
                val latestResult = prefs.getString("pending_action_result", null)
                val latestIdentity = prefs.getString("pending_action_identity_digest", null)
                val latestGeneration = prefs.getInt("pending_action_attempt_generation", -1)
                val latestSubmittedAt = prefs.getLong("pending_action_submit_time", 0L)
                val latestLedger = try { OperationLedger(applicationContext) } catch (_: Exception) {
                    Toast.makeText(this, "Permanent ledger unavailable. Nothing was attested.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val latest = latestLedger.snapshot(requestId)
                val stillValid = latestId == requestId &&
                    latestResult == result &&
                    latestIdentity == identityDigest &&
                    latestGeneration == generation &&
                    latestSubmittedAt == submittedAt &&
                    isUserAttestationWithinTtl(
                        latestSubmittedAt, System.currentTimeMillis(),
                        ChatGptAccessibilityService.UNCERTAIN_ACTION_TTL_MS
                    ) &&
                    prefs.getString("pending_action_stage", null) == "SEND_ATTEMPTED" &&
                    latest?.rootState == OperationRootState.ACTIVE &&
                    latest.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION &&
                    latest.identityDigest == identityDigest &&
                    latest.attemptGeneration == generation &&
                    latestLedger.matchesSavedResult(requestId, result)
                val transition = if (stillValid) {
                    latestLedger.markUserAttestedDelivery(
                        requestId,
                        identityDigest,
                        generation,
                        result,
                        System.currentTimeMillis(),
                        if (submittedAt > Long.MAX_VALUE - ChatGptAccessibilityService.UNCERTAIN_ACTION_TTL_MS) {
                            Long.MAX_VALUE
                        } else {
                            submittedAt + ChatGptAccessibilityService.UNCERTAIN_ACTION_TTL_MS
                        }
                    )
                } else {
                    LedgerTransition.REJECTED
                }
                latestLedger.close()
                if (transition != LedgerTransition.APPLIED &&
                    transition != LedgerTransition.ALREADY_APPLIED
                ) {
                    Toast.makeText(this, "Attestation was rejected because the pending operation changed.", Toast.LENGTH_LONG).show()
                    refreshDiagnostics()
                    return@setPositiveButton
                }
                // The ledger is authoritative. This preference is only a UI projection;
                // service startup/receiver reconciliation clears the stale pending slot.
                prefs.edit().putString(
                    "pending_action_verification_state", "USER_ATTESTED_DELIVERY"
                ).commit()
                if (pendingTool == "HEARTBEAT") {
                    val now = System.currentTimeMillis()
                    prefs.edit()
                        .putLong("heartbeat_last_verified_time", now)
                        .putLong("heartbeat_next_due_time", now + ChatGptAccessibilityService.HEARTBEAT_INTERVAL_MS)
                        .putBoolean("heartbeat_due", false)
                        .remove("heartbeat_in_flight_id")
                        .remove("heartbeat_last_defer_reason")
                        .apply()
                }
                sendBroadcast(
                    Intent(ChatGptAccessibilityService.ACTION_QUARANTINE_ARCHIVE_CHANGED)
                        .setPackage(packageName)
                )
                Toast.makeText(this,
                    "Recorded USER-ATTESTED delivery. This is not a system-verified receipt.",
                    Toast.LENGTH_LONG).show()
                if (pendingTool == "UPDATE_SELF" &&
                    prefs.getBoolean("updater_install_after_report", false)
                ) {
                    prefs.edit().putBoolean("updater_install_after_report", false).apply()
                    val installStatus = UpdateManager.installDownloadedUpdate(applicationContext)
                    Toast.makeText(this, installStatus, Toast.LENGTH_LONG).show()
                }
                refreshDiagnostics()
            }
            .setNegativeButton("I cannot verify", null)
            .show()
    }

    private fun showQuarantinedPayloads() {
        val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
        val store = QuarantinedPayloadStore(prefs)
        val archived = store.list()
        val activeId = prefs.getString("pending_action_id", null)
        val activeResult = prefs.getString("pending_action_result", null)
        val archivedActiveResult = if (activeId.isNullOrBlank()) null else store.read(activeId)
        val activeIsUnknown = prefs.getString("pending_action_stage", null) == "QUARANTINED_UNKNOWN" &&
            !activeId.isNullOrBlank() && !activeResult.isNullOrBlank() &&
            archivedActiveResult != activeResult
        val labels = archived.map { item ->
            item.requestId + when {
                item.result == null -> " · INDEXED PAYLOAD MISSING"
                !item.integrityValid -> " · ARCHIVE INTEGRITY METADATA MISMATCH"
                else -> " · " + item.byteLength + " bytes" +
                    (if (item.exported) " · copied" else " · not copied") +
                    (if (item.acknowledged) " · acknowledged" else "")
            }
        }.toMutableList()
        if (activeIsUnknown) {
            labels.add(0, activeId + " · active recovery copy · not archived yet")
        }
        if (labels.isEmpty()) {
            val integrityError = store.hasIntegrityError()
            AlertDialog.Builder(this)
                .setTitle(if (integrityError) "Quarantine archive integrity issue" else "No uncertain results")
                .setMessage(
                    if (integrityError) {
                        "The quarantine archive index is malformed or has missing payload bytes. No result was displayed or deleted. The active pending copy, if present, must be verified against the permanent ledger before repair."
                    } else {
                        "There are no quarantined result payloads waiting for review."
                    }
                )
                .setPositiveButton("Close", null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Uncertain results · never automatically resent")
            .setItems(labels.toTypedArray()) { _, index ->
                if (activeIsUnknown && index == 0) {
                    showQuarantinedPayload(activeId!!, activeResult!!, archived = false)
                } else {
                    val itemIndex = if (activeIsUnknown) index - 1 else index
                    val item = archived[itemIndex]
                    val payload = item.result
                    if (payload == null) {
                        showQuarantinedArchiveIntegrityFailure(item.requestId, expectedArchive = null)
                    } else {
                        showQuarantinedPayload(item.requestId, payload, archived = true)
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showQuarantinedPayload(requestId: String, result: String, archived: Boolean) {
        val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
        val store = QuarantinedPayloadStore(prefs)
        val ledger = try { OperationLedger(applicationContext) } catch (_: Exception) {
            Toast.makeText(this, "Could not open the permanent ledger. Payload is not displayed.", Toast.LENGTH_LONG).show()
            return
        }
        val snapshot = ledger.snapshot(requestId)
        val validRoot = snapshot?.rootState == OperationRootState.QUARANTINED_UNKNOWN ||
            snapshot?.rootState == OperationRootState.UNKNOWN_ACKNOWLEDGED
        val exactPayload = validRoot && ledger.matchesSavedResult(requestId, result)
        val expectedDigest = snapshot?.resultDigest
        val expectedBytes = snapshot?.resultBytes
        ledger.close()
        if (!exactPayload) {
            if (archived) showQuarantinedArchiveIntegrityFailure(requestId, result)
            else Toast.makeText(this, "Active recovery bytes do not match the permanent ledger. Nothing was copied or deleted.", Toast.LENGTH_LONG).show()
            return
        }
        if (archived && (expectedDigest == null || expectedBytes == null ||
                !store.bindExpectedLedgerResult(requestId, expectedDigest, expectedBytes)
            )
        ) {
            Toast.makeText(this, "Archive metadata could not be bound to the exact ledger result. The payload was not displayed or copied.", Toast.LENGTH_LONG).show()
            return
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("Uncertain send: $requestId")
            .setMessage(result)
            .setPositiveButton("Copy result") { _, _ ->
                val copied = runCatching {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Odin uncertain result", result))
                }.isSuccess
                if (!copied) {
                    Toast.makeText(this, "Could not copy the exact result. The archived copy was kept.", Toast.LENGTH_LONG).show()
                } else if (archived && !store.markExported(requestId)) {
                    Toast.makeText(this, "Result copied, but export could not be recorded. Deletion remains disabled.", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Exact result copied. It was not resent.", Toast.LENGTH_LONG).show()
                }
                refreshDiagnostics()
            }
            .setNegativeButton("Close", null)
        if (archived) {
            builder.setNeutralButton("Acknowledge & delete") { _, _ ->
                if (!store.isExported(requestId)) {
                    Toast.makeText(this, "Copy the result before acknowledging and deleting it.", Toast.LENGTH_LONG).show()
                    return@setNeutralButton
                }
                val ledger = try { OperationLedger(applicationContext) } catch (_: Exception) { null }
                val activeLedger = ledger ?: run {
                    Toast.makeText(this, "Could not open the permanent ledger. Its copy was kept.", Toast.LENGTH_LONG).show()
                    return@setNeutralButton
                }
                val snapshot = activeLedger.snapshot(requestId)
                if (!activeLedger.matchesSavedResult(requestId, result)) {
                    activeLedger.close()
                    Toast.makeText(this, "Archived result does not match the permanent ledger digest. Its copy was kept.", Toast.LENGTH_LONG).show()
                    return@setNeutralButton
                }
                val acknowledgement = when (snapshot?.rootState) {
                    OperationRootState.UNKNOWN_ACKNOWLEDGED -> LedgerTransition.ALREADY_APPLIED
                    OperationRootState.QUARANTINED_UNKNOWN -> activeLedger.acknowledgeUnknown(
                        requestId, snapshot.identityDigest, System.currentTimeMillis()
                    )
                    else -> LedgerTransition.REJECTED
                }
                activeLedger.close()
                if (acknowledgement != LedgerTransition.APPLIED &&
                    acknowledgement != LedgerTransition.ALREADY_APPLIED
                ) {
                    Toast.makeText(this, "Could not acknowledge this unknown operation. Its copy was kept.", Toast.LENGTH_LONG).show()
                } else if (!store.markAcknowledged(requestId)) {
                    Toast.makeText(this, "Acknowledgement could not be saved with the archived copy. It was kept.", Toast.LENGTH_LONG).show()
                } else {
                    // Let the service release any stale active pending preferences
                    // after the ledger acknowledgement, even if payload deletion fails.
                    sendBroadcast(
                        Intent(ChatGptAccessibilityService.ACTION_QUARANTINE_ARCHIVE_CHANGED)
                            .setPackage(packageName)
                    )
                    if (!store.deleteAfterExport(requestId)) {
                        Toast.makeText(this, "Acknowledged as unknown. The archived copy was kept because deletion failed.", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this,
                            "Acknowledged as unknown. Payload deleted; permanent replay tombstone remains.",
                            Toast.LENGTH_LONG).show()
                    }
                    refreshDiagnostics()
                }
            }
        }
        builder.show()
    }

    private fun showQuarantinedArchiveIntegrityFailure(
        requestId: String,
        expectedArchive: String?
    ) {
        val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
        val store = QuarantinedPayloadStore(prefs)
        val activeId = prefs.getString("pending_action_id", null)
        val activeResult = prefs.getString("pending_action_result", null)
        val activeGeneration = prefs.getInt("pending_action_attempt_generation", -1)
        val activeIdentityDigest = prefs.getString("pending_action_identity_digest", null)
        val activeStage = prefs.getString("pending_action_stage", null)
        val ledger = try { OperationLedger(applicationContext) } catch (_: Exception) {
            Toast.makeText(this, "Ledger unavailable. The suspect archive was left untouched.", Toast.LENGTH_LONG).show()
            return
        }
        val snapshot = ledger.snapshot(requestId)
        val activeMatchesLedger = activeId == requestId &&
            activeStage == "QUARANTINED_UNKNOWN" &&
            !activeResult.isNullOrBlank() &&
            snapshot?.rootState == OperationRootState.QUARANTINED_UNKNOWN &&
            snapshot.identityDigest == activeIdentityDigest &&
            snapshot.attemptGeneration == activeGeneration &&
            ledger.matchesSavedResult(requestId, activeResult)
        val archiveMatchesLedger = !expectedArchive.isNullOrBlank() &&
            ledger.matchesSavedResult(requestId, expectedArchive)
        val repairEligible = isQuarantineArchiveRepairEligible(
            snapshot?.rootState ?: OperationRootState.REJECTED_TERMINAL,
            activeMatchesLedger, archiveMatchesLedger, activeResult, expectedArchive
        )
        ledger.close()
        if (!repairEligible) {
            Toast.makeText(this,
                "Archive integrity failed and no independently verified active copy exists. Nothing was displayed, copied, or deleted.",
                Toast.LENGTH_LONG).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Archive integrity failure")
            .setMessage(
                "The archived bytes do not match the permanent ledger. The active pending copy does match. " +
                    "Discard only the mismatched archive entry and let Odin archive the verified active bytes? " +
                    "This does not acknowledge UNKNOWN, release capacity, or change replay protection."
            )
            .setPositiveButton("Discard bad archive") { _, _ ->
                // Re-read every authoritative value immediately before compare-delete.
                val latestId = prefs.getString("pending_action_id", null)
                val latestResult = prefs.getString("pending_action_result", null)
                val latestGeneration = prefs.getInt("pending_action_attempt_generation", -1)
                val latestIdentity = prefs.getString("pending_action_identity_digest", null)
                val latestStage = prefs.getString("pending_action_stage", null)
                val latestLedger = try { OperationLedger(applicationContext) } catch (_: Exception) {
                    Toast.makeText(this, "Ledger unavailable. Archive was not changed.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val latest = latestLedger.snapshot(requestId)
                val latestArchive = store.read(requestId)
                val latestActiveMatches = latestId == requestId &&
                    latestStage == "QUARANTINED_UNKNOWN" &&
                    !latestResult.isNullOrBlank() &&
                    latest?.rootState == OperationRootState.QUARANTINED_UNKNOWN &&
                    latest.identityDigest == latestIdentity &&
                    latest.attemptGeneration == latestGeneration &&
                    latestLedger.matchesSavedResult(requestId, latestResult)
                val latestArchiveMatches = !latestArchive.isNullOrBlank() &&
                    latestLedger.matchesSavedResult(requestId, latestArchive)
                val stillEligible = latestId == requestId &&
                    latestResult == activeResult &&
                    latestGeneration == activeGeneration &&
                    latestIdentity == activeIdentityDigest &&
                    latestArchive == expectedArchive &&
                    isQuarantineArchiveRepairEligible(
                        latest?.rootState ?: OperationRootState.REJECTED_TERMINAL,
                        latestActiveMatches, latestArchiveMatches, latestResult, latestArchive
                    )
                latestLedger.close()
                if (!stillEligible || !store.deleteConflictingPayloadIfUnchanged(
                        requestId, expectedArchive, activeResult!!
                    )
                ) {
                    Toast.makeText(this, "The active copy or archive changed during repair. Nothing was deleted.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                sendBroadcast(
                    Intent(ChatGptAccessibilityService.ACTION_QUARANTINE_ARCHIVE_CHANGED)
                        .setPackage(packageName)
                )
                Toast.makeText(this,
                    "Mismatched archive removed. Verified active bytes remain retained while re-archiving is retried.",
                    Toast.LENGTH_LONG).show()
                refreshDiagnostics()
            }
            .setNegativeButton("Keep blocked", null)
            .show()
    }

    private fun applyUiTheme() {
        val dark = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
            .getBoolean("ui_dark_mode", false)
        nightModeButton.text = if (dark) "Use light mode" else "Use night mode"
        heartbeatButton.text = if (getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
            .getBoolean("heartbeat_enabled", false)) "Disable heartbeat" else "Enable heartbeat"
        val systemBarColor = if (dark) android.graphics.Color.rgb(18, 18, 18) else android.graphics.Color.rgb(250, 250, 250)
        window.statusBarColor = systemBarColor
        window.navigationBarColor = systemBarColor
        window.decorView.systemUiVisibility = if (dark) 0 else
            (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
        val background = if (dark) android.graphics.Color.rgb(18, 18, 18) else android.graphics.Color.rgb(250, 250, 250)
        val foreground = if (dark) android.graphics.Color.rgb(240, 240, 240) else android.graphics.Color.rgb(28, 28, 28)
        val buttonBackground = if (dark) android.graphics.Color.rgb(48, 48, 48) else android.graphics.Color.rgb(225, 225, 225)
        fun style(view: android.view.View) {
            when (view) {
                is TextView -> view.setTextColor(foreground)
                is Button -> {
                    view.setTextColor(foreground)
                    view.background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(buttonBackground)
                        cornerRadius = 12f * resources.displayMetrics.density
                    }
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) style(view.getChildAt(i))
        }
        rootLayout.setBackgroundColor(background)
        style(rootLayout)
        (rootLayout.parent as? ScrollView)?.setBackgroundColor(background)
    }

    private fun isMonitoringPaused(): Boolean =
        getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(ChatGptAccessibilityService.KEY_MONITORING_PAUSED, false)

    private fun toggleMonitoring() {
        val paused = !isMonitoringPaused()
        getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(ChatGptAccessibilityService.KEY_MONITORING_PAUSED, paused)
            .apply()
        refreshDiagnostics()
        Toast.makeText(
            this,
            if (paused) "Odin monitoring paused" else "Odin monitoring resumed",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun refreshDiagnostics() {
        val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
        val enabled = ChatGptAccessibilityService.isEnabled(this)
        val paused = prefs.getBoolean(ChatGptAccessibilityService.KEY_MONITORING_PAUSED, false)
        val payloadStore = QuarantinedPayloadStore(prefs)
        val archiveCount = payloadStore.list().size
        val activeId = prefs.getString("pending_action_id", null)
        val activeUnknown = prefs.getString("pending_action_stage", null) == "QUARANTINED_UNKNOWN" &&
            !activeId.isNullOrBlank() && payloadStore.read(activeId) == null
        quarantineButton.text = "Review uncertain results (${archiveCount + if (activeUnknown) 1 else 0})"
        val pendingConfirmationId = prefs.getString("pending_action_id", null)
        val pendingConfirmationSubmittedAt = prefs.getLong("pending_action_submit_time", 0L)
        val pendingConfirmation = if (
            prefs.getString("pending_action_stage", null) == "SEND_ATTEMPTED" &&
            !pendingConfirmationId.isNullOrBlank() &&
            !prefs.getString("pending_action_result", null).isNullOrBlank() &&
            isUserAttestationWithinTtl(
                pendingConfirmationSubmittedAt, System.currentTimeMillis(),
                ChatGptAccessibilityService.UNCERTAIN_ACTION_TTL_MS
            )
        ) {
            runCatching {
                val ledger = OperationLedger(applicationContext)
                val snapshot = ledger.snapshot(pendingConfirmationId)
                val eligible = snapshot?.rootState == OperationRootState.ACTIVE &&
                    snapshot.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION &&
                    snapshot.identityDigest == prefs.getString("pending_action_identity_digest", null) &&
                    snapshot.attemptGeneration == prefs.getInt("pending_action_attempt_generation", -1)
                ledger.close()
                eligible
            }.getOrDefault(false)
        } else false
        val awaitingConfirmation = pendingConfirmation
        confirmDeliveryButton.isEnabled = awaitingConfirmation
        confirmDeliveryButton.text = if (awaitingConfirmation) {
            "Review delivery awaiting your confirmation"
        } else {
            "No delivery awaiting confirmation"
        }
        status.text = "Accessibility service: " +
            (if (enabled) "ENABLED in Android settings" else "OFF") +
            " | Monitoring: " + (if (paused) "PAUSED" else "RUNNING") +
            if (!enabled) "\nEnable the service in Android settings to receive events." else ""
        monitoringButton.text = if (paused) "Resume monitoring" else "Pause monitoring"
        heartbeatButton.text = if (prefs.getBoolean("heartbeat_enabled", false)) "Disable heartbeat" else "Enable heartbeat"
        // Keep the tablet awake while the user leaves Odin's monitoring screen open.
        // Android automatically releases this flag when the activity is no longer visible.
        if (enabled && !paused) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        metadata.text = prefs.getString("latest_meta", "No diagnostic event captured yet.")
        captured.text = "Privacy mode: ordinary conversation text is not collected or stored."
        nodeReport.text = "Accessibility node text is not retained."
        eventHistory.text = prefs.getString("event_history", "No accessibility events recorded yet.")

        val connected = prefs.getLong("service_connected_time", 0L)
        val lastEvent = prefs.getLong("last_service_event_time", 0L)
        val lastChatGpt = prefs.getLong("last_chatgpt_event_time", 0L)
        val lastOther = prefs.getLong("last_other_event_time", 0L)
        eventSummary.text = buildString {
            appendLine("Installed app version: ").append(installedOdinVersionLabel(this@MainActivity))
            appendLine("Service enabled in Android settings: ").append(if (enabled) "YES" else "NO")
            appendLine("Monitoring: ").append(if (paused) "PAUSED (events are not processed)" else "RUNNING")
            appendLine("Keep screen awake: ").append(if (enabled && !paused) "ON while Odin screen is visible" else "OFF")
            appendLine("Last service connection: ").append(formatTime(connected))
            appendLine("Last accessibility callback processed: ").append(formatTime(lastEvent))
            appendLine("Last ChatGPT event: ").append(formatTime(lastChatGpt))
            appendLine("Last non-ChatGPT event: ").append(formatTime(lastOther))
            appendLine("ChatGPT events: ").append(prefs.getInt("chatgpt_event_count", 0))
            appendLine("Other-app events: ").append(prefs.getInt("other_event_count", 0))
            appendLine("Unique text captures: ").append(prefs.getInt("capture_count", 0))
            appendLine("Duplicate text captures skipped: ").append(prefs.getInt("duplicate_capture_count", 0))
            appendLine("Diagnostic storage estimate: ").append(formatBytes(diagnosticStorageBytes(prefs)))
            appendLine("Retention: routine logs 7 days; important failures 30 days; hard budget 1 MB")
            appendLine("Updater status: " + prefs.getString("updater_status", "No update request yet"))
            appendLine("Updater phase: " + prefs.getString("updater_phase", "IDLE"))
            appendLine(UpdateManager.stagedUpdateDiagnostics(this@MainActivity))
            appendLine("Heartbeat: " + if (prefs.getBoolean("heartbeat_enabled", false)) "ENABLED" else "DISABLED")
            val pendingId = prefs.getString("pending_action_id", null)
            appendLine("Pending action ID: " + (pendingId ?: "none"))
            appendLine("Pending action tool: " + (if (pendingId != null) prefs.getString("pending_action_tool", "unknown") else "none"))
            appendLine("Pending action stage: " + (if (pendingId != null) prefs.getString("pending_action_stage", "unknown") else "none"))
            appendLine("Pending action age ms: " + (if (pendingId != null && prefs.getLong("pending_action_detected_time", 0L) > 0L) System.currentTimeMillis() - prefs.getLong("pending_action_detected_time", 0L) else -1L))
            appendLine("Pending action verification state: " + (if (pendingId != null) prefs.getString("pending_action_verification_state", "unset") else "none"))
            appendLine("Pending action submit age ms: " + (if (pendingId != null && prefs.getLong("pending_action_submit_time", 0L) > 0L) System.currentTimeMillis() - prefs.getLong("pending_action_submit_time", 0L) else -1L))
            appendLine("Pending action retry count: " + (if (pendingId != null) prefs.getInt("pending_action_retry_count", 0) else 0))
            appendLine("Pending result saved: " + (pendingId != null && prefs.getString("pending_action_result", null) != null) + " (chars=" + (if (pendingId != null) prefs.getString("pending_action_result", null)?.length ?: 0 else 0) + ")")
            appendLine("ChatGPT events with no active root: ").append(prefs.getInt("no_active_root_count", 0))
            append("ChatGPT events rejected because root was another package: ")
                .append(prefs.getInt("rejected_root_count", 0))
        }
    }

    private fun formatTime(time: Long): String =
        if (time <= 0L) "Not recorded"
        else SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(time))

    private fun diagnosticStorageBytes(prefs: android.content.SharedPreferences): Long {
        val keys = arrayOf(
            "latest_meta", "action_history", "event_history",
            "action_history_records", "event_history_records"
        )
        return keys.sumOf { key ->
            val value = prefs.all[key] ?: return@sumOf 0L
            key.toByteArray(Charsets.UTF_8).size.toLong() +
                value.toString().toByteArray(Charsets.UTF_8).size.toLong()
        }
    }

    private fun formatBytes(bytes: Long): String =
        String.format(Locale.US, "%.1f KB / 1024 KB", bytes / 1024.0)

    private fun copyAllLogs() {
        val prefs = getSharedPreferences(ChatGptAccessibilityService.PREFS_NAME, MODE_PRIVATE)
        val log = buildString {
            appendLine(installedOdinVersionLabel(this@MainActivity))
            appendLine()
            appendLine("=== Background and event summary ===")
            appendLine(eventSummary.text)
            appendLine()
            appendLine("=== Latest capture diagnostics ===")
            appendLine(metadata.text)
            appendLine()
            appendLine("=== Conversation text collection ===")
            appendLine(captured.text)
            appendLine()
            appendLine("=== Accessibility node details ===")
            appendLine(nodeReport.text)
            appendLine()
            appendLine("=== Persistent Odin action history (last 20) ===")
            appendLine(prefs.getString("action_history", "No Odin action attempts recorded."))
            appendLine()
            appendLine("=== Recent accessibility event history (last 40) ===")
            appendLine(eventHistory.text)
            appendLine()
            appendLine("=== Monitoring state ===")
            appendLine("Paused: " + isMonitoringPaused())
            appendLine("Service enabled in Android settings: " + ChatGptAccessibilityService.isEnabled(this@MainActivity))
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Odin diagnostic logs", log))
        Toast.makeText(this, "All Odin diagnostic logs copied. Paste them into ChatGPT.", Toast.LENGTH_LONG).show()
    }

    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 17f
        setPadding(0, 20, 0, 8)
    }

    private fun bodyText() = TextView(this).apply {
        textSize = 13f
        setTextIsSelectable(true)
    }

    override fun onResume() {
        super.onResume()
        refreshDiagnostics()
        UpdateManager.resumeWaitingInstall(this)?.let { installStatus ->
            Toast.makeText(this, installStatus, Toast.LENGTH_LONG).show()
        }
        status.append("\n" + UpdateManager.recoverAfterUpdate(this))
    }
}
