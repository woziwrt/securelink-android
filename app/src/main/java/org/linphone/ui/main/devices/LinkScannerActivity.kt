/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (c) 2026 Petr Wozniak <petr.wozniak@gmail.com>
 *
 * This file is part of SecureLink, a modified version of linphone-android.
 */
package org.linphone.ui.main.devices

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.R
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.tools.Log
import org.linphone.ui.GenericActivity
import org.linphone.utils.SecureLinkDevices

/**
 * SecureLink 1.3: the camera, looking for the pairing QR code a computer shows (liblinphone's QR detection, as the
 * assistant's scanner). A valid securelink-link of our servers goes back to the caller (RESULT_OK, [EXTRA_LINK]);
 * anything else is refused here. The code's content is never logged – its id is a secret for 10 minutes.
 */
@UiThread
class LinkScannerActivity : GenericActivity() {
    companion object {
        private const val TAG = "[SecureLink Link Scanner]"
        const val EXTRA_LINK = "securelink_link"
    }

    private lateinit var preview: View

    private var lastRefused: String? = null

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            Log.i("$TAG CAMERA permission granted")
            startScanning()
        } else {
            Log.w("$TAG CAMERA permission denied")
            if (!ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.CAMERA)) {
                goToAndroidPermissionSettings() // asked before and refused for good: only Android settings can allow it
            }
            finish()
        }
    }

    private val coreListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onQrcodeFound(core: Core, result: String?) {
            val link = SecureLinkDevices.parse(result)
            if (link == null) {
                coreContext.postOnMainThread {
                    if (result != lastRefused) { // the camera keeps seeing the same code: say it once
                        lastRefused = result
                        Log.w("$TAG A QR code that is not a pairing link of our servers")
                        showRedToast(getString(R.string.securelink_link_invalid_toast), R.drawable.warning_circle)
                    }
                }
                return
            }
            core.isQrcodeVideoPreviewEnabled = false
            Log.i("$TAG Pairing link of [${link.host}] found")
            coreContext.postOnMainThread {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_LINK, result))
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.securelink_link_scanner_activity)
        setUpToastsArea(findViewById(R.id.toasts_area))
        preview = findViewById(R.id.qr_code_preview)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        findViewById<View>(R.id.back).setOnClickListener { finish() }

        if (!isCameraPermissionGranted()) {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        if (isCameraPermissionGranted()) startScanning()
    }

    override fun onPause() {
        coreContext.postOnCoreThread { core ->
            core.removeListener(coreListener)
            core.nativePreviewWindowId = null
            core.isVideoPreviewEnabled = false
            core.isQrcodeVideoPreviewEnabled = false
            coreContext.setFrontCamera()
        }
        super.onPause()
    }

    private fun isCameraPermissionGranted(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    private fun startScanning() {
        coreContext.postOnCoreThread { core ->
            core.removeListener(coreListener)
            core.addListener(coreListener)
            // as the assistant: some devices need this right after the CAMERA permission was granted
            core.reloadVideoDevices()
            if (!coreContext.setBackCamera()) {
                core.videoDevicesList.firstOrNull { it != "StaticImage: Static picture" }?.let { core.videoDevice = it }
            }
            core.nativePreviewWindowId = preview
            core.isQrcodeVideoPreviewEnabled = true
            core.isVideoPreviewEnabled = true
            Log.i("$TAG Video preview with QR scanner enabled")
        }
    }
}
