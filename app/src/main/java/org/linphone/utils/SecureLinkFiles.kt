/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (c) 2026 Petr Wozniak <petr.wozniak@gmail.com>
 *
 * This file is part of SecureLink, a modified version of linphone-android.
 */
package org.linphone.utils

import androidx.annotation.WorkerThread
import java.io.File
import org.linphone.core.Core
import org.linphone.core.Factory
import org.linphone.core.tools.Log

/**
 * Files the app sends are kept like the files it receives: encrypted on disk when the VFS is on (as desktop
 * 74a5c5b8b). Until 1.5 the app's copy of a sent attachment or voice message stayed plain in its private storage,
 * while received ones were encrypted.
 */
object SecureLinkFiles {
    private const val TAG = "[SecureLink Files]"
    private const val HEADER = "bcEncryptedFs"

    /** Set once at start, from VFS.isEnabled (reading it needs the Keystore, too slow for every file). */
    @Volatile
    var vfsOn = false

    private fun isEncrypted(file: File): Boolean {
        return try {
            file.inputStream().use { input ->
                val head = ByteArray(HEADER.length)
                input.read(head) == head.size && String(head, Charsets.US_ASCII) == HEADER
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Replaces the plain file at [path] with an encrypted one under the same name. Returns false (and leaves the plain
     * file as it was) when it could not be done.
     */
    @WorkerThread
    fun encryptInPlace(path: String): Boolean {
        if (!vfsOn) return false
        val file = File(path)
        if (!file.isFile || file.length() == 0L || isEncrypted(file)) return false
        // encrypted copy next to it first; the plain file goes only once the copy is complete
        val tmp = File("$path.slenc")
        if (!Factory.instance().copyFileIntoVfs(path, tmp.absolutePath)) {
            Log.e("$TAG Couldn't encrypt [${file.name}], keeping it as it is")
            tmp.delete()
            return false
        }
        if (!file.delete() || !tmp.renameTo(file)) {
            Log.e("$TAG Couldn't replace [${file.name}] with its encrypted copy")
            tmp.delete()
            return false
        }
        return true
    }

    /**
     * Once per installation: the copies of attachments sent before 1.5 are encrypted in place. Only files the chat
     * database points to and that lie in the app's private storage are touched. The list is read on the core thread,
     * the files are encrypted on a thread of their own; [done] is called with true when nothing failed.
     */
    @WorkerThread
    fun encryptOldSentFiles(core: Core, filesDir: File, done: (Boolean) -> Unit) {
        if (!vfsOn) return
        val root = filesDir.absolutePath + "/"
        val paths = LinkedHashSet<String>()
        for (chatRoom in core.chatRooms) {
            for (content in chatRoom.mediaContents.toList() + chatRoom.documentContents.toList()) {
                val path = content.filePath ?: continue
                if (path.startsWith(root)) paths.add(path)
            }
        }
        Thread {
            var encrypted = 0
            var failed = 0
            for (path in paths) {
                val file = File(path)
                if (!file.isFile || file.length() == 0L || isEncrypted(file)) continue
                if (encryptInPlace(path)) encrypted++ else failed++
            }
            Log.i("$TAG Old plain attachments encrypted: $encrypted, failed: $failed")
            done(failed == 0)
        }.start()
    }
}
