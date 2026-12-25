package com.kadaliao.kaixinguo

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.kadaliao.kaixinguo.model.DOWNLOAD_PAGE
import com.kadaliao.kaixinguo.model.debugLog
import java.io.File

/**
 * Why the system can't install apk over the app running; null when it can.
 * The system checks the same as it installs, but only says that it failed.
 */
@Suppress("DEPRECATION")
@SuppressLint("PackageManagerGetSignatures") // Android 9 reads an APK file's signers for this flag alone.
fun Context.apkProblem(apk: File): String? {
    val new = packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)
    val current = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
    val signers = new?.signatures?.toSet().orEmpty()
    return when {
        new == null || new.packageName != packageName -> "下载的文件不是开心果的安装包"
        signers.isEmpty() || signers != current.signatures?.toSet() ->
            "新版本的签名和现在装的开心果不同，不能覆盖安装。自己构建的开心果要用同一把密钥构建新版本"
        new.longVersionCode <= current.longVersionCode -> "下载的安装包不比现在的版本新"
        else -> null
    }
}

/** Whether the viewer lets the app ask the system to install others. */
fun Context.mayInstall(): Boolean = packageManager.canRequestPackageInstalls()

/** Where the viewer lets it. */
fun Context.mayInstallSettings() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))

/** Opens the system's installer on apk, which asks the viewer first; false when it does not open. */
fun Context.installApk(apk: File): Boolean = open {
    Intent(Intent.ACTION_VIEW)
        .setDataAndType(FileProvider.getUriForFile(this, "$packageName.updates", apk), "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

/** Opens the page to download the app from in the browser; false when there is none, as on most TVs. */
fun Context.openDownloadPage(): Boolean = open { Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD_PAGE)) }

private fun Context.open(intent: () -> Intent): Boolean =
    try {
        startActivity(intent())
        true
    } catch (e: ActivityNotFoundException) {
        debugLog { "open: $e" }
        false
    } catch (e: SecurityException) { // an activity some systems keep to themselves
        debugLog { "open: $e" }
        false
    }
