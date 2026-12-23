package top.colter.dynamic.qqbot

import java.net.URI
import java.nio.file.Path
import top.colter.dynamic.core.data.MessageBatch
import top.colter.dynamic.core.data.MessageContent
import top.colter.dynamic.core.data.MessageButtonStyle
import top.colter.dynamic.core.data.MessageTextAction
import top.colter.dynamic.core.data.MessageTextRun
import top.colter.dynamic.core.data.MessageTextStyle
import top.colter.dynamic.core.plugin.MessageButtonLimits

internal const val QQBOT_MARKDOWN_MSG_TYPE = 2

/** 保留本批次的普通计划，明确未发送时仅降级这一批，不重新生成 @全体 或回复目标。 */
internal data class MarkdownCandidate(
    val batch: MessageBatch,
    val ordinary: List<QqBotSendPlanItem>,
    val mentionAll: Boolean,
    val keyboard: QqBotKeyboard? = QqBotMarkdownRenderer.keyboard(batch),
)

internal object QqBotMarkdownRenderer {
    val buttonLimits = MessageButtonLimits(maxButtons = 25, maxLabelCodePoints = 10, maxButtonsPerRow = 5)

    fun supports(batch: MessageBatch): Boolean {
        var images = 0
        var rich = false
        var caption = false
        for (item in batch.content) {
            when (item) {
                is MessageContent.Text -> {
                    rich = rich || item.runs.isNotEmpty()
                    caption = caption || item.fallbackText.isNotBlank()
                }
                is MessageContent.Image -> images++
                is MessageContent.Mention, is MessageContent.MentionAll -> caption = true
                is MessageContent.Reply -> Unit
                else -> return false
            }
        }
        return batch.format == "markdown" || rich || images > 1 || images == 1 && caption
    }

    private fun MessageContent.Text.validRuns(): List<MessageTextRun> =
        runs.takeIf { it.isNotEmpty() && it.joinToString("") { run -> run.plainText() } == fallbackText }.orEmpty()

    // 标签或动作不适合 QQ 键盘时，整组保留为可读文字，避免静默丢掉某个操作。
    fun keyboard(batch: MessageBatch): QqBotKeyboard? {
        val buttons = mutableListOf<QqBotKeyboardButton>()
        for (item in batch.content) {
            if (item !is MessageContent.Text) continue
            for (run in item.validRuns()) {
                val action = run.action ?: continue
                if (buttons.size >= buttonLimits.maxButtons || run.text.isBlank() ||
                    run.text.codePointCount(0, run.text.length) > buttonLimits.maxLabelCodePoints ||
                    run.text.any(Char::isISOControl)) return null
                val data = when (action) {
                    MessageTextAction.OPEN_URL -> run.url?.let(::webUrl)
                    MessageTextAction.SEND_COMMAND -> run.actionData?.takeIf {
                        it.startsWith('/') && !it.startsWith("//") && it.length in 2..500
                    }
                    MessageTextAction.INPUT_TEXT -> run.actionData?.takeIf { it.isNotBlank() && it.length <= 500 }
                } ?: return null
                if (data.any(Char::isISOControl)) return null
                val style = when (run.buttonStyle) {
                    MessageButtonStyle.SECONDARY -> 0
                    MessageButtonStyle.PRIMARY -> 4
                    MessageButtonStyle.DANGER -> 3
                }
                buttons += QqBotKeyboardButton(
                    id = "template-" + (buttons.size + 1), label = run.text, style = style,
                    actionType = if (action == MessageTextAction.OPEN_URL) 0 else 2, data = data,
                    enter = action == MessageTextAction.SEND_COMMAND,
                )
            }
        }
        return if (buttons.isEmpty()) null else QqBotKeyboard(buttons.chunked(buttonLimits.maxButtonsPerRow).map(::QqBotKeyboardRow))
    }

