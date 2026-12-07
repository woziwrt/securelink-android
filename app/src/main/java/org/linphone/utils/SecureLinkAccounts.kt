/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (c) 2026 Petr Wozniak <petr.wozniak@gmail.com>
 *
 * This file is part of SecureLink, a modified version of linphone-android.
 */
package org.linphone.utils

import androidx.annotation.WorkerThread
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.core.Account
import org.linphone.core.AuthInfo
import org.linphone.core.Address
import org.linphone.core.ChatRoom
import org.linphone.core.Config
import org.linphone.core.ChatMessage
import org.linphone.core.Core
import org.linphone.core.Factory
import org.linphone.core.FriendList
import org.linphone.core.RegistrationState
import org.linphone.core.tools.Log

/**
 * One phone, two servers (two employers, navrhy/DVA-SERVERY-JEDEN-TELEFON.md): a sign-in link from a second server adds
 * an account next to the first one instead of overwriting it. Remote provisioning cannot do that – the profile always
 * writes proxy_0 – so the app downloads the profile itself and builds the account through the API. The server's own
 * values (directory, uploads, support…) travel in the profile's securelink_account section and stay with the account.
 */
object SecureLinkAccounts {
    private const val TAG = "[SecureLink Accounts]"
    private const val SECTION = "securelink_account"
    const val NAMES_SECTION = "securelink_names"
    private const val PARAM_PREFIX = "sl_"

    // the server values a profile also has in its phone-wide [app] section
    private val PHONE_WIDE_KEYS = listOf(
        "admin_uri", "support_email", "privacy_url", "terms_url", "request_url",
        "emergency_name", "emergency_phone", "emergency_email"
    )
    private val KEYS = listOf(
        "domain", "org_name", "dir_url", "upload_url", "admin_uri", "support_email", "privacy_url", "terms_url", "request_url",
        "my_name", "allow_other_circles", "emergency_name", "emergency_phone", "emergency_email"
    )

    /** The last sign-in link was refused because a circle does not allow other circles on the phone (for the message). */
    @Volatile
    var refusedOtherCircles = false
        private set

    /** More circles on one phone – in every build since v2 (Petr 2. 11. 2026: Martin supports several customers from one
     *  phone); each server decides with allow_other_circles. */
    val enabled: Boolean
        get() = true

    /** Downloads the profile behind a sign-in link and adds (or, for the same server, replaces) its account. */
    fun addFromProvisioning(url: String, done: (Boolean) -> Unit) {
        refusedOtherCircles = false
        Thread {
            val xml = try {
                download(url)
            } catch (e: Exception) {
                Log.e("$TAG Downloading the profile failed: $e")
                null
            }
            coreContext.postOnCoreThread { core ->
                val added = xml != null && addAccount(core, xml)
                done(added)
            }
        }.start()
    }

    /** The server value [key] of the account (securelink_account in its profile), "" when it has none. */
    @WorkerThread
    fun setting(account: Account?, key: String): String {
        return account?.params?.getCustomParam(PARAM_PREFIX + key).orEmpty()
    }

