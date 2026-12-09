/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.attache.tmux

import android.content.ContentResolver
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.InputStream

/**
 * Something to send to `/tmp` on the host. It is opened only while it is
 * being sent, a chunk at a time, so a video of a few hundred MB never has
 * to fit in the phone's memory. [size] is -1 when the provider would not
 * say.
 */
class UploadSource(
    /** The file's name on the host, already made safe by [safeRemoteName]. */
    val remoteName: String,
    val size: Long,
    val open: () -> InputStream?,
)

/** A file the person picked on the phone, ready to show in the strip above
 * the input and then to upload. */
class PickedFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val mime: String?,
    val thumbnail: ImageBitmap?,
) {
    val isImage: Boolean get() = mime?.startsWith("image/") == true
    val isVideo: Boolean get() = mime?.startsWith("video/") == true

    fun source(resolver: ContentResolver) = UploadSource(safeRemoteName(name), size) { resolver.openInputStream(uri) }
}

/**
 * Reads a picked file's name, size and type, and a small picture of it
 * where there is one (photos and videos; many document providers too).
 * Reads from the provider, so call it off the main thread.
 */
fun describePickedFile(context: Context, uri: Uri): PickedFile {
    val resolver = context.contentResolver
    var name: String? = null
    var size = -1L
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val s = c.getColumnIndex(OpenableColumns.SIZE)
                if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
            }
        }
    }
    val mime = runCatching { resolver.getType(uri) }.getOrNull()
    val shownName = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
    return PickedFile(uri, shownName, size, mime, pickedThumbnail(context, uri, mime))
}

private fun pickedThumbnail(context: Context, uri: Uri, mime: String?): ImageBitmap? {
    val resolver = context.contentResolver
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        // Works for the photo picker's photos and videos and for any
        // document provider that offers thumbnails; throws for the rest.
        runCatching { resolver.loadThumbnail(uri, Size(THUMB_PX, THUMB_PX), null) }.getOrNull()?.let { return it.asImageBitmap() }
    }
    if (mime?.startsWith("image/") == true) {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / sample > THUMB_PX * 2 || bounds.outHeight / sample > THUMB_PX * 2) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }?.asImageBitmap()
        }.getOrNull()
    }
    if (mime?.startsWith("video/") == true) {
        return runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                retriever.frameAtTime?.asImageBitmap()
            } finally {
                retriever.release()
            }
        }.getOrNull()
    }
    return null
}

private const val THUMB_PX = 180

/**
 * The picked file's name as it can go on the host and then into a prompt:
 * the remote path is pasted into the agent's input as plain text, separated
 * from the next by a space, and goes into a single-quoted shell word on the
 * way there. So only letters and digits (any script: a Chinese name stays
 * readable), `.`, `_` and `-` are kept; everything else becomes `_`. The
 * extension is kept when the name is cut short, since agents go by it.
 */
fun safeRemoteName(name: String): String {
    val cleaned = buildString {
        for (ch in name.trim()) append(if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_')
    }.replace(Regex("_+"), "_").trimStart('.', '-')
    if (cleaned.isEmpty() || cleaned.all { it == '_' || it == '.' }) return "file"
    if (cleaned.length <= MAX_REMOTE_NAME) return cleaned
    val dot = cleaned.lastIndexOf('.')
    val ext = if (dot > 0 && cleaned.length - dot <= 12) cleaned.substring(dot) else ""
    return cleaned.take(MAX_REMOTE_NAME - ext.length) + ext
}

private const val MAX_REMOTE_NAME = 80

/** "1.2 MB" for a file in the strip; empty when the size is not known. */
fun formatPickedSize(bytes: Long): String = when {
    bytes < 0 -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}
