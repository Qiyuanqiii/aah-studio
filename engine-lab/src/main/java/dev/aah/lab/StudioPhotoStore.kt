package dev.aah.lab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.roundToInt

/** Bound decoded memory even for panoramas. ImageDecoder applies EXIF orientation. */
internal fun studioPhotoSize(width: Int, height: Int): Pair<Int, Int> {
    require(width > 0 && height > 0 && width.toLong() * height <= 150_000_000)
    val scale = minOf(1.0, 2048.0 / maxOf(width, height))
    return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
}

/** The only durable state is a sanitized, app-private still. Never persist the picker URI. */
internal class StudioPhotoStore(private val directory: File) {
    private val file = File(directory, "studio-workspace.webp")

    fun load(): Bitmap? = if (file.exists()) decode(ImageDecoder.createSource(file)) else null

    fun importPhoto(context: Context, uri: Uri): Bitmap {
        require(uri.scheme == "content")
        val bitmap = decode(ImageDecoder.createSource(context.contentResolver, uri))
        replace { output ->
            check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, output))
        }
        return bitmap
    }

    private fun decode(source: ImageDecoder.Source): Bitmap =
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val (width, height) = studioPhotoSize(info.size.width, info.size.height)
            decoder.setTargetSize(width, height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }

    // A failed decode, encode or disk write must leave the previous wallpaper intact.
    internal fun replace(encode: (FileOutputStream) -> Unit) {
        val staging = File.createTempFile("studio-wallpaper-", ".tmp", directory)
        try {
            staging.outputStream().use { output ->
                encode(output)
                output.fd.sync()
            }
            Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } finally {
            staging.delete()
        }
    }

    fun clear() {
        Files.deleteIfExists(file.toPath())
    }
}
