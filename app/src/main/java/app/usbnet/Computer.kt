package app.usbnet

import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Starts the system download of the Windows installer. Returns false if no link is configured. */
fun downloadPcInstaller(ctx: Context): Boolean {
    if (Brand.PC_DOWNLOAD_URL.isEmpty()) return false
    return try {
        val req = DownloadManager.Request(Uri.parse(Brand.PC_DOWNLOAD_URL))
            .setTitle(Brand.PC_INSTALLER_NAME)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setMimeType("application/octet-stream")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, Brand.PC_INSTALLER_NAME)
        (ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
        true
    } catch (e: Exception) {
        openUrl(ctx, Brand.PC_DOWNLOAD_URL)
        true
    }
}

private class Req(val titleRes: Int, val subRes: Int, val url: String)

/** "Computer" part of the guide: download the Windows app and its prerequisites, then the steps. */
@Composable
fun ComputerSection() {
    val ctx = LocalContext.current
    val c = LocalAppColors.current
    val hasLink = Brand.PC_DOWNLOAD_URL.isNotEmpty()
    val embedded = remember { PcInstaller.isEmbedded(ctx) }
    val scope = rememberCoroutineScope()
    var showOptions by remember { mutableStateOf(false) }
    val toastSaved = stringResource(R.string.pc_saved)
    val toastSaveFail = stringResource(R.string.pc_save_fail)
    val toastSendFail = stringResource(R.string.pc_send_fail)
    val sendTitle = stringResource(R.string.pc_send_title)
    // System file picker: the user chooses the folder (Download, Documents, a flash drive...) and the file name.
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(PcInstaller.MIME_EXE)
    ) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { PcInstaller.saveTo(ctx, uri) }
            Toast.makeText(ctx, if (ok) toastSaved else toastSaveFail, Toast.LENGTH_LONG).show()
        }
    }
    fun sendFile(zip: Boolean) = scope.launch {
        val f = withContext(Dispatchers.IO) {
            try { if (zip) PcInstaller.prepareZip(ctx) else PcInstaller.prepareExe(ctx) } catch (e: Exception) { null }
        }
        val ok = f != null && PcInstaller.send(ctx, f, if (zip) PcInstaller.MIME_ZIP else PcInstaller.MIME_EXE, sendTitle)
        if (!ok) Toast.makeText(ctx, toastSendFail, Toast.LENGTH_LONG).show()
    }
    val toastStarted = stringResource(R.string.pc_dl_started)
    val toastCopied = stringResource(R.string.pc_link_copied)
    val shareText = stringResource(R.string.pc_share_text, Brand.PC_DOWNLOAD_URL)

    val reqs = listOf(
        Req(R.string.req_win_t, R.string.req_win_s, ""),
        Req(R.string.req_net_t, R.string.req_net_s, Brand.URL_DOTNET),
        Req(R.string.req_vc_t, R.string.req_vc_s, Brand.URL_VCREDIST),
        Req(R.string.req_usb_t, R.string.req_usb_s, Brand.URL_USB_DRIVER),
        Req(R.string.req_cable_t, R.string.req_cable_s, ""),
    )

    if (showOptions) {
        AppDialog(
            title = stringResource(R.string.pc_opt_title),
            onDismiss = { showOptions = false },
            icon = Ic.Download,
            primaryText = stringResource(R.string.pc_opt_send),
            onPrimary = { showOptions = false; sendFile(false) },
            secondaryText = stringResource(R.string.pc_opt_save),
            onSecondary = { showOptions = false; saveLauncher.launch(Brand.PC_INSTALLER_NAME) },
        ) {
            AppText(stringResource(R.string.pc_opt_body), size = 13.sp, color = c.muted, lineHeight = 20.sp)
            Spacer(Modifier.height(12.dp))
            GhostButton(
                text = stringResource(R.string.pc_opt_zip),
                onClick = { showOptions = false; sendFile(true) },
                modifier = Modifier.fillMaxWidth(),
                color = BrandBlue
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(Ic.Download, BrandBlue)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    AppText(stringResource(R.string.pc_dl_title), size = 17.sp, weight = FontWeight.Bold)
                    AppText(stringResource(if (embedded) R.string.pc_emb_sub else R.string.pc_dl_sub), size = 12.sp, color = c.muted, lineHeight = 17.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
            if (embedded) {
                PrimaryButton(
                    text = stringResource(R.string.pc_get_btn),
                    onClick = { showOptions = true },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                AppText(stringResource(R.string.pc_emb_tip), size = 12.sp, color = c.muted, lineHeight = 18.sp)
            } else {
                PrimaryButton(
                    text = stringResource(R.string.pc_dl_btn),
                    onClick = {
                        if (downloadPcInstaller(ctx)) Toast.makeText(ctx, toastStarted, Toast.LENGTH_LONG).show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = hasLink
                )
            }
            if (!hasLink) {
                if (!embedded) {
                Spacer(Modifier.height(8.dp))
                AppText(stringResource(R.string.pc_dl_soon), size = 12.sp, color = AccentAmber, lineHeight = 18.sp)
                }
            } else {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GhostButton(stringResource(R.string.pc_copy), {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("link", Brand.PC_DOWNLOAD_URL))
                        Toast.makeText(ctx, toastCopied, Toast.LENGTH_SHORT).show()
                    }, Modifier.weight(1f))
                    GhostButton(stringResource(R.string.pc_share), {
                        safeStart(
                            ctx,
                            Intent.createChooser(
                                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText),
                                null
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }, Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                AppText(stringResource(R.string.pc_dl_tip), size = 12.sp, color = c.muted, lineHeight = 18.sp)
            }
        }

        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(Ic.Computer, AccentCyan)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    AppText(stringResource(R.string.req_title), size = 17.sp, weight = FontWeight.Bold)
                    AppText(stringResource(R.string.req_sub), size = 12.sp, color = c.muted, lineHeight = 17.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            reqs.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        AppText(stringResource(r.titleRes), size = 14.sp, weight = FontWeight.SemiBold)
                        AppText(stringResource(r.subRes), size = 12.sp, color = c.muted, lineHeight = 17.sp)
                    }
                    if (r.url.isNotEmpty()) {
                        Spacer(Modifier.width(10.dp))
                        ChipButton(stringResource(R.string.req_get), true) { openUrl(ctx, r.url) }
                    }
                }
            }
            AppText(stringResource(R.string.req_note), size = 12.sp, color = c.muted, lineHeight = 18.sp)
        }

        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(Ic.Screen, BrandBlue)
                Spacer(Modifier.width(14.dp))
                AppText(stringResource(R.string.guide_pc_title), size = 17.sp, weight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            stringArrayResource(R.array.g_pc).forEachIndexed { i, text -> StepItem(i + 1, text) }
        }
    }
}
