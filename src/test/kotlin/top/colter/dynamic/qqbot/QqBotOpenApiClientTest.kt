package top.colter.dynamic.qqbot

import java.time.Duration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class QqBotOpenApiClientTest {
    @Test
    fun markdownKeyboardUsesQQMessageShape() {
        val transport = FakeQqBotHttpTransport(postResponses = ArrayDeque(listOf(
            QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
            QqBotHttpResponse(200, """{"id":"group-id"}"""),
            QqBotHttpResponse(200, """{"id":"user-id"}"""),
        )))
        val client = QqBotOpenApiClient(QqBotConfig(appId = "app-id", appSecret = "secret"), transport)
        val request = QqBotSendRequest(
            content = "## 标题", msgType = QQBOT_MARKDOWN_MSG_TYPE,
            keyboard = QqBotKeyboard(listOf(QqBotKeyboardRow(listOf(
                QqBotKeyboardButton("open", "打开", 1, 0, "https://example.org"),
                QqBotKeyboardButton("cmd", "帮助", 0, 2, "/db help", enter = true),
                QqBotKeyboardButton("input", "搜索", 0, 2, "/db search "),
            )))),
        )
        for (scope in listOf(QqBotOpenApiScope.Group("group-openid"), QqBotOpenApiScope.User("user-openid"))) {
            client.sendMessage(scope, request)
            val body = Json.parseToJsonElement(transport.posts.last().body).jsonObject
            assertEquals(2, body.getValue("msg_type").jsonPrimitive.int)
            assertEquals("## 标题", body.getValue("markdown").jsonObject.getValue("content").jsonPrimitive.content)
            val rows = body.getValue("keyboard").jsonObject.getValue("content").jsonObject.getValue("rows").jsonArray
            val actions = rows.single().jsonObject.getValue("buttons").jsonArray.map { it.jsonObject.getValue("action").jsonObject }
            assertEquals(3, actions.size)
            assertEquals("https://example.org", actions[0].getValue("data").jsonPrimitive.content)
            assertEquals(null, actions[0]["enter"])
            assertEquals((scope is QqBotOpenApiScope.User).toString(), actions[1].getValue("enter").jsonPrimitive.content)
            assertEquals("false", actions[2].getValue("enter").jsonPrimitive.content)
            assertEquals("/db search ", actions[2].getValue("data").jsonPrimitive.content)
        }
    }

    @Test
    fun `访问令牌请求使用统一域名与官方应用凭据格式`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = " app-id ", appSecret = " secret "),
            transport = transport,
            nowMillis = { 1_000L },
        )

        val token = client.accessToken()

        assertEquals("token-a", token.value)
        assertEquals(7_201_000L, token.expiresAtMillis)
        assertEquals("https://api.bot.qq.com/app/getAppAccessToken", transport.posts.single().url)
        val body = Json.parseToJsonElement(transport.posts.single().body).jsonObject
        assertEquals("app-id", body.getValue("appId").jsonPrimitive.content)
        assertEquals("secret", body.getValue("clientSecret").jsonPrimitive.content)
    }

    @Test
    fun `访问令牌在刷新提前量前保持缓存`() {
        var now = 10_000L
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":120}"""),
                    QqBotHttpResponse(200, """{"access_token":"token-b","expires_in":120}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
            nowMillis = { now },
        )

        assertEquals("token-a", client.accessToken().value)
        assertEquals("token-a", client.accessToken().value)
        assertEquals(1, transport.posts.size)

        now = 80_001L

        assertEquals("token-b", client.accessToken().value)
        assertEquals(2, transport.posts.size)
    }

    @Test
    fun `网关接入点使用 QQBot 授权并解析限制信息`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
            getResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(
                        200,
                        """
                            {
                              "url":"wss://api.bot.qq.com/websocket/",
                              "shards":1,
                              "session_start_limit":{
                                "total":1000,
                                "remaining":999,
                                "reset_after":86400000,
                                "max_concurrency":1
                              }
                            }
                        """.trimIndent(),
                    ),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val endpoint = client.gatewayBotEndpoint()

        assertEquals("wss://api.bot.qq.com/websocket/", endpoint.url)
        assertEquals(1, endpoint.shards)
        assertEquals(1000, endpoint.sessionStartLimit?.total)
        assertEquals(999, endpoint.sessionStartLimit?.remaining)
        assertEquals(86_400_000L, endpoint.sessionStartLimit?.resetAfterMillis)
        assertEquals(1, endpoint.sessionStartLimit?.maxConcurrency)
        assertEquals("https://api.bot.qq.com/gateway/bot", transport.gets.single().url)
        assertEquals("QQBot token-a", transport.gets.single().headers.getValue("Authorization"))
    }

    @Test
    fun `OpenAPI 错误包含状态码业务码和消息`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(401, """{"err_code":11243,"message":"token invalid"}""")),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val error = assertFailsWith<QqBotOpenApiException> {
            client.accessToken()
        }

        assertEquals(401, error.statusCode)
        assertEquals("11243", error.code)
        assertEquals("token invalid", error.apiMessage)
        assertEquals(
            "获取 QQ 官方机器人访问令牌失败：状态码=401 业务码=11243 消息=token invalid",
            error.message,
        )
    }

    @Test
    fun `回复窗口过期等业务码判定为不可重试`() {
        val nonRetryableCodes = listOf(
            "304103", "40034005", "40034024", "40034025", "40034026", "40034027", "40034128",
            "22006", "304061", "304080", "40054007", "40054010", "40054018", "50059",
            "40034006", "40054002", "40054003", "40054013", "40034101",
            "40054004", "40054005",
            "850019", "850031",
        )
        val retryableCodes = listOf("11243", "40034100", "40093001", null, "")

        nonRetryableCodes.forEach { code ->
            val error = openApiException(code)
            assertEquals(false, error.retryable, "业务码 $code 应判定为不可重试")
        }
        retryableCodes.forEach { code ->
            val error = openApiException(code)
            assertEquals(true, error.retryable, "业务码 $code 应保持可重试")
        }
    }

    @Test
    fun `发送异常类业务码判定为状态未知`() {
        val unknownCodes = listOf("50055001", "50055002", "50055006")
        val knownCodes = listOf("40034005", "40034100", null)

        unknownCodes.forEach { code ->
            assertEquals(true, openApiException(code).outcomeUnknown, "业务码 $code 应判定为状态未知")
        }
        knownCodes.forEach { code ->
            assertEquals(false, openApiException(code).outcomeUnknown, "业务码 $code 不应判定为状态未知")
        }
    }

    @Test
    fun `发送接口 2xx 但缺少消息 ID 时判定为状态未知`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"timestamp":"2026-06-19T04:00:00Z"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val error = assertFailsWith<QqBotOpenApiException> {
            client.sendMessage(
                scope = QqBotOpenApiScope.Group("group-openid"),
                request = QqBotSendRequest(content = "hello", replyToMessageId = "source-msg"),
            )
        }

        assertEquals(true, error.outcomeUnknown)
    }

    @Test
    fun `发送接口成功但响应无法解析时判定为状态未知`() {
        for (body in listOf("", "{\"id\":", "[]", "null", "<html>error</html>")) {
            val transport = FakeQqBotHttpTransport(
                postResponses = ArrayDeque(listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, body),
                )),
            )
            val client = QqBotOpenApiClient(
                config = QqBotConfig(appId = "app-id", appSecret = "secret"),
                transport = transport,
            )

            val error = assertFailsWith<QqBotOpenApiException> {
                client.sendMessage(QqBotOpenApiScope.Group("group"), QqBotSendRequest(content = "hello"))
            }

            assertEquals(true, error.outcomeUnknown, "无法解析的回执：$body")
            assertEquals(2, transport.posts.size)
        }
    }

    @Test
    fun `媒体准备响应无法解析仍可重试且不是消息状态未知`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(listOf(
                QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                QqBotHttpResponse(200, ""),
            )),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val error = assertFailsWith<QqBotOpenApiException> {
            client.prepareMedia(
                QqBotOpenApiScope.Group("group"),
                QqBotMediaPrepareRequest(fileType = QqBotMediaFileType.IMAGE, url = "https://example.com/a.png"),
            )
        }

        assertEquals(false, error.outcomeUnknown)
        assertEquals(true, error.retryable)
    }

    @Test
    fun `鉴权请求收到 401 时刷新令牌并只重试一次`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(401, """{"code":"401","message":"token expired"}"""),
                    QqBotHttpResponse(200, """{"access_token":"token-b","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"send-1"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val receipt = client.sendMessage(
            scope = QqBotOpenApiScope.Group("group-openid"),
            request = QqBotSendRequest(content = "hello", replyToMessageId = "source-msg"),
        )

        assertEquals("send-1", receipt.messageId)
        assertEquals("QQBot token-b", transport.posts.last().headers.getValue("Authorization"))
        assertEquals(4, transport.posts.size)
    }

    @Test
    fun `主动消息限流同时考虑机器人和单目标维度`() {
        var nowMillis = 0L
        val sleeps = mutableListOf<Long>()
        val limiter = QqBotMessageRateLimiter(
            globalIntervalMillis = 2_100L,
            targetIntervalMillis = 3_100L,
            nowMillis = { nowMillis },
            sleepMillis = { delayMillis ->
                sleeps += delayMillis
                nowMillis += delayMillis
            },
        )

        limiter.acquire(QqBotOpenApiScope.Group("group-a"))
        limiter.acquire(QqBotOpenApiScope.Group("group-a"))
        limiter.acquire(QqBotOpenApiScope.Group("group-b"))

        assertEquals(listOf(3_100L, 2_100L), sleeps)
    }

    @Test
    fun `并发预约按实际发送时间推进两个限流窗口`() {
        val reservations = mutableListOf<Long>()
        val limiter = QqBotMessageRateLimiter(
            nowMillis = { 0L },
            sleepMillis = reservations::add,
        )
        listOf("a", "a", "b", "b", "a").forEach { target ->
            limiter.acquire(QqBotOpenApiScope.Group(target))
        }
        assertEquals(listOf(3_100L, 5_200L, 8_300L, 10_400L), reservations)
    }

    @Test
    fun `上传通道临时故障码判定为可重试瞬态`() {
        val transientCodes = listOf("40093001", "850026", "850027")
        transientCodes.forEach { code ->
            val error = openApiException(code)
            assertEquals(true, error.transientUploadFailure, "业务码 $code 应判定为上传瞬态故障")
            assertEquals(true, error.retryable, "上传瞬态故障应保持可重试")
        }
    }

    private fun openApiException(code: String?): QqBotOpenApiException {
        return QqBotOpenApiException(
            action = "发送 QQ 官方机器人消息",
            statusCode = 400,
            code = code,
            message = "业务错误",
            body = """{"err_code":"$code"}""",
        )
    }

    @Test
    fun `网关接入点拒绝缺失 url 的响应`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
            getResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"shards":1}""")),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val error = assertFailsWith<QqBotOpenApiException> {
            client.gatewayBotEndpoint()
        }

        assertEquals("响应缺少 url", error.apiMessage)
        assertEquals(
            "获取 QQ 官方机器人 WebSocket 接入点失败：状态码=200 消息=响应缺少 url",
            error.message,
        )
    }

    @Test
    fun `单聊消息发送提交官方文本负载`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"send-1","timestamp":"2026-06-19T04:00:00Z"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val receipt = client.sendMessage(
            scope = QqBotOpenApiScope.User("user/open id"),
            request = QqBotSendRequest(
                content = "hello",
                replyToMessageId = "source-msg",
                msgSeq = 2,
            ),
        )

        assertEquals("send-1", receipt.messageId)
        val sent = transport.posts.last()
        assertEquals("https://api.bot.qq.com/v2/users/user%2Fopen%20id/messages", sent.url)
        assertEquals("QQBot token-a", sent.headers.getValue("Authorization"))
        val body = Json.parseToJsonElement(sent.body).jsonObject
        assertEquals("hello", body.getValue("content").jsonPrimitive.content)
        assertEquals(0, body.getValue("msg_type").jsonPrimitive.int)
        assertEquals("source-msg", body.getValue("msg_id").jsonPrimitive.content)
        assertEquals(2, body.getValue("msg_seq").jsonPrimitive.int)
    }

    @Test
    fun `群聊消息发送可以提交无回复 id 的纯文本`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"group-send-1"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val receipt = client.sendMessage(
            scope = QqBotOpenApiScope.Group("group-openid"),
            request = QqBotSendRequest(content = "group hello"),
        )

        assertEquals("group-send-1", receipt.messageId)
        val sent = transport.posts.last()
        assertEquals("https://api.bot.qq.com/v2/groups/group-openid/messages", sent.url)
        val body = Json.parseToJsonElement(sent.body).jsonObject
        assertEquals("group hello", body.getValue("content").jsonPrimitive.content)
        assertEquals(false, "msg_id" in body)
        assertEquals(false, "msg_seq" in body)
    }

    @Test
    fun `群聊被动回复提交 msg_id 和 msg_seq`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"group-reply-1"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val receipt = client.sendMessage(
            scope = QqBotOpenApiScope.Group("group-openid"),
            request = QqBotSendRequest(
                content = "连通性正常",
                replyToMessageId = "group-msg-2",
                msgSeq = 1,
            ),
        )

        assertEquals("group-reply-1", receipt.messageId)
        val body = Json.parseToJsonElement(transport.posts.last().body).jsonObject
        assertEquals("连通性正常", body.getValue("content").jsonPrimitive.content)
        assertEquals(0, body.getValue("msg_type").jsonPrimitive.int)
        assertEquals("group-msg-2", body.getValue("msg_id").jsonPrimitive.content)
        assertEquals(1, body.getValue("msg_seq").jsonPrimitive.int)
    }

    @Test
    fun `发送回执保留独立的 QQ 引用索引`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"ordinary-id","ext_info":{"ref_idx":"REFIDX_send=="}}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val receipt = client.sendMessage(QqBotOpenApiScope.Group("group-openid"), QqBotSendRequest(content = "hello"))

        assertEquals("ordinary-id", receipt.messageId)
        assertEquals("REFIDX_send==", receipt.platformReferenceId)
    }

    @Test
    fun `单聊富媒体 URL 上传提交官方文件负载`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"file_uuid":"uuid-1","file_info":"file-info-1","ttl":3600}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val resource = client.prepareMedia(
            scope = QqBotOpenApiScope.User("user/open id"),
            request = QqBotMediaPrepareRequest(
                fileType = QqBotMediaFileType.IMAGE,
                url = " https://example.com/a.png ",
            ),
        )

        assertEquals("file-info-1", resource.fileInfo)
        assertEquals("uuid-1", resource.fileUuid)
        assertEquals(3600L, resource.ttlSeconds)
        val sent = transport.posts.last()
        assertEquals("https://api.bot.qq.com/v2/users/user%2Fopen%20id/files", sent.url)
        assertEquals("QQBot token-a", sent.headers.getValue("Authorization"))
        val body = Json.parseToJsonElement(sent.body).jsonObject
        assertEquals(1, body.getValue("file_type").jsonPrimitive.int)
        assertEquals("https://example.com/a.png", body.getValue("url").jsonPrimitive.content)
        assertEquals(false, body.getValue("srv_send_msg").jsonPrimitive.boolean)
        assertEquals(false, "file_data" in body)
    }

    @Test
    fun `富媒体分片上传合并提交 upload_id 负载`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"file_info":"file-info-1"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val resource = client.prepareMedia(
            scope = QqBotOpenApiScope.Group("group-openid"),
            request = QqBotMediaPrepareRequest(
                fileType = QqBotMediaFileType.VIDEO,
                uploadId = " upload_1 ",
                fileName = "demo.mp4",
            ),
        )

        assertEquals("file-info-1", resource.fileInfo)
        val body = Json.parseToJsonElement(transport.posts.last().body).jsonObject
        assertEquals(2, body.getValue("file_type").jsonPrimitive.int)
        assertEquals("upload_1", body.getValue("upload_id").jsonPrimitive.content)
        assertEquals("demo.mp4", body.getValue("file_name").jsonPrimitive.content)
        assertEquals(null, body["url"]?.jsonPrimitive?.contentOrNull)
        assertEquals(false, body.getValue("srv_send_msg").jsonPrimitive.boolean)
    }

    @Test
    fun `富媒体资源登记拒绝空资源数据`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val error = assertFailsWith<IllegalArgumentException> {
            client.prepareMedia(
                scope = QqBotOpenApiScope.User("user-openid"),
                request = QqBotMediaPrepareRequest(fileType = QqBotMediaFileType.IMAGE),
            )
        }

        assertEquals("QQ 官方机器人富媒体资源 URL 或 upload_id 不能同时为空", error.message)
    }

    @Test
    fun `分片上传预上传解析 upload_id 与分片列表`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(
                        200,
                        """
                            {
                              "upload_id":"upload_1",
                              "block_size":"10485760",
                              "parts":[
                                {"index":0,"presigned_url":"https://cos.example.com/p1","block_size":"10485760"},
                                {"index":1,"presigned_url":"https://cos.example.com/p2","block_size":"10485760"}
                              ],
                              "upload_config":{"concurrency":2,"retry_timeout":300,"retry_delay":1}
                            }
                        """.trimIndent(),
                    ),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val ticket = client.prepareUpload(
            scope = QqBotOpenApiScope.User("user-openid"),
            request = QqBotUploadPrepareRequest(
                fileType = QqBotMediaFileType.VIDEO,
                fileSizeBytes = 15_000_000L,
                fileName = "demo.mp4",
                md5 = "md5-value",
                sha1 = "sha1-value",
                md5Prefix = "md5-prefix",
            ),
        )

        assertEquals("upload_1", ticket.uploadId)
        assertEquals(10_485_760L, ticket.blockSizeBytes)
        assertEquals(2, ticket.parts.size)
        assertEquals(2, ticket.concurrency)
        val sent = transport.posts.last()
        assertEquals("https://api.bot.qq.com/v2/users/user-openid/upload_prepare", sent.url)
        assertEquals(Duration.ofSeconds(30), sent.timeout)
        val body = Json.parseToJsonElement(sent.body).jsonObject
        assertEquals(2, body.getValue("file_type").jsonPrimitive.int)
        assertEquals("15000000", body.getValue("file_size").jsonPrimitive.content)
        assertEquals("demo.mp4", body.getValue("file_name").jsonPrimitive.content)
        assertEquals("md5-value", body.getValue("md5").jsonPrimitive.content)
        assertEquals("sha1-value", body.getValue("sha1").jsonPrimitive.content)
        assertEquals("md5-prefix", body.getValue("md5_10m").jsonPrimitive.content)
    }

    @Test
    fun `分片上传分片 PUT 到预签名 URL 且不携带鉴权头`() {
        val transport = FakeQqBotHttpTransport(
            putResponses = ArrayDeque(listOf(QqBotHttpResponse(200, ""))),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        client.putUploadPart("https://cos.example.com/p1", byteArrayOf(1, 2, 3))

        val put = transport.puts.single()
        assertEquals("https://cos.example.com/p1", put.url)
        assertEquals(listOf<Byte>(1, 2, 3), put.bytes.toList())
        assertEquals(Duration.ofSeconds(60), put.timeout)
    }

    @Test
    fun `分片上传透传剩余超时预算`() {
        val transport = FakeQqBotHttpTransport(
            putResponses = ArrayDeque(listOf(QqBotHttpResponse(200, ""))),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        client.putUploadPart("https://cos.example.com/p1", byteArrayOf(1, 2, 3), Duration.ofSeconds(7))

        assertEquals(Duration.ofSeconds(7), transport.puts.single().timeout)
    }

    @Test
    fun `分片上传分片完成提交 upload_id 与分片信息`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, ""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        client.finishUploadPart(
            scope = QqBotOpenApiScope.Group("group-openid"),
            request = QqBotUploadPartFinishRequest(
                uploadId = "upload_1",
                partIndex = 0,
                blockSizeBytes = 1_048_576L,
                md5 = "part-md5",
            ),
        )

        val sent = transport.posts.last()
        assertEquals("https://api.bot.qq.com/v2/groups/group-openid/upload_part_finish", sent.url)
        assertEquals(Duration.ofSeconds(30), sent.timeout)
        val body = Json.parseToJsonElement(sent.body).jsonObject
        assertEquals("upload_1", body.getValue("upload_id").jsonPrimitive.content)
        assertEquals(0, body.getValue("part_index").jsonPrimitive.int)
        assertEquals("1048576", body.getValue("block_size").jsonPrimitive.content)
        assertEquals("part-md5", body.getValue("md5").jsonPrimitive.content)
    }

    @Test
    fun `群聊纯富媒体消息省略正文并保留媒体和引用`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"media-send-1"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val receipt = client.sendMessage(
            scope = QqBotOpenApiScope.Group("group-openid"),
            request = QqBotSendRequest(
                content = " \n",
                msgType = QQBOT_MEDIA_MSG_TYPE,
                mediaFileInfo = " file-info-1 ",
                replyToMessageId = "source-msg",
                msgSeq = 2,
                referenceMessageId = "REFIDX_source",
            ),
        )

        assertEquals("media-send-1", receipt.messageId)
        val body = Json.parseToJsonElement(transport.posts.last().body).jsonObject
        assertFalse("content" in body)
        assertEquals(7, body.getValue("msg_type").jsonPrimitive.int)
        assertEquals("file-info-1", body.getValue("media").jsonObject.getValue("file_info").jsonPrimitive.content)
        assertEquals("source-msg", body.getValue("msg_id").jsonPrimitive.content)
        assertEquals(2, body.getValue("msg_seq").jsonPrimitive.int)
        assertEquals("REFIDX_source", body.getValue("message_reference").jsonObject.getValue("message_id").jsonPrimitive.content)
    }

    @Test
    fun `单聊富媒体消息仅在有说明时提交正文`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"media-send-1"}"""),
                    QqBotHttpResponse(200, """{"id":"media-send-2"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )
        val scope = QqBotOpenApiScope.User("user-openid")
        val media = QqBotSendRequest(content = "", msgType = QQBOT_MEDIA_MSG_TYPE, mediaFileInfo = "file-info")

        client.sendMessage(scope, media)
        client.sendMessage(scope, media.copy(content = "图片说明"))

        val (imageOnly, imageWithCaption) = transport.posts.takeLast(2).map { Json.parseToJsonElement(it.body).jsonObject }
        assertFalse("content" in imageOnly)
        assertEquals("图片说明", imageWithCaption.getValue("content").jsonPrimitive.content)
    }

    @Test
    fun `回复携带引用索引时提交 message_reference`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"group-send-1"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        client.sendMessage(
            scope = QqBotOpenApiScope.Group("group-openid"),
            request = QqBotSendRequest(
                content = "译文",
                replyToMessageId = "group-msg-1",
                referenceMessageId = " REFIDX_self== ",
            ),
        )

        val body = Json.parseToJsonElement(transport.posts.last().body).jsonObject
        // 被动回复（msg_id/msg_seq）与引用展示（message_reference）是两个独立字段，同时携带
        assertEquals("group-msg-1", body.getValue("msg_id").jsonPrimitive.content)
        assertEquals(1, body.getValue("msg_seq").jsonPrimitive.int)
        assertEquals(
            "REFIDX_self==",
            body.getValue("message_reference").jsonObject.getValue("message_id").jsonPrimitive.content,
        )
    }

    @Test
    fun `没有引用索引时不提交 message_reference`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}"""),
                    QqBotHttpResponse(200, """{"id":"group-send-2"}"""),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        client.sendMessage(
            scope = QqBotOpenApiScope.Group("group-openid"),
            request = QqBotSendRequest(content = "译文", replyToMessageId = "group-msg-1"),
        )

        val body = Json.parseToJsonElement(transport.posts.last().body).jsonObject
        assertEquals("group-msg-1", body.getValue("msg_id").jsonPrimitive.content)
        assertTrue(!body.containsKey("message_reference"))
    }

    @Test
    fun `群信息接口解析群名称与人数`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
            getResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(
                        200,
                        """
                            {
                              "group_openid":"group-openid",
                              "union_group_openid":"union-group-openid",
                              "group_name":"测试群",
                              "group_finger_memo":"",
                              "group_member_num":5
                            }
                        """.trimIndent(),
                    ),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val info = client.groupInfo("group/open id")

        assertEquals("group-openid", info.groupOpenid)
        assertEquals("union-group-openid", info.unionOpenId)
        assertEquals("测试群", info.name)
        assertEquals(5, info.memberCount)
        val request = transport.gets.single()
        assertEquals("https://api.bot.qq.com/v2/groups/group%2Fopen%20id/info", request.url)
        assertEquals("QQBot token-a", request.headers.getValue("Authorization"))
    }

    @Test
    fun `用户资料接口解析昵称头像且正确编码路径`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
            getResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"username":" 测试用户 ","avatar":"http://thirdqq.qlogo.cn/avatar","allow_proactive_msg":false}""")),
            ),
        )
        val client = QqBotOpenApiClient(QqBotConfig(appId = "app-id", appSecret = "secret"), transport)

        val info = client.userInfo("user/open id")

        assertEquals("测试用户", info.name)
        assertEquals("https://thirdqq.qlogo.cn/avatar", info.avatar)
        assertEquals("https://api.bot.qq.com/v2/users/user%2Fopen%20id/info", transport.gets.single().url)
        assertEquals("QQBot token-a", transport.gets.single().headers["Authorization"])
    }

    @Test
    fun `机器人资料接口解析名称并把头像归一到 https`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
            getResponses = ArrayDeque(
                listOf(
                    QqBotHttpResponse(
                        200,
                        """
                            {
                              "id":"2664901145947526480",
                              "username":"PuniBot-测试中",
                              "avatar":"http://thirdqq.qlogo.cn/g?b=oidb&k=abc&s=0",
                              "bot":true,
                              "union_openid":"D094392883510D51560FE12CBEAC894E"
                            }
                        """.trimIndent(),
                    ),
                ),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val info = client.botInfo()

        assertEquals("PuniBot-测试中", info.name)
        // 官方返回 http，统一升级为 https（否则后台走 https 时会被混合内容拦截）
        assertEquals("https://thirdqq.qlogo.cn/g?b=oidb&k=abc&s=0", info.avatar)
        val request = transport.gets.single()
        assertEquals("https://api.bot.qq.com/users/@me", request.url)
        assertEquals("QQBot token-a", request.headers.getValue("Authorization"))
    }

    @Test
    fun `机器人资料缺少头像时为空串`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
            getResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"id":"1","username":"无名 Bot"}""")),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        val info = client.botInfo()

        assertEquals("无名 Bot", info.name)
        assertEquals("", info.avatar)
    }

    @Test
    fun `单聊消息撤回提交官方 DELETE 请求`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
            deleteResponses = ArrayDeque(
                listOf(QqBotHttpResponse(204, "")),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        client.recallMessage(scope = QqBotOpenApiScope.User("user/open id"), messageId = "msg/1")

        val deleted = transport.deletes.single()
        assertEquals("https://api.bot.qq.com/v2/users/user%2Fopen%20id/messages/msg%2F1", deleted.url)
        assertEquals("QQBot token-a", deleted.headers.getValue("Authorization"))
    }

    @Test
    fun `群聊消息撤回提交官方 DELETE 请求`() {
        val transport = FakeQqBotHttpTransport(
            postResponses = ArrayDeque(
                listOf(QqBotHttpResponse(200, """{"access_token":"token-a","expires_in":7200}""")),
            ),
            deleteResponses = ArrayDeque(
                listOf(QqBotHttpResponse(204, "")),
            ),
        )
        val client = QqBotOpenApiClient(
            config = QqBotConfig(appId = "app-id", appSecret = "secret"),
            transport = transport,
        )

        client.recallMessage(scope = QqBotOpenApiScope.Group("group-openid"), messageId = "group-msg-1")

        val deleted = transport.deletes.single()
        assertEquals("https://api.bot.qq.com/v2/groups/group-openid/messages/group-msg-1", deleted.url)
        assertEquals("QQBot token-a", deleted.headers.getValue("Authorization"))
    }
}

