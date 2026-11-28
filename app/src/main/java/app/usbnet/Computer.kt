package app.usbnet

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** True when this build contains the Windows installer (CI copies it to app/src/main/assets). */
fun hasPcInstaller(ctx: Context): Boolean = try {
    ctx.assets.list("")?.contains(Brand.PC_INSTALLER_NAME) == true
} catch (e: Exception) {
    false
}

/** Opens the system share sheet with the installer, so it can go to Telegram, Eitaa, Bale, e-mail... */
fun sharePcInstaller(ctx: Context): Boolean {
    return try {
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val f = File(dir, Brand.PC_INSTALLER_NAME)
        ctx.assets.open(Brand.PC_INSTALLER_NAME).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(Brand.PC_INSTALLER_NAME, uri)
        safeStart(ctx, Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        false
    }
}

private class Req(val titleRes: Int, val subRes: Int, val url: String)

/** "Computer" part of the guide: send/save the Windows installer, prerequisites, then the steps. */
@Composable
fun ComputerSection() {
    val ctx = LocalContext.current
    val c = LocalAppColors.current
    val scope = rememberCoroutineScope()
    val hasInstaller = hasPcInstaller(ctx)
    val toastSaved = stringResource(R.string.pc_saved)
    val toastFail = stringResource(R.string.pc_action_failed)

    // "Save as": the system file picker lets the user choose any folder (Downloads, a flash drive...). No permission needed.
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        val out = ctx.contentResolver.openOutputStream(uri) ?: return@withContext false
                        out.use { o -> ctx.assets.open(Brand.PC_INSTALLER_NAME).use { it.copyTo(o) } }
                        true
                    } catch (e: Exception) {
                        false
                    }
                }
                Toast.makeText(ctx, if (ok) toastSaved else toastFail, Toast.LENGTH_LONG).show()
            }
        }
    }

    val reqs = listOf(
        Req(R.string.req_win_t, R.string.req_win_s, ""),
        Req(R.string.req_net_t, R.string.req_net_s, Brand.URL_DOTNET),
        Req(R.string.req_vc_t, R.string.req_vc_s, Brand.URL_VCREDIST),
        Req(R.string.req_usb_t, R.string.req_usb_s, Brand.URL_USB_DRIVER),
        Req(R.string.req_cable_t, R.string.req_cable_s, ""),
    )

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(Ic.Download, BrandBlue)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    AppText(stringResource(R.string.pc_dl_title), size = 17.sp, weight = FontWeight.Bold)
                    AppText(stringResource(R.string.pc_dl_sub), size = 12.sp, color = c.muted, lineHeight = 17.sp)
                }
            }
            Spacer(Modifier.height(14.dp))
            PrimaryButton(
                text = stringResource(R.string.pc_send_btn),
                onClick = {
                    if (!sharePcInstaller(ctx)) Toast.makeText(ctx, toastFail, Toast.LENGTH_LONG).show()
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = hasInstaller
            )
            Spacer(Modifier.height(10.dp))
            GhostButton(
                text = stringResource(R.string.pc_save_btn),
                onClick = { if (hasInstaller) saveLauncher.launch(Brand.PC_INSTALLER_NAME) },
                modifier = Modifier.fillMaxWidth(),
                color = BrandBlue
            )
            Spacer(Modifier.height(10.dp))
            if (!hasInstaller) {
                AppText(stringResource(R.string.pc_dl_soon), size = 12.sp, color = AccentAmber, lineHeight = 18.sp)
            } else {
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