    /**
     * "Block and wipe" (v2, 1. 11. 2026): the server refused this account's sign-in. Ask the server (/wipe next to the
     * directory, with the account's own login – a blocked account may still ask there) whether the administrator wants
     * the phone wiped. Only an explicit "wipe" answer counts: a plain block, a new invitation or a server fault never
     * deletes anything. [done] gets true on the core thread when the account and its data are gone.
     */
    @WorkerThread
    fun wipeIfAsked(core: Core, account: Account, done: (Boolean) -> Unit) {
        val dir = setting(account, "dir_url").ifEmpty { core.config.getString("misc", "contacts-vcard-list", "").orEmpty() }
        val auth = ownAuthInfo(account)
        if (!dir.endsWith("/dir") || auth == null) {
            done(false)
            return
        }
        val url = dir.removeSuffix("/dir") + "/wipe"
        val user = auth.username.orEmpty()
        val ha1 = if (auth.algorithm.orEmpty().uppercase() == "SHA-256") auth.ha1.orEmpty() else ""
        val password = auth.password.orEmpty()
        Thread {
            val answer = try {
                getWithDigest(url, user, ha1, password)?.trim()
            } catch (e: Exception) {
                Log.w("$TAG Wipe check failed: $e")
                null
            }
            coreContext.postOnCoreThread { c ->
                if (answer != "wipe" || c.accountList.none { it == account }) {
                    done(false)
                    return@postOnCoreThread
                }
                Log.w("$TAG The administrator blocked this phone to be wiped – deleting the account and its data")
                val othersRemain = c.accountList.any { it != account }
                if (!othersRemain) {
                    // the last circle: everything goes, as with the emergency PIN – files, logs, settings, PIN, database
                    // key; the app looks freshly installed (Petr 7. 11. 2026: a lost or stolen phone must keep nothing).
                    // Then a new process, as after the emergency PIN: the running core would write the old config back.
                    val ctx = coreContext.context
                    EmergencyWipe.run(c, ctx)
                    val restart = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                    if (restart != null) {
                        try {
                            ctx.startActivity(android.content.Intent.makeRestartActivityTask(restart.component))
                        } catch (e: Exception) {
                            Log.w("$TAG No restart from the background ($e) – the next start comes up empty")
                        }
                    }
                    Runtime.getRuntime().exit(0)
                }
                wipeAccount(c, account)
                // not in wipeAccount: the emergency PIN wipes every account and must not start downloads meanwhile
                if (othersRemain) coreContext.contactsManager.refreshDirectoryAfterSignOut(c, account)
                done(true)
            }
        }.start()
    }

    /** The account, its conversations, call logs and directory go; the last account takes the rest along (as "sign out"). */
    @WorkerThread
    fun wipeAccount(core: Core, account: Account) {
        val directory = setting(account, "dir_url")
        val wasLast = core.accountList.size <= 1
        val auth = exactAuthInfo(account)
        removeAccount(core, account)
        // blocked: no unregister will come to take the credentials along
        if (auth != null) core.removeAuthInfo(auth)
        if (directory.isNotEmpty()) removeDirectories(core, core.friendsLists.filter { it.uri == directory })
        if (wasLast) {
            core.clearAllAuthInfo()
            core.config.cleanSection(NAMES_SECTION)
            SecureLinkAdmin.scheduleZrtpCacheWipe(core)
            core.config.cleanEntry("misc", "contacts-vcard-list")
            core.config.cleanEntry("misc", "fetch_contacts_vcard_list_at_startup")
            core.config.sync()
            for (list in core.friendsLists) {
                if (list.type == FriendList.Type.VCard4 || list.type == FriendList.Type.CardDAV) {
                    removeFriendList(core, list)
                } else {
                    for (friend in list.friends) list.removeFriend(friend)
                }
            }
        }
        coreContext.contactsManager.onDirectoriesRemoved()
    }

    /**
     * A conversation whose record the chat server dropped (fewer metadata, securelink-metadata-cleanup) and the other
     * side started again: liblinphone keeps its subscription to that conversation's events as "terminated" and refuses
     * the message at once (NotDelivered) until the conference list is subscribed again – what entering the background
     * and the foreground does. So: resubscribe, then send the same message once more (as the robot, 1. 11. 2026).
     */
    @WorkerThread
    fun retryIfRefused(core: Core, message: ChatMessage) {
        if (message.state != ChatMessage.State.NotDelivered) return
        if (!message.chatRoom.hasCapability(ChatRoom.Capabilities.Encrypted.toInt())) return
        Log.w("$TAG Message refused at once – subscribing to the conversations again, then sending it once more")
        core.enterBackground()
        core.enterForeground()
        coreContext.postOnCoreThreadDelayed({ _ ->
            if (message.state == ChatMessage.State.NotDelivered) {
                Log.i("$TAG Sending the refused message once more")
                message.send()
            }
        }, 4000)
    }

