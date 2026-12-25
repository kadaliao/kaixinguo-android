package com.kadaliao.kaixinguo.model

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateTest {
    private val phone = listOf("arm64-v8a", "armeabi-v7a", "armeabi")

    /** What GitHub says of a version, with an APK for each of abis. */
    private fun answer(version: String, abis: List<String> = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "universal"), sums: Boolean = true): String {
        val names = abis.map { "kai-xin-guo-$version-$it.apk" } + if (sums) listOf("kai-xin-guo-$version.sha256") else emptyList()
        val assets = names.map { JSONObject().put("name", it).put("browser_download_url", "https://dl/$it") }
        return JSONObject().put("tag_name", "v$version").put("body", "修好了播放").put("assets", JSONArray(assets)).toString()
    }

    /** An updater of 0.13.3 on a phone, and the GitHub it asks. */
    private inner class Fixture(scope: TestScope, val cache: File = tempDir(), version: String = "0.13.3") {
        var clock = 1_800_000_000_000L
        var answer: () -> String = { answer("0.14.0") }
        var apk = "the new version".toByteArray()
        var sum = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        val asked = ArrayList<String>()
        val updates = File(cache, "updates")
        val updater = Updater(scope.backgroundScope, cache, version, phone, StandardTestDispatcher(scope.testScheduler)) { clock }.also { u ->
            u.fetch = { url ->
                asked += url
                delay(100)
                if (url == LATEST_RELEASE) answer() else "0000  other.apk\n$sum  ${url.substringAfterLast('/').removeSuffix(".sha256")}-arm64-v8a.apk\n"
            }
            u.save = { url, file ->
                flow {
                    asked += url
                    file.writeBytes(apk)
                    emit(50)
                    delay(100)
                    emit(100)
                }
            }
        }

        /** The files left in cache/updates. */
        fun files() = updates.list().orEmpty().toList()
    }

    private fun TestScope.settle() {
        advanceTimeBy(1000)
        runCurrent()
    }

    @Test
    fun versionsCompareByNumber() {
        for ((a, b, newer) in listOf(
            Triple("0.13.3", "0.9.1", true),
            Triple("0.9.1", "0.13.3", false),
            Triple("0.13.10", "0.13.9", true),
            Triple("1.0", "0.99.99", true),
            Triple("0.14", "0.13.3", true),
            Triple("0.13.3", "0.13.3", false),
            Triple("0.14.0", "0.14", false),
            Triple("0.14", "0.14.0", false),
        )) assertEquals("$a after $b", newer, newerVersion(a, b))
    }

    /** The device takes the APK for the first of its processors that has one, else the one for all. */
    @Test
    fun picksTheApk() {
        fun apk(have: List<String>, abis: List<String>) = parseRelease(answer("0.14.0", have), abis).apk
        val all = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "universal")
        assertEquals("kai-xin-guo-0.14.0-arm64-v8a.apk", apk(all, phone))
        assertEquals("kai-xin-guo-0.14.0-armeabi-v7a.apk", apk(all, listOf("armeabi-v7a", "armeabi")))
        assertEquals("kai-xin-guo-0.14.0-armeabi-v7a.apk", apk(listOf("universal", "armeabi-v7a"), phone))
        assertEquals("kai-xin-guo-0.14.0-universal.apk", apk(all, listOf("riscv64")))
        assertEquals("", apk(listOf("x86_64"), phone))
        val r = parseRelease(answer("0.14.0"), phone)
        assertEquals("https://dl/kai-xin-guo-0.14.0-arm64-v8a.apk", r.apkUrl)
        assertEquals("https://dl/kai-xin-guo-0.14.0.sha256", r.sumsUrl)
    }

    /** What the answer lacks is empty; without a version, or not JSON at all, it is an error. */
    @Test
    fun answersWithPartsMissing() {
        assertEquals(Release("0.14.0", "", "", "", ""), parseRelease("""{"tag_name":"v0.14.0","body":null}""", phone))
        assertEquals("", parseRelease("""{"tag_name":"v0.14.0","assets":[{"name":"kai-xin-guo-0.14.0-arm64-v8a.apk"}]}""", phone).apk)
        for (bad in listOf("<html>请先登录 Wi-Fi</html>", "{}", """{"tag_name":"v../../0.14"}""", """{"tag_name":"nightly"}""")) {
            try {
                fail("read ${parseRelease(bad, phone)} from $bad")
            } catch (e: AppError) {
                assertTrue(e.message.startsWith("GitHub"))
            }
        }
    }

    @Test
    fun notesWithoutMarkdown() {
        val body = "修复了**没有画面**。\r\n\r\n## 修复\r\n\r\n- **低清晰度**　见 [说明](https://x/y)\r\n- 点 `重试`\r\n\r\n## 安装\r\n\r\n下载 APK\r\n"
        assertEquals("修复了没有画面。\n\n修复\n\n• 低清晰度　见 说明\n• 点 重试", plainNotes(body))
    }

    @Test
    fun checksums() {
        val sums = "AB12  a.apk\ncd34 *b.apk\n"
        assertEquals("ab12", checksumOf("a.apk", sums))
        assertEquals("cd34", checksumOf("b.apk", sums))
        assertNull(checksumOf("c.apk", sums))
    }

    /** By itself the app looks once a day, over launches too, and what it found stays known. */
    @Test
    fun looksOnceADay() = runTest {
        val f = Fixture(this)
        f.updater.checkDaily()
        f.updater.checkDaily()
        settle()
        assertEquals(listOf(LATEST_RELEASE), f.asked)
        assertEquals("0.14.0", f.updater.release?.version)

        f.clock += CHECK_EVERY_MS - 1
        f.updater.checkDaily()
        settle()
        assertEquals(1, f.asked.size)

        f.updater.flush()
        val next = Fixture(this, f.cache)
        assertEquals("0.14.0", next.updater.release?.version)
        next.clock = f.clock
        next.updater.checkDaily()
        settle()
        assertEquals("looked again within the day", emptyList<String>(), next.asked)
        next.clock += 1
        next.updater.checkDaily()
        settle()
        assertEquals(1, next.asked.size)

        // A clock set back does not stop it from looking.
        next.clock -= 10 * CHECK_EVERY_MS
        next.updater.checkDaily()
        settle()
        assertEquals(2, next.asked.size)

        // Once the new version runs, it is new no more.
        next.updater.flush()
        assertNull(Fixture(this, f.cache, version = "0.14.0").updater.release)
    }

    /** The app's own look fails quietly, and waits for the next day; the viewer's says why, and may be made at once. */
    @Test
    fun onlyTheViewersCheckSaysWhyItFailed() = runTest {
        val f = Fixture(this)
        f.answer = { throw IOException("no route") }
        f.updater.checkDaily()
        assertTrue(f.updater.checking)
        settle()
        assertFalse(f.updater.checking)
        assertEquals(UpdateStep.Idle, f.updater.step)

        f.updater.check()
        f.updater.check() // a second tap while it looks
        settle()
        assertEquals(2, f.asked.size)
        assertEquals(UpdateStep.Failed("连不上 GitHub，请检查网络后重试"), f.updater.step)

        f.answer = { answer("0.13.3") }
        f.updater.check()
        settle()
        assertEquals(UpdateStep.Latest, f.updater.step)
        assertNull(f.updater.release)
    }

    /** A failed look keeps the new version found before. */
    @Test
    fun aFailedLookKeepsWhatWasFound() = runTest {
        val f = Fixture(this)
        f.updater.checkDaily()
        settle()
        f.clock += CHECK_EVERY_MS
        f.answer = { throw IOException("no route") }
        f.updater.checkDaily()
        settle()
        assertEquals("0.14.0", f.updater.release?.version)
        assertEquals(UpdateStep.Idle, f.updater.step)
    }

    /** Nothing is downloaded until the viewer asks, and then once; the APK is there for the next launch too. */
    @Test
    fun downloads() = runTest {
        val f = Fixture(this)
        f.updater.download()
        assertEquals("downloading nothing", UpdateStep.Idle, f.updater.step)
        f.updater.check()
        settle()
        assertEquals(1, f.asked.size)

        f.updater.download()
        f.updater.download() // a second tap
        assertEquals(UpdateStep.Downloading(0), f.updater.step)
        runCurrent()
        assertEquals(UpdateStep.Downloading(50), f.updater.step)
        f.updater.check() // the download goes on
        settle()
        val apk = File(f.updates, "kai-xin-guo-0.14.0-arm64-v8a.apk")
        assertEquals(UpdateStep.Ready(apk), f.updater.step)
        assertEquals("the new version", apk.readText())
        assertEquals(apk, f.updater.apk())
        assertEquals(listOf(LATEST_RELEASE, "https://dl/${apk.name}", "https://dl/kai-xin-guo-0.14.0.sha256"), f.asked)
        assertEquals(listOf(apk.name), f.files())

        // The next launch has it, without the leftovers of a download cut short.
        f.updater.flush()
        File(f.updates, "part-1.apk").writeText("half")
        val next = Fixture(this, f.cache)
        assertEquals(UpdateStep.Ready(apk), next.updater.step)
        assertEquals(listOf(apk.name), next.files())

        // The system may clear the cache: it is to be downloaded again.
        apk.delete()
        assertNull(next.updater.apk())
        assertEquals(UpdateStep.Idle, next.updater.step)

        // The version installed, its APK goes.
        apk.writeText("the new version")
        val updated = Fixture(this, f.cache, version = "0.14.0")
        assertEquals(UpdateStep.Idle, updated.updater.step)
        assertEquals(emptyList<String>(), updated.files())
    }

    /** A download stopped halfway leaves nothing behind, and can start again. */
    @Test
    fun cancels() = runTest {
        val f = Fixture(this)
        f.updater.check()
        settle()
        val save = f.updater.save
        f.updater.save = { _, file ->
            flow {
                file.writeText("half")
                emit(50)
                awaitCancellation()
            }
        }
        f.updater.download()
        runCurrent()
        assertEquals(1, f.files().size)
        f.updater.cancel()
        assertEquals(UpdateStep.Idle, f.updater.step)
        runCurrent()
        assertEquals(emptyList<String>(), f.files())
        assertEquals(UpdateStep.Idle, f.updater.step)

        f.updater.save = save
        f.updater.download()
        settle()
        assertTrue("${f.updater.step}", f.updater.step is UpdateStep.Ready)
    }

    /** An APK that came broken, or that the system would refuse, is deleted, and the viewer told why. */
    @Test
    fun refusesWhatDoesNotCheck() = runTest {
        val f = Fixture(this)
        f.updater.check()
        settle()
        suspend fun fails(message: String) {
            f.updater.download()
            settle()
            assertEquals(UpdateStep.Failed(message), f.updater.step)
            assertEquals(emptyList<String>(), f.files())
        }

        val whole = f.apk
        f.apk = "half of it".toByteArray()
        fails("下载的安装包和发布的不一致，请重试")

        f.apk = whole
        f.updater.inspect = { "签名不同" }
        fails("签名不同")

        val save = f.updater.save
        f.updater.save = { _, _ -> flow { throw IOException("reset") } }
        fails("下载没有完成，请检查网络和存储空间后重试")

        f.updater.save = save
        f.updater.inspect = { null }
        f.updater.download()
        settle()
        assertTrue("${f.updater.step}", f.updater.step is UpdateStep.Ready)
    }

    /** A release without this device's APK, or without checksums, can't be installed from here. */
    @Test
    fun releasesThatCantBeInstalled() = runTest {
        for ((answer, message) in mapOf(
            answer("0.14.0", abis = listOf("x86_64")) to "这个版本没有适合这台设备的安装包",
            answer("0.14.0", sums = false) to "这个版本缺少校验文件，没法确认安装包是否完整",
        )) {
            val f = Fixture(this)
            f.answer = { answer }
            f.updater.check()
            settle()
            f.updater.download()
            settle()
            assertEquals(UpdateStep.Failed(message), f.updater.step)
            assertEquals(emptyList<String>(), f.files())
        }
    }

    private var server: HttpServer? = null

    @After
    fun stop() {
        server?.stop(0)
    }

    /** The real download follows GitHub's redirect to its files, says how far it is, and fails on an error page. */
    @Test
    fun overHttp() = runTest {
        val bytes = ByteArray(300_000) { it.toByte() }
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { x ->
            when (x.requestURI.path) {
                "/apk" -> {
                    x.responseHeaders.add("Location", "/file")
                    x.sendResponseHeaders(302, -1)
                }
                "/file" -> {
                    x.sendResponseHeaders(200, bytes.size.toLong())
                    x.responseBody.write(bytes)
                }
                "/agent" -> {
                    val agent = x.requestHeaders.getFirst("User-Agent").toByteArray()
                    x.sendResponseHeaders(200, agent.size.toLong())
                    x.responseBody.write(agent)
                }
                else -> x.sendResponseHeaders(if (x.requestURI.path == "/limited") 403 else 404, -1)
            }
            x.close()
        }
        srv.start()
        server = srv
        val url = "http://127.0.0.1:${srv.address.port}"
        val file = File(tempDir(), "a.apk")
        val said = downloadTo("$url/apk", file).toList()
        assertEquals(100, said.last())
        assertEquals(said.sorted(), said)
        assertTrue(bytes.contentEquals(file.readBytes()))
        assertEquals("kaixinguo-android", fetchText("$url/agent"))
        assertEquals("GitHub 暂时限制了请求，请稍后再试", attempt { fetchText("$url/limited") }.exceptionOrNull()?.message)
        assertEquals("GitHub 返回了 HTTP 404，请稍后再试", attempt { downloadTo("$url/gone", file).toList() }.exceptionOrNull()?.message)
    }
}
