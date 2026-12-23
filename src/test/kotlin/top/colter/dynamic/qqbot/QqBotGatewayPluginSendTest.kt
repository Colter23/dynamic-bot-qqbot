package top.colter.dynamic.qqbot

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.Message
import top.colter.dynamic.core.data.MessageBatch
import top.colter.dynamic.core.data.MessageContent
import top.colter.dynamic.core.data.MessageTextAction
import top.colter.dynamic.core.data.MessageTextRun
import top.colter.dynamic.core.data.TargetAddress
import top.colter.dynamic.core.data.TargetKind
import top.colter.dynamic.core.plugin.MessageRecallRequest
import top.colter.dynamic.core.plugin.MessageRecallResult
import top.colter.dynamic.core.plugin.MessageSendRequest
import top.colter.dynamic.core.plugin.MessageSendResult
import top.colter.dynamic.core.plugin.MessageSinkMediaDeliveryAdviceRequest
import top.colter.dynamic.core.plugin.MessageSinkMediaDeliveryConfidence
import top.colter.dynamic.core.plugin.MessageSinkMediaDeliveryMethod
import top.colter.dynamic.core.plugin.MessageSinkMediaDeliveryModel
import top.colter.dynamic.core.plugin.MessageSinkMediaDeliveryProbeRequest
import top.colter.dynamic.core.plugin.MessageSinkMediaDeliveryProbeStatus
import top.colter.dynamic.core.plugin.MessageSinkRouteState

class QqBotGatewayPluginSendTest {
    private var activeKeeper: QqBotReplySeqKeeper? = null

