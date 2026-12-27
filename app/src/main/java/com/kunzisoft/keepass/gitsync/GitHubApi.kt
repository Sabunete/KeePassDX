/*
 * This file is part of KeePassDX GitSync, a personal fork of KeePassDX.
 *
 *  KeePassDX is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.kunzisoft.keepass.gitsync

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Minimal client for the GitHub REST "contents" API.
 * Only talks to https://api.github.com, with a fine-grained personal token.
 */
class GitHubApi(
    private val owner: String,
    private val repo: String,
    private val branch: String,
    private val path: String,
    private val token: String
) {

    class RemoteFile(val bytes: ByteArray, val sha: String)

    open class GitHubException(message: String, val httpCode: Int = 0) : IOException(message)
    class AuthException(message: String, httpCode: Int) : GitHubException(message, httpCode)
    class NotFoundException(message: String) : GitHubException(message, 404)
    class ConflictException(message: String, httpCode: Int) : GitHubException(message, httpCode)

    private fun encodedPath(): String {
        return path.trim('/').split('/').joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
    }

    private fun open(url: String, method: String, accept: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.useCaches = false
        connection.setRequestProperty("Accept", accept)
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        connection.setRequestProperty("User-Agent", "KeePassDX-GitSync")
        return connection
    }

    private fun readAll(stream: InputStream?): ByteArray {
        if (stream == null) return ByteArray(0)
        stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    private fun errorMessage(connection: HttpURLConnection): String {
        return try {
            val body = String(readAll(connection.errorStream), Charsets.UTF_8)
            JSONObject(body).optString("message", body)
        } catch (e: Exception) {
            connection.responseMessage ?: ""
        }
    }

    private fun throwForCode(code: Int, rawMessage: String): Nothing {
        val message = "GitHub $code: $rawMessage"
        when (code) {
            401, 403 -> throw AuthException(message, code)
            404 -> throw NotFoundException(message)
            409, 422 -> throw ConflictException(message, code)
            else -> throw GitHubException(message, code)
        }
    }

    /**
     * Checks that the token reaches the repository and that it is private.
     * @return true if the repository is private
     */
    fun checkRepository(): Boolean {
        val connection = open("$API/repos/$owner/$repo", "GET", "application/vnd.github+json")
        try {
            val code = connection.responseCode
            if (code != 200) throwForCode(code, errorMessage(connection))
            val json = JSONObject(String(readAll(connection.inputStream), Charsets.UTF_8))
            return json.optBoolean("private", false)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Downloads the vault. Returns null if the file does not exist yet in the repository.
     */
    fun download(): RemoteFile? {
        val url = "$API/repos/$owner/$repo/contents/${encodedPath()}" +
                (if (branch.isBlank()) "" else "?ref=" + URLEncoder.encode(branch, "UTF-8"))
        // The raw media type works for files up to 100 MB
        val connection = open(url, "GET", "application/vnd.github.raw+json")
        try {
            val code = connection.responseCode
            if (code == 404) return null
            if (code != 200) throwForCode(code, errorMessage(connection))
            val bytes = readAll(connection.inputStream)
            return RemoteFile(bytes, gitBlobSha(bytes))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Uploads the vault.
     * @param expectedRemoteSha the blob sha the file has on GitHub now, null to create it.
     * GitHub refuses the upload (409) if the file changed in the meantime.
     * @return the new blob sha
     */
    fun upload(bytes: ByteArray, expectedRemoteSha: String?, message: String): String {
        return upload(path, bytes, expectedRemoteSha, message)
    }

    fun upload(filePath: String, bytes: ByteArray, expectedRemoteSha: String?, message: String): String {
        return try {
            upload(filePath, bytes, expectedRemoteSha, message, withBranch = true)
        } catch (e: GitHubException) {
            // A repository with no commit yet has no branch: create the file on the default branch
            val branchProblem = e.message?.contains("branch", ignoreCase = true) == true ||
                    e.message?.contains("empty", ignoreCase = true) == true
            if (expectedRemoteSha == null && branchProblem && (e.httpCode == 404 || e.httpCode == 409 || e.httpCode == 422)) {
                upload(filePath, bytes, null, message, withBranch = false)
            } else {
                throw e
            }
        }
    }

    private fun upload(
        filePath: String,
        bytes: ByteArray,
        expectedRemoteSha: String?,
        message: String,
        withBranch: Boolean
    ): String {
        val encoded = filePath.trim('/').split('/').joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        val url = "$API/repos/$owner/$repo/contents/$encoded"
        val body = JSONObject().apply {
            put("message", message)
            put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
            if (withBranch && branch.isNotBlank()) put("branch", branch)
            if (expectedRemoteSha != null) put("sha", expectedRemoteSha)
        }.toString().toByteArray(Charsets.UTF_8)
        val connection = open(url, "PUT", "application/vnd.github+json")
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            if (code != 200 && code != 201) throwForCode(code, errorMessage(connection))
            val json = JSONObject(String(readAll(connection.inputStream), Charsets.UTF_8))
            return json.getJSONObject("content").getString("sha")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val API = "https://api.github.com"
        private const val TIMEOUT_MS = 20_000

        /**
         * Same hash Git uses for a file, so a local file can be compared
         * with the "sha" GitHub reports without downloading anything else.
         */
        fun gitBlobSha(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-1")
            digest.update("blob ${bytes.size}\u0000".toByteArray(Charsets.UTF_8))
            digest.update(bytes)
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
