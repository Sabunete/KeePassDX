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
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.utils.getUriInputStream
import com.kunzisoft.keepass.utils.getUriOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Keeps one local .kdbx file in step with one file in a private GitHub repository.
 *
 * The rule that protects data: the vault is only overwritten on one side when the other
 * side has not changed since the last sync. If both changed, nothing is overwritten and
 * the user chooses what to do (see [resolveUseRemote], [resolveKeepLocal], [resolveSaveRemoteCopy]).
 * Versions are compared with the Git blob hash, the same "sha" GitHub reports.
 */
object GitSync {

    private val TAG = GitSync::class.java.simpleName
    private val LOCK = Any()
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    enum class Status {
        NOT_CONFIGURED,
        UP_TO_DATE,
        DOWNLOADED,
        UPLOADED,
        LOCAL_AHEAD,
        REMOTE_MISSING,
        CONFLICT,
        ERROR
    }

    class Result(val status: Status, val detail: String = "")

    // ---------------------------------------------------------------------------------------
    // Hooks called by KeePassDX
    // ---------------------------------------------------------------------------------------

    /**
     * Called on a background thread just before KeePassDX reads the database file to open it.
     */
    @JvmStatic
    fun beforeOpen(context: Context, databaseUri: Uri?) {
        try {
            val config = GitSyncConfig(context)
            if (!config.autoDownload || !checkLink(context, config, databaseUri)) {
                return
            }
            val result = pull(context)
            when (result.status) {
                Status.DOWNLOADED -> toast(context, R.string.gitsync_toast_downloaded)
                Status.CONFLICT -> toast(context, R.string.gitsync_toast_conflict, long = true)
                Status.ERROR -> toast(
                    context,
                    context.getString(R.string.gitsync_toast_download_failed, result.detail),
                    long = true
                )
                Status.NOT_CONFIGURED -> toast(context, result.detail, long = true)
                Status.LOCAL_AHEAD, Status.REMOTE_MISSING -> {
                    // An earlier upload did not go through (offline, for example): try again
                    if (config.autoUpload) {
                        pushInBackground(context)
                    }
                }
                else -> {}
            }
        } catch (e: Exception) {
            Log.e(TAG, "Sync before open failed", e)
        }
    }

    /**
     * Called after KeePassDX has written the database file successfully.
     */
    @JvmStatic
    fun afterSave(context: Context, databaseUri: Uri?) {
        try {
            val config = GitSyncConfig(context)
            if (!config.autoUpload || !checkLink(context, config, databaseUri)) {
                return
            }
            pushInBackground(context)
        } catch (e: Exception) {
            Log.e(TAG, "Sync after save failed", e)
        }
    }

    /**
     * Decides whether this vault is the one to sync, and says why not when it isn't,
     * instead of skipping in silence.
     */
    private fun checkLink(context: Context, config: GitSyncConfig, databaseUri: Uri?): Boolean {
        if (databaseUri == null || !config.hasRemote()) return false
        if (config.localUri == null) {
            // Repository and token are set but no device file was chosen: use this vault
            config.localUri = databaseUri
            config.forgetSyncState()
            Log.i(TAG, "Vault linked automatically to $databaseUri")
            return true
        }
        if (!config.isLinkedTo(databaseUri)) {
            config.lastStatus = context.getString(R.string.gitsync_status_other_file)
            toast(context, R.string.gitsync_status_other_file, long = true)
            return false
        }
        return true
    }

