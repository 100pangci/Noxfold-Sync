package com.nutomic.syncthingandroid.activities

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.FileProvider
import androidx.core.content.PermissionChecker
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nutomic.syncthingandroid.R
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * "Syncthing Camera" activity host, ported from the legacy PhotoShootActivity.
 * The intro UI now lives in
 * [com.nutomic.syncthingandroid.ui.screens.photoshoot.PhotoShootIntroScreen].
 */
class PhotoShootActivity : ComponentActivity() {

    private val photoShootViewModel: PhotoShootViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                photoShootViewModel.photoOutcomes.collect(::handlePhotoOutcome)
            }
        }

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
        if (photoShootViewModel.isCameraFlowActive) {
            return
        }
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
        pictureIntent.clipData = ClipData.newRawUri("photo", photoUri)
        pictureIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        photoShootViewModel.setPendingPhotoUri(photoUri)

        cameraLauncher.launch(pictureIntent)
    }

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        photoShootViewModel.onCameraResult(result.resultCode == RESULT_OK)
    }

    private fun handlePhotoOutcome(outcome: PhotoShootViewModel.PhotoOutcome) {
        photoShootViewModel.onPhotoOutcomeHandled()
        val message = when (outcome) {
            PhotoShootViewModel.PhotoOutcome.Success -> R.string.photo_shoot_take_picture_success
            PhotoShootViewModel.PhotoOutcome.Failure -> R.string.photo_shoot_take_picture_failure
        }
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
        if (outcome == PhotoShootViewModel.PhotoOutcome.Success) {
            finish()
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
    }
}
