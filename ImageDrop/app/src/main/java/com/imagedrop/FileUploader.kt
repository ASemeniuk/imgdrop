package com.imagedrop

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class FileInfo(
    val uri: Uri,
    val name: String,
    val size: Long,
    val mimeType: String,
    val lastModified: Long?
)

data class UploadResult(
    val success: Boolean,
    val message: String,
    val filesReceived: Int = 0
)

interface UploadProgressListener {
    fun onProgress(fileName: String, bytesUploaded: Long, totalBytes: Long)
    fun onFileComplete(fileName: String)
    fun onError(fileName: String, error: String)
    fun onWaitingForApproval()
    fun onApproved()
    fun onRejected()
}

class FileUploader(private val contentResolver: ContentResolver) {

    companion object {
        private const val TAG = "FileUploader"
        private const val UPLOAD_TIMEOUT_SECONDS = 300L
        private const val PREPARE_TIMEOUT_SECONDS = 120L  // Long timeout for user approval
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(PREPARE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    fun getFileInfo(uri: Uri): FileInfo? {
        return try {
            var name = "unknown"
            var size = 0L
            val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
            var lastModified: Long? = null

            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)

                    if (nameIndex >= 0) {
                        name = cursor.getString(nameIndex) ?: "unknown"
                    }
                    if (sizeIndex >= 0) {
                        size = cursor.getLong(sizeIndex)
                    }

                    // Try to get last modified date (date_modified is in seconds)
                    val dateModifiedIndex = cursor.getColumnIndex("date_modified")
                    if (dateModifiedIndex >= 0) {
                        val rawValue = cursor.getLong(dateModifiedIndex)
                        // Value might be in seconds, milliseconds, or microseconds depending on Android version/device
                        // Normalize to milliseconds
                        lastModified = when {
                            rawValue > 1_000_000_000_000_000L -> rawValue / 1000  // Microseconds -> ms
                            rawValue > 1_000_000_000_000L -> rawValue              // Already ms
                            else -> rawValue * 1000                                 // Seconds -> ms
                        }
                    }
                }
            }

            FileInfo(uri, name, size, mimeType, lastModified)
        } catch (e: Exception) {
            Log.e(TAG, "Error getting file info for $uri", e)
            null
        }
    }

    suspend fun uploadFiles(
        serverHost: String,
        serverPort: Int,
        files: List<FileInfo>,
        progressListener: UploadProgressListener?
    ): UploadResult = withContext(Dispatchers.IO) {
        val baseUrl = "http://$serverHost:$serverPort"

        try {
            // Step 1: Send prepare request and wait for approval
            progressListener?.onWaitingForApproval()

            val prepareResult = sendPrepareRequest(baseUrl, files)
            if (!prepareResult.success) {
                if (prepareResult.message.contains("rejected", ignoreCase = true)) {
                    progressListener?.onRejected()
                }
                return@withContext prepareResult
            }

            progressListener?.onApproved()

            // Step 2: Upload files
            val multipartBuilder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)

            for (fileInfo in files) {
                val inputStream = contentResolver.openInputStream(fileInfo.uri)
                    ?: throw IOException("Cannot open file: ${fileInfo.name}")

                val requestBody = object : RequestBody() {
                    override fun contentType() = fileInfo.mimeType.toMediaType()

                    override fun contentLength() = fileInfo.size

                    override fun writeTo(sink: BufferedSink) {
                        inputStream.source().use { source ->
                            var totalBytesRead = 0L
                            val buffer = okio.Buffer()
                            var bytesRead: Long

                            while (source.read(buffer, 8192).also { bytesRead = it } != -1L) {
                                sink.write(buffer, bytesRead)
                                totalBytesRead += bytesRead
                                progressListener?.onProgress(fileInfo.name, totalBytesRead, fileInfo.size)
                            }
                        }
                    }
                }

                multipartBuilder.addFormDataPart("files", fileInfo.name, requestBody)
            }

            val requestBody = multipartBuilder.build()

            val requestBuilder = Request.Builder()
                .url("$baseUrl/upload")
                .post(requestBody)

            files.firstOrNull()?.lastModified?.let { mtime ->
                requestBuilder.addHeader("X-File-Mtime", mtime.toString())
            }

            val request = requestBuilder.build()

            Log.d(TAG, "Uploading ${files.size} files to $baseUrl/upload")

            val response = client.newCall(request).execute()

            if (response.isSuccessful) {
                val body = response.body?.string() ?: "{}"
                val json = JSONObject(body)

                files.forEach { progressListener?.onFileComplete(it.name) }

                UploadResult(
                    success = true,
                    message = "Transfer complete",
                    filesReceived = json.optInt("received", files.size)
                )
            } else {
                val errorBody = response.body?.string() ?: "Unknown error"
                Log.e(TAG, "Upload failed: ${response.code} - $errorBody")
                UploadResult(
                    success = false,
                    message = "Server error: ${response.code}"
                )
            }
        } catch (e: IOException) {
            Log.e(TAG, "Upload failed", e)
            UploadResult(
                success = false,
                message = "Connection failed: ${e.message}"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Upload error", e)
            UploadResult(
                success = false,
                message = "Error: ${e.message}"
            )
        }
    }

    private fun sendPrepareRequest(baseUrl: String, files: List<FileInfo>): UploadResult {
        val totalSize = files.sumOf { it.size }
        val fileNames = files.map { it.name }

        val json = JSONObject().apply {
            put("fileCount", files.size)
            put("totalSize", totalSize)
            put("fileNames", JSONArray(fileNames))
        }

        val requestBody = json.toString().toRequestBody("application/json".toMediaType())

        val request = Request.Builder()
            .url("$baseUrl/prepare")
            .post(requestBody)
            .build()

        Log.d(TAG, "Sending prepare request to $baseUrl/prepare")

        return try {
            val response = client.newCall(request).execute()
            val body = response.body?.string() ?: "{}"
            val responseJson = JSONObject(body)

            when {
                response.isSuccessful && responseJson.optString("status") == "approved" -> {
                    Log.d(TAG, "Transfer approved")
                    UploadResult(success = true, message = "Approved")
                }
                response.code == 403 -> {
                    Log.d(TAG, "Transfer rejected by user")
                    UploadResult(success = false, message = "Transfer rejected by receiver")
                }
                response.code == 409 -> {
                    Log.d(TAG, "Another transfer pending")
                    UploadResult(success = false, message = "Receiver is busy with another transfer")
                }
                else -> {
                    val message = responseJson.optString("message", "Unknown error")
                    Log.e(TAG, "Prepare failed: ${response.code} - $message")
                    UploadResult(success = false, message = message)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Prepare request failed", e)
            UploadResult(success = false, message = "Connection failed: ${e.message}")
        }
    }
}
