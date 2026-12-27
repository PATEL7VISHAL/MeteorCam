package com.meteorcam.camera.gallery

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.meteorcam.session.model.GalleryLocation
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Publishes JPEGs into shared storage so the system gallery can show them.
 * The folder is created when the app starts, and again when a photo is saved.
 */
class GalleryStore(private val context: Context) {
    fun ensureFolder(relativePath: String): Boolean {
        val path = GalleryLocation.sanitize(relativePath)
        val rawReady = ensureOneFolder(rawFolder(path))
        return ensureOneFolder(path) && rawReady
    }

    fun rawFolder(relativePath: String): String = "${GalleryLocation.sanitize(relativePath)}/raw"

    private fun ensureOneFolder(path: String): Boolean {
        return try {
            val directory = File(Environment.getExternalStorageDirectory(), path)
            if (directory.isDirectory || directory.mkdirs()) true else reserveWithMediaStore(path)
        } catch (_: Exception) {
            false
        }
    }

    fun deletePublished(storedPath: String) {
        val slash = storedPath.lastIndexOf('/')
        if (slash <= 0) return
        val folder = storedPath.substring(0, slash).trimEnd('/')
        val name = storedPath.substring(slash + 1)
        val resolver = context.contentResolver
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        val relative = if (folder.endsWith("/")) folder else "$folder/"
        val removed = resolver.delete(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            selection,
            arrayOf(relative, name),
        )
        if (removed == 0) {
            resolver.delete(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, selection, arrayOf(folder, name))
        }
        val file = File(Environment.getExternalStorageDirectory(), "$folder/$name")
        if (file.isFile) file.delete()
    }

    fun publishVideo(relativePath: String, displayName: String, source: java.io.File): String? {
        if (!source.isFile || source.length() <= 0L) return null
        val path = GalleryLocation.sanitize(relativePath)
        ensureFolder(path)
        val resolver = context.contentResolver
        replaceExisting(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, path, displayName)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            } ?: return null
            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, published, null, null)
            "$path/$displayName"
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    fun publishRaw(relativePath: String, displayName: String, source: java.io.File): String? {
        if (!source.isFile || source.length() <= 0L) return null
        val path = rawFolder(relativePath)
        ensureOneFolder(path)
        val resolver = context.contentResolver
        replaceExisting(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, path, displayName)
        replaceExisting(MediaStore.Files.getContentUri("external"), path, displayName)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collections = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Files.getContentUri("external"),
        )
        for (collection in collections) {
            val uri = try {
                resolver.insert(collection, values)
            } catch (_: Exception) {
                null
            } ?: continue
            try {
                resolver.openOutputStream(uri)?.use { output ->
                    source.inputStream().use { input -> input.copyTo(output) }
                } ?: continue
                val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, published, null, null)
                return "$path/$displayName"
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
            }
        }
        return try {
            val dest = File(Environment.getExternalStorageDirectory(), "$path/$displayName")
            dest.parentFile?.mkdirs()
            source.copyTo(dest, overwrite = true)
            if (dest.isFile && dest.length() > 0L) "$path/$displayName" else null
        } catch (_: Exception) {
            null
        }
    }

    fun publishJpeg(relativePath: String, displayName: String, jpeg: ByteArray): String? {
        if (jpeg.isEmpty()) return null
        val path = GalleryLocation.sanitize(relativePath)
        ensureFolder(path)
        val resolver = context.contentResolver
        replaceExisting(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, path, displayName)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { output -> output.write(jpeg) }
                ?: return null
            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, published, null, null)
            "$path/$displayName"
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    private fun replaceExisting(collection: Uri, path: String, displayName: String) {
        val resolver = context.contentResolver
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        val relative = if (path.endsWith("/")) path else "$path/"
        resolver.delete(collection, selection, arrayOf(relative, displayName))
        resolver.delete(collection, selection, arrayOf(path.trimEnd('/'), displayName))
        val file = File(Environment.getExternalStorageDirectory(), "${path.trimEnd('/')}/$displayName")
        if (file.isFile) file.delete()
    }

    private fun reserveWithMediaStore(path: String): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, ".meteorcam-folder")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { output -> output.write(markerJpeg()) }
            true
        } catch (_: Exception) {
            false
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private fun markerJpeg(): ByteArray {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 40, stream)
                stream.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