    private fun pushInBackground(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
            val result = push(appContext)
            when (result.status) {
                Status.UPLOADED -> toast(appContext, R.string.gitsync_toast_uploaded)
                Status.CONFLICT -> toast(appContext, R.string.gitsync_toast_conflict, long = true)
                Status.ERROR -> toast(
                    appContext,
                    appContext.getString(R.string.gitsync_toast_upload_failed, result.detail),
                    long = true
                )
                Status.NOT_CONFIGURED -> toast(appContext, result.detail, long = true)
                else -> {}
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Sync operations (blocking: call them off the main thread)
    // ---------------------------------------------------------------------------------------

    fun testConnection(context: Context): Result {
        val config = GitSyncConfig(context)
        val api = api(config) ?: return notConfigured(context, config)
        return try {
            val isPrivate = api.checkRepository()
            if (!isPrivate) {
                Result(Status.ERROR, context.getString(R.string.gitsync_error_public_repo))
            } else {
                Result(Status.UP_TO_DATE)
            }
        } catch (e: Exception) {
            Result(Status.ERROR, describe(context, e))
        }
    }

    /**
     * Brings the GitHub version to the device.
     * @param force overwrite the device file even if it changed (only after the user chose so)
     */
    fun pull(context: Context, force: Boolean = false): Result {
        synchronized(LOCK) {
            val config = GitSyncConfig(context)
            val api = api(config) ?: return notConfigured(context, config)
            val localUri = config.localUri ?: return notConfigured(context, config)
            val result = try {
                val remote = api.download()
                if (remote == null) {
                    Result(Status.REMOTE_MISSING)
                } else {
                    val local = readLocal(context, localUri)
                    val localSha = GitHubApi.gitBlobSha(local)
                    val base = config.lastSyncedSha
                    if (localSha == remote.sha) {
                        config.lastSyncedSha = remote.sha
                        config.conflictPending = false
                        Result(Status.UP_TO_DATE)
                    } else {
                        // An empty file was just created to receive the vault: safe to fill
                        val localChanged = if (base == null) local.isNotEmpty() else localSha != base
                        val remoteChanged = base == null || remote.sha != base
                        when {
                            force || !localChanged -> {
                                writeLocal(context, localUri, remote.bytes)
                                config.lastSyncedSha = remote.sha
                                config.conflictPending = false
                                Result(Status.DOWNLOADED)
                            }
                            !remoteChanged -> Result(Status.LOCAL_AHEAD)
                            else -> {
                                config.conflictPending = true
                                Result(Status.CONFLICT)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Download failed", e)
                Result(Status.ERROR, describe(context, e))
            }
            config.lastStatus = statusText(context, result, upload = false)
            return result
        }
    }

    /**
     * Sends the device version to GitHub.
     * @param force replace the GitHub version even if it changed (it stays in the repository history)
     */
    fun push(context: Context, force: Boolean = false): Result {
        synchronized(LOCK) {
            val config = GitSyncConfig(context)
            val api = api(config) ?: return notConfigured(context, config)
            val localUri = config.localUri ?: return notConfigured(context, config)
            val result = try {
                val local = readLocal(context, localUri)
                if (local.isEmpty()) {
                    Result(Status.ERROR, context.getString(R.string.gitsync_error_empty_local))
                } else {
                    val localSha = GitHubApi.gitBlobSha(local)
                    val base = config.lastSyncedSha
                    if (!force && base != null && localSha == base) {
                        Result(Status.UP_TO_DATE)
                    } else {
                        // Which version GitHub must still have for the upload to be accepted
                        val expected: String? = if (force || base == null) {
                            val remote = api.download()
                            when {
                                remote == null -> null
                                remote.sha == localSha -> {
                                    config.lastSyncedSha = localSha
                                    config.conflictPending = false
                                    config.lastStatus = statusText(context, Result(Status.UP_TO_DATE), true)
                                    return Result(Status.UP_TO_DATE)
                                }
                                force -> remote.sha
                                else -> {
                                    // First sync and both sides already hold different vaults
                                    config.conflictPending = true
                                    config.lastStatus = statusText(context, Result(Status.CONFLICT), true)
                                    return Result(Status.CONFLICT)
                                }
                            }
                        } else {
                            base
                        }
                        try {
                            val newSha = api.upload(local, expected, commitMessage(context))
                            config.lastSyncedSha = newSha
                            config.conflictPending = false
                            Result(Status.UPLOADED)
                        } catch (e: GitHubApi.ConflictException) {
                            // GitHub has a version this device has not seen yet
                            config.conflictPending = true
                            Result(Status.CONFLICT)
                        } catch (e: GitHubApi.NotFoundException) {
                            if (expected != null && !force) {
                                // The file was removed from GitHub: treat it as a conflict, never guess
                                config.conflictPending = true
                                Result(Status.CONFLICT)
                            } else {
                                throw e
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Upload failed", e)
                Result(Status.ERROR, describe(context, e))
            }
            config.lastStatus = statusText(context, result, upload = true)
            return result
        }
    }

    /**
     * Conflict choice: keep the GitHub version on the device.
     * The device version is first uploaded next to it as a separate file, so nothing is lost.
     * @return the name of the copy in the repository
     */
    fun resolveUseRemote(context: Context): Result {
        synchronized(LOCK) {
            val config = GitSyncConfig(context)
            val api = api(config) ?: return notConfigured(context, config)
            val localUri = config.localUri ?: return notConfigured(context, config)
            try {
                val local = readLocal(context, localUri)
                var copyName = ""
                if (local.isNotEmpty()) {
                    copyName = conflictCopyPath(config.path)
                    api.upload(copyName, local, null, context.getString(R.string.gitsync_commit_conflict_copy))
                }
                val result = pull(context, force = true)
                return if (result.status == Status.DOWNLOADED || result.status == Status.UP_TO_DATE)
                    Result(Status.DOWNLOADED, copyName)
                else
                    result
            } catch (e: Exception) {
                Log.e(TAG, "Resolve with remote failed", e)
                return Result(Status.ERROR, describe(context, e))
            }
        }
    }

    /**
     * Conflict choice: keep the device version and replace the one on GitHub.
     */
    fun resolveKeepLocal(context: Context): Result = push(context, force = true)

    /**
     * Conflict choice: save the GitHub version in another file, to merge it in KeePassDX
     * (menu "Merge from"). The GitHub version becomes the base, so the merged vault
     * can then be uploaded normally.
     */
    fun resolveSaveRemoteCopy(context: Context, targetUri: Uri): Result {
        synchronized(LOCK) {
            val config = GitSyncConfig(context)
            val api = api(config) ?: return notConfigured(context, config)
            return try {
                val remote = api.download() ?: return Result(Status.REMOTE_MISSING)
                writeLocal(context, targetUri, remote.bytes)
                config.lastSyncedSha = remote.sha
                config.conflictPending = false
                config.lastStatus = context.getString(R.string.gitsync_status_copy_saved)
                Result(Status.DOWNLOADED)
            } catch (e: Exception) {
                Log.e(TAG, "Saving the GitHub copy failed", e)
                Result(Status.ERROR, describe(context, e))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun api(config: GitSyncConfig): GitHubApi? {
        if (config.owner.isBlank() || config.repo.isBlank()) return null
        val token = config.readToken() ?: return null
        return GitHubApi(config.owner, config.repo, config.branch, config.path, token)
    }

    /**
     * Says exactly what is missing, so the screen never fails in silence.
     */
    fun missingSetup(context: Context, config: GitSyncConfig): String? {
        return when {
            config.owner.isBlank() || config.repo.isBlank() -> context.getString(R.string.gitsync_missing_repo)
            !config.hasToken() -> context.getString(R.string.gitsync_missing_token)
            config.readToken() == null -> context.getString(R.string.gitsync_missing_token_unreadable)
            config.localUri == null -> context.getString(R.string.gitsync_missing_file)
            else -> null
        }
    }

    private fun notConfigured(context: Context, config: GitSyncConfig): Result {
        val detail = missingSetup(context, config) ?: context.getString(R.string.gitsync_status_not_configured)
        config.lastStatus = detail
        return Result(Status.NOT_CONFIGURED, detail)
    }

    private fun readLocal(context: Context, uri: Uri): ByteArray {
        val input = context.contentResolver.getUriInputStream(uri)
            ?: throw IOException("Unable to read the vault on this device")
        input.use { stream ->
            val output = ByteArrayOutputStream()
            stream.copyTo(output)
            return output.toByteArray()
        }
    }

    private fun writeLocal(context: Context, uri: Uri, bytes: ByteArray) {
        val output = context.contentResolver.getUriOutputStream(uri)
            ?: throw IOException("Unable to write the vault on this device")
        output.use { it.write(bytes) }
    }

    private fun conflictCopyPath(path: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val device = Build.MODEL?.replace(Regex("[^A-Za-z0-9]+"), "-")?.trim('-') ?: "android"
        val dot = path.lastIndexOf('.')
        return if (dot > path.lastIndexOf('/') && dot > 0)
            "${path.substring(0, dot)}-conflito-$device-$stamp${path.substring(dot)}"
        else
            "$path-conflito-$device-$stamp"
    }

    private fun commitMessage(context: Context): String {
        val model = Build.MODEL ?: "Android"
        return context.getString(R.string.gitsync_commit_message, model)
    }

    fun describe(context: Context, e: Exception): String {
        return when (e) {
            is GitHubApi.AuthException -> context.getString(R.string.gitsync_error_auth)
            is GitHubApi.NotFoundException -> context.getString(R.string.gitsync_error_not_found)
            is GitHubApi.GitHubException -> e.message ?: e.toString()
            is java.net.UnknownHostException -> context.getString(R.string.gitsync_error_offline)
            is java.net.SocketTimeoutException -> context.getString(R.string.gitsync_error_offline)
            else -> e.message ?: e.toString()
        }
    }

    fun statusText(context: Context, result: Result, upload: Boolean): String {
        return when (result.status) {
            Status.NOT_CONFIGURED -> result.detail.ifBlank {
                context.getString(R.string.gitsync_status_not_configured)
            }
            Status.UP_TO_DATE -> context.getString(R.string.gitsync_status_up_to_date)
            Status.DOWNLOADED -> context.getString(R.string.gitsync_status_downloaded)
            Status.UPLOADED -> context.getString(R.string.gitsync_status_uploaded)
            Status.LOCAL_AHEAD -> context.getString(R.string.gitsync_status_local_ahead)
            Status.REMOTE_MISSING -> context.getString(R.string.gitsync_status_remote_missing)
            Status.CONFLICT -> context.getString(R.string.gitsync_status_conflict)
            Status.ERROR -> context.getString(
                if (upload) R.string.gitsync_status_upload_error else R.string.gitsync_status_download_error,
                result.detail
            )
        }
    }

    private fun toast(context: Context, resId: Int, long: Boolean = false) {
        toast(context, context.getString(resId), long)
    }

    private fun toast(context: Context, text: String, long: Boolean = false) {
        val appContext = context.applicationContext
        mainHandler.post {
            Toast.makeText(
                appContext,
                text,
                if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
    }
}