internal data class RecordedPost(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
    val timeout: Duration? = null,
)

internal data class RecordedGet(
    val url: String,
    val headers: Map<String, String>,
)

internal data class RecordedDelete(
    val url: String,
    val headers: Map<String, String>,
)

internal data class RecordedPut(
    val url: String,
    val bytes: ByteArray,
    val timeout: Duration? = null,
)

internal class FakeQqBotHttpTransport(
    private val postResponses: ArrayDeque<QqBotHttpResponse> = ArrayDeque(),
    private val getResponses: ArrayDeque<QqBotHttpResponse> = ArrayDeque(),
    private val deleteResponses: ArrayDeque<QqBotHttpResponse> = ArrayDeque(),
    private val putResponses: ArrayDeque<QqBotHttpResponse> = ArrayDeque(),
) : QqBotHttpTransport {
    val posts: MutableList<RecordedPost> = mutableListOf()
    val gets: MutableList<RecordedGet> = mutableListOf()
    val deletes: MutableList<RecordedDelete> = mutableListOf()
    val puts: MutableList<RecordedPut> = mutableListOf()

    override fun postJson(url: String, headers: Map<String, String>, body: String): QqBotHttpResponse {
        posts += RecordedPost(url = url, headers = headers, body = body)
        return postResponses.removeFirst()
    }

    override fun postJsonWithTimeout(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeout: Duration,
    ): QqBotHttpResponse {
        posts += RecordedPost(url = url, headers = headers, body = body, timeout = timeout)
        return postResponses.removeFirst()
    }

    override fun get(url: String, headers: Map<String, String>): QqBotHttpResponse {
        gets += RecordedGet(url = url, headers = headers)
        return getResponses.removeFirst()
    }

    override fun delete(url: String, headers: Map<String, String>): QqBotHttpResponse {
        deletes += RecordedDelete(url = url, headers = headers)
        return deleteResponses.removeFirst()
    }

    var imageMime: String? = null
    override fun putImage(url: String, bytes: ByteArray, mime: String): QqBotHttpResponse {
        imageMime = mime
        return putBytes(url, bytes)
    }

    override fun putBytes(url: String, bytes: ByteArray): QqBotHttpResponse {
        puts += RecordedPut(url = url, bytes = bytes)
        return putResponses.removeFirst()
    }

    override fun putBytesWithTimeout(url: String, bytes: ByteArray, timeout: Duration): QqBotHttpResponse {
        puts += RecordedPut(url = url, bytes = bytes, timeout = timeout)
        return putResponses.removeFirst()
    }
}
