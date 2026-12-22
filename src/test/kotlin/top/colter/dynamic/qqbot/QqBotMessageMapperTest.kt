package top.colter.dynamic.qqbot

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.MessageBatch
import top.colter.dynamic.core.data.MessageContent
import top.colter.dynamic.core.data.MessageTextAction
import top.colter.dynamic.core.data.MessageTextRun
import top.colter.dynamic.core.data.MessageTextStyle
import top.colter.dynamic.core.data.MessageButtonStyle
import top.colter.dynamic.core.data.TargetKind
import top.colter.dynamic.core.data.TargetAddress

class QqBotMessageMapperTest {
    @Test
    fun 显式格式只作用于当前批次且音视频走原发送计划() {
        val text = MessageBatch(listOf(MessageContent.Text("普通文字")))
        val video = MessageBatch(listOf(MessageContent.Video("", MediaRef("https://example.com/a.mp4"))), "markdown")
        val batches = listOf(text, text.copy(format = "markdown"), video, text)
        val plan = QqBotMessageMapper.toSendPlan(batches)
        assertEquals(listOf(0, 2, 7, 0), plan.map { it.request.msgType })
        assertTrue(plan.all { it.request.keyboard == null })
    }

    @Test
    fun 按钮跨文本片段编号且超限保留可读文字() {
        val actions = (1..26).map { index ->
            MessageContent.Text.formatted(listOf(MessageTextRun("操作$index", action = MessageTextAction.INPUT_TEXT, actionData = "值$index")))
        }
        fun plan(count: Int): QqBotSendPlanItem.Text = assertIs(QqBotMessageMapper.toSendPlan(
            listOf(MessageBatch(actions.take(count), "markdown")),
        ).single())
        val valid = plan(25)
        val rows = checkNotNull(valid.request.keyboard).rows
        assertEquals(List(5) { 5 }, rows.map { it.buttons.size })
        assertEquals(25, rows.flatMap { row -> row.buttons.map { it.id } }.distinct().size)
        assertEquals("请选择操作", QqBotMarkdownRenderer.render(valid.markdown!!) { error("无需上传") })
        val overflow = plan(26)
        assertNull(overflow.request.keyboard)
        assertTrue("操作26：值26" in QqBotMarkdownRenderer.render(overflow.markdown!!) { error("无需上传") })
        val invalid = MessageBatch(listOf(MessageContent.Text("已编辑", (actions.first()).runs)), "markdown")
        assertNull(QqBotMessageMapper.toSendPlan(listOf(invalid)).single().request.keyboard)
    }

    @Test
    fun 格式声明的按钮限制与实际键盘一致且标签按码点计数() {
        val format = QqBotGatewayPlugin().providedMessageFormats.single { it.id == "markdown" }
        val limits = checkNotNull(format.buttonLimits)
        assertEquals(25, limits.maxButtons)
        assertEquals(5, limits.maxButtonsPerRow)
        assertEquals(10, limits.maxLabelCodePoints)
        fun keyboard(label: String): QqBotKeyboard? {
            val runs = listOf("帮助", label).map {
                MessageTextRun(it, action = MessageTextAction.INPUT_TEXT, actionData = "提示")
            }
            return QqBotMarkdownRenderer.keyboard(MessageBatch(listOf(MessageContent.Text.formatted(runs)), "markdown"))
        }
        val boundary = "\uD83D\uDE00".repeat(limits.maxLabelCodePoints)
        assertEquals(2, keyboard(boundary)?.rows?.single()?.buttons?.size)
        assertNull(keyboard(boundary + "字"))
    }

