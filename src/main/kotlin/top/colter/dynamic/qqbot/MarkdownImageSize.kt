package top.colter.dynamic.qqbot

import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlin.math.roundToInt

/** 只限制 QQ 消息中的排版宽度，素材仍上传原文件。 */
internal class MarkdownImageSize private constructor(val width: Int, val height: Int) {
    companion object {
        private const val MAX_DISPLAY_WIDTH = 600

        fun from(width: Int?, height: Int?): MarkdownImageSize? {
            if (width == null || height == null || width <= 0 || height <= 0) return null
            if (width <= MAX_DISPLAY_WIDTH) return MarkdownImageSize(width, height)
            val scaledHeight = (height.toDouble() * MAX_DISPLAY_WIDTH / width).roundToInt().coerceAtLeast(1)
            return MarkdownImageSize(MAX_DISPLAY_WIDTH, scaledHeight)
        }
    }
}

/** 读取上传缓冲区的文件头，不解码像素，也不为探测尺寸发起请求。 */
internal fun MarkdownImage.displaySize(): MarkdownImageSize? {
    // GIF 的首帧可能只覆盖画布的一部分，宽高取逻辑屏幕描述符。
    if (format == "gif") {
        if (bytes.size < 13) return null
        return MarkdownImageSize.from(bytes.le16(6), bytes.le16(8))
    }
    if (format == "webp") return bytes.webpSize()
    return try {
        MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.setInput(input, true, true)
                MarkdownImageSize.from(reader.getWidth(0), reader.getHeight(0))
            } finally {
                reader.dispose()
            }
        }
    } catch (_: Exception) {
        // 尺寸未知时仍允许按原协议发送图片。
        null
    }
}

private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xff
private fun ByteArray.le16(i: Int) = u8(i) or (u8(i + 1) shl 8)

// JDK 的 ImageIO 默认没有 WebP 读取器。只读取首个图像块或扩展画布的宽高。
private fun ByteArray.webpSize(): MarkdownImageSize? {
    if (size < 20) return null
    fun le24(i: Int) = le16(i) or (u8(i + 2) shl 16)
    return when (decodeToString(12, 16)) {
        "VP8X" -> if (size >= 30) MarkdownImageSize.from(le24(24) + 1, le24(27) + 1) else null
        "VP8L" -> if (size >= 25 && u8(20) == 0x2f) {
            MarkdownImageSize.from((le16(21) and 0x3fff) + 1, ((le24(22) shr 6) and 0x3fff) + 1)
        } else null
        "VP8 " -> if (size >= 30 && le24(23) == 0x2a019d) {
            MarkdownImageSize.from(le16(26) and 0x3fff, le16(28) and 0x3fff)
        } else null
        else -> null
    }
}