    /**
     * The person's own name: the directory leaves everyone out of their own list, so the server sends it in the profile
     * (my_name, 1. 11. 2026); an account from remote provisioning finds it in the phone-wide section. "" when unknown.
     */
    @WorkerThread
    fun ownName(core: Core, account: Account): String {
        val identity = account.params.identityAddress ?: return ""
        coreContext.contactsManager.findContactByAddress(identity)?.name?.let { if (it.isNotEmpty()) return it }
        setting(account, "my_name").let { if (it.isNotEmpty()) return it }
        if (core.config.getString(SECTION, "domain", "") != identity.domain) return ""
        return core.config.getString(SECTION, "my_name", "").orEmpty()
    }

    /** The account keeps its server values itself (two servers): an empty one then means "this server has none". */
    @WorkerThread
    fun hasOwnValues(account: Account?): Boolean = setting(account, "domain").isNotEmpty()

    @WorkerThread
    private fun addAccount(core: Core, xml: String): Boolean {
        val profile = Factory.instance().createConfigFromString("")
        if (profile.loadFromXmlString(xml) != 0 || profile.hasSection("proxy_0") == 0) {
            Log.e("$TAG The sign-in link brought no account (expired or already used)")
            return false
        }
        val factory = Factory.instance()
        val identity = factory.createAddress(profile.getString("proxy_0", "reg_identity", "").orEmpty())
        val server = factory.createAddress(profile.getString("proxy_0", "reg_proxy", "").orEmpty())
        val username = profile.getString("auth_info_0", "username", null)
        val password = profile.getString("auth_info_0", "passwd", null)?.takeIf { it.isNotEmpty() }
        // another device of the same person (securelink-user device) gets the SHA-256 digest, never the password
        val ha1 = profile.getString("auth_info_0", "ha1", null)?.takeIf { it.isNotEmpty() }
        if (identity == null || server == null || username == null || (password == null && ha1 == null)) {
            Log.e("$TAG The profile has an incomplete account")
            return false
        }
        val domain = identity.domain.orEmpty()

        // SecureLink: each circle's administrator decides whether its phones may also hold other circles
        // (allow_other_circles, Petr 2. 11. 2026). Another circle is refused when this phone already has one and either
        // the new circle or one already here forbids it. A missing value (older servers) allows it. As iOS.
        val others = core.accountList.filter { it.params.identityAddress?.domain != domain }
        if (others.isNotEmpty()) {
            core.accountList.forEach { adoptPhoneWideValues(core, it) }
            val newAllows = profile.getString(SECTION, "allow_other_circles", "1") != "0"
            val forbidding = others.firstOrNull { setting(it, "allow_other_circles") == "0" }
            if (!newAllows || forbidding != null) {
                val who = forbidding?.let { setting(it, "org_name") } ?: profile.getString(SECTION, "org_name", domain)
                Log.w("$TAG Another circle refused: [$who] does not allow other circles on the phone")
                refusedOtherCircles = true
                return false
            }
        }

        // the same server again (a new invitation): the same person gets the new password in place (removed and added
        // again, the old account's unregister cleared the binding the new one had just made – the phone stayed offline);
        // another account of that server goes, the other server's accounts stay
        val same = core.accountList.find {
            it.params.identityAddress?.domain == domain && it.params.identityAddress?.username == username
        }
        var replacedDefault = false
        core.accountList.filter { it.params.identityAddress?.domain == domain && it != same }.forEach { old ->
            Log.w("$TAG Replacing the account [${old.params.identityAddress?.asStringUriOnly()}]")
            if (old == core.defaultAccount) replacedDefault = true
            // unregister first (removed at once, the server kept the old binding for a year and its push kept ringing
            // this phone), then its credentials and its data go too
            val notRegistered = old.state != RegistrationState.Ok && old.state != RegistrationState.Progress
            val auth = exactAuthInfo(old)
            removeAccount(core, old)
            if (notRegistered && auth != null) core.removeAuthInfo(auth) // no unregister will come to remove it
        }

        // the first account came by remote provisioning: its server values are in the phone-wide sections
        core.accountList.forEach { adoptPhoneWideValues(core, it) }

        val params = same?.params?.clone() ?: core.createAccountParams()
        params.identityAddress = identity
        params.serverAddress = server
        profile.getString("proxy_0", "reg_route", null)?.let { route ->
            factory.createAddress(route)?.let { params.setRoutesAddresses(arrayOf(it)) }
        }
        params.expires = profile.getInt("proxy_0", "reg_expires", 3600)
        params.isRegisterEnabled = true
        params.isPublishEnabled = false
        params.realm = profile.getString("proxy_0", "realm", domain)
        params.conferenceFactoryUri = profile.getString("proxy_0", "conference_factory_uri", null)
        params.limeServerUrl = profile.getString("proxy_0", "lime_server_url", null)
        params.limeAlgo = profile.getString("proxy_0", "lime_algo", null)
        params.instantMessagingEncryptionMandatory = true
        if (same == null) {
            // push as the first account has it (the app sets it up at the first sign-in)
            val first = core.defaultAccount?.params
            params.pushNotificationAllowed = first?.pushNotificationAllowed ?: core.isPushNotificationAvailable
            params.remotePushNotificationAllowed = first?.remotePushNotificationAllowed ?: false
        }
        copyServerValues(profile, params, domain)

        same?.let { exactAuthInfo(it) }?.let { core.removeAuthInfo(it) } // the old password goes (this circle's only)
        val realm = profile.getString("auth_info_0", "realm", domain)
        core.addAuthInfo(
            factory.createAuthInfo(username, null, password, if (password == null) ha1 else null, realm, domain, profile.getString("auth_info_0", "algorithm", "SHA-256"))
        )
        val account = if (same != null) {
            same.params = params
            core.refreshRegisters()
            Log.i("$TAG Signed in again as [${identity.asStringUriOnly()}] of [${setting(same, "org_name")}]")
            same
        } else {
            val added = core.createAccount(params)
            core.addAccount(added)
            Log.i("$TAG Added the account [${identity.asStringUriOnly()}] of [${setting(added, "org_name")}]")
            added
        }
        if (replacedDefault || core.defaultAccount == null) {
            // after CoreContext.onAccountRemoved, which picks another default a moment later
            coreContext.postOnCoreThread { it.defaultAccount = account }
        }

        refreshDirectories(core)
        return true
    }