    fun render(
        candidate: MarkdownCandidate,
        localImage: (Path) -> PreparedMarkdownImage,
    ): String = buildString {
        var allowAll = candidate.mentionAll
        fun lineBreak() {
            if (isNotEmpty() && last() != '\n') append('\n')
        }
        var afterImage = false
        for (item in candidate.batch.content) {
            if (item is MessageContent.Reply) continue
            if (afterImage && (item !is MessageContent.Text || !item.fallbackText.startsWith('\n') && !item.fallbackText.startsWith('\r'))) {
                lineBreak()
            }
            afterImage = item is MessageContent.Image
            when (item) {
                is MessageContent.Text -> {
                    val runs = item.validRuns()
                    if (runs.isEmpty()) append(escape(item.fallbackText))
                    for (run in runs) {
                        when {
                            run.action == null -> appendRun(run)
                            candidate.keyboard == null -> append(escape(run.plainText()))
                            else -> lineBreak()
                        }
                    }
                }
                is MessageContent.Image -> {
                    val source = checkNotNull(QqBotMessageMapper.toMediaResourceSource(QqBotMediaFileType.IMAGE, item.image.uri))
                    val local = source.localFile?.let(localImage)
                    val url = local?.url ?: checkNotNull(source.url?.let(::webUrl))
                    // 同一路径可能已被重新绘制，补发时以实际上传的文件为准。
                    val size = local?.size ?: MarkdownImageSize.from(item.image.width, item.image.height)
                    lineBreak()
                    append("![图片")
                    if (size != null) append(" #").append(size.width).append("px #").append(size.height).append("px")
                    append("](").append(url).append(')')
                    if (item.fallbackText.isNotBlank()) append('\n').append(escape(item.fallbackText))
                }
                is MessageContent.Mention -> {
                    val id = item.target.externalId.trim()
                    if (openid.matches(id)) append("<qqbot-at-user id=\"$id\" />") else append(escape(item.fallbackText))
                }
                is MessageContent.MentionAll -> {
                    append(if (allowAll) QQBOT_MENTION_ALL_SYNTAX else escape(item.fallbackText.ifBlank { QQBOT_MENTION_ALL_FALLBACK }))
                    allowAll = false
                }
                else -> error("不支持的 Markdown 内容")
            }
        }
    }.trim().ifEmpty {
        check(candidate.keyboard != null) { "Markdown 消息不能为空" }
        "请选择操作"
    }

    private fun StringBuilder.appendRun(run: MessageTextRun) {
        val value = escape(run.text)
        when (run.style) {
            MessageTextStyle.PLAIN -> append(value)
            MessageTextStyle.BOLD -> append("**").append(value).append("**")
            MessageTextStyle.TITLE, MessageTextStyle.HEADING, MessageTextStyle.QUOTE -> {
                val prefix = when (run.style) {
                    MessageTextStyle.TITLE -> "# "
                    MessageTextStyle.HEADING -> "## "
                    else -> "> "
                }
                if (isEmpty() || last() == '\n') append(prefix)
                append(value.replace("\n", "\n$prefix"))
            }
            MessageTextStyle.DIVIDER -> append("***")
            MessageTextStyle.LINK -> {
                val url = run.url?.let(::webUrl)
                if (url == null || '\n' in value) append(escape(run.plainText()))
                else append('[').append(value).append("](").append(url).append(')')
            }
        }
    }

    private val openid = Regex("[A-Za-z0-9_-]+")
    private val specials = "\\*_~[]()!#|`"
    private val listMarker = Regex("""(?m)^[ \t]*(?:[-+]|\d+\.)(?=\s)""")

    /** 文本值不能生成平台标签、图片或操作。链接地址单独解析，不在地址内部转义 Markdown。 */
    private fun escape(value: String): String {
        val escaped = buildString {
            for (ch in value.replace("\r\n", "\n").replace('\r', '\n')) {
                when (ch) {
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '&' -> append("&amp;")
                    in specials -> append('\\').append(ch)
                    else -> append(ch)
                }
            }
        }
        return listMarker.replace(escaped) { it.value.dropLast(1) + "\\" + it.value.last() }
    }

    private fun webUrl(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null || uri.userInfo != null) return null
        return uri.toASCIIString().replace("(", "%28").replace(")", "%29")
    }
}
