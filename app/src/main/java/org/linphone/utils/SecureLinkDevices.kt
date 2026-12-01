/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (c) 2026 Petr Wozniak <petr.wozniak@gmail.com>
 *
 * This file is part of SecureLink, a modified version of linphone-android.
 */
package org.linphone.utils

import android.net.Uri
import androidx.annotation.AnyThread
import androidx.annotation.WorkerThread
import java.security.SecureRandom
import org.json.JSONObject
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Account
import org.linphone.core.Core
import org.linphone.core.Factory
import org.linphone.core.tools.Log

/**
 * Another device of the same account, approved by this phone (1.3, navrhy/PAROVANI-ZARIZENI.md). One person has one SIP
 * account on all their devices: a new computer shows a QR code securelink-link://<host>/l/<id>, the phone signed in to
 * that circle scans it, shows what asks to be added and – only after an explicit tap – approves it on the circle's server
 * (link.php, HTTP digest with the account's own login). The server then hands the computer a one-time sign-in.
 * "Sign out all other devices" gives the account a new password; this phone takes it at once and signs in again.
 *
 * Network on plain threads (as SecureLinkAccounts), accounts and credentials on the core thread, every [done] on the main
 * thread. Nothing here logs the pairing id, the password or ha1.
 */
object SecureLinkDevices {
    private const val TAG = "[SecureLink Devices]"
    const val SCHEME = "securelink-link"
    private const val LOGOUT_RETRIES = 3
    private const val LOGOUT_RETRY_PAUSE_MS = 5_000L

    /** A computer's pairing QR code: the circle's server and the pairing id (a secret for 10 minutes – never logged). */
    class Link(val host: String, val id: String)

    /** What asks to be added, from /link/<id>/info, with the circle (account) it would join. */
    class Request(val name: String, val platform: String, val circle: String)

    enum class Problem { NoAccount, Expired, Failed }

    class Device(val platform: String, val device: String, val app: String, val seen: Long)

    /** One circle's devices; [devices] null = the server did not answer. */
    class CircleDevices(val identity: String, val circle: String, val devices: List<Device>?)

    private class Login(val identity: String, val circle: String, val user: String, val ha1: String, val password: String)

    /** Whether [text] is meant as a pairing link at all (to keep it out of logs and route it), valid or not. */
    @AnyThread
    fun isLink(text: String?): Boolean {
        return text?.trim()?.lowercase()?.startsWith("$SCHEME:") == true
    }