    /** The account of the server [remote] belongs to (each server knows only its own people), else the default one. */
    @WorkerThread
    fun accountFor(core: Core, remote: Address?): Account? {
        return core.accountList.find { it.params.identityAddress?.domain == remote?.domain } ?: core.defaultAccount
    }

    /**
     * The account a group with [members] goes through, null when they belong to different companies: a group lives on
     * one server's conference service, and each server lets in only its own people.
     */
    @WorkerThread
    fun accountForGroup(core: Core, members: List<Address>): Account? {
        if (members.map { it.domain }.distinct().size > 1) return null
        return accountFor(core, members.firstOrNull())
    }

    /** The upload server is one for the whole core: before sending, point it at the server of [room]'s account. */
    @WorkerThread
    fun useUploadServerOf(core: Core, room: ChatRoom) {
        val url = setting(room.account, "upload_url")
        if (url.isNotEmpty() && core.fileTransferServer != url) {
            Log.i("$TAG Attachments now go to [$url]")
            core.fileTransferServer = url
        }
    }

    /** More than one server: directories are downloaded by the app (liblinphone cannot pick the right password). */

    /**
     * This circle's own login. findAuthInfo() can return another circle's when the user name is the same on two servers
     * (test accounts like t-ip11 on n1 and .191): its directory, pairing or deletion request was refused with 401
     * (as iOS SecureLinkAccounts.ownAuthInfo, 1. 12. 2026).
     */
    @WorkerThread
    fun ownAuthInfo(account: Account): AuthInfo? {
        val identity = account.params.identityAddress
        val user = identity?.username.orEmpty()
        val domain = identity?.domain.orEmpty()
        if (user.isNotEmpty()) {
            account.core.authInfoList.firstOrNull { it.username == user && (it.domain == domain || it.realm == domain) }
                ?.let { return it }
        }
        return account.findAuthInfo()
    }