    @Test
    fun `普通发送单聊文本并返回回执`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(TargetAddress.of("qq-official", TargetKind.USER, "user-openid"), "hello"),
            routeId = "qqbot:qq-official:app-id",
        )

        val sent = assertIs<MessageSendResult.Sent>(result)
        assertEquals("user-send-1", sent.sinkMessageId)
        assertEquals("qqbot:qq-official:app-id", sent.sinkRouteId)
        assertEquals("app-id", sent.sinkAccountId)
        assertEquals("qqbot", sent.sinkTransportId)
        assertEquals(listOf("app-id:user:user-openid:hello"), gateway.sendCalls)
    }

    @Test
    fun `群聊被动回复超过五条后返回部分成功`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = (1..6).map { index ->
                    MessageBatch(listOf(MessageContent.Text("第${index}条")))
                },
                replyToMessageId = "source-msg",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        val sent = assertIs<MessageSendResult.PartiallySent>(result)
        assertFalse(sent.routeFailure)
        assertEquals(List(5) { "REFIDX_group_${it + 1}==" }, sent.receipts.map { it.platformReferenceId })
        assertEquals(
            listOf("source-msg", "source-msg", "source-msg", "source-msg", "source-msg"),
            gateway.sentRequests.map { it.replyToMessageId },
        )
    }

    @Test
    fun `同一入站消息分多次投递时共享被动回复配额`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)
        val target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid")
        for (count in listOf(4, 2)) {
            val result = plugin.sendMessage(sendRequest(
                target = target,
                batches = (1..count).map { MessageBatch(listOf(MessageContent.Text("回复$it"))) },
                replyToMessageId = "source-msg",
            ), routeId = "qqbot:qq-official:app-id")
            if (count == 4) assertIs<MessageSendResult.Sent>(result) else assertIs<MessageSendResult.PartiallySent>(result)
        }

        assertEquals(List(5) { "source-msg" }, gateway.sentRequests.map { it.replyToMessageId })
        assertEquals(listOf(1, 2, 3, 4, 5), gateway.sentRequests.filter { it.replyToMessageId != null }.map { it.msgSeq })
    }

    @Test
    fun `消息段中的回复目标也共享跨投递配额和序号`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)
        val request = sendRequest(
            target = TargetAddress.of("qq-official", TargetKind.USER, "user-openid"),
            batches = listOf(MessageBatch(listOf(
                MessageContent.Reply(fallbackText = "", messageId = "embedded-reply"),
                MessageContent.Text("回复"),
            ))),
        )

        repeat(4) { assertIs<MessageSendResult.Sent>(plugin.sendMessage(request, "qqbot:qq-official:app-id")) }
        val rejected = assertIs<MessageSendResult.Failed>(plugin.sendMessage(request, "qqbot:qq-official:app-id"))
        assertFalse(rejected.retryable)
        assertFalse(rejected.routeFailure)

        assertEquals(listOf("embedded-reply", "embedded-reply", "embedded-reply", "embedded-reply"), gateway.sentRequests.map { it.replyToMessageId })
        assertEquals(listOf(1, 2, 3, 4), gateway.sentRequests.filter { it.replyToMessageId != null }.map { it.msgSeq })
    }

    @Test
    fun `at全体降级重发同样消耗共享配额但不预占未发送批次`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway(failFirstGroupSend = QqBotOpenApiException(
            action = "send", statusCode = 400, code = "304019", message = "at rejected", body = "",
        ))
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)
        val request = sendRequest(
            target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
            batches = listOf(MessageBatch(listOf(MessageContent.Text("开播"), MessageContent.MentionAll(fallbackText = "")))) +
                (1..4).map { MessageBatch(listOf(MessageContent.Text("后续$it"))) },
            replyToMessageId = "source-msg",
        )

        assertIs<MessageSendResult.PartiallySent>(plugin.sendMessage(request, "qqbot:qq-official:app-id"))

        assertEquals(List(5) { "source-msg" }, gateway.sentRequests.map { it.replyToMessageId })
        assertEquals(listOf(1, 2, 3, 4, 5), gateway.sentRequests.filter { it.replyToMessageId != null }.map { it.msgSeq })
    }

    @Test
    fun `普通发送群聊图片 URL 走富媒体消息`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(
                    MessageBatch(listOf(MessageContent.Text("先看图"))),
                    MessageBatch(
                        listOf(
                            MessageContent.Image(
                                fallbackText = "图片说明",
                                image = MediaRef(uri = "https://example.com/a.png", kind = MediaKind.IMAGE),
                            ),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        val sent = assertIs<MessageSendResult.Sent>(result)
        assertEquals(listOf("group-send-1", "group-media-send-1"), sent.sinkMessageIds)
        assertEquals(
            listOf(
                "app-id:group:group-openid:先看图",
                "app-id:group-media:group-openid:IMAGE:https://example.com/a.png:图片说明",
            ),
            gateway.sendCalls,
        )
        assertEquals(QQBOT_MEDIA_MSG_TYPE, gateway.sentRequests.last().msgType)
    }

    @Test
    fun `同一批次中的图片和文本应合并为一条富媒体消息`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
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
                            MessageContent.Text("\n优妮-KokoroUni 发布了新动态\nhttps://t.bilibili.com/1215152419671900183"),
                        ),
                    ),
                    MessageBatch(listOf(MessageContent.Text("2026年06月18日 14:12:00"))),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        val sent = assertIs<MessageSendResult.Sent>(result)
        assertEquals(listOf("group-media-send-1", "group-send-1"), sent.sinkMessageIds)
        assertEquals(
            listOf(
                "app-id:group-media:group-openid:IMAGE:https://example.com/b.png:优妮-KokoroUni 发布了新动态\nhttps://t.bilibili.com/1215152419671900183",
                "app-id:group:group-openid:2026年06月18日 14:12:00",
            ),
            gateway.sendCalls,
        )
        assertEquals(QQBOT_MEDIA_MSG_TYPE, gateway.sentRequests[0].msgType)
        assertEquals(QQBOT_TEXT_MSG_TYPE, gateway.sentRequests[1].msgType)
    }

    @Test
    fun `普通发送本地图片时回退为文本`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(
                target = TargetAddress.of("qq-official", TargetKind.USER, "user-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Image(
                                fallbackText = "本地图片",
                                image = MediaRef(uri = "file:/tmp/a.png", kind = MediaKind.IMAGE),
                            ),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        assertEquals(listOf("app-id:user:user-openid:本地图片"), gateway.sendCalls)
        assertEquals(emptyList(), gateway.mediaCalls)
    }

    @Test
    fun `普通发送本地图片走分片上传富媒体消息`() = runBlocking {
        val image = createTempImage()
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(
                target = TargetAddress.of("qq-official", TargetKind.USER, "user-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Image(
                                fallbackText = "图片说明",
                                image = MediaRef(uri = image.toUri().toString(), kind = MediaKind.IMAGE),
                            ),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        assertEquals(image, gateway.mediaCalls.single().localFile)
        assertEquals(QQBOT_MEDIA_MSG_TYPE, gateway.sentRequests.single().msgType)
    }

    @Test
    fun `媒体投递建议支持本地文件并保留签名链接为未知`() = runBlocking {
        val image = createTempImage()
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        plugin.setPrivate("gateway", FakeGateway())
        plugin.setPrivate("running", true)

        val advice = plugin.adviseMediaDelivery(
            MessageSinkMediaDeliveryAdviceRequest(routeId = "qqbot:qq-official:app-id"),
        )
        val localProbe = plugin.probeMediaDelivery(
            MessageSinkMediaDeliveryProbeRequest(
                routeId = "qqbot:qq-official:app-id",
                method = MessageSinkMediaDeliveryMethod.LOCAL_FILE,
                uri = image.toUri().toString(),
            ),
        )
        val missingProbe = plugin.probeMediaDelivery(
            MessageSinkMediaDeliveryProbeRequest(
                routeId = "qqbot:qq-official:app-id",
                method = MessageSinkMediaDeliveryMethod.LOCAL_FILE,
                uri = "file:///qqbot/missing/image.png",
            ),
        )
        val signedUrlProbe = plugin.probeMediaDelivery(
            MessageSinkMediaDeliveryProbeRequest(
                routeId = "qqbot:qq-official:app-id",
                method = MessageSinkMediaDeliveryMethod.SIGNED_URL,
                uri = "http://127.0.0.1:8080/media/outbound/a",
            ),
        )

        assertEquals(MessageSinkMediaDeliveryConfidence.CONFIRMED, advice.localFileConfidence)
        assertEquals(MessageSinkMediaDeliveryProbeStatus.AVAILABLE, localProbe.status)
        assertEquals(MessageSinkMediaDeliveryProbeStatus.UNAVAILABLE, missingProbe.status)
        assertEquals(MessageSinkMediaDeliveryProbeStatus.UNKNOWN, signedUrlProbe.status)
    }

    @Test
    fun `插件声明自管媒体交付`() {
        // 本地图片由插件自己分片上传给 QQ，主程序不应改写成签名链接（内网地址腾讯取不到）
        assertEquals(
            MessageSinkMediaDeliveryModel.SELF_MANAGED,
            QqBotGatewayPlugin().mediaDeliveryModel,
        )
    }

    @Test
    fun `消息出口路线带上机器人名称与头像`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway(
            avatar = MediaRef(uri = "https://thirdqq.qlogo.cn/g?b=oidb&k=abc&s=0", kind = MediaKind.AVATAR),
        )
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val route = plugin.listMessageSinkRoutes().single()

        assertEquals("qqbot:qq-official:app-id", route.routeId)
        assertEquals("app-id", route.accountId)
        assertEquals("测试 Bot", route.accountName)
        assertEquals("https://thirdqq.qlogo.cn/g?b=oidb&k=abc&s=0", route.accountAvatar?.uri)
        assertEquals(QQBOT_PLATFORM_ID, route.targetPlatformId)
        assertEquals(MessageSinkRouteState.READY, route.state)
    }

    @Test
    fun `发送命令结果到群聊并返回回执`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(MessageBatch(listOf(MessageContent.Text("ok")))),
                replyToMessageId = "trace-id",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        val sent = assertIs<MessageSendResult.Sent>(result)
        assertEquals("group-send-1", sent.sinkMessageId)
        assertEquals(listOf("app-id:group:group-openid:ok"), gateway.sendCalls)
    }

    @Test
    fun `发送命令结果时使用请求回复目标作为官方被动回复 ID`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(MessageBatch(listOf(MessageContent.Text("pong")))),
                replyToMessageId = "group-msg-1",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        assertEquals("group-msg-1", gateway.sentRequests.single().replyToMessageId)
    }

    @Test
    fun `回复入站消息时携带该消息的引用索引`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        // 先收到一条带 msg_idx 的群消息，插件应留存其引用索引
        plugin.onIncomingEvent(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_AT_MESSAGE_CREATE,
                botAccountId = "app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":31,
                      "t":"GROUP_AT_MESSAGE_CREATE",
                      "d":{
                        "id":"group-msg-1",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid"},
                        "content":"翻译我",
                        "message_type":0,
                        "message_scene":{"source":"default","ext":["msg_idx=REFIDX_self=="]},
                        "timestamp":"${java.time.Instant.now()}"
                      }
                    }
                """.trimIndent(),
            ),
        )

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(MessageBatch(listOf(MessageContent.Text("译文")))),
                replyToMessageId = "group-msg-1",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        val sent = gateway.sentRequests.single()
        // 被动回复用 d.id，引用展示用 msg_idx，两者不是同一个值
        assertEquals("group-msg-1", sent.replyToMessageId)
        assertEquals("REFIDX_self==", sent.referenceMessageId)
    }

    @Test
    fun `没有入站索引记录时回复不带引用`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(MessageBatch(listOf(MessageContent.Text("译文")))),
                replyToMessageId = "never-seen-msg",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        val sent = gateway.sentRequests.single()
        assertEquals("never-seen-msg", sent.replyToMessageId)
        // 拿不到索引时退化为仅被动回复，不影响发送
        assertNull(sent.referenceMessageId)
    }

    @Test
    fun `普通发送拒绝不可用账号且不发送`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway(state = MessageSinkRouteState.UNAVAILABLE)
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(TargetAddress.of("qq-official", TargetKind.USER, "user-openid"), "hello"),
            routeId = "qqbot:qq-official:app-id",
        )

        val failed = assertIs<MessageSendResult.Failed>(result)
        assertEquals("QQ 官方机器人账号不可用：app-id", failed.reason)
        assertEquals(emptyList(), gateway.sendCalls)
    }

    @Test
    fun `发送超时上报状态未知而非可重试失败`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FailingGateway(java.net.http.HttpTimeoutException("请求超时"))
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"), "hello"),
            routeId = "qqbot:qq-official:app-id",
        )

        val uncertain = assertIs<MessageSendResult.Uncertain>(result)
        assertEquals("请求超时", uncertain.reason)
        assertEquals("qqbot", uncertain.sinkTransportId)
    }

    @Test
    fun `富媒体准备超时应上报可重试失败而不是状态未知`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FailingGateway(
            QqBotMediaPreparationException(java.net.http.HttpTimeoutException("请求超时")),
        )
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Image(
                                fallbackText = "图片",
                                image = MediaRef(
                                    uri = "https://example.com/image.png",
                                    kind = MediaKind.IMAGE,
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        val failed = assertIs<MessageSendResult.Failed>(result)
        assertEquals(true, failed.retryable)
        assertEquals(true, failed.reason.contains("富媒体资源准备失败"))
    }

    @Test
    fun `媒体准备失败不会耗尽被动回复配额`() = runBlocking {
        for (kind in listOf(TargetKind.USER, TargetKind.GROUP)) {
            val plugin = QqBotGatewayPlugin().prepareSendTest()
            plugin.setPrivate("gateway", FailingGateway(
                QqBotMediaPreparationException(java.net.http.HttpTimeoutException("准备超时")),
            ))
            plugin.setPrivate("running", true)
            val target = TargetAddress.of("qq-official", kind, "target")
            val mediaRequest = sendRequest(
                target = target,
                batches = listOf(MessageBatch(listOf(MessageContent.Image(
                    fallbackText = "图片",
                    image = MediaRef(uri = "https://example.com/a.png", kind = MediaKind.IMAGE),
                )))),
                replyToMessageId = "source-msg",
            )
            repeat(6) {
                val failed = assertIs<MessageSendResult.Failed>(plugin.sendMessage(mediaRequest, "qqbot:qq-official:app-id"))
                assertTrue(failed.retryable)
            }
            val gateway = FakeGateway()
            plugin.setPrivate("gateway", gateway)
            val limit = if (kind == TargetKind.USER) 4 else 5
            val result = plugin.sendMessage(sendRequest(
                target = target,
                batches = (1..(limit + 1)).map { MessageBatch(listOf(MessageContent.Text("回复$it"))) },
                replyToMessageId = "source-msg",
            ), "qqbot:qq-official:app-id")

            assertIs<MessageSendResult.PartiallySent>(result)
            assertEquals(List(limit) { "source-msg" }, gateway.sentRequests.map { it.replyToMessageId })
            assertEquals((7..(6 + limit)).toList(), gateway.sentRequests.take(limit).map { it.msgSeq })
        }
    }

    @Test
    fun `业务错误码判定为不可重试时透传终态失败`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FailingGateway(
            QqBotOpenApiException(
                action = "发送 QQ 官方机器人消息",
                statusCode = 400,
                code = "40034005",
                message = "回复消息msg_id已过期",
                body = "",
            ),
        )
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"), "hello"),
            routeId = "qqbot:qq-official:app-id",
        )

        val failed = assertIs<MessageSendResult.Failed>(result)
        assertEquals(false, failed.retryable)
        assertFalse(failed.routeFailure)
        assertEquals(
            "发送 QQ 官方机器人消息失败：状态码=400 业务码=40034005 消息=回复消息msg_id已过期",
            failed.reason,
        )
    }

    @Test
    fun `本地回复窗口过期返回消息拒绝且下一条消息仍可发送`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        val keeper = QqBotReplySeqKeeper(nowEpochMillis = { 1_000_000L })
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)
        plugin.setPrivate("retryReplySeqKeeper", keeper)
        val target = TargetAddress.of("qq-official", TargetKind.GROUP, "group")
        keeper.remember("app-id", target, "old", 1L)
        val result = plugin.sendMessage(sendRequest(target, listOf(MessageBatch(listOf(MessageContent.Text("旧回复")))), "old"),
            "qqbot:qq-official:app-id")
        assertFalse(assertIs<MessageSendResult.Failed>(result).routeFailure)
        assertFalse(result.retryable)
        assertTrue(gateway.sentRequests.isEmpty())
        keeper.remember("app-id", target, "new", 1_000L)
        assertIs<MessageSendResult.Sent>(plugin.sendMessage(
            sendRequest(target, listOf(MessageBatch(listOf(MessageContent.Text("新回复")))), "new"), "qqbot:qq-official:app-id"))
        assertEquals("new", gateway.sentRequests.single().replyToMessageId)
    }

    @Test
    fun `官方发送异常码上报状态未知`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FailingGateway(
            QqBotOpenApiException(
                action = "发送 QQ 官方机器人消息",
                statusCode = 500,
                code = "50055002",
                message = "消息发送异常，请稍后重试",
                body = "",
            ),
        )
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = deliveryRequest(TargetAddress.of("qq-official", TargetKind.USER, "user-openid"), "hello"),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Uncertain>(result)
    }

    @Test
    fun `回执解析失败的未知标记上报状态未知`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        plugin.setPrivate("gateway", FailingGateway(QqBotOpenApiException(
            action = "发送 QQ 官方机器人消息",
            statusCode = 200,
            message = "响应不是有效 JSON 对象",
            body = "",
            outcomeUnknownFlag = true,
        )))
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            deliveryRequest(TargetAddress.of("qq-official", TargetKind.GROUP, "group"), "hello"),
            "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Uncertain>(result)
    }

    @Test
    fun `被动回复重试时按已用 msgSeq 续编`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val request = sendRequest(
            target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
            batches = listOf(MessageBatch(listOf(MessageContent.Text("回复")))),
            replyToMessageId = "group-msg-9",
        )
        plugin.sendMessage(request, routeId = "qqbot:qq-official:app-id")
        plugin.sendMessage(request, routeId = "qqbot:qq-official:app-id")

        assertEquals(listOf(1, 2), gateway.sentRequests.map { it.msgSeq })
        assertEquals(listOf("group-msg-9", "group-msg-9"), gateway.sentRequests.map { it.replyToMessageId })
    }

    @Test
    fun `撤回单聊消息`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.recallMessage(
            request = MessageRecallRequest(
                target = TargetAddress.of("qq-official", TargetKind.USER, "user-openid"),
                sinkMessageId = "user-send-1",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageRecallResult.Recalled>(result)
        assertEquals(listOf("app-id:user:user-openid:user-send-1"), gateway.recallCalls)
    }

    @Test
    fun `撤回群聊消息`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.recallMessage(
            request = MessageRecallRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                sinkMessageId = "group-send-1",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageRecallResult.Recalled>(result)
        assertEquals(listOf("app-id:group:group-openid:group-send-1"), gateway.recallCalls)
    }

    @Test
    fun `撤回消息时拒绝空消息 ID`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.recallMessage(
            request = MessageRecallRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                sinkMessageId = "   ",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        val failed = assertIs<MessageRecallResult.Failed>(result)
        assertEquals("QQ 官方机器人消息 ID 为空，无法撤回", failed.reason)
        assertEquals(emptyList(), gateway.recallCalls)
    }

    @Test
    fun `撤回消息时拒绝不可用账号`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway(state = MessageSinkRouteState.UNAVAILABLE)
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.recallMessage(
            request = MessageRecallRequest(
                target = TargetAddress.of("qq-official", TargetKind.USER, "user-openid"),
                sinkMessageId = "user-send-1",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        val failed = assertIs<MessageRecallResult.Failed>(result)
        assertEquals("QQ 官方机器人账号不可用：app-id", failed.reason)
        assertEquals(emptyList(), gateway.recallCalls)
    }

    @Test
    fun `群聊 MentionAll 使用官方 at-everyone 语法`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Text("开播了"),
                            MessageContent.MentionAll(fallbackText = ""),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        val sent = gateway.sentRequests.single()
        assertTrue(sent.content.contains("<qqbot-at-everyone />"))
        assertFalse(sent.content.contains("@全体成员"))
        assertEquals(QQBOT_TEXT_MSG_TYPE, sent.msgType)
    }

    @Test
    fun `单聊 MentionAll 仍降级为纯文本`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.USER, "user-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Text("开播了"),
                            MessageContent.MentionAll(fallbackText = ""),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        val sent = gateway.sentRequests.single()
        assertFalse(sent.content.contains("qqbot-at-everyone"))
        assertTrue(sent.content.contains("@全体成员"))
    }

    @Test
    fun `富媒体批次的 MentionAll 单独补发文本消息`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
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
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        val sent = assertIs<MessageSendResult.Sent>(result)
        assertEquals(listOf("group-media-send-1", "group-send-1"), sent.sinkMessageIds)
        assertEquals(2, gateway.sentRequests.size)

        val media = gateway.sentRequests[0]
        assertEquals(QQBOT_MEDIA_MSG_TYPE, media.msgType)
        assertFalse(media.content.contains("qqbot-at-everyone"))
        assertTrue(media.content.contains("发布了新动态"))

        val atAll = gateway.sentRequests[1]
        assertEquals(QQBOT_TEXT_MSG_TYPE, atAll.msgType)
        assertEquals("<qqbot-at-everyone />", atAll.content)
    }

    @Test
    fun `同一群当天第二次 MentionAll 降级为纯文本`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val request = sendRequest(
            target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
            batches = listOf(
                MessageBatch(
                    listOf(
                        MessageContent.Text("开播了"),
                        MessageContent.MentionAll(fallbackText = ""),
                    ),
                ),
            ),
        )

        plugin.sendMessage(request, routeId = "qqbot:qq-official:app-id")
        plugin.sendMessage(request, routeId = "qqbot:qq-official:app-id")

        assertEquals(2, gateway.sentRequests.size)
        assertTrue(gateway.sentRequests[0].content.contains("<qqbot-at-everyone />"))
        assertFalse(gateway.sentRequests[1].content.contains("qqbot-at-everyone"))
        assertTrue(gateway.sentRequests[1].content.contains("@全体成员"))
    }

    @Test
    fun `平台拒绝 at-everyone 时降级为纯文本重发`() = runBlocking {
        listOf("304019", "1100304").forEach { code ->
            val plugin = QqBotGatewayPlugin().prepareSendTest()
            val gateway = FakeGateway(
                failFirstGroupSend = QqBotOpenApiException(
                    action = "发送 QQ 官方机器人消息",
                    statusCode = 400,
                    code = code,
                    message = "@全体成员 发送失败",
                    body = "",
                ),
            )
            plugin.setPrivate("gateway", gateway)
            plugin.setPrivate("running", true)

            val result = plugin.sendMessage(
                request = sendRequest(
                    target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                    batches = listOf(
                        MessageBatch(
                            listOf(
                                MessageContent.Text("开播了"),
                                MessageContent.MentionAll(fallbackText = ""),
                            ),
                        ),
                    ),
                ),
                routeId = "qqbot:qq-official:app-id",
            )

            assertIs<MessageSendResult.Sent>(result)
            assertEquals(2, gateway.sentRequests.size)
            assertTrue(gateway.sentRequests[0].content.contains("<qqbot-at-everyone />"))
            assertFalse(gateway.sentRequests[1].content.contains("qqbot-at-everyone"))
            assertTrue(gateway.sentRequests[1].content.contains("@全体成员"))
        }
    }

    @Test
    fun `at-everyone 降级重发时续编被动回复序号`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway(
            failFirstGroupSend = QqBotOpenApiException(
                action = "发送 QQ 官方机器人消息",
                statusCode = 400,
                code = "304019",
                message = "@全体成员 次数超限",
                body = "",
            ),
        )
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Text("开播了"),
                            MessageContent.MentionAll(fallbackText = ""),
                        ),
                    ),
                ),
                replyToMessageId = "group-msg-1",
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        assertEquals(2, gateway.sentRequests.size)
        assertEquals(listOf("group-msg-1", "group-msg-1"), gateway.sentRequests.map { it.replyToMessageId })
        // 重发沿用同一 msg_id 时必须换 seq，否则会被官方去重
        assertEquals(1, gateway.sentRequests[0].msgSeq)
        assertEquals(2, gateway.sentRequests[1].msgSeq)
    }

    @Test
    fun `at-everyone 遇到无关客户端错误不降级重发`() = runBlocking {
        for ((status, code) in listOf(429 to null, 401 to "11243", 400 to "40034005", 403 to null)) {
            val plugin = QqBotGatewayPlugin().prepareSendTest()
            val gateway = FakeGateway(failFirstGroupSend = QqBotOpenApiException(
                action = "send", statusCode = status, code = code, message = "发送失败", body = "",
            ))
            plugin.setPrivate("gateway", gateway)
            plugin.setPrivate("running", true)

            val result = plugin.sendMessage(sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group"),
                batches = listOf(MessageBatch(listOf(
                    MessageContent.Text("开播了"), MessageContent.MentionAll(fallbackText = ""),
                ))),
                replyToMessageId = "source-msg",
            ), "qqbot:qq-official:app-id")

            assertIs<MessageSendResult.Failed>(result)
            assertEquals(1, gateway.sentRequests.size, "不应立即重发：status=$status code=$code")
            assertTrue(gateway.sentRequests.single().content.contains("<qqbot-at-everyone />"))
        }
    }

    @Test
    fun `at-everyone 遇到服务端 5xx 不降级重发`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway(
            failFirstGroupSend = QqBotOpenApiException(
                action = "发送 QQ 官方机器人消息",
                statusCode = 500,
                code = null,
                message = "处理失败",
                body = "",
            ),
        )
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Text("开播了"),
                            MessageContent.MentionAll(fallbackText = ""),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        // 5xx 时上游可能已受理，立即换成纯文本重发会有重复推送风险，仍按原有失败语义上报
        val failed = assertIs<MessageSendResult.Failed>(result)
        assertEquals(true, failed.retryable)
        assertEquals(1, gateway.sentRequests.size)
        assertTrue(gateway.sentRequests.single().content.contains("<qqbot-at-everyone />"))
    }

    @Test
    fun `普通群消息不消耗 at-everyone 配额`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway()
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        plugin.sendMessage(
            request = deliveryRequest(
                TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                "普通消息",
            ),
            routeId = "qqbot:qq-official:app-id",
        )
        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Text("开播了"),
                            MessageContent.MentionAll(fallbackText = ""),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Sent>(result)
        assertEquals(2, gateway.sentRequests.size)
        assertFalse(gateway.sentRequests[0].content.contains("qqbot-at-everyone"))
        assertTrue(gateway.sentRequests[1].content.contains("<qqbot-at-everyone />"))
    }

    @Test
    fun `at-everyone 发送超时不上报可重试也不重发`() = runBlocking {
        val plugin = QqBotGatewayPlugin().prepareSendTest()
        val gateway = FakeGateway(
            failFirstGroupSend = java.net.http.HttpTimeoutException("请求超时"),
        )
        plugin.setPrivate("gateway", gateway)
        plugin.setPrivate("running", true)

        val result = plugin.sendMessage(
            request = sendRequest(
                target = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid"),
                batches = listOf(
                    MessageBatch(
                        listOf(
                            MessageContent.Text("开播了"),
                            MessageContent.MentionAll(fallbackText = ""),
                        ),
                    ),
                ),
            ),
            routeId = "qqbot:qq-official:app-id",
        )

        assertIs<MessageSendResult.Uncertain>(result)
        assertEquals(1, gateway.sentRequests.size)
        assertTrue(gateway.sentRequests.single().content.contains("<qqbot-at-everyone />"))
    }

    private val markdownTarget = TargetAddress.of("qq-official", TargetKind.GROUP, "group-openid")
    private val markdownImage = MessageContent.Image("", MediaRef("https://example.com/a(1).png", MediaKind.IMAGE))
    private val markdownBatch = MessageBatch(listOf(markdownImage, MessageContent.Text("说明")))
    private val markdownRoute = "qqbot:qq-official:app-id"

    private fun smartPlugin(gateway: FakeGateway) = QqBotGatewayPlugin().prepareSendTest().apply {
        setPrivate("config", QqBotConfig(messageFormat = QqBotMessageFormat.SMART_MARKDOWN))
        setPrivate("gateway", gateway)
        setPrivate("running", true)
    }

    @Test
    fun 普通模式下显式按钮无权限时只降级当前批次() = runBlocking {
        val gateway = FakeGateway(failFirstGroupSend = QqBotOpenApiException("发送", 403, "304037", "无按钮权限", ""))
        val plugin = smartPlugin(gateway).apply { setPrivate("config", QqBotConfig()) }
        val rich = MessageContent.Text.formatted(listOf(
            MessageTextRun("正文\n"), MessageTextRun("原文", url = "https://example.org", action = MessageTextAction.OPEN_URL),
        ))
        val ordinary = MessageBatch(listOf(MessageContent.Text("下一条")))
        val request = sendRequest(markdownTarget, listOf(MessageBatch(listOf(rich), "markdown"), ordinary), "source")
        val result = assertIs<MessageSendResult.Sent>(plugin.sendMessage(request, markdownRoute))
        assertEquals(2, result.receipts.size)
        assertEquals(listOf(2, 2, 0), gateway.sentRequests.map { it.msgType })
        assertEquals(listOf(1, 2, 3), gateway.sentRequests.map { it.msgSeq })
        assertEquals(listOf("正文", "正文\n原文：https://example.org", "下一条"), gateway.sentRequests.map { it.content })
        assertEquals(listOf(true, false, false), gateway.sentRequests.map { it.keyboard != null })
    }

    private fun rejection(code: String) = QqBotOpenApiException("发送", 400, code, "测试拒绝", "")

    private val action = MessageContent.Text.formatted(listOf(
        MessageTextRun("查看", action = MessageTextAction.OPEN_URL, url = "https://example.org"),
    ))

    @Test
    fun 按钮权限拒绝仅移除键盘并保留多图且随后不再试探() = runBlocking {
        val gateway = FakeGateway(rejections = listOf(rejection("304037")))
        val plugin = smartPlugin(gateway)
        val batch = MessageBatch(List(5) { markdownImage } + action, "markdown")
        repeat(2) { assertIs<MessageSendResult.Sent>(plugin.sendMessage(sendRequest(markdownTarget, listOf(batch), "source"), markdownRoute)) }
        assertEquals(listOf(2, 2, 2), gateway.sentRequests.map { it.msgType })
        assertEquals(listOf(true, false, false), gateway.sentRequests.map { it.keyboard != null })
        assertTrue(gateway.sentRequests.drop(1).all { it.content.contains("查看：https://example.org") && it.content.split("![图片").size == 6 })
        assertTrue(gateway.mediaCalls.isEmpty())
    }

    @Test
    fun 连续拒绝后不重新添加全体或按钮且不影响未拒绝的下一条() = runBlocking {
        for (codes in listOf(listOf("304019", "304039", "50055"), listOf("304039", "304019", "50055"))) {
            val gateway = FakeGateway(rejections = codes.map(::rejection))
            val plugin = smartPlugin(gateway)
            val batch = MessageBatch(listOf(MessageContent.MentionAll(""), action), "markdown")
            val result = plugin.sendMessage(sendRequest(markdownTarget, listOf(batch, batch), "source"), markdownRoute)
            assertEquals(2, assertIs<MessageSendResult.Sent>(result).receipts.size)
            val requests = gateway.sentRequests
            assertEquals(listOf(2, 2, 2, 0, 2), requests.map { it.msgType })
            assertEquals((1..5).toList(), requests.map { it.msgSeq })
            assertTrue(requests.drop(codes.indexOf("304019") + 1).none { QQBOT_MENTION_ALL_SYNTAX in it.content })
            assertTrue(requests.take(4).drop(codes.indexOf("304039") + 1).none { it.keyboard != null })
            assertTrue(requests.last().keyboard != null)
        }
    }

    @Test
    fun 明确无Markdown权限后下一批直接发送普通消息() = runBlocking {
        val gateway = FakeGateway(rejections = listOf(rejection("50056")))
        val plugin = smartPlugin(gateway)
        val batch = MessageBatch(listOf(action), "markdown")
        assertIs<MessageSendResult.Sent>(plugin.sendMessage(sendRequest(markdownTarget, listOf(batch, batch)), markdownRoute))
        assertEquals(listOf(2, 0, 0), gateway.sentRequests.map { it.msgType })
    }

    @Test
    fun 降级途中超时不继续发送也不缓存参数错误() = runBlocking {
        val gateway = FakeGateway(rejections = listOf(rejection("304039"), java.net.http.HttpTimeoutException("timeout")))
        val plugin = smartPlugin(gateway)
        val request = sendRequest(markdownTarget, listOf(MessageBatch(listOf(action), "markdown")))
        assertIs<MessageSendResult.Uncertain>(plugin.sendMessage(request, markdownRoute))
        assertEquals(2, gateway.sentRequests.size)
        assertIs<MessageSendResult.Sent>(plugin.sendMessage(request, markdownRoute))
        assertTrue(gateway.sentRequests.last().keyboard != null)
    }

    @Test
    fun 权限按账号与能力隔离且到期后自动恢复() {
        var now = 0L
        val policy = QqBotMarkdownPolicy { now }
        val keyboard = QqBotMarkdownPolicy.Capability.KEYBOARD
        val markdown = QqBotMarkdownPolicy.Capability.MARKDOWN
        assertTrue(policy.rejected("a", "304037"))
        assertFalse(policy.rejected("a", "304037"))
        assertTrue(policy.allowed("b", keyboard))
        assertTrue(policy.allowed("a", markdown))
        assertFalse(policy.allowed("a", keyboard))
        now += 30 * 60_000L
        assertTrue(policy.allowed("a", keyboard))
        for (code in listOf("304036", "40034127", "50056")) {
            assertTrue(policy.rejected("a", code))
            assertFalse(policy.allowed("a", markdown))
            assertTrue(policy.allowed("a", keyboard))
            now += 30 * 60_000L
            assertTrue(policy.allowed("a", markdown))
        }
    }

    @Test
    fun 智能模式合并图文并保留分段引用配额及回执() = runBlocking {
        val gateway = FakeGateway()
        val plugin = smartPlugin(gateway)
        plugin.setPrivate("messageIndexKeeper", QqBotMessageIndexKeeper().apply { remember("source", "ref-index") })
        val batch = MessageBatch(listOf(markdownImage, MessageContent.MentionAll(""), markdownImage))
        val result = plugin.sendMessage(sendRequest(markdownTarget, listOf(batch, markdownBatch), "source"), markdownRoute)
        val sent = assertIs<MessageSendResult.Sent>(result)
        assertEquals(listOf(2, 2), gateway.sentRequests.map { it.msgType })
        assertEquals(listOf(1, 2), gateway.sentRequests.map { it.msgSeq })
        assertTrue(gateway.sentRequests.all { it.referenceMessageId == "ref-index" && it.replyToMessageId == "source" })
        assertEquals(2, gateway.sentRequests.first().content.split("![图片").size - 1)
        assertTrue(QQBOT_MENTION_ALL_SYNTAX in gateway.sentRequests.first().content)
        assertEquals(listOf("REFIDX_group_1==", "REFIDX_group_2=="), sent.receipts.map { it.platformReferenceId })
        assertTrue(gateway.mediaCalls.isEmpty())
    }

    @Test
    fun 仅明确拒绝时降级一次且使用新的回复序号() = runBlocking {
        val gateway = FakeGateway(failFirstGroupSend = QqBotOpenApiException("发送", 400, "304010", "转存失败", ""))
        val plugin = smartPlugin(gateway)
        plugin.setPrivate("messageIndexKeeper", QqBotMessageIndexKeeper().apply { remember("source", "ref-index") })
        val result = plugin.sendMessage(sendRequest(markdownTarget, listOf(markdownBatch), "source"), markdownRoute)
        assertIs<MessageSendResult.Sent>(result)
        assertEquals(listOf(2, 7), gateway.sentRequests.map { it.msgType })
        assertEquals(listOf(1, 2), gateway.sentRequests.map { it.msgSeq })
        assertTrue(gateway.sentRequests.all { it.referenceMessageId == "ref-index" })
    }

    @Test
    fun 本地绘图首次上传与缓存命中均按原比例声明相同的尺寸() = runBlocking {
        var uploads = 0
        val store = QqBotMarkdownMediaStore("app-id", null, {
            uploads++
            MarkdownResource("id", "qqbot-media://image/v1/demo", 300)
        }, { error("不应淘汰") })
        val gateway = FakeGateway(markdownMedia = store)
        val plugin = smartPlugin(gateway)
        val file = Files.createTempFile("qqbot-draw-size", ".png")
        try {
            val picture = java.awt.image.BufferedImage(1080, 720, java.awt.image.BufferedImage.TYPE_INT_RGB)
            javax.imageio.ImageIO.write(picture, "png", file.toFile())
            val ref = MediaRef(file.toString(), MediaKind.IMAGE)
            // 同一动态重新绘图后，历史消息仍可能携带旧版竖图的尺寸。
            val stale = ref.copy(width = 720, height = 1080)
            for (media in listOf(stale, ref, ref.copy(width = 1080, height = 720), stale)) {
                val batch = MessageBatch(listOf(MessageContent.Image("", media)), "markdown")
                val request = sendRequest(markdownTarget, listOf(batch))
                assertIs<MessageSendResult.Sent>(plugin.sendMessage(request, markdownRoute))
            }
            assertEquals(1, uploads)
            assertEquals(List(4) { "![图片 #600px #400px](qqbot-media://image/v1/demo)" }, gateway.sentRequests.map { it.content })
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun 上传前失败不占用被动回复次数() = runBlocking {
        val gateway = FakeGateway()
        val plugin = smartPlugin(gateway)
        val batch = MessageBatch(listOf(MessageContent.Image("", MediaRef(createTempImage().toString())), MessageContent.Text("图")))
        assertIs<MessageSendResult.Sent>(plugin.sendMessage(sendRequest(markdownTarget, listOf(batch), "source"), markdownRoute))
        assertEquals(7, gateway.sentRequests.single().msgType)
        assertEquals(1, gateway.sentRequests.single().msgSeq)
    }

    @Test
    fun 降级后配额不足不发送残缺图片组() = runBlocking {
        val gateway = FakeGateway(failFirstGroupSend = QqBotOpenApiException("发送", 400, "50055", "格式错误", ""))
        val plugin = smartPlugin(gateway)
        val batch = MessageBatch(List(5) { markdownImage })
        val result = plugin.sendMessage(sendRequest(markdownTarget, listOf(batch), "source"), markdownRoute)
        assertFalse(assertIs<MessageSendResult.Failed>(result).retryable)
        assertEquals(2, gateway.sentRequests.single().msgType)
    }

    @Test
    fun 超时和限流不自动改发普通消息() = runBlocking {
        listOf(java.net.http.HttpTimeoutException("timeout"), QqBotOpenApiException("发送", 429, "504000", "限流", ""),
            QqBotOpenApiException("发送", 400, "50055", "不确定", "", outcomeUnknownFlag = true)).forEach { error ->
            val gateway = FakeGateway(failFirstGroupSend = error)
            val plugin = smartPlugin(gateway)
            val result = plugin.sendMessage(sendRequest(markdownTarget, listOf(markdownBatch)), markdownRoute)
            if (error is QqBotOpenApiException && error.statusCode == 429) assertIs<MessageSendResult.Failed>(result)
            else assertIs<MessageSendResult.Uncertain>(result)
            assertEquals(2, gateway.sentRequests.single().msgType)
        }
    }

    private fun QqBotGatewayPlugin.prepareSendTest(): QqBotGatewayPlugin {
        setPrivate("config", QqBotConfig())
        val keeper = QqBotReplySeqKeeper()
        setPrivate("retryReplySeqKeeper", keeper)
        activeKeeper = keeper
        return this
    }

    private fun createTempImage(): Path {
        val dir = Files.createTempDirectory("qqbot-send-test")
        val file = dir.resolve("image.png")
        Files.write(file, byteArrayOf(1, 2, 3, 4))
        file.toFile().deleteOnExit()
        dir.toFile().deleteOnExit()
        return file
    }

    private fun deliveryRequest(target: TargetAddress, text: String): MessageSendRequest {
        return sendRequest(
            target = target,
            batches = listOf(MessageBatch(listOf(MessageContent.Text(text)))),
        )
    }

    private fun deliveryRequest(target: TargetAddress, batches: List<MessageBatch>): MessageSendRequest {
        return sendRequest(target = target, batches = batches)
    }

    private fun sendRequest(
        target: TargetAddress,
        batches: List<MessageBatch>,
        replyToMessageId: String? = null,
    ): MessageSendRequest {
        if (replyToMessageId != null) {
            activeKeeper?.remember("app-id", target, replyToMessageId, System.currentTimeMillis() / 1000)
        }
        batches.flatMap { it.content }.filterIsInstance<MessageContent.Reply>().forEach {
            activeKeeper?.remember("app-id", target, it.messageId, System.currentTimeMillis() / 1000)
        }
        val message = Message(
            id = "message-1",
            time = 1,
            targets = listOf(target),
            batches = batches,
            replyToMessageId = replyToMessageId,
        )
        return MessageSendRequest(
            message = message,
            target = target,
        )
    }

    private class FakeGateway(
        private val state: MessageSinkRouteState = MessageSinkRouteState.READY,
        private val avatar: MediaRef? = null,
        private val failFirstGroupSend: Throwable? = null,
        private val rejections: List<Throwable> = emptyList(),
        override val markdownMedia: QqBotMarkdownMediaStore? = null,
    ) : QqBotGateway {
        val sendCalls: MutableList<String> = mutableListOf()
        val sentRequests: MutableList<QqBotSendRequest> = mutableListOf()
        val mediaCalls: MutableList<QqBotMediaResourceSource> = mutableListOf()
        val recallCalls: MutableList<String> = mutableListOf()
        private var groupSendAttempted: Boolean = false

        override suspend fun connect(onIncomingEvent: (QqBotIncomingEvent) -> Unit) {
        }

        override suspend fun availableAccounts(): List<QqBotRuntimeAccount> {
            return listOf(
                QqBotRuntimeAccount(accountId = "app-id", name = "测试 Bot", state = state, avatar = avatar),
            )
        }

        override suspend fun sendUserMessage(
            accountId: String,
            openid: String,
            request: QqBotSendRequest,
        ): QqBotSendReceipt {
            sentRequests += request
            sendCalls += "$accountId:user:$openid:${request.content}"
            return QqBotSendReceipt(messageId = "user-send-1")
        }

        override suspend fun sendGroupMessage(
            accountId: String,
            groupOpenid: String,
            request: QqBotSendRequest,
        ): QqBotSendReceipt {
            sentRequests += request
            rejections.getOrNull(sentRequests.lastIndex)?.let { throw it }
            if (!groupSendAttempted) {
                groupSendAttempted = true
                failFirstGroupSend?.let { throw it }
            }
            sendCalls += "$accountId:group:$groupOpenid:${request.content}"
            return QqBotSendReceipt(messageId = "group-send-1", platformReferenceId = "REFIDX_group_${request.msgSeq}==")
        }

        override suspend fun sendUserMediaMessage(
            accountId: String,
            openid: String,
            media: QqBotMediaResourceSource,
            request: QqBotSendRequest,
        ): QqBotSendReceipt {
            sentRequests += request
            mediaCalls += media
            sendCalls += "$accountId:user-media:$openid:${media.fileType}:${media.debugValue()}:${request.content}"
            return QqBotSendReceipt(messageId = "user-media-send-1")
        }

        override suspend fun sendGroupMediaMessage(
            accountId: String,
            groupOpenid: String,
            media: QqBotMediaResourceSource,
            request: QqBotSendRequest,
        ): QqBotSendReceipt {
            sentRequests += request
            mediaCalls += media
            sendCalls += "$accountId:group-media:$groupOpenid:${media.fileType}:${media.debugValue()}:${request.content}"
            return QqBotSendReceipt(messageId = "group-media-send-1")
        }

        override suspend fun recallUserMessage(accountId: String, openid: String, messageId: String) {
            recallCalls += "$accountId:user:$openid:$messageId"
        }

        override suspend fun recallGroupMessage(accountId: String, groupOpenid: String, messageId: String) {
            recallCalls += "$accountId:group:$groupOpenid:$messageId"
        }

        override fun close() {
        }

        private fun QqBotMediaResourceSource.debugValue(): String {
            return url ?: localFile?.fileName?.toString().orEmpty()
        }
    }

    private class FailingGateway(
        private val error: Throwable,
    ) : QqBotGateway {
        override suspend fun connect(onIncomingEvent: (QqBotIncomingEvent) -> Unit) {
        }

        override suspend fun availableAccounts(): List<QqBotRuntimeAccount> {
            return listOf(QqBotRuntimeAccount(accountId = "app-id", name = "测试 Bot"))
        }

        override suspend fun sendUserMessage(
            accountId: String,
            openid: String,
            request: QqBotSendRequest,
        ): QqBotSendReceipt = throw error

        override suspend fun sendGroupMessage(
            accountId: String,
            groupOpenid: String,
            request: QqBotSendRequest,
        ): QqBotSendReceipt = throw error

        override suspend fun sendUserMediaMessage(
            accountId: String,
            openid: String,
            media: QqBotMediaResourceSource,
            request: QqBotSendRequest,
        ): QqBotSendReceipt = throw error

        override suspend fun sendGroupMediaMessage(
            accountId: String,
            groupOpenid: String,
            media: QqBotMediaResourceSource,
            request: QqBotSendRequest,
        ): QqBotSendReceipt = throw error

        override suspend fun recallUserMessage(accountId: String, openid: String, messageId: String) {
            throw error
        }

        override suspend fun recallGroupMessage(accountId: String, groupOpenid: String, messageId: String) {
            throw error
        }

        override fun close() {
        }
    }
}

private fun Any.setPrivate(name: String, value: Any?) {
    val field = javaClass.getDeclaredField(name)
    field.isAccessible = true
    field.set(this, value)
}
