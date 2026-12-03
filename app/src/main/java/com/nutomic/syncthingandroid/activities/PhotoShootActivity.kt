package com.nutomic.syncthingandroid.activities

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.content.PermissionChecker
import androidx.lifecycle.lifecycleScope
import com.nutomic.syncthingandroid.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.nutomic.syncthingandroid.ui.theme.ApplicationTheme
import com.nutomic.syncthingandroid.ui.screens.photoshoot.PhotoShootIntroScreen
import com.nutomic.syncthingandroid.util.FileUtils
import com.nutomic.syncthingandroid.util.FileUtils.ExternalStorageDirType
import com.nutomic.syncthingandroid.util.PermissionUtil
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Syncthing Camera" activity host, ported from the legacy PhotoShootActivity.
 * The intro UI now lives in
 * [com.nutomic.syncthingandroid.ui.screens.photoshoot.PhotoShootIntroScreen].
 */
class PhotoShootActivity : ComponentActivity() {

    private var lastPhotoUri: Uri? by androidx.compose.runtime.mutableStateOf(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Check if required camera hardware is present.
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            android.widget.Toast.makeText(
                this, getString(R.string.photo_shoot_intro_no_camera), android.widget.Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }

        // Check if user granted permissions before and consented to use this feature.
        val prefEnableSyncthingCamera =
            com.nutomic.syncthingandroid.util.PreferenceManager.getDefaultSharedPreferences(this)
                .getBoolean(com.nutomic.syncthingandroid.service.Constants.PREF_ENABLE_SYNCTHING_CAMERA, false)
        // Pictures go to the app-specific Android/media directory, which needs no storage
        // permission since Android 10; only the legacy path on older releases does.
        val needsStoragePermission =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !PermissionUtil.haveStoragePermission(this)
        val haveRequiredPermissions = !needsStoragePermission && haveCameraPermission()
        if (prefEnableSyncthingCamera && haveRequiredPermissions) {
            // Take a shortcut and offer to take a picture instantly.
            openCameraIntent()
            return
        }

        setContent {
            ApplicationTheme {
                PhotoShootIntroScreen(
                    onGo = { openCameraIntent() },
                    onBack = { finish() },
                )
            }
        }
    }

    private fun haveCameraPermission(): Boolean =
        PermissionChecker.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PermissionChecker.PERMISSION_GRANTED

    private fun openCameraIntent() {
        val pictureIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (pictureIntent.resolveActivity(packageManager) == null) {
            Log.e(TAG, "This system does not support the ACTION_IMAGE_CAPTURE intent.")
            finish()
            return
        }

        // Create a file to store the image.
        val photoFile: File
        try {
            val created = createImageFile()
            if (created == null) {
                Log.e(TAG, "openCameraIntent: photoFile == null")
                return
            }
            photoFile = created
        } catch (ex: IOException) {
            Log.e(TAG, "Error occurred while creating the temp image file")
            return
        }

        val photoUri = FileProvider.getUriForFile(this, "$packageName.provider", photoFile)
        pictureIntent.putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
        lastPhotoUri = photoUri

        cameraLauncher.launch(pictureIntent)
    }

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = lastPhotoUri
        lastPhotoUri = null
        lifecycleScope.launch {
            val imageIsValid = if (result.resultCode == RESULT_OK && uri != null) {
                try {
                    withContext(Dispatchers.IO) { isPhotoDecodable(uri) }
                } catch (e: CancellationException) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteTemporaryPhoto(uri) }
                    throw e
                } catch (e: Exception) {
                    Log.d(TAG, "Camera result is not a decodable image.", e)
                    false
                }
            } else {
                false
            }

            if (imageIsValid) {
                android.widget.Toast.makeText(
                    this@PhotoShootActivity,
                    R.string.photo_shoot_take_picture_success,
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                finish()
            } else {
                if (uri != null) {
                    withContext(Dispatchers.IO) { deleteTemporaryPhoto(uri) }
                }
                android.widget.Toast.makeText(
                    this@PhotoShootActivity,
                    R.string.photo_shoot_take_picture_failure,
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** Reads the image header, then decodes a small bitmap to verify its pixel data. */
    private fun isPhotoDecodable(uri: Uri): Boolean {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        val boundsInput = contentResolver.openInputStream(uri) ?: return false
        boundsInput.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return false
        }

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > MAX_VALIDATION_DIMENSION ||
            bounds.outHeight / sampleSize > MAX_VALIDATION_DIMENSION
        ) {
            sampleSize *= 2
        }
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
        }
        val bitmap = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOptions)
        } ?: return false
        bitmap.recycle()
        return true
    }

    private fun deleteTemporaryPhoto(uri: Uri) {
        try {
            contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Delete temporary file FAILED", e)
        }
    }

    private fun createImageFile(): File? {
        val timeStamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.getDefault())
            .format(LocalDateTime.now())
        val imageFileName = "IMG_$timeStamp" + "_"
        val storageDir = FileUtils.getExternalFilesDir(this, ExternalStorageDirType.INT_MEDIA, Environment.DIRECTORY_PICTURES)
            ?: return null
        storageDir.mkdirs()
        return File.createTempFile(imageFileName, ".jpg", storageDir)
    }

    companion object {
        private const val TAG = "PhotoShootActivity"
        private const val MAX_VALIDATION_DIMENSION = 1024
    }
}