    /**
     * liblinphone downloads a vCard list holding only a raw pointer to it (FriendList::synchronizeFriendsFromServer): a
     * list removed while its download ran crashed the app as soon as the server asked for the password (iPhone 11,
     * 7. 12. 2026: a wiped circle at start; same SDK here). A removed list is kept alive two minutes, long enough for
     * that download.
     */
    private val removedLists = mutableListOf<FriendList>()

    @WorkerThread
    fun removeFriendList(core: Core, list: FriendList) {
        removedLists.add(list)
        core.removeFriendList(list)
        coreContext.postOnCoreThreadDelayed({ _ -> removedLists.remove(list) }, 120000L)
    }

    /** Only the login of this user name on this server, never liblinphone's guess – for removing one. */
    @WorkerThread
    fun exactAuthInfo(account: Account): AuthInfo? {
        val identity = account.params.identityAddress
        val user = identity?.username.orEmpty()
        val domain = identity?.domain.orEmpty()
        if (user.isEmpty()) return null
        return account.core.authInfoList.firstOrNull { it.username == user && (it.domain == domain || it.realm == domain) }
    }

    /**
     * Removes [account] with its data. liblinphone then deletes the account's logins by user name only
     * (Core::findAuthInfo) and so also the login of another circle with the same user name – that circle asked for a
     * password at its next registration (desktop, Zenbook, 7. 12. 2026). The other circles' logins are kept aside and
     * put back once liblinphone is done (it deletes them when the server confirms the unregistration).
     */
    @WorkerThread
    fun removeAccount(core: Core, account: Account) {
        val removed = account.params.identityAddress?.asStringUriOnly().orEmpty()
        val kept = core.accountList
            .filter { it.params.identityAddress?.asStringUriOnly().orEmpty() != removed }
            .mapNotNull { exactAuthInfo(it)?.clone() }
        core.removeAccountWithData(account)
        if (kept.isEmpty()) return
        for (delay in listOf(0L, 250L, 500L, 1000L, 2000L, 5000L, 10000L, 60000L)) {
            coreContext.postOnCoreThreadDelayed({ c -> restoreLogins(c, kept) }, delay)
        }
    }

    @WorkerThread
    private fun restoreLogins(core: Core, kept: List<AuthInfo>) {
        for (login in kept) {
            // only for a circle still on the phone, and only when its login is gone
            val owner = core.accountList.any {
                val identity = it.params.identityAddress
                identity?.username == login.username && (identity?.domain == login.domain || identity?.domain == login.realm)
            }
            val present = core.authInfoList.any {
                it.username == login.username && it.domain == login.domain && it.realm == login.realm
            }
            if (!owner || present) continue
            Log.w("$TAG The login of [${login.username}@${login.domain}] went with the removed circle – put back")
            core.addAuthInfo(login)
        }
    }

    @WorkerThread
    fun isMultiServer(core: Core): Boolean = core.accountList.size > 1

    /**
     * Whether the app downloads the directories itself instead of liblinphone syncing the phone-wide one: two circles,
     * or one circle whose directory is not misc/contacts-vcard-list. The second case is a circle left after signing out
     * of the first one (7. 11. 2026, E2E): it never had a list liblinphone syncs (the app's lists are not stored), so the
     * single-server sync found nothing and the contacts stayed empty, even after a restart.
     */
    @WorkerThread
    fun appDownloadsDirectories(core: Core, leaving: Account? = null): Boolean {
        val accounts = core.accountList.filter { it != leaving }
        if (accounts.size > 1) return true
        val phoneWide = core.config.getString("misc", "contacts-vcard-list", "").orEmpty()
        return accounts.any { setting(it, "dir_url").let { url -> url.isNotEmpty() && url != phoneWide } }
    }

