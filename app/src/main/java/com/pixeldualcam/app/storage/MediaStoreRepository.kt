package com.pixeldualcam.app.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MediaStoreRepository(private val context: Context) {

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /**
     * Writes JPEG stills directly to DCIM/Camera via MediaStore.
     * On Google Pixel devices, Google Photos monitors DCIM/Camera and
     * automatically syncs new files to the cloud in the background.
     *
     * If [deviceOrientationDegrees] is non-zero (e.g. phone held in landscape),
     * rotates the bitmap so the saved JPEG is naturally upright in every gallery app.
     */
    fun saveBitmapToGooglePhotosFolder(
        bitmap: Bitmap,
        prefix: String = "PXL_DUAL",
        deviceOrientationDegrees: Int = 0
    ): Uri? {
        val outputBitmap = if (deviceOrientationDegrees % 360 != 0) {
            val matrix = Matrix().apply {
                // Physical clockwise rotation of device -> rotate image counter-clockwise to make upright
                postRotate(-deviceOrientationDegrees.toFloat())
            }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } else {
            bitmap
        }

        val name = "${prefix}_${timestamp()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: run {
                if (outputBitmap !== bitmap) outputBitmap.recycle()
                return null
            }

        return try {
            resolver.openOutputStream(uri)?.use { stream ->
                outputBitmap.compress(Bitmap.CompressFormat.JPEG, 96, stream)
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            null
        } finally {
            if (outputBitmap !== bitmap) {
                outputBitmap.recycle()
            }
        }
    }

    /**
     * Creates a pending MediaStore Video entry in DCIM/Camera so MediaRecorder
     * writes directly to a Scoped Storage file descriptor that auto-syncs to Google Photos.
     */
    fun createPendingVideoUri(prefix: String = "PXL_DUAL_VID"): Uri? {
        val name = "${prefix}_${timestamp()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
    }

    fun finalizePendingVideo(uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        context.contentResolver.update(uri, values, null, null)
    }

    fun deletePendingUri(uri: Uri) {
        context.contentResolver.delete(uri, null, null)
    }
}
