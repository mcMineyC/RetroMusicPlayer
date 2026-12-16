package code.name.monkey.retromusic.fragments.settings

import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings.Global.getString
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import code.name.monkey.appthemehelper.common.prefs.supportv7.ATEPreference
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.SENDSPIN_ADD_CLIENT
import code.name.monkey.retromusic.SENDSPIN_ADD_GROUP
import code.name.monkey.retromusic.SENDSPIN_CLIENTS
import code.name.monkey.retromusic.SENDSPIN_GROUPS
import code.name.monkey.retromusic.SENDSPIN_LISTENING
import code.name.monkey.retromusic.SENDSPIN_SERVER_NAME
import code.name.monkey.retromusic.extensions.showToast
import code.name.monkey.retromusic.sendspin.ManualClient
import code.name.monkey.retromusic.sendspin.PairingRequest
import code.name.monkey.retromusic.sendspin.PairingToken
import code.name.monkey.retromusic.sendspin.SendspinDevice
import code.name.monkey.retromusic.sendspin.SendspinManager
import code.name.monkey.retromusic.sendspin.SendspinPairingSession
import code.name.monkey.retromusic.sendspin.SendspinPairingUi
import code.name.monkey.retromusic.sendspin.SendspinStore
import code.name.monkey.retromusic.sendspin.SpeakerGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * Settings › Audio › Sendspin: turn the server on, name it, and manage clients (pairing by
 * token, QR code or code, unpaired approval, audio inputs, manual addresses, speaker groups).
 * Speakers themselves are picked from the cast/output dialog like any other route.
 */
class SendspinSettingsFragment : AbsSettingsFragment() {

    private val manager: SendspinManager by inject()