    /** Gives an account from remote provisioning its server values (securelink_account / [app] / [misc] of the phone). */
    @WorkerThread
    private fun adoptPhoneWideValues(core: Core, account: Account) {
        if (setting(account, "domain").isNotEmpty()) return
        val config = core.config
        val domain = account.params.identityAddress?.domain.orEmpty()
        val params = account.params.clone()
        if (config.getString(SECTION, "domain", "") == domain) {
            for (key in KEYS) params.addCustomParam(PARAM_PREFIX + key, config.getString(SECTION, key, "").orEmpty())
        } else { // a profile from before securelink_account (31. 10. 2026)
            params.addCustomParam(PARAM_PREFIX + "domain", domain)
            params.addCustomParam(PARAM_PREFIX + "org_name", domain)
            params.addCustomParam(PARAM_PREFIX + "dir_url", config.getString("misc", "contacts-vcard-list", "").orEmpty())
            params.addCustomParam(PARAM_PREFIX + "upload_url", core.fileTransferServer.orEmpty())
            for (key in PHONE_WIDE_KEYS) {
                params.addCustomParam(PARAM_PREFIX + key, config.getString("app", key, "").orEmpty())
            }
        }
        account.params = params
        // the phone-wide directory list would keep failing with two passwords – the app takes it over
        config.cleanEntry("misc", "contacts-vcard-list")
        config.cleanEntry("misc", "fetch_contacts_vcard_list_at_startup")
        Log.i("$TAG The account [${account.params.identityAddress?.asStringUriOnly()}] keeps its server values itself")
    }

    /**
     * A server directory that belongs to no account any more goes, with its people (A2, 7. 11. 2026): the server moved
     * (a new invitation brought another dir_url – the old list kept the old people under the old company name) or a
     * circle was signed out another way than "Sign out". Only directory lists (vCard 4) with an address are touched,
     * and nothing at all when no account names a directory (then nobody can tell which list is whose).
     */
    @WorkerThread
    fun removeOrphanDirectories(core: Core, leaving: Account? = null) {
        val wanted = core.accountList.filter { it != leaving }.map { setting(it, "dir_url") }.toMutableSet()
        wanted.add(core.config.getString("misc", "contacts-vcard-list", "").orEmpty())
        wanted.remove("")
        if (wanted.isEmpty()) return
        val orphans = core.friendsLists.filter {
            it.type == FriendList.Type.VCard4 && !it.uri.isNullOrEmpty() && it.uri !in wanted
        }
        orphans.forEach { Log.w("$TAG Directory [${it.displayName}] [${it.uri}] belongs to no account any more") }
        removeDirectories(core, orphans)
    }

    /**
     * Removes a circle's directory lists – its people vanish from the app (contacts, names in conversations and calls).
     * Only the app's own lists: SecureLink never reads or writes the phone's address book (no contacts permission).
     */
    @WorkerThread
    fun removeDirectories(core: Core, lists: List<FriendList>) {
        if (lists.isEmpty()) return
        val kept = core.friendsLists.filter { it !in lists }
            .flatMap { list -> list.friends.mapNotNull { it.address?.username } }.toSet()
        for (list in lists) {
            Log.w("$TAG Removing the directory [${list.displayName}] [${list.uri}] with ${list.friends.size} people")
            for (friend in list.friends) { // the remembered names of its people go too, unless another circle has them
                friend.address?.username?.takeIf { it !in kept }?.let { core.config.cleanEntry(NAMES_SECTION, it) }
            }
            removeFriendList(core, list)
        }
        coreContext.contactsManager.onDirectoriesRemoved()
    }