    /**
     * The pairing link in [text], null unless it is exactly securelink-link://<host>/l/<32 hex> and the host is ours
     * (securelink.cc or a name under it): a planted QR code must not send this phone's login anywhere else.
     */
    @AnyThread
    fun parse(text: String?): Link? {
        if (!isLink(text)) return null
        val uri = try {
            Uri.parse(text!!.trim())
        } catch (e: Exception) {
            return null
        }
        val host = uri.host?.lowercase() ?: return null
        if (!Regex("^[a-z0-9.-]+$").matches(host)) return null
        if (host != "securelink.cc" && !host.endsWith(".securelink.cc")) return null
        if (uri.port != -1 || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        val id = Regex("^/l/([0-9a-f]{32})$").find(uri.path.orEmpty())?.groupValues?.get(1) ?: return null
        return Link(host, id)
    }

    /** The circle's name as the app shows it elsewhere (org_name from the server, else the SIP domain). */
    @WorkerThread
    fun circleName(account: Account): String {
        return SecureLinkAccounts.setting(account, "org_name").ifEmpty { account.params.identityAddress?.domain.orEmpty() }
    }

    /**
     * The hosts of [account]'s server: its directory, uploads, SIP proxy, LIME server and SIP domain. On n1 the computer
     * may name the server phones connect to (n1.securelink.cc) while the directory lives on securelink.cc – all of them
     * belong to that circle's server, so any of them may receive this account's login.
     */
    @WorkerThread
    private fun hostsOf(core: Core, account: Account): Set<String> {
        val urls = mutableListOf(
            SecureLinkAccounts.setting(account, "dir_url"),
            SecureLinkAccounts.setting(account, "upload_url"),
            account.params.limeServerUrl.orEmpty()
        )
        if (!SecureLinkAccounts.hasOwnValues(account)) { // the first account from remote provisioning: phone-wide values
            urls.add(core.config.getString("misc", "contacts-vcard-list", "").orEmpty())
            urls.add(core.fileTransferServer.orEmpty())
        }
        val hosts = urls.mapNotNull { if (it.isEmpty()) null else Uri.parse(it).host }.toMutableSet()
        account.params.serverAddress?.domain?.let { hosts.add(it) }
        account.params.identityAddress?.domain?.let { hosts.add(it) }
        return hosts.map { it.lowercase() }.filter { it.isNotEmpty() }.toSet()
    }

    /** The account of the circle whose server [host] is, null when this phone has none there (multi-circle: pick by host). */
    @WorkerThread
    fun accountForHost(core: Core, host: String): Account? {
        return core.accountList.firstOrNull { host.lowercase() in hostsOf(core, it) }
    }

    @WorkerThread
    private fun loginOf(account: Account): Login? {
        val auth = SecureLinkAccounts.ownAuthInfo(account) ?: return null
        val user = auth.username.orEmpty()
        if (user.isEmpty()) return null
        val ha1 = if (auth.algorithm.orEmpty().uppercase() == "SHA-256") auth.ha1.orEmpty() else ""
        val password = auth.password.orEmpty()
        if (ha1.isEmpty() && password.isEmpty()) return null
        val identity = account.params.identityAddress?.asStringUriOnly().orEmpty()
        return Login(identity, circleName(account), user, ha1, password)
    }

    private fun base(host: String) = "https://$host/link"

    /** Reads what asks to be added (/link/<id>/info); [done] on the main thread with the request or the problem. */
    @AnyThread
    fun fetchInfo(link: Link, done: (Request?, Problem?) -> Unit) {
        coreContext.postOnCoreThread { core ->
            val login = accountForHost(core, link.host)?.let { loginOf(it) }
            if (login == null) {
                Log.w("$TAG No account of this phone on [${link.host}] – pairing refused")
                coreContext.postOnMainThread { done(null, Problem.NoAccount) }
                return@postOnCoreThread
            }
            Thread {
                var request: Request? = null
                var problem: Problem? = null
                try {
                    val answer = SecureLinkAccounts.requestWithDigest(
                        "GET", "${base(link.host)}/${link.id}/info", login.user, login.ha1, login.password
                    )
                    when (answer.first) {
                        200 -> {
                            val json = JSONObject(answer.second)
                            request = Request(text(json, "name"), text(json, "platform"), login.circle)
                        }
                        404 -> problem = Problem.Expired
                        else -> {
                            Log.w("$TAG Pairing info on [${link.host}] answered ${answer.first}")
                            problem = Problem.Failed
                        }
                    }
                } catch (e: Exception) {
                    Log.w("$TAG Pairing info on [${link.host}] failed: ${e.javaClass.simpleName}")
                    problem = Problem.Failed
                }
                coreContext.postOnMainThread { done(request, problem) }
            }.start()
        }
    }

    /**
     * Approves or declines the pairing – called only from the user's tap on "Add" / "Decline". [done] on the main thread:
     * true when the server took the decision.
     */
    @AnyThread
    fun decide(link: Link, approve: Boolean, done: (Boolean) -> Unit) {
        coreContext.postOnCoreThread { core ->
            val login = accountForHost(core, link.host)?.let { loginOf(it) }
            if (login == null) {
                coreContext.postOnMainThread { done(false) }
                return@postOnCoreThread
            }
            Thread {
                val ok = try {
                    val what = if (approve) "approve" else "decline"
                    val answer = SecureLinkAccounts.requestWithDigest(
                        "POST", "${base(link.host)}/${link.id}/$what", login.user, login.ha1, login.password
                    )
                    Log.i("$TAG Pairing $what on [${link.host}] answered ${answer.first}")
                    answer.first == 200
                } catch (e: Exception) {
                    Log.w("$TAG Pairing decision on [${link.host}] failed: ${e.javaClass.simpleName}")
                    false
                }
                coreContext.postOnMainThread { done(ok) }
            }.start()
        }
    }

    /** The signed-in devices of every circle on this phone (/link/devices), in account order; [done] on the main thread. */
    @AnyThread
    fun listDevices(done: (List<CircleDevices>) -> Unit) {
        coreContext.postOnCoreThread { core ->
            val circles = core.accountList.mapNotNull { account ->
                val login = loginOf(account) ?: return@mapNotNull null
                val host = serverHost(core, account) ?: return@mapNotNull null
                Pair(login, host)
            }
            Thread {
                val result = circles.map { (login, host) ->
                    val devices = try {
                        val answer = SecureLinkAccounts.requestWithDigest(
                            "GET", "${base(host)}/devices", login.user, login.ha1, login.password
                        )
                        if (answer.first == 200) {
                            parseDevices(answer.second)
                        } else {
                            Log.w("$TAG Devices of [${login.circle}] answered ${answer.first}")
                            null
                        }
                    } catch (e: Exception) {
                        Log.w("$TAG Devices of [${login.circle}] failed: ${e.javaClass.simpleName}")
                        null
                    }
                    CircleDevices(login.identity, login.circle, devices)
                }
                coreContext.postOnMainThread { done(result) }
            }.start()
        }
    }

    /** The circles this phone could sign out other devices of: (identity, circle name). [done] on the main thread. */
    @AnyThread
    fun circles(done: (List<Pair<String, String>>) -> Unit) {
        coreContext.postOnCoreThread { core ->
            val list = core.accountList.mapNotNull { account ->
                val login = loginOf(account) ?: return@mapNotNull null
                if (serverHost(core, account) == null) return@mapNotNull null
                Pair(login.identity, login.circle)
            }
            coreContext.postOnMainThread { done(list) }
        }
    }

    /**
     * "Sign out all other devices" of the account [identity]: the server gives the account a new password, drops every
     * sign-in and keeps only this phone's message keys (keep = its own +sip.instance). This phone stores the new password
     * at once and registers again – otherwise it would be signed out too. [done] on the main thread.
     */
    @AnyThread
    fun logoutOthers(identity: String, done: (Boolean) -> Unit) {
        coreContext.postOnCoreThread { core ->
            val account = core.accountList.find { it.params.identityAddress?.asStringUriOnly() == identity }
            val login = account?.let { loginOf(it) }
            val host = account?.let { serverHost(core, it) }
            if (login == null || host == null) {
                coreContext.postOnMainThread { done(false) }
                return@postOnCoreThread
            }
            val keep = ownInstance(core)
            // one request id per tap: a repeat with the same rid gets the server's stored answer (kept 5 min), so a late
            // answer of the worker never loses the new password. Never logged.
            val rid = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val body = JSONObject().apply {
                put("rid", rid)
                if (keep != null) put("keep", keep)
            }.toString()
            Thread {
                var password = ""
                for (attempt in 1..1 + LOGOUT_RETRIES) {
                    val code = try {
                        val answer = SecureLinkAccounts.requestWithDigest(
                            "POST", "${base(host)}/logout-others", login.user, login.ha1, login.password, body
                        )
                        Log.i("$TAG Sign out other devices of [${login.circle}] answered ${answer.first} (attempt $attempt)")
                        if (answer.first == 200) password = text(JSONObject(answer.second), "password")
                        answer.first
                    } catch (e: Exception) {
                        Log.w("$TAG Sign out other devices of [${login.circle}] failed (attempt $attempt): ${e.javaClass.simpleName}")
                        -1
                    }
                    // only "busy" (503) or no answer at all is repeated – the same request, the same rid
                    if (code != 503 && code != -1) break
                    if (attempt <= LOGOUT_RETRIES) Thread.sleep(LOGOUT_RETRY_PAUSE_MS)
                }
                coreContext.postOnCoreThread { c ->
                    val ok = password.isNotEmpty() && usePassword(c, identity, password)
                    coreContext.postOnMainThread { done(ok) }
                }
            }.start()
        }
    }

    /**
     * The new password replaces the account's credentials (same user, realm and domain, SHA-256 as every SecureLink
     * account) and the account registers again: the server dropped every registration, this phone's too.
     */
    @WorkerThread
    private fun usePassword(core: Core, identity: String, password: String): Boolean {
        val account = core.accountList.find { it.params.identityAddress?.asStringUriOnly() == identity }
        val old = account?.let { SecureLinkAccounts.ownAuthInfo(it) }
        if (account == null || old == null) {
            Log.e("$TAG The account is gone – the new password has nowhere to go")
            return false
        }
        val fresh = Factory.instance().createAuthInfo(
            old.username.orEmpty(),
            old.userid,
            password,
            null,
            old.realm,
            old.domain,
            "SHA-256"
        )
        core.removeAuthInfo(old)
        core.addAuthInfo(fresh)
        account.refreshRegister()
        Log.i("$TAG New password stored for [${circleName(account)}], registering again")
        return true
    }

    /** This phone's +sip.instance (urn:uuid:…), the GRUU its message keys are stored under on the server; null if unknown. */
    @WorkerThread
    private fun ownInstance(core: Core): String? {
        val uuid = core.config.getString("misc", "uuid", "").orEmpty().lowercase().removePrefix("urn:uuid:")
        return if (Regex("^[0-9a-f-]{36}$").matches(uuid)) "urn:uuid:$uuid" else null
    }

    /** The host link.php answers on for [account]: its directory's server (the same host the app already trusts). */
    @WorkerThread
    private fun serverHost(core: Core, account: Account): String? {
        val dir = SecureLinkAccounts.setting(account, "dir_url").ifEmpty {
            if (SecureLinkAccounts.hasOwnValues(account)) "" else core.config.getString("misc", "contacts-vcard-list", "").orEmpty()
        }
        if (!dir.startsWith("https://")) return null // the lab VM (plain http on :8080) has no /link
        val host = Uri.parse(dir).host?.lowercase() ?: return null
        return if (host == "securelink.cc" || host.endsWith(".securelink.cc")) host else null
    }

    /** A JSON string value, "" for a missing or null one (optString would give "null"). */
    private fun text(json: JSONObject, key: String): String = if (json.isNull(key)) "" else json.optString(key)

    private fun parseDevices(json: String): List<Device> {
        val array = JSONObject(json).optJSONArray("devices") ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let {
                Device(text(it, "platform"), text(it, "device"), text(it, "app"), it.optLong("seen"))
            }
        }
    }
}
