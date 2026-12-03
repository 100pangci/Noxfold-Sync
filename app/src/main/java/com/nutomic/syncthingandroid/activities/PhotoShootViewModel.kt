package com.nutomic.syncthingandroid.activities

import android.app.Application
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keeps photo validation alive across Activity configuration changes. */
class PhotoShootViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {

    private val photoOutcomeChannel = Channel<PhotoOutcome>(Channel.BUFFERED)
    val photoOutcomes = photoOutcomeChannel.receiveAsFlow()
    private var isHandlingCameraResult = false

    val isCameraFlowActive: Boolean
        get() = isHandlingCameraResult || savedStateHandle.get<String>(KEY_PENDING_PHOTO_URI) != null

    fun setPendingPhotoUri(uri: Uri) {
        savedStateHandle[KEY_PENDING_PHOTO_URI] = uri.toString()
    }

    fun onCameraResult(photoTaken: Boolean) {
        isHandlingCameraResult = true
        val uri = savedStateHandle.remove<String>(KEY_PENDING_PHOTO_URI)?.let(Uri::parse)
        viewModelScope.launch {
            val photoIsValid = if (photoTaken && uri != null) {
                try {
                    withContext(Dispatchers.IO) { isPhotoDecodable(uri) }
                } catch (e: CancellationException) {
                    // A cancelled validation must not remove a potentially valid photo.
                    throw e
                } catch (e: Exception) {
                    Log.d(TAG, "Camera result is not a decodable image.", e)
                    false
                }
            } else {
                false
            }

            if (photoIsValid) {
                photoOutcomeChannel.send(PhotoOutcome.Success)
            } else {
                if (uri != null) {
                    withContext(NonCancellable + Dispatchers.IO) { deleteTemporaryPhoto(uri) }
                }
                photoOutcomeChannel.send(PhotoOutcome.Failure)
            }
        }
    }

    fun onPhotoOutcomeHandled() {
        isHandlingCameraResult = false
    }

    /** Reads the image header, then decodes a small bitmap to verify its pixel data. */
    private fun isPhotoDecodable(uri: Uri): Boolean {
        val resolver = getApplication<Application>().contentResolver
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        val boundsInput = resolver.openInputStream(uri) ?: return false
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
        val bitmap = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOptions)
        } ?: return false
        bitmap.recycle()
        return true
    }

    private fun deleteTemporaryPhoto(uri: Uri) {
        try {
            getApplication<Application>().contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Delete temporary file FAILED", e)
        }
    }

    sealed interface PhotoOutcome {
        data object Success : PhotoOutcome
        data object Failure : PhotoOutcome
    }

    companion object {
        private const val TAG = "PhotoShootViewModel"
        private const val KEY_PENDING_PHOTO_URI = "pending_photo_uri"
        private const val MAX_VALIDATION_DIMENSION = 1024
    }
}