    /** Downloads every server's directory with that account's own login and puts it into the account's contact list. */
    @WorkerThread
    fun refreshDirectories(core: Core, leaving: Account? = null) {
        removeOrphanDirectories(core, leaving)
        for (account in core.accountList.filter { it != leaving }) {
            val url = setting(account, "dir_url")
            val auth = ownAuthInfo(account)
            if (url.isEmpty() || auth == null) continue
            val user = auth.username.orEmpty()
            val ha1 = if (auth.algorithm.orEmpty().uppercase() == "SHA-256") auth.ha1.orEmpty() else ""
            val password = auth.password.orEmpty()
            val name = setting(account, "org_name").ifEmpty { account.params.identityAddress?.domain.orEmpty() }
            Thread {
                val body = try {
                    getWithDigest(url, user, ha1, password)
                } catch (e: Exception) {
                    Log.w("$TAG Directory of [$name] failed: $e")
                    null
                }
                if (body != null) coreContext.postOnCoreThread { c -> fillDirectory(c, url, name, body) }
            }.start()
        }
    }

    @WorkerThread
    private fun fillDirectory(core: Core, url: String, name: String, vcards: String) {
        // a new list each time: the list liblinphone made from the first profile does not let its friends go one by one
        core.friendsLists.filter { it.uri == url }.forEach { removeFriendList(core, it) }
        val list = core.createFriendList()
        list.displayName = name
        list.uri = url
        list.type = FriendList.Type.VCard4
        core.addFriendList(list)
        val count = if (vcards.isBlank()) 0 else list.importFriendsFromVcard4Buffer(vcards)
        // two employers: the company goes with the name, so a contact, a call, a message and a notification all say it
        if (isMultiServer(core)) {
            for (friend in list.friends) {
                friend.edit()
                friend.name = "${friend.name} · $name"
                friend.done()
            }
        }
        Log.i("$TAG Directory of [$name]: $count people")
        // SecureLink: woken by a call's push the app has no directory yet (it is downloaded, not stored) and showed the bare
        // account number (Petr 2. 11. 2026) – remember the names for that moment, as iOS (securelink_names). Display only.
        for (friend in list.friends) {
            val user = friend.address?.username
            val shown = friend.name
            if (!user.isNullOrEmpty() && !shown.isNullOrEmpty()) core.config.setString(NAMES_SECTION, user, shown)
        }
        core.friendsLists.forEach { Log.i("$TAG   list [${it.displayName}] ${it.type} [${it.uri}]: ${it.friends.size}") }
        coreContext.contactsManager.onDirectoryRefreshed(list)
    }

    private fun getWithDigest(link: String, user: String, storedHa1: String, password: String): String? {
        val url = URL(link)
        var answer = get(url, null)
        if (answer.first == 401 && answer.second != null) {
            val challenge = answer.second.orEmpty()
            val realm = Regex("realm=\"([^\"]*)\"").find(challenge)?.groupValues?.get(1).orEmpty()
            val ha1 = storedHa1.ifEmpty { if (password.isEmpty()) "" else SecureLinkAdmin.sha256("$user:$realm:$password") }
            val cnonce = UUID.randomUUID().toString().replace("-", "")
            val header = SecureLinkAdmin.digestAuthorization(challenge, user, ha1, url.path, cnonce, "GET")
            if (header != null) answer = get(url, header)
        }
        if (answer.first != 200) Log.w("$TAG [$link] answered ${answer.first}")
        return if (answer.first == 200) answer.third else null
    }

