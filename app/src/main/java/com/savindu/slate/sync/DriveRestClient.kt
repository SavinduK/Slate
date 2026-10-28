package com.savindu.slate.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlin.math.min
import kotlin.random.Random

/**
 * Lightweight zero-dependency HTTPS client (`HttpsURLConnection`) against Google Drive REST API v3:
 * - Supports both `appDataFolder` (`drive.appdata`) and `"Slate"` folder + shared files (`drive.file`)
 * - Multipart upload for files <= 5 MB and chunked Resumable Upload (`uploadType=resumable`) for > 5 MB
 * - Handles HTTP 401 (transparent token refresh), 403 quota vs rate-limit errors, and 429/5xx retry
 *   with exponential backoff
 * - Supports moving deleted slates to Trash and adding collaborators via Drive Permissions v3 API
 */
class DriveRestClient(
    private val authManager: DriveAuthManager
) {

    companion object {
        private const val DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
        private const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
        const val RESUMABLE_THRESHOLD_BYTES = 5L * 1024L * 1024L // 5 MB
        private const val RESUMABLE_CHUNK_BYTES = 1024 * 1024 // 1 MB (4 x 256 KB multiple)
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        const val SLATE_FOLDER_NAME = "Slate"
    }

    data class RemoteDriveFile(
        val id: String,
        val name: String,
        val mimeType: String,
        val modifiedTimeMs: Long,
        val sizeBytes: Long,
        val trashed: Boolean,
        val shared: Boolean
    )

    sealed class DriveException(message: String, cause: Throwable? = null) : Exception(message, cause) {
        class NetworkOffline(message: String = "Offline — changes queued for sync", cause: Throwable? = null) :
            DriveException(message, cause)

        class AuthExpired(message: String = "Google Drive session needs re-authorization") :
            DriveException(message)

        class QuotaExceeded(message: String = "Google Drive storage quota is full") :
            DriveException(message)

        class PermissionDenied(message: String = "Google Drive permission denied") :
            DriveException(message)

        class NotFound(message: String = "Drive file not found") :
            DriveException(message)

        class ApiFailure(val code: Int, message: String) :
            DriveException(message)
    }

    private data class RawHttpResponse(
        val code: Int,
        val bodyBytes: ByteArray,
        val headers: Map<String, List<String>>
    ) {
        fun bodyUtf8(): String = bodyBytes.toString(Charsets.UTF_8)
        fun headerFirst(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    }

    suspend fun getOrCreateSlateFolder(
        signedInEmail: String,
        cachedFolderId: String?
    ): String = withContext(Dispatchers.IO) {
        if (!cachedFolderId.isNullOrBlank()) {
            try {
                val checkResp = executeAuthorizedRequest(
                    useDriveFileScope = true,
                    signedInEmail = signedInEmail,
                    url = "$DRIVE_API_BASE/files/$cachedFolderId?fields=id,trashed",
                    method = "GET"
                )
                val json = JSONObject(checkResp.bodyUtf8())
                if (!json.optBoolean("trashed", false) && json.optString("id").isNotBlank()) {
                    return@withContext cachedFolderId
                }
            } catch (_: DriveException.NotFound) {
                // Recreate or re-find below
            }
        }

        val query = "mimeType='$FOLDER_MIME' and name='$SLATE_FOLDER_NAME' and trashed=false"
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val searchUrl =
            "$DRIVE_API_BASE/files?spaces=drive&q=$encodedQ&pageSize=5&fields=files(id,name,trashed)"

        val listResp = executeAuthorizedRequest(
            useDriveFileScope = true,
            signedInEmail = signedInEmail,
            url = searchUrl,
            method = "GET"
        )
        val files = JSONObject(listResp.bodyUtf8()).optJSONArray("files")
        if (files != null && files.length() > 0) {
            val firstId = files.getJSONObject(0).optString("id")
            if (firstId.isNotBlank()) return@withContext firstId
        }

        val createMeta = JSONObject().apply {
            put("name", SLATE_FOLDER_NAME)
            put("mimeType", FOLDER_MIME)
        }.toString().toByteArray(Charsets.UTF_8)

        val createResp = executeAuthorizedRequest(
            useDriveFileScope = true,
            signedInEmail = signedInEmail,
            url = "$DRIVE_API_BASE/files?fields=id",
            method = "POST",
            contentType = "application/json; charset=UTF-8",
            body = createMeta
        )
        val createdId = JSONObject(createResp.bodyUtf8()).optString("id")
        if (createdId.isBlank()) {
            throw DriveException.ApiFailure(500, "Could not create Slate folder in Google Drive")
        }
        createdId
    }

    suspend fun listAllFiles(
        useDriveFileScope: Boolean,
        signedInEmail: String,
        slateFolderId: String?
    ): List<RemoteDriveFile> = withContext(Dispatchers.IO) {
        val results = ArrayList<RemoteDriveFile>()
        var pageToken: String? = null

        val spaces = if (useDriveFileScope) "drive" else "appDataFolder"
        val query = if (useDriveFileScope && !slateFolderId.isNullOrBlank()) {
            "('$slateFolderId' in parents or sharedWithMe = true) and trashed = false"
        } else {
            "trashed = false"
        }
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val fields = URLEncoder.encode(
            "nextPageToken,files(id,name,mimeType,modifiedTime,size,trashed,shared)",
            "UTF-8"
        )

        do {
            val tokenParam = if (!pageToken.isNullOrBlank()) {
                "&pageToken=${URLEncoder.encode(pageToken, "UTF-8")}"
            } else {
                ""
            }
            val url =
                "$DRIVE_API_BASE/files?spaces=$spaces&q=$encodedQ&pageSize=200&fields=$fields$tokenParam"

            val resp = executeAuthorizedRequest(
                useDriveFileScope = useDriveFileScope,
                signedInEmail = signedInEmail,
                url = url,
                method = "GET"
            )
            val root = JSONObject(resp.bodyUtf8())
            val arr = root.optJSONArray("files") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optString("id", "")
                val name = item.optString("name", "")
                if (id.isBlank() || name.isBlank()) continue
                results.add(
                    RemoteDriveFile(
                        id = id,
                        name = name,
                        mimeType = item.optString("mimeType", "application/octet-stream"),
                        modifiedTimeMs = parseRfc3339Millis(item.optString("modifiedTime", "")),
                        sizeBytes = item.optLong("size", 0L),
                        trashed = item.optBoolean("trashed", false),
                        shared = item.optBoolean("shared", false)
                    )
                )
            }
            pageToken = root.optString("nextPageToken", "").ifBlank { null }
        } while (!pageToken.isNullOrBlank())

        results
    }

    suspend fun getSingleFileMetadata(
        fileId: String,
        useDriveFileScope: Boolean,
        signedInEmail: String
    ): RemoteDriveFile? = withContext(Dispatchers.IO) {
        try {
            val fields = URLEncoder.encode("id,name,mimeType,modifiedTime,size,trashed,shared", "UTF-8")
            val resp = executeAuthorizedRequest(
                useDriveFileScope = useDriveFileScope,
                signedInEmail = signedInEmail,
                url = "$DRIVE_API_BASE/files/$fileId?fields=$fields",
                method = "GET"
            )
            val item = JSONObject(resp.bodyUtf8())
            RemoteDriveFile(
                id = item.optString("id", fileId),
                name = item.optString("name", ""),
                mimeType = item.optString("mimeType", "application/octet-stream"),
                modifiedTimeMs = parseRfc3339Millis(item.optString("modifiedTime", "")),
                sizeBytes = item.optLong("size", 0L),
                trashed = item.optBoolean("trashed", false),
                shared = item.optBoolean("shared", false)
            )
        } catch (_: DriveException.NotFound) {
            null
        }
    }

    suspend fun downloadFileBytes(
        fileId: String,
        useDriveFileScope: Boolean,
        signedInEmail: String
    ): ByteArray = withContext(Dispatchers.IO) {
        val resp = executeAuthorizedRequest(
            useDriveFileScope = useDriveFileScope,
            signedInEmail = signedInEmail,
            url = "$DRIVE_API_BASE/files/$fileId?alt=media",
            method = "GET"
        )
        resp.bodyBytes
    }

    /**
     * Uploads a local [File] to Drive:
     * - Automatically uses `multipart/related` when `file.length() <= 5 MB`
     * - Automatically switches to chunked `uploadType=resumable` when `file.length() > 5 MB`
     */
    suspend fun uploadLocalFile(
        localFile: File,
        remoteName: String,
        mimeType: String,
        existingFileId: String?,
        useDriveFileScope: Boolean,
        signedInEmail: String,
        parentFolderId: String?
    ): RemoteDriveFile = withContext(Dispatchers.IO) {
        val totalLen = localFile.length()
        if (totalLen > RESUMABLE_THRESHOLD_BYTES) {
            uploadResumableFromFile(
                localFile = localFile,
                totalBytes = totalLen,
                remoteName = remoteName,
                mimeType = mimeType,
                existingFileId = existingFileId,
                useDriveFileScope = useDriveFileScope,
                signedInEmail = signedInEmail,
                parentFolderId = parentFolderId
            )
        } else {
            uploadBytesMultipart(
                bytes = localFile.readBytes(),
                remoteName = remoteName,
                mimeType = mimeType,
                existingFileId = existingFileId,
                useDriveFileScope = useDriveFileScope,
                signedInEmail = signedInEmail,
                parentFolderId = parentFolderId
            )
        }
    }

    suspend fun uploadBytes(
        bytes: ByteArray,
        remoteName: String,
        mimeType: String,
        existingFileId: String?,
        useDriveFileScope: Boolean,
        signedInEmail: String,
        parentFolderId: String?
    ): RemoteDriveFile = withContext(Dispatchers.IO) {
        if (bytes.size.toLong() > RESUMABLE_THRESHOLD_BYTES) {
            val tmp = File.createTempFile("slate_resumable_", ".bin")
            try {
                tmp.writeBytes(bytes)
                uploadResumableFromFile(
                    localFile = tmp,
                    totalBytes = bytes.size.toLong(),
                    remoteName = remoteName,
                    mimeType = mimeType,
                    existingFileId = existingFileId,
                    useDriveFileScope = useDriveFileScope,
                    signedInEmail = signedInEmail,
                    parentFolderId = parentFolderId
                )
            } finally {
                tmp.delete()
            }
        } else {
            uploadBytesMultipart(
                bytes = bytes,
                remoteName = remoteName,
                mimeType = mimeType,
                existingFileId = existingFileId,
                useDriveFileScope = useDriveFileScope,
                signedInEmail = signedInEmail,
                parentFolderId = parentFolderId
            )
        }
    }

    private suspend fun uploadBytesMultipart(
        bytes: ByteArray,
        remoteName: String,
        mimeType: String,
        existingFileId: String?,
        useDriveFileScope: Boolean,
        signedInEmail: String,
        parentFolderId: String?
    ): RemoteDriveFile {
        val boundary = "slate_boundary_${UUID.randomUUID()}"
        val metaJson = buildMetadataJson(
            remoteName = remoteName,
            isNewFile = existingFileId.isNullOrBlank(),
            useDriveFileScope = useDriveFileScope,
            parentFolderId = parentFolderId
        )

        val bodyOut = ByteArrayOutputStream(bytes.size + 512)
        val headerPart = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(metaJson).append("\r\n")
            append("--").append(boundary).append("\r\n")
            append("Content-Type: ").append(mimeType).append("\r\n\r\n")
        }
        bodyOut.write(headerPart.toByteArray(Charsets.UTF_8))
        bodyOut.write(bytes)
        bodyOut.write("\r\n--$boundary--".toByteArray(Charsets.UTF_8))

        val fields = URLEncoder.encode("id,name,mimeType,modifiedTime,size,trashed,shared", "UTF-8")
        val isUpdate = !existingFileId.isNullOrBlank()
        val url = if (isUpdate) {
            "$DRIVE_UPLOAD_BASE/files/$existingFileId?uploadType=multipart&fields=$fields"
        } else {
            "$DRIVE_UPLOAD_BASE/files?uploadType=multipart&fields=$fields"
        }

        val resp = try {
            executeAuthorizedRequest(
                useDriveFileScope = useDriveFileScope,
                signedInEmail = signedInEmail,
                url = url,
                method = "POST",
                methodOverride = if (isUpdate) "PATCH" else null,
                contentType = "multipart/related; boundary=$boundary",
                body = bodyOut.toByteArray()
            )
        } catch (nf: DriveException.NotFound) {
            if (isUpdate) {
                // File was removed remotely; create fresh
                return uploadBytesMultipart(
                    bytes = bytes,
                    remoteName = remoteName,
                    mimeType = mimeType,
                    existingFileId = null,
                    useDriveFileScope = useDriveFileScope,
                    signedInEmail = signedInEmail,
                    parentFolderId = parentFolderId
                )
            } else {
                throw nf
            }
        }

        val json = JSONObject(resp.bodyUtf8())
        return RemoteDriveFile(
            id = json.optString("id"),
            name = json.optString("name", remoteName),
            mimeType = json.optString("mimeType", mimeType),
            modifiedTimeMs = parseRfc3339Millis(json.optString("modifiedTime", "")),
            sizeBytes = json.optLong("size", bytes.size.toLong()),
            trashed = json.optBoolean("trashed", false),
            shared = json.optBoolean("shared", false)
        )
    }

    /**
     * Google Drive v3 Resumable Upload protocol (`uploadType=resumable`) for files > 5 MB.
     * Streams 1 MB chunks directly from disk without buffering the entire file in memory.
     */
    private suspend fun uploadResumableFromFile(
        localFile: File,
        totalBytes: Long,
        remoteName: String,
        mimeType: String,
        existingFileId: String?,
        useDriveFileScope: Boolean,
        signedInEmail: String,
        parentFolderId: String?
    ): RemoteDriveFile {
        val metaBytes = buildMetadataJson(
            remoteName = remoteName,
            isNewFile = existingFileId.isNullOrBlank(),
            useDriveFileScope = useDriveFileScope,
            parentFolderId = parentFolderId
        ).toByteArray(Charsets.UTF_8)

        val fields = URLEncoder.encode("id,name,mimeType,modifiedTime,size,trashed,shared", "UTF-8")
        val isUpdate = !existingFileId.isNullOrBlank()
        val initUrl = if (isUpdate) {
            "$DRIVE_UPLOAD_BASE/files/$existingFileId?uploadType=resumable&fields=$fields"
        } else {
            "$DRIVE_UPLOAD_BASE/files?uploadType=resumable&fields=$fields"
        }

        val initResp = executeAuthorizedRequest(
            useDriveFileScope = useDriveFileScope,
            signedInEmail = signedInEmail,
            url = initUrl,
            method = "POST",
            methodOverride = if (isUpdate) "PATCH" else null,
            contentType = "application/json; charset=UTF-8",
            extraHeaders = mapOf(
                "X-Upload-Content-Type" to mimeType,
                "X-Upload-Content-Length" to totalBytes.toString()
            ),
            body = metaBytes
        )

        val sessionUri = initResp.headerFirst("Location")
            ?: throw DriveException.ApiFailure(500, "Drive resumable upload missing Location URI")

        var offset = 0L
        val buffer = ByteArray(RESUMABLE_CHUNK_BYTES)

        FileInputStream(localFile).use { fis ->
            while (offset < totalBytes) {
                val remaining = totalBytes - offset
                val chunkSize = min(RESUMABLE_CHUNK_BYTES.toLong(), remaining).toInt()
                var readTotal = 0
                while (readTotal < chunkSize) {
                    val r = fis.read(buffer, readTotal, chunkSize - readTotal)
                    if (r <= 0) break
                    readTotal += r
                }
                if (readTotal <= 0) break

                val chunkBytes = if (readTotal == buffer.size) buffer else buffer.copyOf(readTotal)
                val endByteInclusive = offset + readTotal - 1L
                val rangeHeader = "bytes $offset-$endByteInclusive/$totalBytes"

                val chunkResp = putResumableChunkWithRetry(
                    sessionUri = sessionUri,
                    mimeType = mimeType,
                    rangeHeader = rangeHeader,
                    chunkBytes = chunkBytes
                )

                if (chunkResp.code == 308) {
                    // Intermediate chunk acknowledged by Drive
                    val serverRange = chunkResp.headerFirst("Range")
                    offset = if (serverRange != null && serverRange.contains('-')) {
                        serverRange.substringAfter('-').trim().toLongOrNull()?.plus(1L)
                            ?: (offset + readTotal)
                    } else {
                        offset + readTotal
                    }
                } else if (chunkResp.code in 200..201) {
                    val json = JSONObject(chunkResp.bodyUtf8())
                    return RemoteDriveFile(
                        id = json.optString("id"),
                        name = json.optString("name", remoteName),
                        mimeType = json.optString("mimeType", mimeType),
                        modifiedTimeMs = parseRfc3339Millis(json.optString("modifiedTime", "")),
                        sizeBytes = json.optLong("size", totalBytes),
                        trashed = json.optBoolean("trashed", false),
                        shared = json.optBoolean("shared", false)
                    )
                } else {
                    throw DriveException.ApiFailure(
                        chunkResp.code,
                        "Resumable upload failed with status ${chunkResp.code}"
                    )
                }
            }
        }
        throw DriveException.ApiFailure(500, "Resumable upload ended before final confirmation")
    }

    private suspend fun putResumableChunkWithRetry(
        sessionUri: String,
        mimeType: String,
        rangeHeader: String,
        chunkBytes: ByteArray
    ): RawHttpResponse {
        var attempt = 0
        while (true) {
            try {
                val conn = (URL(sessionUri).openConnection() as HttpsURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    doOutput = true
                    setFixedLengthStreamingMode(chunkBytes.size)
                    setRequestProperty("Content-Type", mimeType)
                    setRequestProperty("Content-Range", rangeHeader)
                }
                val resp = try {
                    conn.outputStream.use { it.write(chunkBytes) }
                    val code = conn.responseCode
                    val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                    val respBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
                    RawHttpResponse(code, respBytes, conn.headerFields ?: emptyMap())
                } finally {
                    conn.disconnect()
                }

                if (resp.code == 308 || resp.code in 200..201) {
                    return resp
                }
                if ((resp.code == 429 || resp.code in 500..504) && attempt < 3) {
                    val backoff = computeBackoffMs(attempt, resp.headerFirst("Retry-After"))
                    attempt++
                    delay(backoff)
                    continue
                }
                throw mapErrorResponse(resp)
            } catch (ioe: IOException) {
                if (attempt < 2) {
                    attempt++
                    delay(1000L * attempt)
                    continue
                }
                throw DriveException.NetworkOffline(cause = ioe)
            }
        }
    }

    /**
     * Moves a Drive file to Trash (`{"trashed": true}`).
     * Note: `appDataFolder` does not support Trash in Drive v3, so if Drive returns 400/403 in
     * `appDataFolder`, we fall back cleanly to permanent `DELETE` while recording a tombstone.
     */
    suspend fun trashOrDeleteFile(
        fileId: String,
        useDriveFileScope: Boolean,
        signedInEmail: String
    ) = withContext(Dispatchers.IO) {
        try {
            if (useDriveFileScope) {
                val body = JSONObject().put("trashed", true).toString().toByteArray(Charsets.UTF_8)
                executeAuthorizedRequest(
                    useDriveFileScope = true,
                    signedInEmail = signedInEmail,
                    url = "$DRIVE_API_BASE/files/$fileId",
                    method = "POST",
                    methodOverride = "PATCH",
                    contentType = "application/json; charset=UTF-8",
                    body = body
                )
            } else {
                executeAuthorizedRequest(
                    useDriveFileScope = false,
                    signedInEmail = signedInEmail,
                    url = "$DRIVE_API_BASE/files/$fileId",
                    method = "DELETE"
                )
            }
        } catch (_: DriveException.NotFound) {
            // Already removed
        } catch (_: DriveException.PermissionDenied) {
            // E.g. non-owner collaborator removing local copy; ignore remote trash error safely
        }
    }

    /**
     * Shares a Drive file (`role = "writer"`) with [collaboratorEmail] via Drive Permissions API v3.
     */
    suspend fun addCollaboratorPermission(
        fileId: String,
        collaboratorEmail: String,
        signedInEmail: String
    ): Unit = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("type", "user")
            put("role", "writer")
            put("emailAddress", collaboratorEmail.trim())
        }.toString().toByteArray(Charsets.UTF_8)

        executeAuthorizedRequest(
            useDriveFileScope = true,
            signedInEmail = signedInEmail,
            url = "$DRIVE_API_BASE/files/$fileId/permissions?sendNotificationEmail=true&fields=id",
            method = "POST",
            contentType = "application/json; charset=UTF-8",
            body = payload
        )
        Unit
    }

    private fun buildMetadataJson(
        remoteName: String,
        isNewFile: Boolean,
        useDriveFileScope: Boolean,
        parentFolderId: String?
    ): String {
        return JSONObject().apply {
            put("name", remoteName)
            if (isNewFile) {
                if (useDriveFileScope) {
                    if (!parentFolderId.isNullOrBlank()) {
                        put("parents", JSONArray().put(parentFolderId))
                    }
                } else {
                    put("parents", JSONArray().put("appDataFolder"))
                }
            }
        }.toString()
    }

    private suspend fun executeAuthorizedRequest(
        useDriveFileScope: Boolean,
        signedInEmail: String,
        url: String,
        method: String,
        methodOverride: String? = null,
        contentType: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        body: ByteArray? = null
    ): RawHttpResponse {
        var token = authManager.getValidAccessToken(
            useDriveFileScope = useDriveFileScope,
            signedInEmail = signedInEmail,
            forceRefresh = false
        ) ?: throw DriveException.AuthExpired()

        var refreshedAfter401 = false
        var attempt = 0

        while (true) {
            val resp = try {
                performHttpCall(
                    url = url,
                    method = method,
                    methodOverride = methodOverride,
                    bearerToken = token,
                    contentType = contentType,
                    extraHeaders = extraHeaders,
                    body = body
                )
            } catch (ioe: IOException) {
                throw DriveException.NetworkOffline(cause = ioe)
            }

            if (resp.code in 200..299) {
                return resp
            }

            // 1. Handle HTTP 401 Unauthorized: invalidate & refresh token once
            if (resp.code == 401 && !refreshedAfter401) {
                refreshedAfter401 = true
                token = authManager.getValidAccessToken(
                    useDriveFileScope = useDriveFileScope,
                    signedInEmail = signedInEmail,
                    forceRefresh = true,
                    staleTokenToClear = token
                ) ?: throw DriveException.AuthExpired()
                continue
            }
            if (resp.code == 401) {
                throw DriveException.AuthExpired()
            }

            // 2. Handle HTTP 403 Forbidden: distinguish storage quota from burst rate-limiting
            if (resp.code == 403) {
                val errReason = parseDriveErrorReason(resp.bodyUtf8())
                val isRateLimit = errReason.contains("rateLimit", ignoreCase = true) ||
                    errReason.contains("userRateLimit", ignoreCase = true)
                if (isRateLimit && attempt < 3) {
                    val waitMs = computeBackoffMs(attempt, resp.headerFirst("Retry-After"))
                    attempt++
                    delay(waitMs)
                    continue
                }
                if (errReason.contains("quota", ignoreCase = true) ||
                    errReason.contains("storageQuotaExceeded", ignoreCase = true) ||
                    errReason.contains("dailyLimitExceeded", ignoreCase = true)
                ) {
                    throw DriveException.QuotaExceeded()
                }
                throw DriveException.PermissionDenied(
                    parseDriveErrorMessage(resp.bodyUtf8()) ?: "Google Drive access denied"
                )
            }

            // 3. Handle HTTP 429 Too Many Requests & transient 5xx with exponential backoff
            if ((resp.code == 429 || resp.code in 500..504) && attempt < 3) {
                val waitMs = computeBackoffMs(attempt, resp.headerFirst("Retry-After"))
                attempt++
                delay(waitMs)
                continue
            }

            throw mapErrorResponse(resp)
        }
    }

    private fun performHttpCall(
        url: String,
        method: String,
        methodOverride: String?,
        bearerToken: String,
        contentType: String?,
        extraHeaders: Map<String, String>,
        body: ByteArray?
    ): RawHttpResponse {
        val conn = (URL(url).openConnection() as HttpsURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 45_000
            setRequestProperty("Authorization", "Bearer $bearerToken")
            setRequestProperty("Accept", "application/json")
            if (!methodOverride.isNullOrBlank()) {
                setRequestProperty("X-HTTP-Method-Override", methodOverride)
            }
            if (!contentType.isNullOrBlank()) {
                setRequestProperty("Content-Type", contentType)
            }
            for ((k, v) in extraHeaders) {
                setRequestProperty(k, v)
            }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
            }
        }
        return try {
            if (body != null) {
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val respBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            RawHttpResponse(
                code = code,
                bodyBytes = respBytes,
                headers = conn.headerFields ?: emptyMap()
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun computeBackoffMs(attempt: Int, retryAfterHeader: String?): Long {
        val retryAfterSec = retryAfterHeader?.trim()?.toLongOrNull()
        if (retryAfterSec != null && retryAfterSec in 1..60) {
            return retryAfterSec * 1000L
        }
        val base = 1000L * (1 shl attempt.coerceIn(0, 4))
        val jitter = Random.nextLong(80L, 380L)
        return base + jitter
    }

    private fun parseDriveErrorReason(rawJson: String): String {
        return try {
            val err = JSONObject(rawJson).optJSONObject("error") ?: return ""
            val arr = err.optJSONArray("errors")
            if (arr != null && arr.length() > 0) {
                arr.getJSONObject(0).optString("reason", "")
            } else {
                err.optString("status", "")
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseDriveErrorMessage(rawJson: String): String? {
        return try {
            JSONObject(rawJson).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun mapErrorResponse(resp: RawHttpResponse): DriveException {
        if (resp.code == 404) return DriveException.NotFound()
        val msg = parseDriveErrorMessage(resp.bodyUtf8()) ?: "Drive error (${resp.code})"
        return DriveException.ApiFailure(resp.code, msg)
    }

    private fun parseRfc3339Millis(value: String): Long {
        if (value.isBlank()) return 0L
        return try {
            Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            0L
        }
    }
}
