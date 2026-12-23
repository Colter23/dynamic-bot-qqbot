package top.colter.dynamic.qqbot

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Semaphore
import kotlinx.serialization.Serializable
import top.colter.dynamic.core.config.PluginDataStore
import top.colter.dynamic.core.tools.loggerFor

private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
private val logger = loggerFor<QqBotMarkdownMediaStore>()

internal data class PreparedMarkdownImage(val url: String, val size: MarkdownImageSize?)

internal class MarkdownImage(val bytes: ByteArray) {
    val format: String = when {
        bytes.size !in 12..MAX_IMAGE_BYTES -> error("QQ 素材图片大小无效")
        bytes.sliceArray(0..7).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)) -> "png"
        bytes[0] == (-1).toByte() && bytes[1] == (-40).toByte() && bytes[2] == (-1).toByte() -> "jpeg"
        bytes.decodeToString(0, 6) in setOf("GIF87a", "GIF89a") -> "gif"
        bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP" -> "webp"
        else -> error("QQ 素材仅支持 PNG、JPEG、GIF 和 WebP")
    }
    val mime = "image/$format"
    val md5 = QqBotFileHasher.md5(bytes)
    val sha1 = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
}

@Serializable
internal data class MarkdownResource(val id: String, val url: String, val ttl: Long) {
    init {
        require(id.isNotBlank() && url.matches(Regex("qqbot-media://image/v1/[A-Za-z0-9_+=./~-]+")) && ttl > 0)
    }
}

@Serializable
internal data class MarkdownEntry(val resource: MarkdownResource, val expiresAt: Long)

@Serializable
internal data class MarkdownIndex(val entries: Map<String, MarkdownEntry> = emptyMap())

/** 一个网关对应一个 AppID。只回收本地账本内的素材；发送中的引用在回执返回前始终受保护。 */
internal class QqBotMarkdownMediaStore(
    account: String,
    private val data: PluginDataStore?,
    private val upload: (MarkdownImage) -> MarkdownResource,
    private val delete: (String) -> Unit,
    private val capacity: Int = 32,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val name = "markdown-images-" + QqBotFileHasher.md5(account.trim().toByteArray())
    private val entries = LinkedHashMap<String, MarkdownEntry>(capacity, 0.75f, true)
    private val references = mutableMapOf<String, Int>()
    private val pending = mutableMapOf<String, CompletableFuture<String>>()
    private val permits = Semaphore(2, true)
    private val inventoryLock = Any()
    private val saveLock = Any()
    private var reserved = 0
    private var deleting: String? = null

    init {
        if (data != null && data.exists(name)) {
            entries.putAll(data.loadOrCreate(name, MarkdownIndex::class) { MarkdownIndex() }.entries)
        }
    }

    inner class Lease : AutoCloseable {
        private val held = mutableSetOf<String>()
        fun prepareImage(path: Path): PreparedMarkdownImage {
            require(Files.size(path) in 1..MAX_IMAGE_BYTES.toLong()) { "QQ 素材图片超过 10 MB" }
            val image = MarkdownImage(Files.newInputStream(path).use { it.readNBytes(MAX_IMAGE_BYTES + 1) })
            return PreparedMarkdownImage(acquire(image, held), image.displaySize())
        }

        fun invalidate() {
            synchronized(this@QqBotMarkdownMediaStore) {
                if (held.isEmpty()) return
                held.forEach { key -> entries[key]?.let { entries[key] = it.copy(expiresAt = 0) } }
            }
            save()
        }

        override fun close() = synchronized(this@QqBotMarkdownMediaStore) {
            held.forEach(::release)
            held.clear()
        }
    }

    // 只在更新索引和引用时持有缓存锁。等待同一张图片的请求也要先占引用，避免被其他上传淘汰。
    private fun acquire(image: MarkdownImage, held: MutableSet<String>): String {
        val key = image.sha1 + image.md5
        var owner = false
        val future = synchronized(this) {
            // 过期换新会先删除旧素材，同图请求应等待换新；普通容量淘汰没有对应的任务。
            pending[key]?.let { task ->
                retain(key, held)
                return@synchronized task
            }
            check(key != deleting) { "QQ 素材正在回收" }
            val old = entries[key]
            if (old != null && old.expiresAt > now() + 60) {
                retain(key, held)
                return old.resource.url
            }
            check(key !in references) { "QQ 素材正在使用" }
            owner = true
            retain(key, held)
            CompletableFuture<String>().also { pending[key] = it }
        }
        if (owner) {
            try {
                permits.acquire()
                try {
                    future.complete(register(key, image))
                } finally {
                    permits.release()
                }
            } catch (e: Throwable) {
                future.completeExceptionally(e)
            } finally {
                synchronized(this) { pending.remove(key) }
            }
        }
        return try {
            future.join()
        } catch (e: RuntimeException) {
            synchronized(this) { if (held.remove(key)) release(key) }
            throw if (e is CompletionException) e.cause ?: e else e
        }
    }

    private fun retain(key: String, held: MutableSet<String>) {
        if (held.add(key)) references[key] = (references[key] ?: 0) + 1
    }

    private fun release(key: String) {
        references.computeIfPresent(key) { _, n -> if (n > 1) n - 1 else null }
    }

    // 只串行化选取淘汰项和预留容量；上传、缓存命中及租约释放不等待其他文件的网络传输。
    private fun register(key: String, image: MarkdownImage): String {
        synchronized(inventoryLock) {
            val stale = synchronized(this) { key in entries }
            if (stale) removeUnused(key)
            else if (synchronized(this) { entries.size + reserved >= capacity }) removeUnused()
            synchronized(this) { reserved++ }
        }
        val resource = try {
            try {
                upload(image)
            } catch (e: QqBotOpenApiException) {
                if (e.code != "40035007" || e.statusCode !in 400..499 || e.statusCode == 429 || e.outcomeUnknown) throw e
                synchronized(inventoryLock) { if (!removeUnused(optional = true)) throw e }
                upload(image)
            }
        } catch (e: Throwable) {
            synchronized(this) { reserved-- }
            throw e
        }
        synchronized(this) {
            reserved--
            entries[key] = MarkdownEntry(resource, now() + resource.ttl)
        }
        save()
        return resource.url
    }

    private fun removeUnused(stale: String? = null, optional: Boolean = false): Boolean {
        val (key, id) = synchronized(this) {
            val key = stale ?: entries.keys.firstOrNull { it !in references }
            if (key == null && optional) return false
            checkNotNull(key) { "QQ 素材正在使用" }
            deleting = key
            key to entries.getValue(key).resource.id
        }
        try {
            delete(id)
            synchronized(this) { entries.remove(key) }
        } finally {
            synchronized(this) { deleting = null }
        }
        save()
        return true
    }

    private fun save() = synchronized(saveLock) {
        try {
            data?.save(name, synchronized(this) { MarkdownIndex(entries.toMap()) })
        } catch (e: Exception) {
            logger.warn { "QQ 素材索引写入失败：类型=" + e.javaClass.simpleName }
        }
    }
}
