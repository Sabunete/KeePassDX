/*
 * This file is part of KeePassDX GitSync, a personal fork of KeePassDX.
 *
 *  KeePassDX is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.kunzisoft.keepass.gitsync

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Settings of the GitHub synchronisation.
 * Stored in their own private preferences file, excluded from Android backups.
 * The token is encrypted with a key that never leaves the Android Keystore (Android 6+).
 */
class GitSyncConfig(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var owner: String
        get() = prefs.getString(KEY_OWNER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_OWNER, value.trim()).apply()

    var repo: String
        get() = prefs.getString(KEY_REPO, "") ?: ""
        set(value) = prefs.edit().putString(KEY_REPO, value.trim()).apply()

    /** Empty means the repository's default branch */
    var branch: String
        get() = prefs.getString(KEY_BRANCH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BRANCH, value.trim()).apply()

    var path: String
        get() = prefs.getString(KEY_PATH, "cofre.kdbx")?.ifBlank { "cofre.kdbx" } ?: "cofre.kdbx"
        set(value) = prefs.edit().putString(KEY_PATH, value.trim().trim('/')).apply()

    var localUri: Uri?
        get() = prefs.getString(KEY_LOCAL_URI, null)?.let { Uri.parse(it) }
        set(value) = prefs.edit().putString(KEY_LOCAL_URI, value?.toString()).apply()

    var autoDownload: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DOWNLOAD, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DOWNLOAD, value).apply()

    var autoUpload: Boolean
        get() = prefs.getBoolean(KEY_AUTO_UPLOAD, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_UPLOAD, value).apply()

    /** Blob sha of the version both sides agreed on at the last sync */
    var lastSyncedSha: String?
        get() = prefs.getString(KEY_LAST_SHA, null)
        set(value) = prefs.edit().putString(KEY_LAST_SHA, value).apply()

    var lastStatus: String
        get() = prefs.getString(KEY_LAST_STATUS, "") ?: ""
        set(value) = prefs.edit()
            .putString(KEY_LAST_STATUS, value)
            .putLong(KEY_LAST_STATUS_TIME, System.currentTimeMillis())
            .apply()

    val lastStatusTime: Long
        get() = prefs.getLong(KEY_LAST_STATUS_TIME, 0L)

    var conflictPending: Boolean
        get() = prefs.getBoolean(KEY_CONFLICT, false)
        set(value) = prefs.edit().putBoolean(KEY_CONFLICT, value).apply()

    fun isConfigured(): Boolean {
        return owner.isNotBlank() && repo.isNotBlank() && localUri != null && hasToken()
    }

    /** Repository and token are filled in (the device file may still be missing) */
    fun hasRemote(): Boolean = owner.isNotBlank() && repo.isNotBlank() && hasToken()

    fun isLinkedTo(uri: Uri?): Boolean {
        val linked = localUri ?: return false
        if (uri == null) return false
        if (linked.toString() == uri.toString()) return true
        if (Uri.decode(linked.toString()) == Uri.decode(uri.toString())) return true
        // The same document can be reached through a tree URI or a document URI
        return try {
            linked.authority == uri.authority &&
                    DocumentsContract.isDocumentUri(appContext, linked) &&
                    DocumentsContract.isDocumentUri(appContext, uri) &&
                    DocumentsContract.getDocumentId(linked) == DocumentsContract.getDocumentId(uri)
        } catch (e: Exception) {
            false
        }
    }

    fun forgetSyncState() {
        prefs.edit().remove(KEY_LAST_SHA).remove(KEY_CONFLICT).apply()
    }

    // ---- Token ----

    fun hasToken(): Boolean = prefs.contains(KEY_TOKEN)

    fun saveToken(token: String) {
        val clean = token.trim()
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_TOKEN).remove(KEY_TOKEN_PLAIN).apply()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            val stored = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                    Base64.encodeToString(encrypted, Base64.NO_WRAP)
            prefs.edit().putString(KEY_TOKEN, stored).putBoolean(KEY_TOKEN_PLAIN, false).apply()
        } else {
            // Android 5 and older have no usable Keystore AES key: the token stays in app-private storage
            prefs.edit().putString(KEY_TOKEN, clean).putBoolean(KEY_TOKEN_PLAIN, true).apply()
        }
    }

    fun readToken(): String? {
        val stored = prefs.getString(KEY_TOKEN, null) ?: return null
        if (prefs.getBoolean(KEY_TOKEN_PLAIN, false)) return stored
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val parts = stored.split(":")
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to decrypt the GitHub token", e)
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private val TAG = GitSyncConfig::class.java.simpleName
        const val PREFS_NAME = "github_sync"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "keepassdx_github_sync_token"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        private const val KEY_OWNER = "owner"
        private const val KEY_REPO = "repo"
        private const val KEY_BRANCH = "branch"
        private const val KEY_PATH = "path"
        private const val KEY_LOCAL_URI = "local_uri"
        private const val KEY_AUTO_DOWNLOAD = "auto_download"
        private const val KEY_AUTO_UPLOAD = "auto_upload"
        private const val KEY_LAST_SHA = "last_synced_sha"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_STATUS_TIME = "last_status_time"
        private const val KEY_CONFLICT = "conflict_pending"
        private const val KEY_TOKEN = "token"
        private const val KEY_TOKEN_PLAIN = "token_plain"
    }
}
