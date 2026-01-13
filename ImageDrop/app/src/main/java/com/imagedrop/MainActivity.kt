package com.imagedrop

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import com.imagedrop.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress

class MainActivity : AppCompatActivity(), UploadProgressListener {

    companion object {
        private const val TAG = "MainActivity"
        private const val DELETE_IMAGES_REQUEST_CODE = 1001
        private const val DELETE_VIDEOS_REQUEST_CODE = 1002
        private const val PERMISSION_IMAGES_REQUEST_CODE = 1003
        private const val PERMISSION_VIDEOS_REQUEST_CODE = 1004
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var serviceDiscovery: ServiceDiscovery
    private lateinit var fileUploader: FileUploader

    private var pendingFiles: List<FileInfo> = emptyList()
    private var discoveredServices: List<DiscoveredService> = emptyList()

    // For sequential deletion of images and videos
    private var pendingImageUris: List<Uri> = emptyList()
    private var pendingVideoUris: List<Uri> = emptyList()
    private var deletedImagesCount = 0
    private var deletedVideosCount = 0

    // File names by type (determined once before deletion starts)
    private var imageFileNames: List<String> = emptyList()
    private var videoFileNames: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        serviceDiscovery = ServiceDiscovery(this)
        fileUploader = FileUploader(contentResolver)

        setupUI()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleIntent(it) }
    }

    private fun setupUI() {
        binding.servicesRecyclerView.layoutManager = LinearLayoutManager(this)

        binding.refreshButton.setOnClickListener {
            discoverServices()
        }

        binding.manualButton.setOnClickListener {
            showManualEntryDialog()
        }

        binding.cancelButton.setOnClickListener {
            finish()
        }
    }

    private fun showManualEntryDialog() {
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 32, 48, 0)
        }

        val ipEdit = EditText(this).apply {
            hint = "192.168.1.100"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setSingleLine()
        }

        val portEdit = EditText(this).apply {
            hint = "12345"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }

        container.addView(TextView(this).apply { text = "IP Address" })
        container.addView(ipEdit)
        container.addView(TextView(this).apply {
            text = "Port"
            setPadding(0, 24, 0, 0)
        })
        container.addView(portEdit)

        AlertDialog.Builder(this)
            .setTitle("Enter server address")
            .setView(container)
            .setPositiveButton("Connect") { _, _ ->
                val ip = ipEdit.text.toString().trim()
                val port = portEdit.text.toString().trim()
                parseAndConnect(ip, port)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun parseAndConnect(ip: String, portStr: String) {
        if (ip.isEmpty()) {
            showError("Please enter an IP address")
            return
        }

        val port = portStr.toIntOrNull()
        if (port == null || port < 1 || port > 65535) {
            showError("Invalid port number")
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val address = InetAddress.getByName(ip)
                val service = DiscoveredService(
                    name = "Manual ($ip)",
                    host = address,
                    port = port
                )
                withContext(Dispatchers.Main) {
                    startTransfer(service)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    showError("Invalid IP address: ${e.message}")
                }
            }
        }
    }

    private fun handleIntent(intent: Intent) {
        val uris = mutableListOf<Uri>()

        when (intent.action) {
            Intent.ACTION_SEND -> {
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uri ->
                    uris.add(uri)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uriList ->
                    uris.addAll(uriList)
                }
            }
        }

        if (uris.isEmpty()) {
            // App launched normally, not from share
            binding.statusText.text = "Share images from Gallery to transfer them"
            binding.fileCountText.visibility = View.GONE
            binding.progressContainer.visibility = View.GONE
            return
        }

        // Get file info for all URIs
        pendingFiles = uris.mapNotNull { uri ->
            fileUploader.getFileInfo(uri)
        }

        if (pendingFiles.isEmpty()) {
            showError("Could not access selected files")
            return
        }

        updateFileCountDisplay()
        discoverServices()
    }

    private fun updateFileCountDisplay() {
        val totalSize = pendingFiles.sumOf { it.size }
        binding.fileCountText.text = "${pendingFiles.size} file(s) - ${formatSize(totalSize)}"
        binding.fileCountText.visibility = View.VISIBLE
    }

    private fun discoverServices() {
        binding.statusText.text = "Searching for receivers..."
        binding.progressBar.visibility = View.VISIBLE
        binding.servicesRecyclerView.visibility = View.GONE
        binding.refreshButton.isEnabled = false

        lifecycleScope.launch {
            try {
                discoveredServices = serviceDiscovery.discoverServices()

                withContext(Dispatchers.Main) {
                    binding.progressBar.visibility = View.GONE
                    binding.refreshButton.isEnabled = true

                    if (discoveredServices.isEmpty()) {
                        binding.statusText.text = "No receivers found.\nMake sure imagedrop is running on your computer."
                        binding.servicesRecyclerView.visibility = View.GONE
                    } else if (discoveredServices.size == 1 && pendingFiles.isNotEmpty()) {
                        // Auto-connect if only one service found
                        binding.statusText.text = "Found: ${discoveredServices[0].name}"
                        startTransfer(discoveredServices[0])
                    } else {
                        binding.statusText.text = "Select a receiver:"
                        binding.servicesRecyclerView.visibility = View.VISIBLE
                        binding.servicesRecyclerView.adapter = ServiceAdapter(discoveredServices) { service ->
                            startTransfer(service)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Discovery failed", e)
                withContext(Dispatchers.Main) {
                    binding.progressBar.visibility = View.GONE
                    binding.refreshButton.isEnabled = true
                    binding.statusText.text = "Discovery failed: ${e.message}"
                }
            }
        }
    }

    private fun startTransfer(service: DiscoveredService) {
        if (pendingFiles.isEmpty()) {
            showError("No files to transfer")
            return
        }

        binding.statusText.text = "Transferring to ${service.name}..."
        binding.progressContainer.visibility = View.VISIBLE
        binding.servicesRecyclerView.visibility = View.GONE
        binding.refreshButton.isEnabled = false
        binding.transferProgressBar.progress = 0
        binding.transferStatusText.text = "Starting transfer..."

        lifecycleScope.launch {
            val result = fileUploader.uploadFiles(
                serverHost = service.host.hostAddress ?: "localhost",
                serverPort = service.port,
                files = pendingFiles,
                progressListener = this@MainActivity
            )

            withContext(Dispatchers.Main) {
                binding.refreshButton.isEnabled = true

                if (result.success) {
                    binding.statusText.text = "Transfer complete!"
                    binding.transferStatusText.text = "${result.filesReceived} file(s) received"
                    binding.transferProgressBar.progress = 100

                    // Ask about deleting original files
                    showDeleteConfirmation()
                } else {
                    binding.statusText.text = "Transfer failed"
                    binding.transferStatusText.text = result.message
                    showError(result.message)
                }
            }
        }
    }

    override fun onProgress(fileName: String, bytesUploaded: Long, totalBytes: Long) {
        val progress = if (totalBytes > 0) ((bytesUploaded * 100) / totalBytes).toInt() else 0
        runOnUiThread {
            binding.transferProgressBar.progress = progress
            binding.transferStatusText.text = "$fileName: ${formatSize(bytesUploaded)} / ${formatSize(totalBytes)}"
        }
    }

    override fun onFileComplete(fileName: String) {
        runOnUiThread {
            binding.transferStatusText.text = "$fileName complete"
        }
    }

    override fun onError(fileName: String, error: String) {
        runOnUiThread {
            binding.transferStatusText.text = "Error: $fileName - $error"
        }
    }

    override fun onWaitingForApproval() {
        runOnUiThread {
            binding.statusText.text = "Waiting for approval..."
            binding.transferStatusText.text = "Please accept the transfer on the receiver"
            binding.transferProgressBar.isIndeterminate = true
        }
    }

    override fun onApproved() {
        runOnUiThread {
            binding.statusText.text = "Transfer approved!"
            binding.transferStatusText.text = "Uploading files..."
            binding.transferProgressBar.isIndeterminate = false
            binding.transferProgressBar.progress = 0
        }
    }

    override fun onRejected() {
        runOnUiThread {
            binding.statusText.text = "Transfer rejected"
            binding.transferStatusText.text = "The receiver declined the transfer"
            binding.transferProgressBar.isIndeterminate = false
        }
    }

    private fun showDeleteConfirmation() {
        AlertDialog.Builder(this)
            .setTitle("Transfer Complete")
            .setMessage("Delete ${pendingFiles.size} original file(s) from device?")
            .setPositiveButton("Delete") { _, _ ->
                checkPermissionAndDelete()
            }
            .setNegativeButton("Keep") { _, _ ->
                Toast.makeText(this, "Files kept on device", Toast.LENGTH_SHORT).show()
                finish()
            }
            .setCancelable(false)
            .show()
    }

    private fun checkPermissionAndDelete() {
        // On Android 11+, we handle images and videos separately with their own permissions
        // On older versions, use the legacy storage permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            deletedImagesCount = 0
            deletedVideosCount = 0

            // Determine file types ONCE and store them (URIs may become invalid after first deletion)
            imageFileNames = pendingFiles.filter { file ->
                contentResolver.getType(file.uri)?.startsWith("image/") == true
            }.map { it.name }

            videoFileNames = pendingFiles.filter { file ->
                contentResolver.getType(file.uri)?.startsWith("video/") == true
            }.map { it.name }

            Log.d(TAG, "Files to delete: ${imageFileNames.size} images, ${videoFileNames.size} videos")

            when {
                imageFileNames.isNotEmpty() -> startImageDeletion()
                videoFileNames.isNotEmpty() -> startVideoDeletion()
                else -> {
                    Toast.makeText(this, "No supported media files to delete", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        } else {
            val permission = Manifest.permission.READ_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
                deleteOriginalFilesLegacy()
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(permission), PERMISSION_IMAGES_REQUEST_CODE)
            }
        }
    }

    private fun startImageDeletion() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permission = Manifest.permission.READ_MEDIA_IMAGES
            if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
                queryAndDeleteImages()
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(permission), PERMISSION_IMAGES_REQUEST_CODE)
            }
        } else {
            queryAndDeleteImages()
        }
    }

    private fun queryAndDeleteImages() {
        pendingImageUris = imageFileNames.mapNotNull { findImageUriByName(it) }
        Log.d(TAG, "Found ${pendingImageUris.size} images in MediaStore")

        if (pendingImageUris.isEmpty()) {
            // No images found in MediaStore, try videos if there are any
            if (videoFileNames.isNotEmpty()) {
                startVideoDeletion()
            } else {
                showDeletionSummary()
            }
        } else {
            requestDeleteImages()
        }
    }

    private fun startVideoDeletion() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permission = Manifest.permission.READ_MEDIA_VIDEO
            if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
                queryAndDeleteVideos()
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(permission), PERMISSION_VIDEOS_REQUEST_CODE)
            }
        } else {
            queryAndDeleteVideos()
        }
    }

    private fun queryAndDeleteVideos() {
        pendingVideoUris = videoFileNames.mapNotNull { findVideoUriByName(it) }
        Log.d(TAG, "Found ${pendingVideoUris.size} videos in MediaStore")

        if (pendingVideoUris.isEmpty()) {
            showDeletionSummary()
        } else {
            requestDeleteVideos()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED

        when (requestCode) {
            PERMISSION_IMAGES_REQUEST_CODE -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    // Legacy flow
                    if (granted) {
                        deleteOriginalFilesLegacy()
                    } else {
                        Toast.makeText(this, "Permission denied - cannot delete files", Toast.LENGTH_LONG).show()
                        finish()
                    }
                } else {
                    // Android 11+ flow
                    if (granted) {
                        queryAndDeleteImages()
                    } else {
                        Log.d(TAG, "Image permission denied")
                        if (videoFileNames.isNotEmpty()) {
                            startVideoDeletion()
                        } else {
                            showDeletionSummary()
                        }
                    }
                }
            }
            PERMISSION_VIDEOS_REQUEST_CODE -> {
                if (granted) {
                    queryAndDeleteVideos()
                } else {
                    Log.d(TAG, "Video permission denied")
                    showDeletionSummary()
                }
            }
        }
    }

    private fun findImageUriByName(fileName: String): Uri? {
        return queryMediaStore(fileName, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
    }

    private fun findVideoUriByName(fileName: String): Uri? {
        return queryMediaStore(fileName, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
    }

    private fun queryMediaStore(fileName: String, contentUri: Uri): Uri? {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val selectionArgs = arrayOf(fileName)

        try {
            contentResolver.query(
                contentUri,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    Log.d(TAG, "Found MediaStore ID $id for file $fileName in $contentUri")
                    return Uri.withAppendedPath(contentUri, id.toString())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query MediaStore for $fileName", e)
        }

        return null
    }

    private fun deleteOriginalFilesLegacy() {
        // Android 10 and below - try DocumentsContract
        var deletedCount = 0
        var failedCount = 0

        for (fileInfo in pendingFiles) {
            try {
                val deleted = DocumentsContract.deleteDocument(contentResolver, fileInfo.uri)
                if (deleted) {
                    deletedCount++
                } else {
                    failedCount++
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete ${fileInfo.name}", e)
                failedCount++
            }
        }

        val message = when {
            failedCount == 0 -> "$deletedCount file(s) deleted"
            deletedCount == 0 -> "Could not delete files (no permission)"
            else -> "$deletedCount deleted, $failedCount failed"
        }

        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun requestDeleteImages() {
        try {
            val deleteRequest = MediaStore.createDeleteRequest(contentResolver, pendingImageUris)
            startIntentSenderForResult(
                deleteRequest.intentSender,
                DELETE_IMAGES_REQUEST_CODE,
                null, 0, 0, 0
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create image delete request", e)
            // Continue to videos even if images fail
            startVideoDeletion()
        }
    }

    private fun requestDeleteVideos() {
        try {
            val deleteRequest = MediaStore.createDeleteRequest(contentResolver, pendingVideoUris)
            startIntentSenderForResult(
                deleteRequest.intentSender,
                DELETE_VIDEOS_REQUEST_CODE,
                null, 0, 0, 0
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create video delete request", e)
            showDeletionSummary()
        }
    }

    private fun showDeletionSummary() {
        val totalDeleted = deletedImagesCount + deletedVideosCount
        val totalFiles = pendingImageUris.size + pendingVideoUris.size
        val message = if (totalDeleted == totalFiles) {
            "$totalDeleted file(s) deleted"
        } else {
            "$totalDeleted of $totalFiles file(s) deleted"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            DELETE_IMAGES_REQUEST_CODE -> {
                if (resultCode == Activity.RESULT_OK) {
                    deletedImagesCount = pendingImageUris.size
                    Log.d(TAG, "Deleted $deletedImagesCount images")
                }
                // Continue to videos if there are any
                if (videoFileNames.isNotEmpty()) {
                    startVideoDeletion()
                } else {
                    showDeletionSummary()
                }
            }
            DELETE_VIDEOS_REQUEST_CODE -> {
                if (resultCode == Activity.RESULT_OK) {
                    deletedVideosCount = pendingVideoUris.size
                    Log.d(TAG, "Deleted $deletedVideosCount videos")
                }
                showDeletionSummary()
            }
        }
    }

    private fun showError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            bytes < 1024 * 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
            else -> "${bytes / (1024 * 1024 * 1024)} GB"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceDiscovery.stopDiscovery()
    }

    // RecyclerView Adapter for services list
    private class ServiceAdapter(
        private val services: List<DiscoveredService>,
        private val onServiceClick: (DiscoveredService) -> Unit
    ) : RecyclerView.Adapter<ServiceAdapter.ViewHolder>() {

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val nameText: TextView = view.findViewById(android.R.id.text1)
            val addressText: TextView = view.findViewById(android.R.id.text2)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(android.R.layout.simple_list_item_2, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val service = services[position]
            holder.nameText.text = service.name
            holder.addressText.text = "${service.host.hostAddress}:${service.port}"
            holder.itemView.setOnClickListener { onServiceClick(service) }
        }

        override fun getItemCount() = services.size
    }
}