    @Test
    fun explicitFormatButtonMapping() {
        val batch = MessageBatch(listOf(
            MessageContent.Text.formatted(listOf(
                MessageTextRun("标题", MessageTextStyle.HEADING),
                MessageTextRun("查看原文", action = MessageTextAction.OPEN_URL, url = "https://example.org/a", buttonStyle = MessageButtonStyle.PRIMARY),
                MessageTextRun("打开帮助", action = MessageTextAction.SEND_COMMAND, actionData = "/db help"),
                MessageTextRun("填入关键词", action = MessageTextAction.INPUT_TEXT, actionData = "本周直播表"),
                MessageTextRun("动态正文 <qqbot-at-everyone />"),
            )),
            MessageContent.Image("", MediaRef("https://example.org/image.png")),
        ), format = "markdown")

        val item = assertIs<QqBotSendPlanItem.Text>(QqBotMessageMapper.toSendPlan(listOf(batch)).single())
        assertEquals(QQBOT_MARKDOWN_MSG_TYPE, item.request.msgType)
        assertEquals(3, item.request.keyboard?.rows?.sumOf { it.buttons.size })
        assertEquals(0, item.request.keyboard?.rows?.first()?.buttons?.first()?.actionType)
        assertEquals(2, item.request.keyboard?.rows?.first()?.buttons?.get(1)?.actionType)
        val rendered = QqBotMarkdownRenderer.render(item.markdown!!) { error("no upload needed") }
        assertEquals("## 标题", rendered.lineSequence().first())
        assertFalse("查看原文" in rendered || "打开帮助" in rendered || "填入关键词" in rendered)
        assertFalse(QQBOT_MENTION_ALL_SYNTAX in rendered)
        assertEquals(4, item.request.keyboard?.rows?.first()?.buttons?.first()?.style)
    }

    @Test
    fun `普通文字中的艾特标签按文本发送`() {
        val text = """直播表 <qqbot-at-everyone /> <qqbot-at-user id="member" /> <@another> 1 < 2"""
        val batches = listOf(MessageBatch(listOf(MessageContent.Text(text))))
        val expected = """直播表 &lt;qqbot-at-everyone /&gt; &lt;qqbot-at-user id="member" /&gt; &lt;@another&gt; 1 < 2"""

        assertEquals(expected, QqBotMessageMapper.toSendPlan(batches).single().request.content)
        assertEquals(expected, QqBotMessageMapper.toTextRequest(batches).content)
    }

    @Test
    fun `本地文件解析支持 Windows 盘符路径`() {
        val file = createTempImage()

        val slashForm = QqBotMessageMapper.toMediaResourceSource(
            QqBotMediaFileType.IMAGE,
            file.toString().replace('\\', '/'),
        )
        val backslashForm = QqBotMessageMapper.toMediaResourceSource(
            QqBotMediaFileType.IMAGE,
            file.toString(),
        )

        assertEquals(file, slashForm?.localFile)
        assertEquals(file, backslashForm?.localFile)
        assertEquals("image.png", slashForm?.fileName)
    }

    @Test
    fun `本地文件解析支持 file URI`() {
        val file = createTempImage()

        val resolved = QqBotMessageMapper.resolveLocalFile(file.toUri().toString())

        assertEquals(file, resolved)
    }

    @Test
    fun `本地文件解析拒绝不存在的文件与其他 scheme`() {
        assertNull(QqBotMessageMapper.resolveLocalFile("file:///qqbot/missing/image.png"))
        assertNull(QqBotMessageMapper.resolveLocalFile("D:/qqbot/missing/image.png"))
        assertNull(QqBotMessageMapper.resolveLocalFile("ftp://example.com/image.png"))
        assertNull(QqBotMessageMapper.resolveLocalFile("http://example.com/image.png"))
        assertNull(QqBotMessageMapper.resolveLocalFile(""))
    }

    @Test
    fun `媒体来源解析优先识别 HTTP URL`() {
        val resolved = QqBotMessageMapper.toMediaResourceSource(
            QqBotMediaFileType.IMAGE,
            "https://example.com/a.png",
        )

        assertEquals("https://example.com/a.png", resolved?.url)
        assertNull(resolved?.localFile)
    }

