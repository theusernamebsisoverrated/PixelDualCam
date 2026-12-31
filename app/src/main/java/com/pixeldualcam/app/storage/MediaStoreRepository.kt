package com.pixeldualcam.app.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MediaStoreRepository(private val context: Context) {

    private val fileTimestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    /**
     * Writes JPEG stills directly to DCIM/Camera via MediaStore.
     * On Google Pixel devices, Google Photos monitors DCIM/Camera and
     * automatically syncs new files to the cloud in the background.
     */
    fun saveBitmapToGooglePhotosFolder(bitmap: Bitmap, prefix: String = "PXL_DUAL"): Uri? {
        val name = "${prefix}_${fileTimestamp.format(Date())}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null

        return try {
            resolver.openOutputStream(uri)?.use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    /**
     * Creates a pending MediaStore Video entry in DCIM/Camera so MediaRecorder
     * writes directly to a Scoped Storage file descriptor that auto-syncs to Google Photos.
     */
    fun createPendingVideoUri(prefix: String = "PXL_DUAL_VID"): Uri? {
        val name = "${prefix}_${fileTimestamp.format(Date())}.mp4"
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
