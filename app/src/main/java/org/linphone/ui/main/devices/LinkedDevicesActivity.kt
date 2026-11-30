/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (c) 2026 Petr Wozniak <petr.wozniak@gmail.com>
 *
 * This file is part of SecureLink, a modified version of linphone-android.
 */
package org.linphone.ui.main.devices

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.UiThread
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import org.linphone.R
import org.linphone.core.tools.Log
import org.linphone.ui.GenericActivity
import org.linphone.utils.ConfirmationDialogModel
import org.linphone.utils.DialogUtils
import org.linphone.utils.SecureLinkDevices

/**
 * SecureLink 1.3 (About → Linked devices): every circle's signed-in devices (platform, app version, last seen) from its
 * server, "Link a computer" (scanner → confirmation) and "Sign out all other devices" (new account password; computers
 * then have to be linked again). Devices cannot be signed out one by one: they share the account's password.
 */
@UiThread
class LinkedDevicesActivity : GenericActivity() {
    companion object {
        private const val TAG = "[SecureLink Linked Devices]"
    }

    private lateinit var circles: LinearLayout

    private var busy = false

    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val link = result.data?.getStringExtra(LinkScannerActivity.EXTRA_LINK)
        if (result.resultCode == RESULT_OK && link != null) {
            LinkConfirmation.start(this, link) { decided -> if (decided) refresh() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.securelink_linked_devices_activity)
        setUpToastsArea(findViewById(R.id.toasts_area))
        circles = findViewById(R.id.circles)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.link_computer).setOnClickListener {
            scanLauncher.launch(Intent(this, LinkScannerActivity::class.java))
        }
        findViewById<View>(R.id.logout_others).setOnClickListener { pickCircleToSignOut() }

        refresh()
    }

    private fun refresh() {
        circles.removeAllViews()
        circles.addView(text(getString(R.string.securelink_devices_loading)))
        SecureLinkDevices.listDevices { list ->
            if (isFinishing || isDestroyed) return@listDevices
            circles.removeAllViews()
            if (list.isEmpty()) {
                circles.addView(text(getString(R.string.securelink_devices_none)))
                return@listDevices
            }
            for (circle in list) {
                if (list.size > 1) circles.addView(header(circle.circle)) // several circles: say whose devices these are
                val devices = circle.devices
                when {
                    devices == null -> circles.addView(text(getString(R.string.securelink_devices_failed)))
                    devices.isEmpty() -> circles.addView(text(getString(R.string.securelink_devices_none)))
                    else -> devices.sortedByDescending { it.seen }.forEach { circles.addView(row(it)) }
                }
            }
        }
    }

    private fun row(device: SecureLinkDevices.Device): View {
        val view = layoutInflater.inflate(R.layout.securelink_linked_device_row, circles, false)
        val phone = device.platform == "android" || device.platform == "ios"
        view.findViewById<ImageView>(R.id.icon).setImageResource(if (phone) R.drawable.device_mobile_camera else R.drawable.desktop)
        view.findViewById<TextView>(R.id.name).text = LinkConfirmation.platformLabel(this, device.platform, device.device)
        val details = mutableListOf<String>()
        if (device.app.isNotEmpty()) details.add(getString(R.string.securelink_devices_app_version, device.app))
        if (device.seen > 0) {
            val time = DateUtils.formatDateTime(
                this,
                device.seen * 1000,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH
            )
            details.add(getString(R.string.securelink_devices_last_seen, time))
        }
        view.findViewById<TextView>(R.id.details).apply {
            text = details.joinToString(" · ")
            visibility = if (details.isEmpty()) View.GONE else View.VISIBLE
        }
        return view
    }

    private fun header(name: String): View {
        val view = layoutInflater.inflate(R.layout.securelink_linked_devices_circle, circles, false) as TextView
        view.text = name
        return view
    }

    private fun text(message: String): View {
        val view = layoutInflater.inflate(R.layout.securelink_linked_devices_note, circles, false) as TextView
        view.text = message
        return view
    }

    /** Several circles: which one's other devices (each has its own password); one circle: straight to the question. */
    private fun pickCircleToSignOut() {
        if (busy) return
        SecureLinkDevices.circles { list ->
            if (isFinishing || isDestroyed) return@circles
            when {
                list.isEmpty() -> showRedToast(getString(R.string.securelink_link_no_account_toast), R.drawable.warning_circle)
                list.size == 1 -> confirmSignOut(list[0].first, list[0].second)
                else -> AlertDialog.Builder(this)
                    .setTitle(R.string.securelink_pick_circle)
                    .setItems(list.map { it.second }.toTypedArray()) { _, which -> confirmSignOut(list[which].first, list[which].second) }
                    .setNegativeButton(R.string.dialog_cancel, null)
                    .show()
            }
        }
    }

    private fun confirmSignOut(identity: String, circle: String) {
        val model = ConfirmationDialogModel()
        val dialog = DialogUtils.getSecureLinkConfirmDialog(
            this,
            model,
            getString(R.string.securelink_devices_logout_others),
            getString(R.string.securelink_devices_logout_message),
            getString(R.string.securelink_devices_logout_confirm)
        )
        model.dismissEvent.observe(this) {
            it.consume { dialog.dismiss() }
        }
        model.confirmEvent.observe(this) {
            it.consume {
                dialog.dismiss()
                if (busy) return@consume
                busy = true
                Log.i("$TAG Signing out all other devices of [$circle]")
                SecureLinkDevices.logoutOthers(identity) { ok ->
                    busy = false
                    if (isFinishing || isDestroyed) return@logoutOthers
                    if (ok) {
                        showGreenToast(getString(R.string.securelink_devices_logout_done_toast), R.drawable.check)
                    } else {
                        showRedToast(getString(R.string.securelink_link_failed_toast), R.drawable.warning_circle)
                    }
                    // a moment for this phone to sign in again with the new password before the list is asked for
                    findViewById<View>(R.id.root).postDelayed({ if (!isFinishing && !isDestroyed) refresh() }, 2000)
                }
            }
        }
        dialog.show()
    }
}