    @Test
    fun `发送计划把同批次图文合并为一条富媒体消息`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(
                    listOf(
                        MessageContent.Image(
                            fallbackText = "",
                            image = MediaRef(
                                uri = "https://example.com/b.png",
                                kind = MediaKind.IMAGE,
                            ),
                        ),
                        MessageContent.Text("文字说明"),
                    ),
                ),
            ),
        )

        val mediaItem = assertIs<QqBotSendPlanItem.Media>(plan.single())
        assertEquals(QQBOT_MEDIA_MSG_TYPE, mediaItem.request.msgType)
        assertEquals("文字说明", mediaItem.request.content)
    }

    @Test
    fun `纯图片富媒体消息正文为空`() {
        val image = MediaRef(uri = "https://example.com/picture.png", kind = MediaKind.IMAGE)
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(MessageBatch(listOf(MessageContent.Image("", image), MessageContent.Image(" \n", image)))),
            replyToMessageId = "source-msg",
        )

        assertEquals(2, plan.size)
        plan.forEachIndexed { index, item ->
            val request = assertIs<QqBotSendPlanItem.Media>(item).request
            assertEquals("", request.content)
            assertEquals("source-msg", request.replyToMessageId)
            assertEquals(index + 1, request.msgSeq)
        }
    }

    @Test
    fun `发送计划对不可发送媒体回退为文本提示`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(
                    listOf(
                        MessageContent.Image(
                            fallbackText = "",
                            image = MediaRef(
                                uri = "data:image/png;base64,AAAA",
                                kind = MediaKind.IMAGE,
                            ),
                        ),
                    ),
                ),
            ),
        )

        val textItem = assertIs<QqBotSendPlanItem.Text>(plan.single())
        assertEquals(QQBOT_TEXT_MSG_TYPE, textItem.request.msgType)
        assertTrue(textItem.request.content.contains("暂不支持发送图片"))
    }

    @Test
    fun `发送计划为多条消息递增 msgSeq`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(listOf(MessageContent.Text("第一段"))),
                MessageBatch(listOf(MessageContent.Text("第二段"))),
                MessageBatch(listOf(MessageContent.Text("第三段"))),
            ),
            replyToMessageId = "source-msg",
        )

        assertEquals(listOf(1, 2, 3), plan.map { it.request.msgSeq })
        assertTrue(plan.all { it.request.replyToMessageId == "source-msg" })
    }

    @Test
    fun `被动回复超过平台限制时拒绝超出部分`() {
        val plan = (1..6).map { index ->
            QqBotSendPlanItem.Text(
                QqBotSendRequest(
                    content = "第${index}条",
                    replyToMessageId = "source-msg",
                    msgSeq = index,
                ),
            )
        }

        val keeper = QqBotReplySeqKeeper()
        val target = TargetAddress.of("qq-official", TargetKind.GROUP, "group")
        keeper.remember("app", target, "source-msg", System.currentTimeMillis() / 1000)
        val limited = plan.take(5).map { keeper.reserve("app", target, it).item }
        assertFailsWith<QqBotPassiveReplyException> { keeper.reserve("app", target, plan.last()) }

        assertEquals(List(5) { "source-msg" }, limited.map { it.request.replyToMessageId })
        assertEquals(listOf(1, 2, 3, 4, 5), limited.map { it.request.msgSeq })
    }

    @Test
    fun `发送计划保留批次图文边界`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(listOf(MessageContent.Text("先看图"))),
                MessageBatch(
                    listOf(
                        MessageContent.Image(
                            fallbackText = "图片说明",
                            image = MediaRef(
                                uri = "https://example.com/a.png",
                                kind = MediaKind.IMAGE,
                            ),
                        ),
                    ),
                ),
            ),
        )

        assertEquals(2, plan.size)
        assertIs<QqBotSendPlanItem.Text>(plan[0])
        assertIs<QqBotSendPlanItem.Media>(plan[1])
        assertFalse(plan[0].request.msgSeq == plan[1].request.msgSeq)
    }

    @Test
    fun `发送计划映射 Mention 为官方 at 协议`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(
                    listOf(
                        MessageContent.Text("通知："),
                        MessageContent.Mention(
                            fallbackText = "@某用户",
                            target = top.colter.dynamic.core.data.TargetAddress.of(
                                platformId = "qq-official",
                                kind = TargetKind.USER,
                                externalId = "user-openid-1",
                            ),
                        ),
                    ),
                ),
            ),
        )

        val textItem = assertIs<QqBotSendPlanItem.Text>(plan.single())
        assertEquals(true, textItem.request.content.contains("""<qqbot-at-user id="user-openid-1" />"""))
    }

    @Test
    fun `发送计划对 MentionAll 降级为纯文本`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(
                    listOf(
                        MessageContent.Text("新动态来了"),
                        MessageContent.MentionAll(fallbackText = ""),
                    ),
                ),
            ),
        )

        val textItem = assertIs<QqBotSendPlanItem.Text>(plan.single())
        assertEquals(true, textItem.request.content.contains("新动态来了"))
        assertEquals(true, textItem.request.content.contains("@全体成员"))
    }

    @Test
    fun `群聊文本消息的 MentionAll 使用官方 at-everyone 语法`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(
                    listOf(
                        MessageContent.Text("新动态来了"),
                        MessageContent.MentionAll(fallbackText = ""),
                    ),
                ),
            ),
            mentionAllAllowed = true,
        )

        val textItem = assertIs<QqBotSendPlanItem.Text>(plan.single())
        assertEquals(true, textItem.request.content.contains("<qqbot-at-everyone />"))
        assertFalse(textItem.request.content.contains("@全体成员"))
        assertEquals(QQBOT_TEXT_MSG_TYPE, textItem.request.msgType)
    }

    @Test
    fun `富媒体批次的 MentionAll 抽成独立文本消息`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(
                    listOf(
                        MessageContent.Image(
                            fallbackText = "",
                            image = MediaRef(uri = "https://example.com/a.png", kind = MediaKind.IMAGE),
                        ),
                        MessageContent.Text("\n发布了新动态"),
                        MessageContent.MentionAll(fallbackText = ""),
                    ),
                ),
            ),
            mentionAllAllowed = true,
        )

        assertEquals(2, plan.size)
        val mediaItem = assertIs<QqBotSendPlanItem.Media>(plan[0])
        assertEquals(QQBOT_MEDIA_MSG_TYPE, mediaItem.request.msgType)
        assertFalse(mediaItem.request.content.contains("qqbot-at-everyone"))

        val atAllItem = assertIs<QqBotSendPlanItem.Text>(plan[1])
        assertEquals(QQBOT_TEXT_MSG_TYPE, atAllItem.request.msgType)
        assertEquals("<qqbot-at-everyone />", atAllItem.request.content)
    }

    @Test
    fun `一条消息里的多个 MentionAll 只有第一个使用官方语法`() {
        val plan = QqBotMessageMapper.toSendPlan(
            batches = listOf(
                MessageBatch(
                    listOf(
                        MessageContent.Text("通知"),
                        MessageContent.MentionAll(fallbackText = ""),
                        MessageContent.Text("\n"),
                        MessageContent.MentionAll(fallbackText = ""),
                    ),
                ),
            ),
            mentionAllAllowed = true,
        )

        val content = assertIs<QqBotSendPlanItem.Text>(plan.single()).request.content
        assertEquals(1, Regex(Regex.escape(QQBOT_MENTION_ALL_SYNTAX)).findAll(content).count())
        assertTrue(content.contains("@全体成员"))
    }

    private fun createTempImage(): Path {
        val dir = Files.createTempDirectory("qqbot-mapper-test")
        val file = dir.resolve("image.png")
        Files.write(file, byteArrayOf(1, 2, 3, 4))
        file.toFile().deleteOnExit()
        dir.toFile().deleteOnExit()
        return file
    }
}