    /**
     * SecureLink: any request with the account's own login (HTTP digest SHA-256, as the directory) – pairing another
     * device (link.php, 1.3) also posts. (HTTP status, body of a 200 answer); never logs the body or the address.
     */
    fun requestWithDigest(
        method: String,
        link: String,
        user: String,
        storedHa1: String,
        password: String,
        body: String? = null
    ): Pair<Int, String> {
        val url = URL(link)
        var answer = request(url, method, null, body, "application/json")
        if (answer.first == 401 && answer.second != null) {
            val challenge = answer.second.orEmpty()
            val realm = Regex("realm=\"([^\"]*)\"").find(challenge)?.groupValues?.get(1).orEmpty()
            val ha1 = storedHa1.ifEmpty { if (password.isEmpty()) "" else SecureLinkAdmin.sha256("$user:$realm:$password") }
            val cnonce = UUID.randomUUID().toString().replace("-", "")
            val header = SecureLinkAdmin.digestAuthorization(challenge, user, ha1, url.path, cnonce, method)
            if (header != null) answer = request(url, method, header, body, "application/json")
        }
        return Pair(answer.first, answer.third)
    }

    /** (HTTP status, WWW-Authenticate challenge, body) */
    private fun get(url: URL, authorization: String?): Triple<Int, String?, String> {
        return request(url, "GET", authorization, null, "text/vcard")
    }

    /** (HTTP status, WWW-Authenticate challenge, body of a 200 answer) */
    private fun request(
        url: URL,
        method: String,
        authorization: String?,
        body: String?,
        accept: String
    ): Triple<Int, String?, String> {
        val connection = url.openConnection() as HttpURLConnection
        try {
            if (connection is HttpsURLConnection) connection.sslSocketFactory = tls.socketFactory
            connection.connectTimeout = 30_000
            connection.readTimeout = 30_000
            connection.requestMethod = method
            connection.setRequestProperty("Accept", accept)
            if (authorization != null) connection.setRequestProperty("Authorization", authorization)
            if (method == "POST") { // an empty POST still says Content-Length: 0
                val bytes = body.orEmpty().toByteArray()
                connection.doOutput = true
                if (body != null) connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val code = connection.responseCode
            val answer = if (code == 200) connection.inputStream.bufferedReader().use { it.readText() } else ""
            return Triple(code, connection.getHeaderField("WWW-Authenticate"), answer)
        } finally {
            connection.disconnect()
        }
    }

    @WorkerThread
    private fun copyServerValues(profile: Config, params: org.linphone.core.AccountParams, domain: String) {
        if (profile.hasSection(SECTION) != 0) {
            for (key in KEYS) {
                params.addCustomParam(PARAM_PREFIX + key, profile.getString(SECTION, key, "").orEmpty())
            }
            return
        }
        // a server from before securelink_account (31. 10. 2026): its values are in the profile's own [app] / [misc] –
        // never leave them empty, the first company's phone-wide values would stand in for them
        params.addCustomParam(PARAM_PREFIX + "domain", domain)
        params.addCustomParam(PARAM_PREFIX + "org_name", domain)
        params.addCustomParam(PARAM_PREFIX + "dir_url", profile.getString("misc", "contacts-vcard-list", "").orEmpty())
        params.addCustomParam(PARAM_PREFIX + "upload_url", profile.getString("misc", "file_transfer_server_url", "").orEmpty())
        for (key in PHONE_WIDE_KEYS) {
            params.addCustomParam(PARAM_PREFIX + key, profile.getString("app", key, "").orEmpty())
        }
    }

    // our CA (as liblinphone with sip/root_ca) and the system ones (install pages, Let's Encrypt)
    private val tls: SSLContext by lazy {
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        File(corePreferences.rootCaPath).inputStream().use { input ->
            CertificateFactory.getInstance("X.509").generateCertificates(input).forEachIndexed { i, cert ->
                trust.setCertificateEntry("securelink-$i", cert)
            }
        }
        KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }.let { system ->
            for (alias in system.aliases()) trust.setCertificateEntry(alias, system.getCertificate(alias))
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
    }

    private fun download(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            if (connection is HttpsURLConnection) connection.sslSocketFactory = tls.socketFactory // the lab VM: plain http
            connection.connectTimeout = 30_000
            connection.readTimeout = 30_000
            val code = connection.responseCode
            if (code != 200) {
                Log.e("$TAG The server answered $code for the profile")
                return null
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
