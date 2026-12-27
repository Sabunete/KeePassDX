/*
 * This file is part of KeePassDX GitSync, a personal fork of KeePassDX.
 *
 *  KeePassDX is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.kunzisoft.keepass.gitsync

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.util.Log
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.appcompat.widget.Toolbar
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.activities.MainCredentialActivity
import com.kunzisoft.keepass.activities.stylish.StylishActivity
import com.kunzisoft.keepass.database.ContextualDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GitSyncActivity : StylishActivity() {

    private lateinit var config: GitSyncConfig

    private lateinit var progress: ProgressBar
    private lateinit var statusView: TextView
    private lateinit var conflictContainer: View
    private lateinit var repoInput: TextInputEditText
    private lateinit var branchInput: TextInputEditText
    private lateinit var pathInput: TextInputEditText
    private lateinit var tokenLayout: TextInputLayout
    private lateinit var tokenInput: TextInputEditText
    private lateinit var localNameView: TextView
    private lateinit var useOpenButton: Button
    private lateinit var autoDownloadSwitch: SwitchCompat
    private lateinit var autoUploadSwitch: SwitchCompat
    private val actionButtons = mutableListOf<View>()

    private val pickExistingLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { linkLocalFile(it) }
        }

    private val createNewLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            uri?.let { linkLocalFile(it) }
        }

    private val saveRemoteCopyLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            uri?.let { saveRemoteCopy(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_github_sync)
        config = GitSyncConfig(this)

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        toolbar.title = getString(R.string.gitsync_title)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)

        progress = findViewById(R.id.gitsync_progress)
        statusView = findViewById(R.id.gitsync_status)
        conflictContainer = findViewById(R.id.gitsync_conflict_container)
        repoInput = findViewById(R.id.gitsync_repo)
        branchInput = findViewById(R.id.gitsync_branch)
        pathInput = findViewById(R.id.gitsync_path)
        tokenLayout = findViewById(R.id.gitsync_token_layout)
        tokenInput = findViewById(R.id.gitsync_token)
        localNameView = findViewById(R.id.gitsync_local_name)
        useOpenButton = findViewById(R.id.gitsync_use_open)
        autoDownloadSwitch = findViewById(R.id.gitsync_auto_download)
        autoUploadSwitch = findViewById(R.id.gitsync_auto_upload)

        if (config.owner.isNotBlank()) {
            repoInput.setText("${config.owner}/${config.repo}")
        }
        branchInput.setText(config.branch)
        pathInput.setText(config.path)
        autoDownloadSwitch.isChecked = config.autoDownload
        autoUploadSwitch.isChecked = config.autoUpload
        autoDownloadSwitch.setOnCheckedChangeListener { _, checked -> config.autoDownload = checked }
        autoUploadSwitch.setOnCheckedChangeListener { _, checked -> config.autoUpload = checked }

        bindAction(R.id.gitsync_save) {
            if (saveForm()) Toast.makeText(this, R.string.gitsync_saved, Toast.LENGTH_SHORT).show()
        }
        bindAction(R.id.gitsync_test) { if (saveForm()) runTest() }
        bindAction(R.id.gitsync_pick_existing) {
            pickExistingLauncher.launch(arrayOf("*/*"))
        }
        bindAction(R.id.gitsync_create_new) {
            createNewLauncher.launch(config.path.substringAfterLast('/'))
        }
        bindAction(R.id.gitsync_use_open) {
            ContextualDatabase.getInstance().fileUri?.let { linkLocalFile(it, takePermission = false) }
        }
        bindAction(R.id.gitsync_open_vault) {
            val uri = config.localUri
            if (uri != null) {
                MainCredentialActivity.launch(this, uri, null, null)
            }
        }
        bindAction(R.id.gitsync_download) { if (saveForm() && canWriteLocal()) runPull() }
        bindAction(R.id.gitsync_upload) { if (saveForm()) runPush() }
        bindAction(R.id.gitsync_resolve) { if (saveForm()) showConflictDialog() }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (::config.isInitialized) refresh()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun bindAction(id: Int, action: () -> Unit) {
        val view = findViewById<View>(id)
        actionButtons.add(view)
        view.setOnClickListener { action() }
    }

    private fun refresh() {
        tokenLayout.hint = getString(
            if (config.hasToken()) R.string.gitsync_token_saved_hint else R.string.gitsync_token_hint
        )
        val uri = config.localUri
        localNameView.text = uri?.let { displayName(it) } ?: getString(R.string.gitsync_local_none)
        findViewById<View>(R.id.gitsync_open_vault).visibility =
            if (uri != null) View.VISIBLE else View.GONE

        val database = ContextualDatabase.getInstance()
        val openUri = database.fileUri
        useOpenButton.visibility =
            if (database.loaded && openUri != null && !config.isLinkedTo(openUri)) View.VISIBLE else View.GONE

        conflictContainer.visibility = if (config.conflictPending) View.VISIBLE else View.GONE

        val missing = GitSync.missingSetup(this, config)
        findViewById<TextView>(R.id.gitsync_missing).apply {
            text = missing ?: ""
            visibility = if (missing != null) View.VISIBLE else View.GONE
        }
        findViewById<TextView>(R.id.gitsync_open_now).apply {
            if (database.loaded && openUri != null) {
                text = getString(
                    if (config.isLinkedTo(openUri)) R.string.gitsync_open_now_linked else R.string.gitsync_open_now,
                    displayName(openUri)
                )
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }

        val status = config.lastStatus
        statusView.text = if (status.isBlank()) {
            ""
        } else {
            getString(
                R.string.gitsync_last_status,
                status,
                DateUtils.getRelativeTimeSpanString(config.lastStatusTime)
            )
        }
    }

    private fun displayName(uri: Uri): String {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: uri.lastPathSegment ?: uri.toString()
        } catch (e: Exception) {
            uri.lastPathSegment ?: uri.toString()
        }
    }

    /**
     * Saves the form fields. Returns false if something is wrong.
     */
    private fun saveForm(): Boolean {
        val repoText = repoInput.text?.toString()?.trim()?.trim('/') ?: ""
        val parts = repoText.removePrefix("https://github.com/").split('/')
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            repoInput.error = getString(R.string.gitsync_error_bad_repo)
            return false
        }
        val newOwner = parts[0].trim()
        val newRepo = parts[1].trim().removeSuffix(".git")
        val newBranch = branchInput.text?.toString()?.trim().orEmpty()
        val newPath = pathInput.text?.toString()?.trim()?.trim('/').orEmpty().ifBlank { "cofre.kdbx" }

        val targetChanged = newOwner != config.owner || newRepo != config.repo ||
                newBranch != config.branch || newPath != config.path
        config.owner = newOwner
        config.repo = newRepo
        config.branch = newBranch
        config.path = newPath
        if (targetChanged) config.forgetSyncState()

        val token = tokenInput.text?.toString()?.trim().orEmpty()
        if (token.isNotEmpty()) {
            config.saveToken(token)
            tokenInput.setText("")
        }
        refresh()
        return true
    }

    private fun linkLocalFile(uri: Uri, takePermission: Boolean = true) {
        if (takePermission) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: Exception) {
                Log.w(TAG, "Unable to keep the permission on the vault file", e)
            }
        }
        if (!config.isLinkedTo(uri)) {
            config.localUri = uri
            config.forgetSyncState()
        }
        refresh()
    }

    /**
     * Writing the device file while the same vault is open would let the open copy
     * overwrite what came from GitHub at the next save.
     */
    private fun canWriteLocal(): Boolean {
        val database = ContextualDatabase.getInstance()
        if (database.loaded && config.isLinkedTo(database.fileUri)) {
            AlertDialog.Builder(this)
                .setMessage(R.string.gitsync_error_close_first)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return false
        }
        return true
    }

    private fun runInBackground(work: () -> GitSync.Result, onDone: (GitSync.Result) -> Unit) {
        setBusy(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    work()
                } catch (e: Exception) {
                    GitSync.Result(GitSync.Status.ERROR, GitSync.describe(this@GitSyncActivity, e))
                }
            }
            setBusy(false)
            refresh()
            onDone(result)
        }
    }

    private fun setBusy(busy: Boolean) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        actionButtons.forEach { it.isEnabled = !busy }
    }

    private fun showMessage(text: String) {
        AlertDialog.Builder(this)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun runTest() {
        runInBackground({ GitSync.testConnection(this) }) { result ->
            showMessage(
                if (result.status == GitSync.Status.UP_TO_DATE) getString(R.string.gitsync_test_ok)
                else GitSync.statusText(this, result, upload = false)
            )
        }
    }

    private fun runPull() {
        runInBackground({ GitSync.pull(this) }) { result ->
            if (result.status == GitSync.Status.CONFLICT) showConflictDialog()
            else showMessage(GitSync.statusText(this, result, upload = false))
        }
    }

    private fun runPush() {
        runInBackground({ GitSync.push(this) }) { result ->
            if (result.status == GitSync.Status.CONFLICT) showConflictDialog()
            else showMessage(GitSync.statusText(this, result, upload = true))
        }
    }

    private fun showConflictDialog() {
        val choices = arrayOf(
            getString(R.string.gitsync_conflict_use_remote),
            getString(R.string.gitsync_conflict_keep_local),
            getString(R.string.gitsync_conflict_merge)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.gitsync_conflict_title)
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> if (canWriteLocal()) {
                        runInBackground({ GitSync.resolveUseRemote(this) }) { result ->
                            if (result.status == GitSync.Status.DOWNLOADED && result.detail.isNotBlank()) {
                                showMessage(getString(R.string.gitsync_conflict_copy_done, result.detail))
                            } else {
                                showMessage(GitSync.statusText(this, result, upload = false))
                            }
                        }
                    }
                    1 -> runInBackground({ GitSync.resolveKeepLocal(this) }) { result ->
                        showMessage(GitSync.statusText(this, result, upload = true))
                    }
                    2 -> {
                        val name = config.path.substringAfterLast('/')
                        saveRemoteCopyLauncher.launch(name.replace(".kdbx", "-github.kdbx"))
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveRemoteCopy(uri: Uri) {
        runInBackground({ GitSync.resolveSaveRemoteCopy(this, uri) }) { result ->
            if (result.status == GitSync.Status.DOWNLOADED) {
                showMessage(getString(R.string.gitsync_merge_help))
            } else {
                showMessage(GitSync.statusText(this, result, upload = false))
            }
        }
    }

    companion object {
        private val TAG = GitSyncActivity::class.java.simpleName

        fun launch(activity: Activity) {
            activity.startActivity(Intent(activity, GitSyncActivity::class.java))
        }
    }
}
