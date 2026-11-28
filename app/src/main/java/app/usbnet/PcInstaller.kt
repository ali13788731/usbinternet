package app.usbnet

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The Windows installer is packed inside this APK (assets/pc/CableNet-Setup.exe, put there by the CI build).
 * From here it can be saved anywhere with the file manager, or sent through any app (Telegram, Eitaa, Bale,
 * Bluetooth, e-mail...) so that the user can open it on the computer.
 */
object PcInstaller {
    private const val ASSET_DIR = "pc"
    private val EXE = Brand.PC_INSTALLER_NAME
    private const val ZIP = "CableNet-Setup.zip"

    const val MIME_EXE = "application/octet-stream"
    const val MIME_ZIP = "application/zip"

    /** True when this build carries the installer (local builds without the CI step do not). */
    fun isEmbedded(ctx: Context): Boolean = try {
        ctx.assets.list(ASSET_DIR)?.contains(EXE) == true
    } catch (e: Exception) {
        false
    }

    private fun shareDir(ctx: Context): File = File(ctx.cacheDir, "share").apply { mkdirs() }

    private fun openAsset(ctx: Context) = ctx.assets.open("$ASSET_DIR/$EXE")

    /** Copies the installer into the app cache (needed to hand it to another app). */
    fun prepareExe(ctx: Context): File {
        val f = File(shareDir(ctx), EXE)
        openAsset(ctx).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        return f
    }

    /** Same installer inside a .zip: some apps (e-mail, some messengers) refuse to send .exe files. */
    fun prepareZip(ctx: Context): File {
        val f = File(shareDir(ctx), ZIP)
        ZipOutputStream(f.outputStream().buffered()).use { z ->
            z.putNextEntry(ZipEntry(EXE))
            openAsset(ctx).use { it.copyTo(z) }
            z.closeEntry()
        }
        return f
    }

    /** Writes the installer to a file the user created through the system file picker. */
    fun saveTo(ctx: Context, uri: Uri): Boolean = try {
        val out = ctx.contentResolver.openOutputStream(uri) ?: return false
        out.use { o -> openAsset(ctx).use { it.copyTo(o) } }
        true
    } catch (e: Exception) {
        false
    }

    /** Opens the system share sheet (Telegram, Eitaa, Bale, Bluetooth, e-mail...) for the prepared file. */
    fun send(ctx: Context, file: File, mime: String, chooserTitle: String): Boolean {
        return try {
            val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            safeStart(ctx, Intent.createChooser(send, chooserTitle).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            false
        }
    }
}
