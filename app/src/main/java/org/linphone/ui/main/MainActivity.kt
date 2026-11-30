/*
 * Copyright (c) 2010-2023 Belledonne Communications SARL.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.ui.main

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.os.Parcelable
import android.view.Gravity
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.UiThread
import androidx.annotation.WorkerThread
import androidx.car.app.connection.CarConnection
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.databinding.DataBindingUtil
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavOptions
import androidx.navigation.findNavController
import kotlin.math.max
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.R
import org.linphone.compatibility.Compatibility
import org.linphone.core.Account
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.GlobalState
import org.linphone.core.RegistrationState
import org.linphone.core.tools.Log
import org.linphone.databinding.MainActivityBinding
import org.linphone.ui.GenericActivity
import org.linphone.ui.assistant.AssistantActivity
import org.linphone.ui.main.chat.fragment.ConversationsListFragmentDirections
import org.linphone.utils.PasswordDialogModel
import org.linphone.ui.main.viewmodel.MainViewModel
import org.linphone.ui.main.viewmodel.SharedMainViewModel
import org.linphone.utils.AppUtils
import org.linphone.utils.DialogUtils
import org.linphone.utils.ConfirmationDialogModel
import org.linphone.utils.Event
import org.linphone.utils.FileUtils
import org.linphone.utils.LinphoneUtils
import androidx.core.content.edit
import org.linphone.ui.sso.SingleSignOnActivity
import org.linphone.ui.SecureLinkTerms
import org.linphone.utils.SecureLinkAccounts
import org.linphone.utils.SecureLinkAdmin
import org.linphone.utils.SecureLinkDevices
import org.linphone.ui.main.devices.LinkConfirmation

@UiThread
class MainActivity : GenericActivity() {
    companion object {
        private const val TAG = "[Main Activity]"

        private const val DEFAULT_FRAGMENT_KEY = "default_fragment"
        private const val CONTACTS_FRAGMENT_ID = 1
        private const val HISTORY_FRAGMENT_ID = 2
        private const val CHAT_FRAGMENT_ID = 3
        private const val MEETINGS_FRAGMENT_ID = 4

        const val ARGUMENTS_CHAT = "Chat"
        const val ARGUMENTS_CONVERSATION_ID = "ConversationId"
    }

    private lateinit var binding: MainActivityBinding

    private lateinit var viewModel: MainViewModel

    private lateinit var sharedViewModel: SharedMainViewModel

    private var currentlyDisplayedAuthDialog: Dialog? = null

    private var navigatedToDefaultFragment = false

    private val destinationListener = object : NavController.OnDestinationChangedListener {
        override fun onDestinationChanged(
            controller: NavController,
            destination: NavDestination,
            arguments: Bundle?
        ) {
            Log.i("$TAG Latest visited fragment was restored")
            navigatedToDefaultFragment = true
            controller.removeOnDestinationChangedListener(this)
        }
    }

    private val postNotificationsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            Log.i("$TAG POST_NOTIFICATIONS permission has been granted")
            viewModel.updateMissingPermissionAlert()
        } else {
            Log.w("$TAG POST_NOTIFICATIONS permission has been denied!")
        }
    }

    // SecureLink: microphone and notifications are asked once an account exists (no permissions page before login)
    private val afterLoginPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        Log.i("$TAG Permissions asked after login: $results")
        viewModel.updateMissingPermissionAlert()
        // Refused and Android will not ask again (refused twice, now or before) – only the settings page helps
        val blocked = results.filter { !it.value && !shouldShowRequestPermissionRationale(it.key) }.keys
        if (blocked.isNotEmpty()) {
            Log.w("$TAG $blocked can no longer be asked for, offering the app settings")
            showPermissionsDialog(blocked.toList(), true)
        }
    }
    private var afterLoginPermissionsAsked = false

    // SecureLink: a login by link or QR happens while this activity is already resumed, so onResume() alone would
    // only ask at the next app start – ask as soon as the account registers for the first time
    private val afterLoginCoreListener = object : CoreListenerStub() {
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: RegistrationState?,
            message: String
        ) {
            if (state == RegistrationState.Ok) {
                coreContext.postOnMainThread {
                    showTermsAfterLogin()
                    askPermissionsAfterLogin()
                }
            }
        }
    }

    private val fullScreenIntentPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            Log.i("$TAG USE_FULL_SCREEN_INTENT permission has been granted")
            viewModel.updateMissingPermissionAlert()
        } else {
            Log.w("$TAG USE_FULL_SCREEN_INTENT permission has been denied!")
        }
    }

    private val accessLocalNetworkPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            Log.i("$TAG ACCESS_LOCAL_NETWORK permission has been granted")
            viewModel.updateMissingPermissionAlert()
        } else {
            Log.w("$TAG ACCESS_LOCAL_NETWORK permission has been denied!")
        }
    }

    @SuppressLint("InlinedApi")
    override fun onCreate(savedInstanceState: Bundle?) {
        // Must be done before the setContentView
        installSplashScreen()

        val sw600dpLand = resources.configuration.smallestScreenWidthDp >= 600 &&
                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (sw600dpLand) {
            // Do not force white icons in status bar as it will use the app's background color depending on device light/dark theme
            Log.i("$TAG Device is in sw600dp-land configuration")
            enableEdgeToEdge()
        } else {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) {
                    true // Force dark mode to always have white icons in status bar, black over orange isn't looking great
                }
            )
        }

        super.onCreate(savedInstanceState)

        binding = DataBindingUtil.setContentView(this, R.layout.main_activity)
        binding.lifecycleOwner = this
        setUpToastsArea(binding.toastsArea)

        // Will give the device's status bar background color
        ViewCompat.setOnApplyWindowInsetsListener(binding.notificationsArea) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(0, insets.top, 0, 0)
            windowInsets
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainNavContainer) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val keyboard = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(insets.left, 0, insets.right, max(insets.bottom, keyboard.bottom))
            WindowInsetsCompat.CONSUMED
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.drawerMenuContent) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        while (!coreContext.isReady()) {
            Thread.sleep(50)
        }

        viewModel = run {
            ViewModelProvider(this)[MainViewModel::class.java]
        }
        binding.viewModel = viewModel

        sharedViewModel = run {
            ViewModelProvider(this)[SharedMainViewModel::class.java]
        }

        viewModel.goBackToCallEvent.observe(this) {
            it.consume {
                coreContext.showCallActivity()
            }
        }

        viewModel.openDrawerEvent.observe(this) {
            it.consume {
                openDrawerMenu()
            }
        }

        viewModel.askPostNotificationsPermissionEvent.observe(this) {
            it.consume {
                if (ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS)) {
                    Log.w("$TAG Asking for POST_NOTIFICATIONS permission")
                    postNotificationsPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    Log.e("$TAG Permission request for POST_NOTIFICATIONS will be automatically denied, go to android app settings instead")
                    goToAndroidPermissionSettings()
                }
            }
        }

        viewModel.askFullScreenIntentPermissionEvent.observe(this) {
            it.consume {
                if (ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.USE_FULL_SCREEN_INTENT)) {
                    Log.w("$TAG Asking for USE_FULL_SCREEN_INTENT permission")
                    fullScreenIntentPermissionLauncher.launch(Manifest.permission.USE_FULL_SCREEN_INTENT)
                } else {
                    Log.e("$TAG Permission request for USE_FULL_SCREEN_INTENT will be automatically denied, go to manage app full screen intent android settings instead")
                    Compatibility.requestFullScreenIntentPermission(this)
                }
            }
        }

        viewModel.askAccessLocalNetworkPermissionEvent.observe(this) {
            it.consume {
                Log.w("$TAG Asking for ACCESS_LOCAL_NETWORK permission")
                accessLocalNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
        }

        viewModel.showNewAccountToastEvent.observe(this) {
            it.consume {
                val message = getString(R.string.new_account_configured_toast)
                showGreenToast(message, R.drawable.user_circle)
            }
        }

        viewModel.startLoadingContactsEvent.observe(this) {
            it.consume {
                if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                    loadContacts()
                }
            }
        }

        viewModel.lastAccountRemovedEvent.observe(this) {
            it.consume {
                startActivity(Intent(this, AssistantActivity::class.java))
            }
        }

        viewModel.clearFilesOrTextPendingSharingEvent.observe(this) {
            it.consume {
                sharedViewModel.filesToShareFromIntent.value = arrayListOf()
                sharedViewModel.textToShareFromIntent.value = ""
            }
        }

        sharedViewModel.filesToShareFromIntent.observe(this) { list ->
            if (list.isNotEmpty()) {
                viewModel.addFilesPendingSharing(list)
            } else {
                viewModel.filesOrTextPendingSharingListCleared()
            }
        }

        sharedViewModel.textToShareFromIntent.observe(this) { text ->
            if (!text.isEmpty()) {
                viewModel.addTextPendingSharing()
            } else {
                viewModel.filesOrTextPendingSharingListCleared()
            }
        }

        // Wait for latest visited fragment to be displayed before hiding the splashscreen
        binding.root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                return if (navigatedToDefaultFragment) {
                    Log.i("$TAG Report UI has been fully drawn (TTFD)")
                    try {
                        reportFullyDrawn()
                    } catch (se: SecurityException) {
                        Log.e("$TAG Security exception when doing reportFullyDrawn(): $se")
                    }
                    binding.root.viewTreeObserver.removeOnPreDrawListener(this)
                    true
                } else {
                    false
                }
            }
        })
        coreContext.bearerAuthenticationRequestedEvent.observe(this) {
            it.consume { pair ->
                val serverUrl = pair.first
                val username = pair.second

                Log.i(
                    "$TAG Bearer auth request, navigating to Single Sign On Fragment with server URL [$serverUrl] and username [$username]"
                )
                val intent = Intent(this, SingleSignOnActivity::class.java)
                intent.putExtra(SingleSignOnActivity.INTENT_EXTRA_USERNAME, username)
                intent.putExtra(SingleSignOnActivity.INTENT_EXTRA_SERVER_URL, serverUrl)
                startActivity(intent)
            }
        }

        // SecureLink "block and wipe": the account and its data are already gone – say so; no account left → first screen
        // (B3) one circle of several: say which one went and that the others keep working
        coreContext.wipedByAdministratorEvent.observe(this) {
            it.consume { (circle, othersRemain) ->
                val model = ConfirmationDialogModel()
                val dialog = DialogUtils.getSecureLinkConfirmDialog(
                    this,
                    model,
                    if (othersRemain) {
                        getString(R.string.securelink_wiped_circle_title, circle)
                    } else {
                        getString(R.string.securelink_wiped_title)
                    },
                    getString(
                        if (othersRemain) R.string.securelink_wiped_circle_message else R.string.securelink_wiped_message,
                        circle
                    ),
                    getString(R.string.securelink_signed_out_ok),
                    showCancel = false
                )
                val close = {
                    dialog.dismiss()
                    coreContext.postOnCoreThread { core ->
                        if (core.accountList.isEmpty()) {
                            coreContext.postOnMainThread {
                                startActivity(Intent(this, AssistantActivity::class.java))
                                finish()
                            }
                        }
                    }
                }
                model.dismissEvent.observe(this) { e -> e.consume { close() } }
                model.confirmEvent.observe(this) { e -> e.consume { close() } }
                dialog.show()
            }
        }

        coreContext.signedOutByAdministratorEvent.observe(this) {
            it.consume { (circle, othersRemain) ->
                val model = ConfirmationDialogModel()
                val dialog = DialogUtils.getSecureLinkConfirmDialog(
                    this,
                    model,
                    if (othersRemain) {
                        getString(R.string.securelink_signed_out_circle_title, circle)
                    } else {
                        getString(R.string.securelink_signed_out_title)
                    },
                    getString(
                        if (othersRemain) {
                            R.string.securelink_signed_out_circle_message
                        } else {
                            R.string.securelink_signed_out_message
                        },
                        circle
                    ),
                    getString(R.string.securelink_signed_out_ok),
                    showCancel = false
                )
                model.dismissEvent.observe(this) { e -> e.consume { dialog.dismiss() } }
                model.confirmEvent.observe(this) { e -> e.consume { dialog.dismiss() } }
                dialog.show()
            }
        }

        coreContext.digestAuthenticationRequestedEvent.observe(this) {
            it.consume { identity ->
                try {
                    if (coreContext.digestAuthInfoPendingPasswordUpdate != null) {
                        showAuthenticationRequestedDialog(identity)
                    }
                } catch (e: WindowManager.BadTokenException) {
                    Log.e("$TAG Failed to show authentication dialog: $e")
                }
            }
        }

        coreContext.clearAuthenticationRequestDialogEvent.observe(this) {
            it.consume {
                currentlyDisplayedAuthDialog?.dismiss()
            }
        }

        coreContext.showGreenToastEvent.observe(this) {
            it.consume { pair ->
                val message = getString(pair.first)
                val icon = pair.second
                showGreenToast(message, icon)
            }
        }

        coreContext.showRedToastEvent.observe(this) {
            it.consume { pair ->
                val message = getString(pair.first)
                val icon = pair.second
                showRedToast(message, icon)
            }
        }

        coreContext.showFormattedRedToastEvent.observe(this) {
            it.consume { pair ->
                val message = pair.first
                val icon = pair.second
                showRedToast(message, icon)
            }
        }

        coreContext.provisioningAppliedEvent.observe(this) {
            it.consume {
                Log.i("$TAG Remote provisioning was applied, checking if theme has changed")
                checkMainColorTheme()
            }
        }

        coreContext.filesToExportToNativeMediaGalleryEvent.observe(this) {
            it.consume { files ->
                Log.i("$TAG Found [${files.size}] files to export to native media gallery")
                for (file in files) {
                    exportFileToNativeMediaGallery(file)
                }

                coreContext.postOnCoreThread {
                    coreContext.clearFilesToExportToNativeGallery()
                }
            }
        }

        CarConnection(this).type.observe(this) {
            val asString = when (it) {
                CarConnection.CONNECTION_TYPE_NOT_CONNECTED -> "NOT CONNECTED"
                CarConnection.CONNECTION_TYPE_PROJECTION -> "PROJECTION"
                CarConnection.CONNECTION_TYPE_NATIVE -> "NATIVE"
                else -> "UNEXPECTED ($it)"
            }
            Log.i("$TAG Car connection is [$asString]")
            val projection = it == CarConnection.CONNECTION_TYPE_PROJECTION
            coreContext.isConnectedToAndroidAuto = projection
        }

        coreContext.postOnCoreThread { core ->
            // SecureLink: no welcome pages, the first screen is the assistant with the QR scanner
            corePreferences.firstLaunch = false
            if (core.accountList.isEmpty() && isConfigLink(intent)) {
                // SecureLink: a sign-in link started the app – handleIntent() applies it; the assistant on top would
                // hide the result and the first tap on the link would look ignored (31 Oct 2026)
                Log.i("$TAG No account yet, but the app was opened by a sign-in link, not showing Assistant")
            } else if (core.accountList.isEmpty()) {
                Log.w("$TAG No account found, showing Assistant activity")
                coreContext.postOnMainThread {
                    try {
                        startActivity(Intent(this, AssistantActivity::class.java))
                    } catch (ise: IllegalStateException) {
                        Log.e("$TAG Can't start activity: $ise")
                    }
                }
            }
        }
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)

        goToLatestVisitedFragment()

        // We don't want that intent to be handled upon rotation
        if (savedInstanceState == null && intent != null) {
            Log.d("$TAG savedInstanceState is null but intent isn't, handling it")
            handleIntent(intent)
        }
    }

    override fun onPause() {
        window.decorView.removeCallbacks(directoryRefresh)
        viewModel.enableAccountMonitoring(false)

        currentlyDisplayedAuthDialog?.dismiss()
        currentlyDisplayedAuthDialog = null

        val defaultFragmentId = when (sharedViewModel.currentlyDisplayedFragment.value) {
            R.id.contactsListFragment -> {
                CONTACTS_FRAGMENT_ID
            }
            R.id.historyListFragment -> {
                HISTORY_FRAGMENT_ID
            }
            R.id.conversationsListFragment -> {
                CHAT_FRAGMENT_ID
            }
            R.id.meetingsListFragment -> {
                MEETINGS_FRAGMENT_ID
            }
            else -> { // Default
                HISTORY_FRAGMENT_ID
            }
        }
        getPreferences(MODE_PRIVATE).edit {
            putInt(DEFAULT_FRAGMENT_KEY, defaultFragmentId)
        }
        Log.i("$TAG Stored [$defaultFragmentId] as default page")

        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        coreContext.postOnCoreThread { it.addListener(afterLoginCoreListener) }
    }

    override fun onStop() {
        coreContext.postOnCoreThread { it.removeListener(afterLoginCoreListener) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()

        viewModel.enableAccountMonitoring(true)
        viewModel.updateMissingPermissionAlert()
        viewModel.updateAccountsAndNetworkReachability()
        showTermsAfterLogin()
        askPermissionsAfterLogin()
        offerNewVersion()
        // SecureLink: the directory is fresh on every foreground and every 5 minutes while the app is open (as iOS)
        directoryRefresh.run()
    }

    private val directoryRefresh = object : Runnable {
        override fun run() {
            coreContext.postOnCoreThread { core -> coreContext.contactsManager.refreshDirectoryIfStale(core) }
            window.decorView.removeCallbacks(this)
            window.decorView.postDelayed(this, 5 * 60_000L)
        }
    }

    // SecureLink: terms of use (18+, no objectionable content, reports within 24 h) accepted once after login (as iOS)
    private fun showTermsAfterLogin() {
        coreContext.postOnCoreThread { core ->
            if (core.accountList.isEmpty()) return@postOnCoreThread
            val termsUrl = SecureLinkAdmin.setting(core, "terms_url")
            coreContext.postOnMainThread { SecureLinkTerms.showIfNeeded(this, termsUrl) }
        }
    }

    // SecureLink: the app comes from the customer's own server, not from Google Play – ask that server at most every
    // 6 hours whether it gives out a newer version; "Later" keeps quiet about that version for a day
    private var updateDialogShown = false

    private fun offerNewVersion() {
        if (updateDialogShown) return
        if (installedFromGooglePlay()) return // B4: Google Play updates its own installations
        val mine = getString(R.string.linphone_app_version)
        coreContext.postOnCoreThread { core ->
            if (core.accountList.isEmpty()) return@postOnCoreThread
            val now = (System.currentTimeMillis() / 1000).toInt()
            if (now - core.config.getInt("securelink", "update_checked", 0) < 6 * 3600) return@postOnCoreThread
            core.config.setInt("securelink", "update_checked", now)
            SecureLinkAdmin.checkForUpdate(core, mine) { update ->
                if (update == null) return@checkForUpdate
                coreContext.postOnCoreThread { c ->
                    val later = c.config.getInt("securelink", "update_later_${update.version}", 0)
                    if (now - later < 24 * 3600) return@postOnCoreThread
                    coreContext.postOnMainThread { showNewVersion(update) }
                }
            }
        }
    }

    // SecureLink: a phone with SecureLink from Google Play was offered the server's APK too (B4, 7. 11. 2026) – its
    // updates come from Play, the server's offer is for phones that installed the APK from the server
    private fun installedFromGooglePlay(): Boolean {
        val installer = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                packageManager.getInstallSourceInfo(packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                packageManager.getInstallerPackageName(packageName)
            }
        } catch (e: Exception) {
            Log.w("$TAG Install source unknown: $e")
            null
        }
        return installer == "com.android.vending"
    }

    private fun showNewVersion(update: SecureLinkAdmin.AppUpdate) {
        if (updateDialogShown || isFinishing) return
        updateDialogShown = true
        val model = ConfirmationDialogModel()
        val dialog = DialogUtils.getSecureLinkConfirmDialog(
            this,
            model,
            getString(R.string.securelink_update_title),
            getString(R.string.securelink_update_message, update.version.substringBefore('+')),
            getString(R.string.securelink_update_download)
        )
        model.dismissEvent.observe(this) { e ->
            e.consume {
                coreContext.postOnCoreThread { c ->
                    c.config.setInt("securelink", "update_later_${update.version}", (System.currentTimeMillis() / 1000).toInt())
                }
                dialog.dismiss()
            }
        }
        model.confirmEvent.observe(this) { e ->
            e.consume {
                dialog.dismiss()
                try {
                    // the browser downloads it like the first time; opening the file installs it over this version
                    startActivity(Intent(Intent.ACTION_VIEW, update.link.toUri()))
                } catch (ex: Exception) {
                    Log.e("$TAG No browser for the update link: $ex")
                }
            }
        }
        dialog.show()
    }

    private fun askPermissionsAfterLogin() {
        if (afterLoginPermissionsAsked) return
        coreContext.postOnCoreThread { core ->
            if (core.accountList.isEmpty()) return@postOnCoreThread
            coreContext.postOnMainThread {
                val missing = arrayListOf(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    missing.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                missing.removeAll {
                    ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
                }
                afterLoginPermissionsAsked = true
                if (missing.isNotEmpty()) {
                    // once asked and refused twice, Android shows no window any more – then straight to the settings
                    val prefs = getSharedPreferences("securelink", MODE_PRIVATE)
                    val blocked = missing.any {
                        prefs.getBoolean("asked_$it", false) && !shouldShowRequestPermissionRationale(it)
                    }
                    Log.i("$TAG Asking for $missing after login (blocked by Android: $blocked)")
                    showPermissionsDialog(missing, blocked)
                }
            }
        }
    }

    // SecureLink: at every start while microphone or notifications are missing, first in our own words why – the bare
    // system window gave people no reason to allow it, and once refused twice it does not come at all (29.–30. 10.)
    private fun showPermissionsDialog(missing: List<String>, toSettings: Boolean) {
        val model = ConfirmationDialogModel()
        val dialog = DialogUtils.getSecureLinkConfirmDialog(
            this,
            model,
            getString(R.string.securelink_permissions_title),
            getString(
                if (toSettings) R.string.securelink_permissions_settings_message else R.string.securelink_permissions_message
            ),
            getString(if (toSettings) R.string.securelink_permissions_settings_ok else R.string.securelink_permissions_ok)
        )
        model.dismissEvent.observe(this) { e -> e.consume { dialog.dismiss() } }
        model.confirmEvent.observe(this) { e ->
            e.consume {
                dialog.dismiss()
                if (toSettings) {
                    try {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())
                        )
                    } catch (ex: Exception) {
                        Log.e("$TAG No app settings page: $ex")
                    }
                } else {
                    val prefs = getSharedPreferences("securelink", MODE_PRIVATE).edit()
                    missing.forEach { prefs.putBoolean("asked_$it", true) }
                    prefs.apply()
                    afterLoginPermissionsLauncher.launch(missing.toTypedArray())
                }
            }
        }
        dialog.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Log.d("$TAG Handling new intent")
        handleIntent(intent)
    }

    @SuppressLint("RtlHardcoded")
    fun toggleDrawerMenu() {
        if (binding.drawerMenu.isDrawerOpen(Gravity.LEFT)) {
            closeDrawerMenu()
        } else {
            openDrawerMenu()
        }
    }

    fun closeDrawerMenu() {
        binding.drawerMenu.closeDrawer(binding.drawerMenuContent, true)
    }

    private fun openDrawerMenu() {
        binding.drawerMenu.openDrawer(binding.drawerMenuContent, true)
    }

    fun findNavController(): NavController {
        return findNavController(R.id.main_nav_container)
    }

    fun loadContacts() {
        coreContext.contactsManager.loadContacts(this)
    }

    private fun goToLatestVisitedFragment() {
        try {
            // Prevent navigating to default fragment upon rotation (we only want to do it on first start)
            if (intent.action == Intent.ACTION_MAIN && intent.type == null && intent.data == null) {
                if (viewModel.mainIntentHandled) {
                    Log.d(
                        "$TAG Main intent without type nor data was already handled, do nothing"
                    )
                    navigatedToDefaultFragment = true
                    return
                } else {
                    viewModel.mainIntentHandled = true
                }
            }

            val defaultFragmentId = getPreferences(MODE_PRIVATE).getInt(
                DEFAULT_FRAGMENT_KEY,
                HISTORY_FRAGMENT_ID
            )
            Log.i(
                "$TAG Trying to navigate to set default destination [$defaultFragmentId]"
            )
            try {
                val navOptionsBuilder = NavOptions.Builder()
                navOptionsBuilder.setPopUpTo(R.id.historyListFragment, true)
                navOptionsBuilder.setLaunchSingleTop(true)
                val navOptions = navOptionsBuilder.build()
                val args = bundleOf()
                when (defaultFragmentId) {
                    CONTACTS_FRAGMENT_ID -> {
                        findNavController().addOnDestinationChangedListener(destinationListener)
                        findNavController().navigate(
                            R.id.contactsListFragment,
                            args,
                            navOptions
                        )
                    }
                    CHAT_FRAGMENT_ID -> {
                        findNavController().addOnDestinationChangedListener(destinationListener)
                        findNavController().navigate(
                            R.id.conversationsListFragment,
                            args,
                            navOptions
                        )
                    }
                    MEETINGS_FRAGMENT_ID -> {
                        findNavController().addOnDestinationChangedListener(destinationListener)
                        findNavController().navigate(
                            R.id.meetingsListFragment,
                            args,
                            navOptions
                        )
                    }
                    else -> {
                        Log.i("$TAG Default fragment is the same as the latest visited one")
                        navigatedToDefaultFragment = true
                    }
                }
            } catch (ise: IllegalStateException) {
                Log.e("$TAG Can't navigate to Conversations fragment: $ise")
            }
        } catch (ise: IllegalStateException) {
            Log.i("$TAG Failed to handle intent: $ise")
        }
    }

    private fun handleIntent(intent: Intent) {
        val extras = intent.extras
        val hasExtra = extras != null && !extras.isEmpty
        // SecureLink: a pairing link's id is a secret for 10 minutes – never in the log
        val data = if (SecureLinkDevices.isLink(intent.dataString)) "${SecureLinkDevices.SCHEME}:…" else intent.data
        Log.i(
            "$TAG Handling intent action [${intent.action}], type [${intent.type}], data [$data] and has ${if (hasExtra) "extras" else "no extra"}"
        )

        val action = intent.action ?: return
        when (action) {
            Intent.ACTION_SEND -> {
                handleSendIntent(intent, false)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                handleSendIntent(intent, true)
            }
            Intent.ACTION_VIEW -> {
                val uri = intent.data?.toString() ?: ""
                if (SecureLinkDevices.isLink(uri)) {
                    // SecureLink 1.3: a computer asks to join this account – asked on screen, approved only by a tap
                    LinkConfirmation.start(this, uri)
                } else if (uri.startsWith("securelink-config:")) {
                    handleConfigIntent(uri)
                } else {
                    handleCallIntent(intent)
                }
            }
            Intent.ACTION_DIAL, Intent.ACTION_CALL -> {
                handleCallIntent(intent)
            }
            Intent.ACTION_VIEW_LOCUS -> {
                val locus = Compatibility.extractLocusIdFromIntent(intent)
                if (locus != null) {
                    Log.i("$TAG Found chat room locus intent extra: $locus")
                    handleLocusOrShortcut(locus)
                }
            }
            else -> {
                handleMainIntent(intent)
            }
        }
    }

    private fun handleLocusOrShortcut(id: String) {
        Log.i("$TAG Found locus ID [$id]")
        if (id.isNotEmpty()) {
            Log.i("$TAG Navigating to conversation with ID [$id], computed from shortcut ID")
            sharedViewModel.showConversationEvent.value = Event(id)
        }
    }

    private fun handleMainIntent(intent: Intent) {
        coreContext.postOnCoreThread { core ->
            if (intent.hasExtra(ARGUMENTS_CHAT)) {
                Log.i("$TAG Intent has [Chat] extra")
                coreContext.postOnMainThread {
                    try {
                        Log.i("$TAG Trying to go to Conversations fragment")
                        val args = intent.extras
                        val conversationId = args?.getString(ARGUMENTS_CONVERSATION_ID, "")
                        if (conversationId.isNullOrEmpty()) {
                            Log.w("$TAG Found [Chat] extra but no conversation ID!")
                        } else {
                            Log.i("$TAG Found [Chat] extra with conversation ID [$conversationId]")
                            sharedViewModel.showConversationEvent.value = Event(conversationId)
                        }
                        args?.clear()

                        if (findNavController().currentDestination?.id == R.id.conversationsListFragment) {
                            Log.w(
                                "$TAG Current destination is already conversations list, skipping navigation"
                            )
                        } else {
                            val navOptionsBuilder = NavOptions.Builder()
                            navOptionsBuilder.setPopUpTo(
                                findNavController().currentDestination?.id ?: R.id.historyListFragment,
                                true
                            )
                            navOptionsBuilder.setLaunchSingleTop(true)
                            val navOptions = navOptionsBuilder.build()
                            findNavController().navigate(
                                R.id.conversationsListFragment,
                                args,
                                navOptions
                            )
                        }
                    } catch (ise: IllegalStateException) {
                        Log.e("$TAG Can't navigate to Conversations fragment: $ise")
                    }
                }
            }
        }
    }

    private fun handleSendIntent(intent: Intent, multiple: Boolean) {
        val parcelablesUri = arrayListOf<Uri>()
        if (multiple) {
            val parcelables =
                intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)
            for (parcelable in parcelables.orEmpty()) {
                val uri = parcelable as? Uri
                if (uri != null) {
                    Log.i("$TAG Found URI [$uri] in parcelable extra list")
                    parcelablesUri.add(uri)
                }
            }
        } else {
            val uri = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
            if (uri != null) {
                Log.i("$TAG Found URI [$uri] in parcelable extra")
                parcelablesUri.add(uri)
            }
        }

        val list = arrayListOf<String>()
        lifecycleScope.launch {
            val deferred = arrayListOf<Deferred<String?>>()
            for (uri in parcelablesUri) {
                Log.i("$TAG Deferring copy from file [${uri.path}] to local storage")
                deferred.add(async { FileUtils.getFilePath(this@MainActivity, uri, false) })
            }

            if (binding.drawerMenu.isOpen) {
                Log.i("$TAG Drawer menu is opened, closing it")
                closeDrawerMenu()
            }
            if (findNavController().currentDestination?.id == R.id.conversationsListFragment) {
                if (sharedViewModel.displayedChatRoom != null) {
                    Log.w(
                        "$TAG Closing already opened conversation to prevent attaching file in it directly"
                    )
                    sharedViewModel.hideConversationEvent.value = Event(true)
                } else {
                    Log.i("$TAG No chat room currently displayed, nothing to close")
                }
            }

            val paths = deferred.awaitAll()
            for (path in paths) {
                Log.i("$TAG Found file to share [$path] in intent")
                if (path != null) list.add(path)
            }

            var textToShare = ""
            if (intent.type == "text/plain") {
                Log.i("$TAG Intent type is [${intent.type}], expecting text in Intent.EXTRA_TEXT")
                textToShare = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                if (textToShare.isEmpty()) {
                    Log.e("$TAG Intent.EXTRA_TEXT not found in intent!")
                } else {
                    Log.i("$TAG Found extra text in intent, long of [${textToShare.length}]")
                }
            }

            if (list.isNotEmpty()) {
                sharedViewModel.filesToShareFromIntent.postValue(list)
            } else {
                if (textToShare.isNotEmpty()) {
                    Log.i("$TAG Found plain text to share")
                    sharedViewModel.textToShareFromIntent.postValue(textToShare)
                } else {
                    Log.w("$TAG Failed to find at least one file or text to share!")
                }
            }

            if (findNavController().currentDestination?.id == R.id.debugFragment) {
                Log.i(
                    "$TAG App is already started and in debug fragment, navigating to conversations list"
                )
                val conversationId = parseShortcutIfAny(intent)
                if (conversationId != null) {
                    Log.i(
                        "$TAG Navigating from debug to conversation with ID [$conversationId], computed from shortcut ID"
                    )
                    sharedViewModel.showConversationEvent.postValue(Event(conversationId))
                }

                val action = ConversationsListFragmentDirections.actionGlobalConversationsListFragment()
                val options = NavOptions.Builder()
                options.apply {
                    setPopUpTo(R.id.helpFragment, true)
                    setLaunchSingleTop(true)
                }
                findNavController().navigate(action, options.build())
            } else {
                val conversationId = parseShortcutIfAny(intent)
                if (conversationId != null) {
                    Log.i(
                        "$TAG Navigating to conversation with conversation ID [$conversationId] addresses, computed from shortcut ID"
                    )
                    sharedViewModel.showConversationEvent.postValue(Event(conversationId))
                }

                if (findNavController().currentDestination?.id == R.id.conversationsListFragment) {
                    Log.w(
                        "$TAG Current destination is already conversations list, skipping navigation"
                    )
                } else {
                    val action = ConversationsListFragmentDirections.actionGlobalConversationsListFragment()
                    findNavController().navigate(action)
                }
            }
        }
    }

    private fun parseShortcutIfAny(intent: Intent): String? {
        val shortcutId = intent.getStringExtra("android.intent.extra.shortcut.ID") // Intent.EXTRA_SHORTCUT_ID
        if (shortcutId != null) {
            Log.i("$TAG Found shortcut ID [$shortcutId]")
            return shortcutId
        } else {
            Log.i("$TAG No shortcut ID was found")
        }
        return null
    }

    private fun handleCallIntent(intent: Intent) {
        val uri = intent.data?.toString()
        if (uri.isNullOrEmpty()) {
            Log.e("$TAG Intent data is null or empty, can't process [${intent.action}] intent")
            return
        }

        Log.i("$TAG Found URI [$uri] as data for intent [${intent.action}]")
        val sipUriToCall = when {
            uri.startsWith("tel:") -> uri.substring("tel:".length)
            uri.startsWith("callto:") -> uri.substring("callto:".length)
            else -> uri.replace("%40", "@") // Unescape @ character if needed
        }

        coreContext.postOnCoreThread {
            val address = coreContext.core.interpretUrl(
                sipUriToCall,
                LinphoneUtils.applyInternationalPrefix()
            )
            Log.i("$TAG Interpreted SIP URI is [${address?.asStringUriOnly()}]")
            if (address != null) {
                // Skip network reachability test, this code will be called too soon
                coreContext.startAudioCall(address, skipNetworkReachabilityTest = true)
            }
        }
    }

    private fun isConfigLink(intent: Intent?): Boolean {
        return intent?.action == Intent.ACTION_VIEW &&
            intent.data?.toString().orEmpty().startsWith("securelink-config:")
    }

    private fun handleConfigIntent(uri: String) {
        Log.i("$TAG Trying to parse config intent [$uri] as remote provisioning URL")
        val url = LinphoneUtils.getRemoteProvisioningUrlFromUri(uri)
        if (url == null) {
            Log.e("$TAG Couldn't parse URI [$uri] into a valid remote provisioning URL, aborting")
            return
        }

        coreContext.postOnCoreThread { core ->
            // SecureLink: already signed in – a second server's link adds its account (one phone, two employers);
            // debug builds only until the whole feature is done (navrhy/DVA-SERVERY-JEDEN-TELEFON.md)
            if (SecureLinkAccounts.enabled && core.accountList.isNotEmpty()) {
                SecureLinkAccounts.addFromProvisioning(url) { added ->
                    if (added) coreContext.provisioningAppliedEvent.postValue(Event(true))
                    val toast = if (added) {
                        Pair(R.string.remote_provisioning_config_applied_toast, R.drawable.smiley)
                    } else if (SecureLinkAccounts.refusedOtherCircles) {
                        Pair(R.string.securelink_circles_not_allowed, R.drawable.warning_circle)
                    } else {
                        Pair(R.string.remote_provisioning_config_failed_toast, R.drawable.warning_circle)
                    }
                    (if (added) coreContext.showGreenToastEvent else coreContext.showRedToastEvent).postValue(Event(toast))
                }
                return@postOnCoreThread
            }
            core.provisioningUri = url
            Log.w("$TAG Remote provisioning URL set to [$url], restarting Core now")
            core.stop()
            SecureLinkAdmin.wipeZrtpCacheIfScheduled(core.config) // SecureLink: new account, no inherited trust
            // SecureLink: the link brought no account (expired or already used) – show the assistant as on a plain start
            core.addListener(object : CoreListenerStub() {
                @WorkerThread
                override fun onGlobalStateChanged(core: Core, state: GlobalState?, message: String) {
                    if (state != GlobalState.On) return
                    core.removeListener(this)
                    if (core.accountList.isEmpty()) {
                        Log.w("$TAG Sign-in link brought no account, showing Assistant activity")
                        coreContext.postOnMainThread {
                            try {
                                startActivity(Intent(this@MainActivity, AssistantActivity::class.java))
                            } catch (ise: IllegalStateException) {
                                Log.e("$TAG Can't start activity: $ise")
                            }
                        }
                    }
                }
            })
            Log.i("$TAG Core has been stopped, let's restart it")
            core.start()
            Log.i("$TAG Core has been restarted")
        }
    }

    private fun showAuthenticationRequestedDialog(identity: String) {
        currentlyDisplayedAuthDialog?.dismiss()

        val label = AppUtils.getFormattedString(
            R.string.account_settings_dialog_invalid_password_message,
            identity
        )
        val model = PasswordDialogModel(label)
        val dialog = DialogUtils.getAuthRequestedDialog(this, model)

        model.dismissEvent.observe(this) {
            it.consume {
                dialog.dismiss()
            }
        }

        model.confirmEvent.observe(this) {
            it.consume { password ->
                coreContext.postOnCoreThread {
                    coreContext.updateAuthInfo(password)
                }
                dialog.dismiss()
            }
        }

        dialog.show()
        currentlyDisplayedAuthDialog = dialog
    }

    private fun exportFileToNativeMediaGallery(filePath: String) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                Log.i("$TAG Export file [$filePath] to Android's MediaStore")
                val mediaStorePath = FileUtils.addContentToMediaStore(filePath)
                if (mediaStorePath.isNotEmpty()) {
                    Log.i("$TAG File [$filePath] has been successfully exported to MediaStore")
                } else {
                    Log.e("$TAG Failed to export file [$filePath] to MediaStore!")
                }
            }
        }
    }
}
