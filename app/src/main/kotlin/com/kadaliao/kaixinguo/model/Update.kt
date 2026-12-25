package com.kadaliao.kaixinguo.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Where the viewer gets a version by hand, when the app can't. */
const val DOWNLOAD_PAGE = "https://github.com/kadaliao/kaixinguo-android/releases/latest"

/** What GitHub says of the newest version; drafts and prereleases don't count. */
internal const val LATEST_RELEASE = "https://api.github.com/repos/kadaliao/kaixinguo-android/releases/latest"

/** How long the app waits before it looks for a new version by itself again. */
const val CHECK_EVERY_MS = 24 * 60 * 60 * 1000L

/** Release is a version on GitHub. */
data class Release(
    val version: String,
    /** What it changed, as plain text. */
    val notes: String,
    /** The name of the APK this device takes; empty when it has none. */
    val apk: String,
    val apkUrl: String,
    /** Where its APKs' checksums are; empty without them. */
    val sumsUrl: String,
)

/**
 * Reads GitHub's description of a release, and picks the APK for the first
 * of `abis`, the processors the device runs code for, that has one; the
 * universal APK when none does. docs/releasing.md names the files.
 */
fun parseRelease(text: String, abis: List<String>): Release {
    val o = try {
        JSONObject(text)
    } catch (e: JSONException) {
        throw AppError("GitHub 返回的内容不对，请稍后再试")
    }
    // The version goes into a file's name, so it is numbers and dots or nothing.
    val version = o.optString("tag_name").removePrefix("v")
    if (!version.matches(Regex("""\d+(\.\d+)*"""))) throw AppError("GitHub 上没有找到新版本的信息")
    val assets = o.optJSONArray("assets") ?: JSONArray()
    val urls = (0 until assets.length()).mapNotNull(assets::optJSONObject)
        .associate { it.optString("name") to it.optString("browser_download_url") }
    val apk = (abis + "universal").map { "kai-xin-guo-$version-$it.apk" }.firstOrNull { !urls[it].isNullOrEmpty() }.orEmpty()
    return Release(
        version,
        notes = if (o.isNull("body")) "" else plainNotes(o.optString("body")),
        apk = apk,
        apkUrl = urls[apk].orEmpty(),
        sumsUrl = urls["kai-xin-guo-$version.sha256"].orEmpty(),
    )
}

/** What a release's notes say changed, without their Markdown, nor how to install it by hand, which comes after. */
internal fun plainNotes(body: String): String =
    body.lines().takeWhile { !it.startsWith("## 安装") }.joinToString("\n") { line ->
        line.replace(Regex("^#+ +"), "")
            .replace(Regex("^( *)[-*] +"), "$1• ")
            .replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "$1")
            .replace("**", "").replace("`", "")
    }.replace(Regex("\n{3,}"), "\n\n").trim()

/** Whether version a comes after b, number by number: 0.13 comes after 0.9. */
fun newerVersion(a: String, b: String): Boolean {
    fun numbers(v: String) = v.split('.').map { n -> n.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
    val x = numbers(a)
    val y = numbers(b)
    for (i in 0 until maxOf(x.size, y.size)) {
        val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
        if (d != 0) return d > 0
    }
    return false
}

/** The SHA-256 of the file called name, in the lines `shasum` wrote; null when none is its. */
internal fun checksumOf(name: String, sums: String): String? =
    sums.lineSequence().map { it.trim().split(Regex(" +\\*?"), limit = 2) }
        .firstOrNull { it.size == 2 && it[1] == name }?.first()?.lowercase()

private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { s ->
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Opens url, which answered 200; an answer of anything else is thrown. */
private fun connect(url: String): HttpURLConnection {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        // GitHub wants a name, and Android's own would tell it the phone's model.
        c.setRequestProperty("User-Agent", "kaixinguo-android")
        when (val code = c.responseCode) {
            200 -> return c
            403, 429 -> throw AppError("GitHub 暂时限制了请求，请稍后再试")
            else -> throw AppError("GitHub 返回了 HTTP $code，请稍后再试")
        }
    } catch (e: Exception) {
        c.disconnect()
        throw e
    }
}

/** The text at url. */
internal suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
    val c = connect(url)
    try {
        c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}

/** Downloads url to file, saying how much of it came, in percent. */
internal fun downloadTo(url: String, file: File): Flow<Int> = flow {
    val c = connect(url)
    try {
        val total = c.contentLengthLong
        var got = 0L
        var said = 0
        c.inputStream.use { input ->
            file.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    got += n
                    val percent = if (total > 0) (got * 100 / total).toInt() else 0
                    if (percent != said) emit(percent)
                    said = percent
                }
            }
        }
        if (got < total) throw IOException("got $got of $total bytes")
    } finally {
        c.disconnect()
    }
}.flowOn(Dispatchers.IO).conflate()

/** UpdateStep is how far the app is with an update. */
sealed interface UpdateStep {
    data object Idle : UpdateStep

    /** The version running is the newest. */
    data object Latest : UpdateStep
    data class Downloading(val percent: Int) : UpdateStep

    /** The new version's APK is here, checked, for the system to install. */
    data class Ready(val apk: File) : UpdateStep
    data class Failed(val message: String) : UpdateStep
}

/** When the app last looked for a new version, and what GitHub answered the last time it did. */
private data class LastCheck(val at: Long = 0, val answer: String = "")

/**
 * Updater finds the app's new versions on GitHub, and downloads one when the
 * viewer asks. The system installs it, and asks the viewer first. It belongs
 * to the main thread, as the model does.
 */
