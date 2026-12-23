package top.colter.dynamic.qqbot

import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.MessageBatch
import top.colter.dynamic.core.data.MessageContent
import top.colter.dynamic.core.data.MessageTextRun
import top.colter.dynamic.core.data.MessageTextStyle

class QqBotMarkdownTest {
    private fun QqBotMarkdownMediaStore.Lease.image(path: java.nio.file.Path): String = prepareImage(path).url

    private val image = MessageContent.Image("", MediaRef("https://example.com/a(1).png", width = 200, height = 100))
    private val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13)

    @Test
    fun 普通文本单图音视频不走排版() {
        assertEquals(QqBotMessageFormat.NORMAL, QqBotConfig().messageFormat)
        for (item in listOf(image, MessageContent.Text("**普通文本**"), MessageContent.Video("", MediaRef("movie.mp4")),
            MessageContent.Audio("", MediaRef("voice.wav")))) {
            assertFalse(QqBotMarkdownRenderer.supports(MessageBatch(listOf(item))))
        }
        assertFalse(QqBotMarkdownRenderer.supports(MessageBatch(listOf(image, image, MessageContent.Video("", MediaRef("movie.mp4"))))))
    }

    @Test
    fun 仅结构化排版可以产生链接或标签() {
        val rich = MessageContent.Text.formatted(listOf(
            MessageTextRun("测试", MessageTextStyle.HEADING), MessageTextRun(" 发布动态", MessageTextStyle.HEADING),
            MessageTextRun("\n"), MessageTextRun("查看", MessageTextStyle.LINK, "https://example.org/x(a)"),
        ))
        val batch = MessageBatch(listOf(rich, image, MessageContent.Text("**外部** <qqbot-at-everyone /> <qqbot-cmd-input /> ![图](http://example.org)")))
        val rendered = QqBotMarkdownRenderer.render(MarkdownCandidate(batch, emptyList(), true)) { error("不应上传") }
        assertTrue(rendered.startsWith("## 测试 发布动态\n[查看](https://example.org/x%28a%29)\n![图片 #200px #100px](https://example.com/a%281%29.png)"))
        assertFalse("<qqbot-" in rendered || "**外部**" in rendered || "![图]" in rendered)
    }

    @Test
    fun 图片按显示宽度等比缩放且无完整尺寸时不猜测比例() {
        fun markup(width: Int?, height: Int?): String {
            val photo = image.copy(image = image.image.copy(width = width, height = height))
            val batch = MessageBatch(listOf(photo), "markdown")
            return QqBotMarkdownRenderer.render(MarkdownCandidate(batch, emptyList(), false)) { error("远程图片不应下载") }
                .substringBefore("](")
        }
        assertEquals("![图片 #600px #1067px", markup(1080, 1920))
        assertEquals("![图片 #600px #338px", markup(1920, 1080))
        assertEquals("![图片 #600px #1800px", markup(1080, 3240))
        assertEquals("![图片 #200px #100px", markup(200, 100))
        assertEquals("![图片 #600px #1px", markup(Int.MAX_VALUE, 1))
        assertEquals("![图片 #600px #600px", markup(Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals("![图片", markup(null, 1080))
        assertEquals("![图片", markup(0, 1080))
    }

    @Test
    fun GIF使用完整画布而不是局部首帧的尺寸() {
        // 320 × 240 的逻辑画布，首帧只更新从 (5, 5) 开始的 16 × 16 区域。
        val gif = java.util.HexFormat.of().parseHex(
            "4749463839614001f000800000ff00000000ff21f904000a000000" +
                "2c050005001000100000020e848fa9cbed0fa39cb4da8bb33e05003b",
        )
        val size = checkNotNull(MarkdownImage(gif).displaySize())
        assertEquals(320, size.width)
        assertEquals(240, size.height)
        assertEquals(null, MarkdownImage(gif.copyOf(12)).displaySize())
        val invalid = gif.copyOf().apply { fill(0, 6, 8) }
        assertEquals(null, MarkdownImage(invalid).displaySize())
    }

    @Test
    fun 旧素材可直接从不同编码的WebP头恢复宽高() {
        // 三个图像块都表示 320 × 240，扩展和无损格式存储宽高减一。
        fun header(tag: String, payload: ByteArray): MarkdownImage {
            val padded = if (payload.size % 2 == 0) payload else payload + 0.toByte()
            return MarkdownImage("RIFF".encodeToByteArray() + byteArrayOf((12 + padded.size).toByte(), 0, 0, 0) +
                "WEBP$tag".encodeToByteArray() + byteArrayOf(payload.size.toByte(), 0, 0, 0) + padded)
        }
        val images = listOf(
            header("VP8 ", byteArrayOf(0, 0, 0, -99, 1, 42, 64, 1, -16, 0)),
            header("VP8L", byteArrayOf(47, 63, -63, 59, 0)),
            header("VP8X", byteArrayOf(0, 0, 0, 0, 63, 1, 0, -17, 0, 0)),
        )
        for (photo in images) {
            val size = checkNotNull(photo.displaySize())
            assertEquals(320, size.width)
            assertEquals(240, size.height)
        }
        assertEquals(null, header("VP8X", byteArrayOf(0)).displaySize())
        assertEquals(null, MarkdownImage(png).displaySize())
    }

    @Test
    fun 图文之间按需换行并保留模板空行() {
        fun caption(text: String): String {
            val batch = MessageBatch(listOf(image, MessageContent.Text(text)))
            return QqBotMarkdownRenderer.render(MarkdownCandidate(batch, emptyList(), false)) { error("无需上传") }
                .substringAfterLast(')')
        }
        assertEquals("\n说明", caption("说明"))
        assertEquals("\n说明", caption("\n说明"))
        assertEquals("\n\n说明", caption("\n\n说明"))
    }

    @Test
    fun 过期及平台失效素材仅在下一次使用时替换() {
        val path = Files.createTempFile("qq-markdown-expiry", ".png")
        var clock = 10L
        val removed = mutableListOf<String>()
        var count = 0
        val media = QqBotMarkdownMediaStore("app", FakePluginDataStore(), {
            count++
            MarkdownResource("id$count", "qqbot-media://image/v1/$count", 300)
        }, { removed += it }, now = { clock })
        try {
            Files.write(path, png)
            media.Lease().use { it.image(path) }
            clock += 301
            assertTrue(removed.isEmpty())
            media.Lease().use { lease ->
                assertEquals("qqbot-media://image/v1/2", lease.image(path))
                lease.invalidate()
            }
            media.Lease().use { assertEquals("qqbot-media://image/v1/3", it.image(path)) }
            assertEquals(listOf("id1", "id2"), removed)
            Files.write(path, byteArrayOf(1, 2, 3))
            assertFails { media.Lease().use { it.image(path) } }
            assertEquals(3, count)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun 过期素材删除期间同图请求等待并共用换新结果() {
        val path = Files.createTempFile("qq-markdown-renew", ".png")
        val pool = Executors.newFixedThreadPool(2)
        val deleting = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val started = CountDownLatch(1)
        val uploads = AtomicInteger()
        var clock = 10L
        val store = QqBotMarkdownMediaStore("app", null, {
            val id = uploads.incrementAndGet().toString()
            MarkdownResource(id, "qqbot-media://image/v1/$id", 300)
        }, { id ->
            check(id == "1")
            deleting.countDown()
            check(resume.await(8, TimeUnit.SECONDS))
        }, capacity = 1, now = { clock })
        fun request() = store.Lease().use { it.image(path) }
        try {
            Files.write(path, png)
            assertEquals("qqbot-media://image/v1/1", request())
            clock += 301
            val owner = pool.submit<String> { request() }
            assertTrue(deleting.await(3, TimeUnit.SECONDS))
            val other = pool.submit<String> {
                started.countDown()
                request()
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { other.get(200, TimeUnit.MILLISECONDS) }
            resume.countDown()
            assertEquals("qqbot-media://image/v1/2", owner.get(3, TimeUnit.SECONDS))
            assertEquals("qqbot-media://image/v1/2", other.get(3, TimeUnit.SECONDS))
            assertEquals(2, uploads.get())
        } finally {
            resume.countDown()
            pool.shutdownNow()
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun 容量淘汰时不能复用正在删除的旧图() {
        val first = Files.createTempFile("qq-markdown-old", ".png")
        val second = Files.createTempFile("qq-markdown-new", ".png")
        var count = 0
        lateinit var store: QqBotMarkdownMediaStore
        store = QqBotMarkdownMediaStore("app", null, {
            val id = (++count).toString()
            MarkdownResource(id, "qqbot-media://image/v1/$id", 300)
        }, {
            assertFailsWith<IllegalStateException> { store.Lease().use { it.image(first) } }
        }, capacity = 1)
        try {
            Files.write(first, png)
            Files.write(second, png + 1.toByte())
            assertEquals("qqbot-media://image/v1/1", store.Lease().use { it.image(first) })
            assertEquals("qqbot-media://image/v1/2", store.Lease().use { it.image(second) })
            assertEquals(2, count)
        } finally {
            Files.deleteIfExists(first)
            Files.deleteIfExists(second)
        }
    }

    @Test
    fun 素材并发复用和跨重启恢复且不淘汰使用中的图片() {
        val data = FakePluginDataStore()
        val uploads = AtomicInteger()
        val deleted = mutableListOf<String>()
        fun store(account: String) = QqBotMarkdownMediaStore(account, data, {
            val id = uploads.incrementAndGet().toString()
            MarkdownResource(id, "qqbot-media://image/v1/$id", 1000)
        }, { deleted += it }, capacity = 1)
        val first = Files.createTempFile("qq-markdown-a", ".png")
        val second = Files.createTempFile("qq-markdown-b", ".png")
        try {
            Files.write(first, png)
            Files.write(second, png + byteArrayOf(1))
            val media = store("app1")
            val tasks = List(6) { CompletableFuture.supplyAsync { media.Lease().use { it.image(first) } } }
            assertEquals(1, tasks.map { it.join() }.distinct().size)
            assertEquals(1, uploads.get())
            val reloaded = store("app1")
            reloaded.Lease().use { lease ->
                assertEquals("qqbot-media://image/v1/1", lease.image(first))
                assertFails { reloaded.Lease().use { it.image(second) } }
                assertTrue(deleted.isEmpty())
            }
            reloaded.Lease().use { it.image(second) }
            assertEquals(listOf("1"), deleted)
            store("app2").Lease().use { it.image(second) }
            assertEquals(3, uploads.get())
        } finally {
            Files.deleteIfExists(first)
            Files.deleteIfExists(second)
        }
    }

    @Test
    fun 并发上传最多两张且缓存命中不被网络阻塞() {
        val paths = List(4) { i -> Files.createTempFile("qq-upload", ".png").also { Files.write(it, png + i.toByte()) } }
        val pool = Executors.newFixedThreadPool(6)
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val running = AtomicInteger()
        val max = AtomicInteger()
        val store = QqBotMarkdownMediaStore("app", null, {
            val id = calls.incrementAndGet()
            if (id != 1) {
                val active = running.incrementAndGet()
                max.updateAndGet { old -> maxOf(old, active) }
                started.countDown()
                check(release.await(8, TimeUnit.SECONDS))
                running.decrementAndGet()
            }
            MarkdownResource("$id", "qqbot-media://image/v1/$id", 300)
        }, { error("不应删除") })
        fun request(i: Int) = pool.submit<String> { store.Lease().use { it.image(paths[i]) } }
        try {
            val hit = request(0).get(3, TimeUnit.SECONDS)
            val tasks = listOf(1, 1, 2, 3).map(::request)
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertEquals(hit, request(0).get(3, TimeUnit.SECONDS))
            release.countDown()
            assertEquals(3, tasks.map { it.get(3, TimeUnit.SECONDS) }.distinct().size)
            assertEquals(4, calls.get())
            assertEquals(2, max.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
            paths.forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun 上传失败后释放容量并可重新上传() {
        val path = Files.createTempFile("qq-upload-retry", ".png")
        val calls = AtomicInteger()
        val store = QqBotMarkdownMediaStore("app", null, {
            if (calls.incrementAndGet() == 1) error("测试失败")
            MarkdownResource("ok", "qqbot-media://image/v1/ok", 300)
        }, { error("不应删除") }, capacity = 1)
        try {
            Files.write(path, png)
            store.Lease().use { lease ->
                assertFails { lease.image(path) }
                assertEquals("qqbot-media://image/v1/ok", lease.image(path))
            }
        } finally { Files.deleteIfExists(path) }
    }

    @Test
    fun 素材走独立上传协议且请求正文没有普通文本和富媒体字段() {
        val image = MarkdownImage(png)
        val http = FakeQqBotHttpTransport(postResponses = ArrayDeque(listOf(
            QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
            QqBotHttpResponse(200, """{"upload_id":"up","presigned_url":"https://example.myqcloud.com/test"}"""),
            QqBotHttpResponse(200, """{"image_id":"im1","url":"qqbot-media://image/v1/ref","ttl":86400}"""),
            QqBotHttpResponse(200, """{"id":"send1","ext_info":{"ref_idx":"idx"}}"""),
        )), deleteResponses = ArrayDeque(listOf(QqBotHttpResponse(200, "{}"))),
            putResponses = ArrayDeque(listOf(QqBotHttpResponse(200, "", "\"" + image.md5 + "\""))))
        val client = QqBotOpenApiClient(QqBotConfig(appId = "app", appSecret = "secret"), http)
        val resource = client.uploadMarkdownImage(image)
        assertTrue(http.posts[1].url.endsWith("/v2/media-images/prepare"))
        assertEquals("image/png", http.imageMime)
        assertEquals("https://example.myqcloud.com/test", http.puts.single().url)
        assertTrue(http.posts[2].url.endsWith("/v2/media-images/complete"))
        val receipt = client.sendMessage(QqBotOpenApiScope.User("user"), QqBotSendRequest(
            "![图片](" + resource.url + ")", 2, "incoming", 3, referenceMessageId = "reference"))
        assertEquals("idx", receipt.platformReferenceId)
        val body = Json.parseToJsonElement(http.posts.last().body).jsonObject
        assertEquals("2", body.getValue("msg_type").jsonPrimitive.content)
        assertFalse("content" in body || "media" in body)
        assertEquals("true", body.getValue("markdown").jsonObject.getValue("force_verify_image_resource").jsonPrimitive.content)
        assertEquals("3", body.getValue("msg_seq").jsonPrimitive.content)
        assertEquals("reference", body.getValue("message_reference").jsonObject.getValue("message_id").jsonPrimitive.content)
        client.deleteMarkdownImage(resource.id)
        assertTrue(http.deletes.single().url.endsWith("/v2/media-images/im1/delete"))
    }
}
