package com.vimo.editor.sync

import android.net.Uri
import android.util.Base64
import com.vimo.editor.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

class DropboxSyncProvider(
    private val prefs: AppPrefs
) : SyncProvider {

    companion object {
        const val PROVIDER_ID = "dropbox"
        const val REDIRECT_URI = "vimo://oauth/dropbox"
        private const val CHUNK_SIZE = 4 * 1024 * 1024
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    override val providerId: String = PROVIDER_ID
    override val displayName: String = "Dropbox"

    override fun isConfigured(): Boolean = prefs.dropboxAppKey.isNotBlank()

    override fun isAuthenticated(): Boolean =
        !prefs.dropboxAccessToken.isNullOrBlank() || !prefs.dropboxRefreshToken.isNullOrBlank()

    override fun buildAuthorizeUrl(): String {
        val appKey = prefs.dropboxAppKey
        require(appKey.isNotBlank()) { "Dropbox App Key is not configured" }

        val verifierBytes = ByteArray(48)
        SecureRandom().nextBytes(verifierBytes)
        val verifier = Base64.encodeToString(verifierBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        prefs.dropboxPkceVerifier = verifier

        val challengeDigest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.encodeToString(challengeDigest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

        return Uri.parse("https://www.dropbox.com/oauth2/authorize").buildUpon()
            .appendQueryParameter("client_id", appKey)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("token_access_type", "offline")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .build()
            .toString()
    }

    override suspend fun completeAuthFromCode(code: String) = withContext(Dispatchers.IO) {
        val verifier = prefs.dropboxPkceVerifier
            ?: error("Missing PKCE verifier; restart Dropbox sign-in")
        val appKey = prefs.dropboxAppKey
        require(appKey.isNotBlank()) { "Dropbox App Key missing" }

        val body = FormBody.Builder()
            .add("code", code)
            .add("grant_type", "authorization_code")
            .add("client_id", appKey)
            .add("code_verifier", verifier)
            .add("redirect_uri", REDIRECT_URI)
            .build()

        val req = Request.Builder()
            .url("https://api.dropboxapi.com/oauth2/token")
            .post(body)
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Dropbox auth failed (${resp.code}): $raw")
            }
            val json = JSONObject(raw)
            prefs.dropboxAccessToken = json.getString("access_token")
            if (json.has("refresh_token")) {
                prefs.dropboxRefreshToken = json.getString("refresh_token")
            }
            val expiresIn = json.optLong("expires_in", 14400L)
            prefs.dropboxTokenExpiryMs = System.currentTimeMillis() + (expiresIn - 120L) * 1000L
            prefs.dropboxPkceVerifier = null
        }
    }

    override fun disconnect() {
        prefs.clearDropboxAuth()
    }

    private suspend fun requireValidAccessToken(): String = withContext(Dispatchers.IO) {
        val current = prefs.dropboxAccessToken
        val expiry = prefs.dropboxTokenExpiryMs
        if (!current.isNullOrBlank() && System.currentTimeMillis() < expiry) {
            return@withContext current
        }
        val refresh = prefs.dropboxRefreshToken
        if (refresh.isNullOrBlank()) {
            return@withContext current ?: error("Not signed in to Dropbox")
        }
        val appKey = prefs.dropboxAppKey
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refresh)
            .add("client_id", appKey)
            .build()
        val req = Request.Builder()
            .url("https://api.dropboxapi.com/oauth2/token")
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Dropbox token refresh failed (${resp.code}): $raw")
            val json = JSONObject(raw)
            val newToken = json.getString("access_token")
            prefs.dropboxAccessToken = newToken
            val expiresIn = json.optLong("expires_in", 14400L)
            prefs.dropboxTokenExpiryMs = System.currentTimeMillis() + (expiresIn - 120L) * 1000L
            newToken
        }
    }

    override suspend fun listRemoteFolders(parentPath: String): List<RemoteFolder> = withContext(Dispatchers.IO) {
        val token = requireValidAccessToken()
        val normalized = normalizeRemoteRoot(parentPath)
        val out = mutableListOf<RemoteFolder>()
        var cursor: String? = null
        var hasMore = true

        while (hasMore) {
            val url: String
            val payload: JSONObject
            if (cursor == null) {
                url = "https://api.dropboxapi.com/2/files/list_folder"
                payload = JSONObject().apply {
                    put("path", normalized)
                    put("recursive", false)
                    put("include_deleted", false)
                }
            } else {
                url = "https://api.dropboxapi.com/2/files/list_folder/continue"
                payload = JSONObject().put("cursor", cursor)
            }

            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Failed to list Dropbox folders (${resp.code}): $raw")
                val json = JSONObject(raw)
                val entries = json.getJSONArray("entries")
                for (i in 0 until entries.length()) {
                    val item = entries.getJSONObject(i)
                    if (item.optString(".tag") == "folder") {
                        out.add(
                            RemoteFolder(
                                name = item.getString("name"),
                                path = item.getString("path_display")
                            )
                        )
                    }
                }
                cursor = json.optString("cursor", "").ifBlank { null }
                hasMore = json.optBoolean("has_more", false) && cursor != null
            }
        }
        out.sortedBy { it.name.lowercase() }
    }

    override suspend fun fetchChanges(remoteRootPath: String, cursor: String?): RemoteChangePage =
        withContext(Dispatchers.IO) {
            val token = requireValidAccessToken()
            val normalizedRoot = normalizeRemoteRoot(remoteRootPath)
            val allEntries = mutableListOf<RemoteEntry>()

            var activeCursor = cursor
            var hasMore = true
            var firstCall = true

            while (hasMore) {
                val url: String
                val payload: JSONObject
                if (firstCall && activeCursor.isNullOrBlank()) {
                    url = "https://api.dropboxapi.com/2/files/list_folder"
                    payload = JSONObject().apply {
                        put("path", normalizedRoot)
                        put("recursive", true)
                        put("include_deleted", true)
                    }
                } else {
                    url = "https://api.dropboxapi.com/2/files/list_folder/continue"
                    payload = JSONObject().apply {
                        put("cursor", activeCursor!!)
                    }
                }
                firstCall = false

                val req = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()

                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        error("Dropbox list_folder failed (${resp.code}): $raw")
                    }
                    val json = JSONObject(raw)
                    val arr = json.getJSONArray("entries")
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val tag = obj.optString(".tag")
                        val pathDisplay = obj.optString("path_display", obj.optString("path_lower", ""))
                        val rel = toRelativePath(normalizedRoot, pathDisplay) ?: continue
                        allEntries.add(
                            RemoteEntry(
                                relativePath = rel,
                                isFolder = tag == "folder",
                                isDeleted = tag == "deleted",
                                rev = obj.optString("rev", "").ifBlank { null },
                                contentHash = obj.optString("content_hash", "").ifBlank { null },
                                size = obj.optLong("size", 0L)
                            )
                        )
                    }
                    activeCursor = json.getString("cursor")
                    hasMore = json.optBoolean("has_more", false)
                }
            }

            RemoteChangePage(allEntries, activeCursor.orEmpty())
        }

    override suspend fun downloadFile(remoteRootPath: String, relativePath: String, destination: File): Unit =
        withContext(Dispatchers.IO) {
            val token = requireValidAccessToken()
            val fullRemote = joinRemotePath(remoteRootPath, relativePath)
            val arg = JSONObject().put("path", fullRemote).toString().toAsciiJson()

            val req = Request.Builder()
                .url("https://content.dropboxapi.com/2/files/download")
                .header("Authorization", "Bearer $token")
                .header("Dropbox-API-Arg", arg)
                .post(ByteArray(0).toRequestBody(null))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    error("Dropbox download failed (${resp.code}): $err")
                }
                destination.parentFile?.mkdirs()
                val tmp = File(destination.parentFile, ".${destination.name}.vimo_tmp")
                resp.body!!.byteStream().use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (destination.exists()) destination.delete()
                if (!tmp.renameTo(destination)) {
                    tmp.copyTo(destination, overwrite = true)
                    tmp.delete()
                }
            }
        }

    override suspend fun uploadFile(remoteRootPath: String, relativePath: String, source: File): UploadedMeta =
        withContext(Dispatchers.IO) {
            val token = requireValidAccessToken()
            val fullRemote = joinRemotePath(remoteRootPath, relativePath)
            val arg = JSONObject().apply {
                put("path", fullRemote)
                put("mode", "overwrite")
                put("autorename", false)
                put("mute", true)
            }.toString().toAsciiJson()

            val req = Request.Builder()
                .url("https://content.dropboxapi.com/2/files/upload")
                .header("Authorization", "Bearer $token")
                .header("Dropbox-API-Arg", arg)
                .post(source.asRequestBody(OCTET_MEDIA))
                .build()

            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Dropbox upload failed (${resp.code}): $raw")
                val json = JSONObject(raw)
                UploadedMeta(
                    rev = json.optString("rev", "").ifBlank { null },
                    contentHash = json.optString("content_hash", "").ifBlank { null }
                )
            }
        }

    override suspend fun deleteRemote(remoteRootPath: String, relativePath: String) =
        withContext(Dispatchers.IO) {
            val token = requireValidAccessToken()
            val fullRemote = joinRemotePath(remoteRootPath, relativePath)
            val payload = JSONObject().put("path", fullRemote)
            val req = Request.Builder()
                .url("https://api.dropboxapi.com/2/files/delete_v2")
                .header("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                // Ignore 409 path_lookup/not_found on already-deleted files
                if (!resp.isSuccessful && resp.code != 409) {
                    val raw = resp.body?.string().orEmpty()
                    error("Dropbox delete failed (${resp.code}): $raw")
                }
            }
        }

    /** Official Dropbox 4 MiB block SHA-256 content_hash algorithm. */
    override fun computeLocalContentHash(file: File): String {
        val blockHashes = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val chunkDigest = MessageDigest.getInstance("SHA-256")
                var chunkRead = 0
                while (chunkRead < CHUNK_SIZE) {
                    val toRead = minOf(buf.size, CHUNK_SIZE - chunkRead)
                    val n = input.read(buf, 0, toRead)
                    if (n == -1) break
                    chunkDigest.update(buf, 0, n)
                    chunkRead += n
                }
                if (chunkRead == 0) break
                blockHashes.write(chunkDigest.digest())
            }
        }
        val overall = MessageDigest.getInstance("SHA-256").digest(blockHashes.toByteArray())
        return overall.joinToString("") { "%02x".format(it) }
    }

    private fun normalizeRemoteRoot(path: String): String {
        val trimmed = path.trim().trimEnd('/')
        if (trimmed.isEmpty() || trimmed == "/") return ""
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }

    private fun joinRemotePath(root: String, rel: String): String {
        val r = normalizeRemoteRoot(root)
        val cleanRel = rel.trimStart('/')
        return "$r/$cleanRel"
    }

    private fun toRelativePath(normalizedRoot: String, fullPath: String): String? {
        if (fullPath.isBlank()) return null
        val rel = if (normalizedRoot.isEmpty()) {
            fullPath.trimStart('/')
        } else if (fullPath.startsWith("$normalizedRoot/", ignoreCase = true)) {
            fullPath.substring(normalizedRoot.length + 1)
        } else {
            return null
        }
        return rel.takeIf { it.isNotBlank() }
    }

    private fun String.toAsciiJson(): String {
        val sb = StringBuilder(length)
        for (ch in this) {
            if (ch.code < 0x80) sb.append(ch)
            else sb.append(String.format("\\u%04x", ch.code))
        }
        return sb.toString()
    }
}
