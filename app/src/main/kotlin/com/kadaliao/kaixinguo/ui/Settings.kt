package com.kadaliao.kaixinguo.ui

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.kadaliao.kaixinguo.installApk
import com.kadaliao.kaixinguo.mayInstall
import com.kadaliao.kaixinguo.mayInstallSettings
import com.kadaliao.kaixinguo.model.DOWNLOAD_PAGE
import com.kadaliao.kaixinguo.model.UpdateStep
import com.kadaliao.kaixinguo.openDownloadPage
import kotlinx.coroutines.launch

/**
 * SettingsDialog is the settings: the app's updates, and the signing
 * service playback falls back to when the built-in signing stops working.
 * Its buttons are the service's: leaving it while the service is being
 * checked saves nothing.
 */
@Composable
fun SettingsDialog(close: () -> Unit) {
    val model = LocalModel.current
    val form = remember { model.signerForm() }
    val scope = rememberCoroutineScope()
    val save = { scope.launch { if (form.save()) close() } }
    val urlError = form.urlError
    AlertDialog(
        onDismissRequest = close,
        title = { Text("设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                UpdateSection()
                Text("签名服务", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "红果改了签名校验时，内置签名可能暂时播不了。这时开心果会改用你部署的 openhongguo-signer 签名服务取播放地址，其他请求不经过它。不需要时留空。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = form.url,
                    onValueChange = form::editUrl,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("地址") },
                    placeholder = { Text("https://signer.example.com") },
                    singleLine = true,
                    isError = urlError.isNotEmpty(),
                    supportingText = if (urlError.isNotEmpty()) ({ Text(urlError) }) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                )
                OutlinedTextField(
                    value = form.token,
                    onValueChange = form::editToken,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Token") },
                    placeholder = { Text("签名服务没有设 token 时留空") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                )
                if (form.error.isNotEmpty()) {
                    Text(form.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { save() }, enabled = !form.checking && urlError.isEmpty()) {
                Text(
                    when {
                        form.checking -> "正在检查…"
                        form.unsure -> "仍然保存"
                        else -> "保存"
                    },
                )
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

/**
 * UpdateSection says which version runs, and gets the next: it looks for
 * one, downloads it, and opens the system's installer on it. A download goes
 * on without the settings; the installer opens by itself only over them.
 */
@Composable
private fun UpdateSection() {
    val updater = LocalModel.current.updater
    val context = LocalContext.current
    val release = updater.release
    val step = updater.step
    // The viewer waits here for the version to download, to install it.
    var waiting by remember { mutableStateOf(false) }
    var stuck by remember { mutableStateOf(false) } // the installer did not open
    val tv = isTv()
    var noBrowser by remember { mutableStateOf(tv) } // as TVs come, though some say they have one
    fun open() {
        updater.apk()?.let { stuck = !context.installApk(it) }
    }
    val allow = rememberLauncherForActivityResult(StartActivityForResult()) { if (context.mayInstall()) open() }
    fun install() {
        if (context.mayInstall()) return open()
        try {
            allow.launch(context.mayInstallSettings())
        } catch (e: ActivityNotFoundException) {
            open() // some TVs have no such page: the installer says what to do
        }
    }
    fun download() {
        waiting = true
        updater.download()
    }
    LaunchedEffect(step) {
        if (waiting && step is UpdateStep.Ready) {
            waiting = false
            install()
        }
    }
    val small = MaterialTheme.typography.bodySmall
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    Text("版本更新", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text(
        "当前版本 ${updater.version}" + when {
            release != null -> "，有新版本 ${release.version}"
            step == UpdateStep.Latest -> "，已经是最新版本"
            else -> ""
        },
        style = small,
        color = faint,
    )
    if (release != null) {
        Text("安装前系统会请你确认，第一次还要允许开心果安装应用。观看记录和收藏都会保留。", style = small, color = faint)
    }
    if (step is UpdateStep.Downloading) {
        Text("正在下载 ${step.percent}%", style = small, color = faint)
        LinearProgressIndicator(progress = { step.percent / 100f }, modifier = Modifier.fillMaxWidth())
    }
    val problem = if (stuck) "打不开系统的安装界面" else (step as? UpdateStep.Failed)?.message
    if (problem != null) Text(problem, style = small, color = MaterialTheme.colorScheme.error)
    // One button all along, so a TV remote's focus stays on it.
    val (label, press) = when {
        release == null -> (if (updater.checking) "正在检查…" else "检查更新") to updater::check
        step is UpdateStep.Downloading -> "取消下载" to updater::cancel
        step is UpdateStep.Ready -> "安装" to ::install
        step is UpdateStep.Failed -> "重试" to ::download
        else -> "下载并安装" to ::download
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = press) { Text(label) }
        if (problem != null && !noBrowser) TextButton(onClick = { noBrowser = !context.openDownloadPage() }) { Text("打开下载页") }
    }
    if (problem != null && noBrowser) Text("也可以在电脑或手机上打开 $DOWNLOAD_PAGE 下载安装包", style = small, color = faint)
    if (release != null && release.notes.isNotEmpty()) Text(release.notes, style = small)
}