    /** Where the next QR scan result goes. */
    private var onScanned: ((String) -> Unit)? = null

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val callback = onScanned
        onScanned = null
        result.contents?.let { callback?.invoke(it) }
    }

    private val hasCamera: Boolean
        get() = requireContext().packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.pref_sendspin)
    }

    override fun invalidateSettings() {
        findPreference<EditTextPreference>(SENDSPIN_SERVER_NAME)?.apply {
            summaryProvider = Preference.SummaryProvider<EditTextPreference> {
                it.text?.trim()?.ifEmpty { null } ?: manager.defaultServerName
            }
            setOnBindEditTextListener { it.hint = manager.defaultServerName }
        }
        findPreference<Preference>(SENDSPIN_ADD_CLIENT)?.setOnPreferenceClickListener {
            showAddClientDialog()
            true
        }
        findPreference<Preference>(SENDSPIN_ADD_GROUP)?.setOnPreferenceClickListener {
            editGroup(null)
            true
        }
        findPreference<Preference>(SENDSPIN_LISTENING)?.setOnPreferenceClickListener {
            manager.stopListening()
            true
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                manager.acquireDiscovery()
                manager.refreshDevices()
                try {
                    combine(manager.enabled, manager.devices, manager.groups, manager.listeningTo) { enabled, devices, groups, listening ->
                        Shown(enabled, devices, groups, listening)
                    }.collect { shown ->
                        showDevices(shown.enabled, shown.devices, shown.listening)
                        showGroups(shown.enabled, shown.groups)
                        showListening(shown.devices, shown.listening)
                    }
                } finally {
                    manager.releaseDiscovery()
                }
            }
        }
    }

    private data class Shown(
        val enabled: Boolean,
        val devices: List<SendspinDevice>,
        val groups: List<SpeakerGroup>,
        val listening: String?,
    )

    private fun showListening(devices: List<SendspinDevice>, listening: String?) {
        findPreference<Preference>(SENDSPIN_LISTENING)?.apply {
            isVisible = listening != null
            if (listening != null) {
                title = getString(R.string.sendspin_listening_title, devices.firstOrNull { it.key == listening }?.name ?: "?")
            }
        }
    }

    private fun showDevices(enabled: Boolean, devices: List<SendspinDevice>, listening: String?) {
        val category = findPreference<PreferenceCategory>(SENDSPIN_CLIENTS) ?: return
        category.removeAll()
        val context = category.context
        if (!enabled || devices.isEmpty()) {
            category.addPreference(ATEPreference(context).apply {
                layoutResource = R.layout.list_item_view
                isSelectable = false
                summary = getString(if (enabled) R.string.sendspin_no_clients else R.string.sendspin_disabled_hint)
            })
            return
        }
        devices.sortedWith(compareBy({ it.status.ordinal }, { it.name.lowercase() })).forEach { device ->
            category.addPreference(ATEPreference(context).apply {
                key = "sendspin_device_${device.key}"
                layoutResource = R.layout.list_item_view
                setIcon(R.drawable.ic_volume_up)
                title = device.name
                val parts = mutableListOf(getString(when (device.status) {
                    SendspinDevice.Status.PAIRED -> R.string.sendspin_status_paired
                    SendspinDevice.Status.APPROVED -> R.string.sendspin_status_approved
                    SendspinDevice.Status.NEW -> R.string.sendspin_status_new
                }))
                if (device.isDisplayOnly) parts += getString(R.string.sendspin_status_display)
                if (device.isSource) parts += getString(R.string.sendspin_status_input)
                if (device.incoming && device.isReachable) parts += getString(R.string.sendspin_status_connected_in)
                if (device.key == listening) parts += getString(R.string.sendspin_listening_summary)
                val status = parts.joinToString(" · ")
                summary = if (!device.isReachable) getString(R.string.sendspin_status_offline, status) else status
                setOnPreferenceClickListener {
                    showDeviceActions(device)
                    true
                }
            })
        }
    }

    private fun showGroups(enabled: Boolean, groups: List<SpeakerGroup>) {
        val category = findPreference<PreferenceCategory>(SENDSPIN_GROUPS) ?: return
        category.removeAll()
        val context = category.context
        if (!enabled || groups.isEmpty()) {
            category.addPreference(ATEPreference(context).apply {
                layoutResource = R.layout.list_item_view
                isSelectable = false
                summary = getString(if (enabled) R.string.sendspin_no_groups else R.string.sendspin_disabled_hint)
            })
            return
        }
        val names = manager.devices.value.associate { it.key to it.name }
        groups.sortedBy { it.name.lowercase() }.forEach { group ->
            category.addPreference(ATEPreference(context).apply {
                key = "sendspin_group_${group.id}"
                layoutResource = R.layout.list_item_view
                setIcon(R.drawable.ic_volume_up)
                title = group.name
                summary = group.keys.joinToString(", ") { names[it] ?: "?" }
                setOnPreferenceClickListener {
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(group.name)
                        .setItems(arrayOf(getString(R.string.sendspin_group_edit), getString(R.string.sendspin_group_delete))) { _, which ->
                            if (which == 0) editGroup(group) else manager.deleteSpeakerGroup(group.id)
                        }
                        .show()
                    true
                }
            })
        }
    }

    /** Creates ([group] null) or edits a speaker group: name, then members. */
    private fun editGroup(group: SpeakerGroup?) {
        val pickMembers = { name: String ->
            // Inputs alone can't take part in playback; displays and controllers can.
            val devices = manager.devices.value.filter { it.roles.isEmpty() || it.roles.any { r -> r != "source@v1" } }
            val labels = devices.map { it.name }.toTypedArray()
            val checked = BooleanArray(devices.size) { group?.keys?.contains(devices[it].key) == true }
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.sendspin_group_pick_title, name))
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val keys = devices.filterIndexed { i, _ -> checked[i] }.map { it.key }
                    if (keys.size < 2) showToast(R.string.sendspin_group_need_speakers)
                    else if (group == null) manager.saveSpeakerGroup(name, keys)
                    else manager.saveSpeakerGroup(name, keys, group.id)
                }
                .show()
        }
        if (group != null) {
            pickMembers(group.name)
            return
        }
        askText(getString(R.string.pref_title_sendspin_add_group), R.string.pref_summary_sendspin_add_group,
            R.string.sendspin_group_name_hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
            onText = { text ->
                val name = text.trim()
                if (name.isEmpty()) showToast(R.string.sendspin_group_need_name) else pickMembers(name)
            })
    }

    private fun showDeviceActions(device: SendspinDevice) {
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        // Pairing works over a connection Retro opens, or the one a speaker opened to Retro.
        val canPair = device.isReachable && device.status != SendspinDevice.Status.PAIRED
        if (canPair) {
            if (hasCamera) actions += R.string.sendspin_action_pair_scan to { scanPairingQr(device) }
            actions += R.string.sendspin_action_pair_dynamic to { startPairing(device, PairingRequest.DynamicCode(preferQr = hasCamera)) }
            actions += R.string.sendspin_action_pair_static to { askStaticCode(device) }
            actions += R.string.sendspin_action_pair to { askToken(device) }
        }
        if (device.isSource && device.isReachable) {
            if (manager.listeningTo.value == device.key) {
                actions += R.string.sendspin_action_listen_stop to { manager.stopListening() }
            } else {
                actions += R.string.sendspin_action_listen to { listenTo(device) }
            }
        }
        if (device.clientId != null) {
            when (device.status) {
                SendspinDevice.Status.NEW ->
                    actions += R.string.sendspin_action_approve to { manager.setApproved(device.clientId, true) }
                SendspinDevice.Status.APPROVED ->
                    actions += R.string.sendspin_action_revoke to { manager.setApproved(device.clientId, false) }
                SendspinDevice.Status.PAIRED -> Unit
            }
            if (device.sourceApproved && device.status != SendspinDevice.Status.PAIRED) {
                actions += R.string.sendspin_action_source_revoke to { manager.setSourceApproved(device.clientId, false) }
            }
            actions += R.string.sendspin_action_forget to { manager.forget(device.clientId) }
        }
        if (device.manual) actions += R.string.sendspin_action_remove to { manager.removeManualClient(device.key) }
        if (actions.isEmpty()) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(device.name)
            .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    /** Unpaired inputs need explicit approval: playing to a device doesn't imply it. */
    private fun listenTo(device: SendspinDevice) {
        val id = device.clientId ?: return
        if (device.status == SendspinDevice.Status.PAIRED || device.sourceApproved) {
            manager.startListening(device.key)
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.sendspin_source_approve_title, device.name))
            .setMessage(getString(R.string.sendspin_source_approve_message, device.name))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.sendspin_source_approve) { _, _ ->
                manager.setSourceApproved(id, true).invokeOnCompletion {
                    view?.post { manager.startListening(device.key) }
                }
            }
            .show()
    }

    private fun scan(prompt: Int, onResult: (String) -> Unit) {
        onScanned = onResult
        scanner.launch(ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(getString(prompt))
            .setBeepEnabled(false)
            .setOrientationLocked(false))
    }

    /** A printed or displayed `SP:0` token starts token pairing; `SP:1` needs a session first. */
    private fun scanPairingQr(device: SendspinDevice) {
        scan(R.string.sendspin_scan_prompt) { text ->
            when (PairingToken.versionOf(text)) {
                '0' -> PairingToken.parse(text)?.let { startPairing(device, PairingRequest.Token(it)) }
                    ?: showToast(R.string.sendspin_pair_bad_token)
                '1' -> showToast(R.string.sendspin_pair_scanned_dynamic, Toast.LENGTH_LONG)
                else -> showToast(R.string.sendspin_pair_not_a_token)
            }
        }
    }

    /** A one-field input dialog (token or code), with an optional extra button. */
    private fun askText(
        title: String,
        message: Int,
        hint: Int,
        inputType: Int,
        onText: (String) -> Unit,
        onCancel: () -> Unit = {},
        extra: Pair<Int, (AlertDialog) -> Unit>? = null,
    ): AlertDialog {
        val view = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_sendspin_pair, null)
        val input = view.findViewById<EditText>(R.id.token)
        input.inputType = inputType
        view.findViewById<TextInputLayout>(R.id.token_layout).hint = getString(hint)
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setView(view)
            .setCancelable(false)
            .setNegativeButton(R.string.action_cancel) { _, _ -> onCancel() }
            .setPositiveButton(android.R.string.ok) { _, _ -> onText(input.text?.toString().orEmpty()) }
        if (extra != null) builder.setNeutralButton(extra.first, null)
        val dialog = builder.show()
        if (extra != null) {
            // Set after show() so the button doesn't dismiss before the action decides.
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { extra.second(dialog) }
        }
        return dialog
    }

    private fun askToken(device: SendspinDevice) {
        askText(getString(R.string.sendspin_pair_title, device.name), R.string.sendspin_pair_message,
            R.string.sendspin_pair_hint,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS,
            onText = { text ->
                val token = PairingToken.parse(text)
                if (token == null) showToast(R.string.sendspin_pair_bad_token)
                else startPairing(device, PairingRequest.Token(token))
            },
            extra = if (hasCamera) R.string.sendspin_pair_scan to { dialog ->
                dialog.dismiss()
                scanPairingQr(device)
            } else null)
    }

    private fun askStaticCode(device: SendspinDevice) {
        askText(getString(R.string.sendspin_pair_title, device.name), R.string.sendspin_pair_static_message,
            R.string.sendspin_pair_static_hint, InputType.TYPE_CLASS_NUMBER,
            onText = { text ->
                // Separators are presentation only.
                val digits = text.filter(Char::isDigit)
                if (digits.length != 8) showToast(R.string.sendspin_pair_static_invalid)
                else startPairing(device, PairingRequest.StaticCode(digits))
            })
    }

    private fun startPairing(device: SendspinDevice, request: PairingRequest) {
        val appContext = requireContext().applicationContext
        var session: SendspinPairingSession? = null
        var waitDialog: AlertDialog? = null
        val ui = object : SendspinPairingUi {
            override fun onPending(message: String?) {
                if (message != null && isAdded) {
                    // The message comes from the speaker; show it attributed to the device.
                    waitDialog?.setMessage(getString(R.string.sendspin_pair_dynamic_pending, message))
                }
            }

            override fun onCodeNeeded(retry: Boolean, qr: Boolean) {
                waitDialog?.dismiss()
                waitDialog = null
                if (!isAdded) {
                    session?.cancel()
                    return
                }
                if (qr) askQrCode(device, retry, session) else askText(getString(R.string.sendspin_pair_title, device.name),
                    if (retry) R.string.sendspin_pair_dynamic_retry else R.string.sendspin_pair_dynamic_message,
                    R.string.sendspin_pair_dynamic_hint, InputType.TYPE_CLASS_NUMBER,
                    onText = { session?.submitCode(it) },
                    onCancel = { session?.cancel() })
            }

            override fun onFinished(success: Boolean, message: Int) {
                waitDialog?.dismiss()
                waitDialog = null
                // The screen may be gone by now; toast through the app context.
                Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
            }
        }
        if (request is PairingRequest.DynamicCode) {
            // The spec asks servers to tell the user to start pairing on the device first.
            waitDialog = MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.sendspin_pair_title, device.name))
                .setMessage(R.string.sendspin_pair_dynamic_wait)
                .setCancelable(false)
                .setNegativeButton(R.string.action_cancel) { _, _ -> session?.cancel() }
                .show()
        } else {
            showToast(R.string.sendspin_pairing)
        }
        session = manager.startPairing(device.key, request, ui)
    }

    /** Dynamic pairing in the QR format: scan the speaker's `SP:1` code, or paste it. */
    private fun askQrCode(device: SendspinDevice, retry: Boolean, session: SendspinPairingSession?) {
        val submit: (String) -> Unit = { text ->
            if (PairingToken.parseDynamicCode(text) == null) {
                showToast(R.string.sendspin_pair_qr_invalid)
                askQrCode(device, retry, session)
            } else {
                session?.submitCode(text)
            }
        }
        askText(getString(R.string.sendspin_pair_title, device.name),
            if (retry) R.string.sendspin_pair_qr_retry else R.string.sendspin_pair_qr_message,
            R.string.sendspin_pair_qr_hint,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS,
            onText = submit,
            onCancel = { session?.cancel() },
            extra = if (hasCamera) R.string.sendspin_pair_scan to { dialog ->
                dialog.dismiss()
                scan(R.string.sendspin_scan_dynamic_prompt) { submit(it) }
            } else null)
    }

    private fun showAddClientDialog() {
        val view = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_sendspin_add_client, null)
        val host = view.findViewById<EditText>(R.id.host)
        val port = view.findViewById<EditText>(R.id.port)
        val path = view.findViewById<EditText>(R.id.path)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.pref_title_sendspin_add_client)
            .setView(view)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val h = host.text?.toString()?.trim().orEmpty()
                val p = port.text?.toString()?.trim()?.toIntOrNull()
                if (h.isEmpty() || p == null || p !in 1..65535) {
                    showToast(R.string.sendspin_add_client_invalid)
                    return@setPositiveButton
                }
                val rawPath = path.text?.toString()?.trim().orEmpty().ifEmpty { SendspinStore.DEFAULT_PATH }
                manager.addManualClient(ManualClient(h, p, if (rawPath.startsWith("/")) rawPath else "/$rawPath"))
            }
            .show()
    }
}
