package com.cinecam.app.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PendingVideo(val uri: Uri, val pfd: ParcelFileDescriptor)

/** Writes into DCIM/CineCam through MediaStore (no storage permission needed). */
object MediaSaver {
    private const val TAG = "CineCam"
    private const val DIR = "DCIM/CineCam"

    fun baseName(prefix: String): String =
        prefix + "_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private fun insert(ctx: Context, collection: Uri, name: String, mime: String): Uri? {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, DIR)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(collection, v)
    }

    private fun publish(ctx: Context, uri: Uri) {
        val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, v, null, null)
    }

    private val images: Uri get() = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val videos: Uri get() = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun saveJpeg(ctx: Context, name: String, bytes: ByteArray): Uri? {
        val uri = insert(ctx, images, "$name.jpg", "image/jpeg") ?: return null
        return try {
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            publish(ctx, uri)
            uri
        } catch (e: Exception) {
            Log.e(TAG, "JPEG save failed", e)
            ctx.contentResolver.delete(uri, null, null)
            null
        }
    }

    fun saveDng(
        ctx: Context, name: String, chars: CameraCharacteristics,
        result: TotalCaptureResult, image: Image, exifOrientation: Int,
    ): Uri? {
        val uri = insert(ctx, images, "$name.dng", "image/x-adobe-dng") ?: return null
        return try {
            ctx.contentResolver.openOutputStream(uri)!!.use { out ->
                DngCreator(chars, result).use { dng ->
                    dng.setOrientation(exifOrientation)
                    dng.writeImage(out, image)
                }
            }
            publish(ctx, uri)
            uri
        } catch (e: Exception) {
            Log.e(TAG, "DNG save failed", e)
            ctx.contentResolver.delete(uri, null, null)
            null
        }
    }

    fun createVideo(ctx: Context): PendingVideo? {
        val uri = insert(ctx, videos, baseName("VID") + ".mp4", "video/mp4") ?: return null
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")
        if (pfd == null) {
            ctx.contentResolver.delete(uri, null, null); return null
        }
        return PendingVideo(uri, pfd)
    }

    fun finishVideo(ctx: Context, p: PendingVideo, ok: Boolean): Uri? {
        runCatching { p.pfd.close() }
        return if (ok) {
            publish(ctx, p.uri); p.uri
        } else {
            ctx.contentResolver.delete(p.uri, null, null); null
        }
    }
}