class Updater(
    private val scope: CoroutineScope,
    cacheDir: File,
    /** The version running, as 0.13.3. */
    val version: String,
    /** The processors the device runs code for, the best first. */
    private val abis: List<String>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** The APKs, in the cache for the system to clear when it runs short of space. */
    private val dir = File(cacheDir, "updates")

    /** Kept over launches, so a new version found yesterday still shows today. */
    private val store = JSONFile(
        File(cacheDir, "update.json"),
        encode = { c: LastCheck -> JSONObject().put("checked", c.at).put("answer", c.answer).toString() },
        decode = { text -> JSONObject(text).let { LastCheck(it.optLong("checked"), it.optString("answer")) } },
    )
    private var last = store.load() ?: LastCheck()

    /** The newest version, when it is newer than the one running; null when none is known. */
    var release by mutableStateOf(attempt { parseRelease(last.answer, abis) }.getOrNull()?.takeIf(::isNew))
        private set
    var checking by mutableStateOf(false)
        private set
    var step by mutableStateOf(downloaded() ?: UpdateStep.Idle)
        private set
    private var downloading: Job? = null

    /** The text at a URL, and the download of one to a file, in percent; the tests' need no network. */
    var fetch: suspend (String) -> String = ::fetchText
    var save: (String, File) -> Flow<Int> = ::downloadTo

    /** Why the system can't install an APK over this app; null when it can. */
    var inspect: (File) -> String? = { null }

    init {
        // The APK of the version now running goes, and what a download cut short left.
        val keep = (step as? UpdateStep.Ready)?.apk
        dir.listFiles()?.forEach { if (it != keep) it.delete() }
    }

    private fun isNew(r: Release) = newerVersion(r.version, version)

    /** The new version's APK, when it is here from before: a file has the APK's name only once it is checked. */
    private fun downloaded(): UpdateStep? = release?.let { File(dir, it.apk) }?.takeIf { it.isFile }?.let(UpdateStep::Ready)

    /** Looks for a new version, as the viewer asks. */
    fun check() = look(quiet = false)

    /** Looks for a new version as the app opens, at most once a day, and says nothing when it can't. */
    fun checkDaily() {
        if (now() - last.at !in 0 until CHECK_EVERY_MS) look(quiet = true)
    }

    private fun look(quiet: Boolean) {
        if (checking || step is UpdateStep.Downloading) return
        checking = true
        if (step is UpdateStep.Failed) step = UpdateStep.Idle
        remember(LastCheck(now(), last.answer))
        scope.launch {
            val got = attempt {
                val answer = fetch(LATEST_RELEASE)
                parseRelease(answer, abis) to answer
            }
            checking = false
            if (step is UpdateStep.Downloading) return@launch // it goes on with the version it began with
            got.onSuccess { (r, answer) ->
                remember(last.copy(answer = answer))
                release = r.takeIf(::isNew)
                step = if (release == null) UpdateStep.Latest else downloaded() ?: UpdateStep.Idle
            }.onFailure {
                debugLog { "update: $it" }
                if (!quiet) step = UpdateStep.Failed(if (it is IOException) "连不上 GitHub，请检查网络后重试" else friendly(it))
            }
        }
    }

    private fun remember(c: LastCheck) {
        last = c
        store.save(c)
    }

    /** Waits until the last check is on disk, as the app goes to the background. */
    fun flush() = store.flush()

    /** Downloads the new version, unless it is here or on its way. */
    fun download() {
        val r = release ?: return
        if (step is UpdateStep.Downloading || step is UpdateStep.Ready) return
        step = UpdateStep.Downloading(0)
        downloading = scope.launch {
            attempt { fetchApk(r) }
                .onSuccess { step = UpdateStep.Ready(it) }
                .onFailure {
                    debugLog { "update: $it" }
                    step = UpdateStep.Failed(if (it is IOException) "下载没有完成，请检查网络和存储空间后重试" else friendly(it))
                }
        }
    }

    /** Stops the download; what came of it goes. */
    fun cancel() {
        if (step !is UpdateStep.Downloading) return
        downloading?.cancel()
        step = UpdateStep.Idle
    }

    /** The APK to install; null when the system has cleared it from the cache since, and it is to be downloaded again. */
    fun apk(): File? {
        val apk = (step as? UpdateStep.Ready)?.apk ?: return null
        if (apk.isFile) return apk
        step = UpdateStep.Idle
        return null
    }

    /** Downloads the version's APK and checks that it came whole and installs over this app. */
    private suspend fun fetchApk(r: Release): File {
        if (r.apk.isEmpty()) throw AppError("这个版本没有适合这台设备的安装包")
        // A name of its own: a download the viewer stopped may still be writing to its file for a moment.
        val part = withContext(io) {
            dir.deleteRecursively()
            dir.mkdirs()
            File.createTempFile("part-", ".apk", dir)
        }
        try {
            save(r.apkUrl, part).collect { step = UpdateStep.Downloading(it) }
            val sum = if (r.sumsUrl.isEmpty()) null else checksumOf(r.apk, fetch(r.sumsUrl))
            if (sum == null) throw AppError("这个版本缺少校验文件，没法确认安装包是否完整")
            return withContext(io) {
                if (sha256(part) != sum) throw AppError("下载的安装包和发布的不一致，请重试")
                inspect(part)?.let { throw AppError(it) }
                File(dir, r.apk).also { if (!part.renameTo(it)) throw IOException("can't rename ${part.name}") }
            }
        } finally {
            part.delete() // no longer there once it has the APK's name
        }
    }
}
