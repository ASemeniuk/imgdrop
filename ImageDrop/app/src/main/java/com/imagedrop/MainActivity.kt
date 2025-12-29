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
        private const val DELETE_REQUEST_CODE = 1001
        private const val PERMISSION_REQUEST_CODE = 1002
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var serviceDiscovery: ServiceDiscovery
    private lateinit var fileUploader: FileUploader

    private var pendingFiles: List<FileInfo> = emptyList()
    private var discoveredServices: List<DiscoveredService> = emptyList()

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
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                        android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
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
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            deleteOriginalFiles()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(permission), PERMISSION_REQUEST_CODE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                deleteOriginalFiles()
            } else {
                Toast.makeText(this, "Permission denied - cannot delete files", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun findMediaStoreUriByName(fileName: String): Uri? {
        // Search MediaStore for a file with this name
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ?"
        val selectionArgs = arrayOf(fileName)

        try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    Log.d(TAG, "Found MediaStore ID $id for file $fileName")
                    return Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to find MediaStore URI for $fileName", e)
        }

        Log.w(TAG, "No MediaStore entry found for $fileName")
        return null
    }

    private fun deleteOriginalFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ - use MediaStore delete request (shows system dialog)
            // Find files by name in MediaStore (works around MIUI sharing copies)
            val mediaUris = pendingFiles.mapNotNull { fileInfo ->
                findMediaStoreUriByName(fileInfo.name)
            }

            if (mediaUris.isEmpty()) {
                Log.e(TAG, "No matching files found in MediaStore")
                Toast.makeText(this, "Cannot find original files to delete", Toast.LENGTH_LONG).show()
                finish()
                return
            }

            Log.d(TAG, "Found ${mediaUris.size} files to delete out of ${pendingFiles.size}")

            try {
                val deleteRequest = MediaStore.createDeleteRequest(contentResolver, mediaUris)
                startIntentSenderForResult(
                    deleteRequest.intentSender,
                    DELETE_REQUEST_CODE,
                    null, 0, 0, 0
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create delete request", e)
                Toast.makeText(this, "Could not delete files: ${e.message}", Toast.LENGTH_LONG).show()
                finish()
            }
        } else {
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
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == DELETE_REQUEST_CODE) {
            val message = if (resultCode == Activity.RESULT_OK) {
                "${pendingFiles.size} file(s) deleted"
            } else {
                "Files kept on device"
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            finish()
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
