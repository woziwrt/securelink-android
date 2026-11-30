/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (c) 2026 Petr Wozniak <petr.wozniak@gmail.com>
 *
 * This file is part of SecureLink, a modified version of linphone-android.
 */
package org.linphone.ui.main.devices

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.TextView
import androidx.annotation.UiThread
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.Lifecycle
import org.linphone.R
import org.linphone.core.tools.Log
import org.linphone.ui.AppLock
import org.linphone.ui.GenericActivity
import org.linphone.utils.SecureLinkDevices

/**
 * SecureLink 1.3: "Add a computer to your account?" for a scanned or opened pairing link (securelink-link://…). Shows the
 * computer's name and kind and the circle it would join, with the warning, and approves only on the tap on "Add".
 * Never over the app lock: the dialog is its own window and would sit above the lock screen, so it waits until the
 * activity is unlocked and closes without a decision when the lock comes back.
 */
@UiThread
object LinkConfirmation {
    private const val TAG = "[SecureLink Link Confirmation]"
    private const val POLL_MS = 500L
    private const val WAIT_MAX_POLLS = 1200 // 10 minutes, as long as a pairing lives on the server

    /** [done] gets true when the user decided and the server took it; not called if the activity goes away meanwhile. */
    fun start(activity: GenericActivity, text: String, done: (Boolean) -> Unit = {}) {
        val link = SecureLinkDevices.parse(text)
        if (link == null) {
            Log.w("$TAG Not a pairing link of a SecureLink server – refused")
            activity.showRedToast(activity.getString(R.string.securelink_link_invalid_toast), R.drawable.warning_circle)
            done(false)
            return
        }
        // reading what asks to be added changes nothing on the server – it may run while the app is still locked
        SecureLinkDevices.fetchInfo(link) { request, problem ->
            if (activity.isFinishing || activity.isDestroyed) return@fetchInfo
            if (request == null) {
                val message = when (problem) {
                    SecureLinkDevices.Problem.NoAccount -> R.string.securelink_link_no_account_toast
                    SecureLinkDevices.Problem.Expired -> R.string.securelink_link_expired_toast
                    else -> R.string.securelink_link_failed_toast
                }
                activity.showRedToast(activity.getString(message), R.drawable.warning_circle)
                done(false)
                return@fetchInfo
            }
            whenUnlocked(activity, 0) { show(activity, link, request, done) }
        }
    }

    /** Kind of device for people: "Windows", "Mac", "iPhone"… */
    fun platformLabel(context: Context, platform: String, device: String = ""): String {
        return context.getString(
            when (platform.lowercase()) {
                "windows" -> R.string.securelink_platform_windows
                "mac" -> R.string.securelink_platform_mac
                "linux" -> R.string.securelink_platform_linux
                "android" -> R.string.securelink_platform_android
                "ios" -> if (device.lowercase() == "ipad") R.string.securelink_platform_ipad else R.string.securelink_platform_iphone
                "computer" -> R.string.securelink_platform_computer
                else -> R.string.securelink_platform_unknown
            }
        )
    }

    private fun whenUnlocked(activity: GenericActivity, polls: Int, action: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val resumed = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if (resumed && !AppLock.isShown(activity)) {
            action()
            return
        }
        if (polls >= WAIT_MAX_POLLS) {
            Log.w("$TAG Still locked or in the background – the pairing is left to expire")
            return
        }
        activity.window.decorView.postDelayed({ whenUnlocked(activity, polls + 1, action) }, POLL_MS)
    }

    private fun show(
        activity: GenericActivity,
        link: SecureLinkDevices.Link,
        request: SecureLinkDevices.Request,
        done: (Boolean) -> Unit
    ) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_securelink_link_device, null, false)
        val name = request.name.ifEmpty { activity.getString(R.string.securelink_platform_computer) }
        view.findViewById<TextView>(R.id.computer).text =
            activity.getString(R.string.securelink_link_computer, name, platformLabel(activity, request.platform))
        view.findViewById<TextView>(R.id.circle).text = activity.getString(R.string.securelink_link_circle, request.circle)

        val dialog = Dialog(activity, R.style.Theme_LinphoneDialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(view)
        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            val background = activity.getColor(R.color.bc_black).toDrawable()
            background.alpha = 153 // 60% opacity, as DialogUtils
            setBackgroundDrawable(background)
        }
        // back closes it without a decision (the pairing expires on the server); a tap beside it does nothing
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)

        var decided = false
        val decide = { approve: Boolean ->
            if (!decided) {
                decided = true
                dialog.dismiss()
                Log.i("$TAG User tapped [${if (approve) "Add" else "Decline"}]")
                SecureLinkDevices.decide(link, approve) { ok ->
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        when {
                            !ok -> activity.showRedToast(
                                activity.getString(R.string.securelink_link_failed_toast),
                                R.drawable.warning_circle
                            )
                            approve -> activity.showGreenToast(
                                activity.getString(R.string.securelink_link_added_toast),
                                R.drawable.check
                            )
                            else -> activity.showGreenToast(
                                activity.getString(R.string.securelink_link_declined_toast),
                                R.drawable.info
                            )
                        }
                    }
                    done(ok)
                }
            }
        }
        dialog.setOnDismissListener { if (!decided) done(false) } // closed unanswered: nothing goes to the server
        view.findViewById<View>(R.id.add).setOnClickListener { decide(true) }
        view.findViewById<View>(R.id.decline).setOnClickListener { decide(false) }

        // the app lock coming back (idle, background) closes the question unanswered
        val watch = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (activity.isFinishing || activity.isDestroyed || AppLock.isShown(activity)) {
                    Log.i("$TAG App locked – closing the question without a decision")
                    dialog.dismiss()
                    return
                }
                activity.window.decorView.postDelayed(this, POLL_MS)
            }
        }
        dialog.show()
        activity.window.decorView.postDelayed(watch, POLL_MS)
    }
}
