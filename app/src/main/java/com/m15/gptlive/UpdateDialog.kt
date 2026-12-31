package com.m15.gptlive

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun UpdateDialog() {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<ReadyUpdate?>(null) }
    LaunchedEffect(Unit) {
        pending = withContext(Dispatchers.IO) { AppUpdates.checkForUpdate(context.applicationContext) }
    }

    fun install() {
        val update = pending ?: return
        try {
            check(update.file.isFile)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", update.file)
            context.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            pending = null
        } catch (_: RuntimeException) {
            Toast.makeText(context, "Не удалось открыть APK. Перезапустите приложение.", Toast.LENGTH_LONG).show()
        }
    }

    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) install()
    }
    val update = pending ?: return
    AlertDialog(
        onDismissRequest = { pending = null },
        title = { Text("Версия ${update.version} скачана") },
        text = { Text("Установить обновление? Перевод прервётся. Android может попросить разрешить установку из этого источника.") },
        confirmButton = {
            TextButton(onClick = {
                if (context.packageManager.canRequestPackageInstalls()) install()
                else try {
                    settings.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")))
                } catch (_: RuntimeException) {
                    Toast.makeText(context, "Разрешите установку APK в настройках Android.", Toast.LENGTH_LONG).show()
                }
            }) { Text("Установить") }
        },
        dismissButton = { TextButton(onClick = { pending = null }) { Text("Позже") } }
    )
}
