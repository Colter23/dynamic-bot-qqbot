package top.colter.dynamic.qqbot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import top.colter.dynamic.core.data.IncomingMessageReference
import top.colter.dynamic.core.data.IncomingMessageSegment
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.TargetKind

class QqBotIncomingMessageMapperTest {
    @Test
    fun `单聊消息映射为用户入站消息`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_C2C_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":1,
                      "t":"C2C_MESSAGE_CREATE",
                      "d":{
                        "id":"msg-1",
                        "author":{"user_openid":"user-openid","username":" 测试用户 ","avatar":"http://thirdqq.qlogo.cn/avatar"},
                        "content":"hello",
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals(QQBOT_PLATFORM_ID, incoming.platformId)
        assertEquals(TargetKind.USER, incoming.target.kind)
        assertEquals("user-openid", incoming.target.externalId)
        assertEquals("bot-app-id", incoming.target.accountId)
        assertEquals("user-openid", incoming.senderId)
        assertEquals("测试用户", incoming.senderName)
        assertEquals("https://thirdqq.qlogo.cn/avatar", incoming.senderAvatar?.uri)
        assertEquals(MediaKind.AVATAR, incoming.senderAvatar?.kind)
        assertEquals("bot-app-id", incoming.botAccountId)
        assertEquals("msg-1", incoming.messageId)
        assertEquals(1_781_841_600L, incoming.timestamp)
        assertEquals("hello", incoming.text)
        assertEquals(QQBOT_RAW_FORMAT, incoming.rawFormat)
        assertEquals("hello", assertIs<IncomingMessageSegment.Text>(incoming.segments.single()).text)
    }

    @Test
    fun `群 at 消息带附件映射为群入站消息`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_AT_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":2,
                      "t":"GROUP_AT_MESSAGE_CREATE",
                      "d":{
                        "id":"group-msg-1",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid","username":"用户昵称","member_nickname":" 群内昵称 ","avatar":"https://thirdqq.qlogo.cn/group-avatar"},
                        "content":"@bot 看图",
                        "timestamp":"2026-06-19T04:00:30Z",
                        "attachments":[
                          {"content_type":"image/png","filename":"a.png","url":"https://example.com/a.png"},
                          {"content_type":"video/mp4","filename":"b.mp4","url":"https://example.com/b.mp4"},
                          {"content_type":"application/pdf","filename":"c.pdf","url":"https://example.com/c.pdf"}
                        ]
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals(TargetKind.GROUP, incoming.target.kind)
        assertEquals("group-openid", incoming.target.externalId)
        assertEquals("member-openid", incoming.senderId)
        assertEquals("群内昵称", incoming.senderName)
        assertEquals("https://thirdqq.qlogo.cn/group-avatar", incoming.senderAvatar?.uri)
        assertEquals("group-msg-1", incoming.messageId)
        assertEquals(1_781_841_630L, incoming.timestamp)
        assertEquals("@bot 看图", incoming.text)
        assertEquals(setOf("bot-app-id"), incoming.mentions)
        assertEquals(4, incoming.segments.size)
        assertEquals("@bot 看图", assertIs<IncomingMessageSegment.Text>(incoming.segments[0]).text)
        assertEquals("https://example.com/a.png", assertIs<IncomingMessageSegment.Image>(incoming.segments[1]).url)
        assertEquals("https://example.com/b.mp4", assertIs<IncomingMessageSegment.Video>(incoming.segments[2]).url)
        assertEquals("application/pdf", assertIs<IncomingMessageSegment.Unknown>(incoming.segments[3]).segmentType)
    }

    @Test
    fun `群普通消息映射为群入站消息且不标记提及`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":2,
                      "t":"GROUP_MESSAGE_CREATE",
                      "id":"GROUP_MESSAGE_CREATE:event-id",
                      "d":{
                        "id":"group-msg-2",
                        "group_id":"2200000000000000F189092",
                        "group_openid":"2200000000000000F189092",
                        "author":{
                          "member_openid":"member-openid",
                          "union_openid":"member-openid",
                          "member_nickname":"   ",
                          "username":"Colter"
                        },
                        "content":"测试",
                        "message_type":0,
                        "timestamp":"2026-06-19T17:35:57+08:00"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals(TargetKind.GROUP, incoming.target.kind)
        assertEquals("2200000000000000F189092", incoming.target.externalId)
        assertEquals("member-openid", incoming.senderId)
        assertEquals("group-msg-2", incoming.messageId)
        assertEquals("Colter", incoming.senderName)
        assertNull(incoming.senderAvatar)
        assertEquals("测试", incoming.text)
        assertEquals(emptySet(), incoming.mentions)
    }

    @Test
    fun `群普通消息包含 at 时解析提及账号`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":3,
                      "t":"GROUP_MESSAGE_CREATE",
                      "id":"GROUP_MESSAGE_CREATE:event-id",
                      "d":{
                        "id":"group-msg-3",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid"},
                        "content":"<@bot-member-openid> 测试",
                        "mentions":[
                          {
                            "bot":true,
                            "id":"bot-member-openid",
                            "is_you":true,
                            "member_openid":"bot-member-openid",
                            "username":"PuniBot-测试中"
                          }
                        ],
                        "message_type":0
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals("<@bot-member-openid> 测试", incoming.text)
        assertEquals(setOf("bot-app-id"), incoming.mentions)
        assertEquals(2, incoming.segments.size)
        val mention = assertIs<IncomingMessageSegment.Mention>(incoming.segments[0])
        assertEquals("bot-app-id", mention.targetId)
        assertEquals(" 测试", assertIs<IncomingMessageSegment.Text>(incoming.segments[1]).text)
    }

    @Test
    fun `群普通消息带图片附件时映射为图片消息段`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":5,
                      "t":"GROUP_MESSAGE_CREATE",
                      "id":"GROUP_MESSAGE_CREATE:event-id",
                      "d":{
                        "id":"group-msg-with-image",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid","username":"Colter"},
                        "content":"测试",
                        "attachments":[
                          {
                            "content":"",
                            "content_type":"image/jpeg",
                            "filename":"EBA1A8BA5ACE6A73B5406D86A04E85FF.jpg",
                            "height":1000,
                            "size":47836,
                            "url":"https://multimedia.nt.qq.com.cn/download?appid=1407&fileid=image-file-id&rkey=image-rkey&spec=0",
                            "width":1000
                          }
                        ],
                        "message_type":0,
                        "timestamp":"2026-06-19T18:27:07+08:00"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals(TargetKind.GROUP, incoming.target.kind)
        assertEquals("group-openid", incoming.target.externalId)
        assertEquals("测试", incoming.text)
        assertEquals(2, incoming.segments.size)
        assertEquals("测试", assertIs<IncomingMessageSegment.Text>(incoming.segments[0]).text)
        val image = assertIs<IncomingMessageSegment.Image>(incoming.segments[1])
        assertEquals("EBA1A8BA5ACE6A73B5406D86A04E85FF.jpg", image.file)
        assertEquals("https://multimedia.nt.qq.com.cn/download?appid=1407&fileid=image-file-id&rkey=image-rkey&spec=0", image.url)
    }

    @Test
    fun `不支持的事件返回 null`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = "GROUP_ADD_ROBOT",
                rawPayload = """{"op":0,"s":3,"t":"GROUP_ADD_ROBOT","d":{"group_openid":"g"}}""",
            ),
        )

        assertNull(incoming)
    }

    @Test
    fun `群卡片消息提取跳转链接段`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":6,
                      "t":"GROUP_MESSAGE_CREATE",
                      "d":{
                        "id":"group-msg-ark",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid"},
                        "content":"[分享] 聊聊本次更新",
                        "message_type":3,
                        "ark_data":{
                          "ark_type":"miniapp",
                          "ark_name":"哔哩哔哩",
                          "prompt":"聊聊本次更新",
                          "fields":{
                            "title":"聊聊本次更新",
                            "desc":"【明日方舟】的视频",
                            "jump_url":"https://b23.tv/xxxxx",
                            "preview":"https://i0.hdslb.com/bfs/preview.jpg",
                            "source":"哔哩哔哩"
                          }
                        },
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        val link = incoming.segments.filterIsInstance<IncomingMessageSegment.Link>().single()
        assertEquals("https://b23.tv/xxxxx", link.url)
        assertEquals("聊聊本次更新", link.title)
    }

    @Test
    fun `单聊卡片消息提取跳转链接段`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_C2C_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":7,
                      "t":"C2C_MESSAGE_CREATE",
                      "d":{
                        "id":"msg-ark",
                        "author":{"user_openid":"user-openid"},
                        "content":"[卡片消息] 小程序",
                        "message_type":3,
                        "ark_data":{
                          "ark_type":"miniapp",
                          "fields":{
                            "jump_url":"https://www.bilibili.com/video/BV1xx411c7mD"
                          }
                        },
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        val link = incoming.segments.filterIsInstance<IncomingMessageSegment.Link>().single()
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD", link.url)
    }

    @Test
    fun `卡片无跳转链接时不追加链接段`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_C2C_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":8,
                      "t":"C2C_MESSAGE_CREATE",
                      "d":{
                        "id":"msg-ark-no-url",
                        "author":{"user_openid":"user-openid"},
                        "content":"[卡片消息] 位置",
                        "message_type":3,
                        "ark_data":{
                          "ark_type":"map",
                          "fields":{
                            "title":"某地",
                            "address":"某省某市"
                          }
                        },
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals(0, incoming.segments.filterIsInstance<IncomingMessageSegment.Link>().size)
    }

    @Test
    fun `群引用消息产生回复段并携带引用目标`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":9,
                      "t":"GROUP_MESSAGE_CREATE",
                      "d":{
                        "id":"group-msg-quote",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid","member_role":"owner"},
                        "content":"这个建议很有帮助，谢谢你！",
                        "message_type":103,
                        "msg_elements":[
                          {
                            "msg_idx":"REFIDX_aaaaaaaaaaaaaaa==",
                            "message_type":103,
                            "content":"每天坚持阅读半小时",
                            "author":{"member_openid":"other-member"}
                          }
                        ],
                        "message_scene":{
                          "source":"default",
                          "ext":[
                            "ref_msg_idx=REFIDX_aaaaaaaaaaaaaaa==",
                            "msg_idx=REFIDX_zzzzzzzzzzzzzzz=="
                          ]
                        },
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals("这个建议很有帮助，谢谢你！", incoming.text)
        assertEquals(2, incoming.segments.size)
        val reply = assertIs<IncomingMessageSegment.Reply>(incoming.segments[0])
        assertEquals("REFIDX_aaaaaaaaaaaaaaa==", reply.messageId)
        assertEquals(
            "这个建议很有帮助，谢谢你！",
            assertIs<IncomingMessageSegment.Text>(incoming.segments[1]).text,
        )
        assertEquals("REFIDX_aaaaaaaaaaaaaaa==", incoming.replyTo?.messageId)
        assertEquals("other-member", incoming.replyTo?.senderId)
    }

    @Test
    fun `单聊引用消息缺少 msg_elements 时回退 ref_msg_idx`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_C2C_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":10,
                      "t":"C2C_MESSAGE_CREATE",
                      "d":{
                        "id":"msg-quote",
                        "author":{"user_openid":"user-openid"},
                        "content":"同意",
                        "message_type":103,
                        "message_scene":{
                          "source":"default",
                          "ext":["ref_msg_idx=REFIDX_c2c=="]
                        },
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals(2, incoming.segments.size)
        assertEquals("REFIDX_c2c==", assertIs<IncomingMessageSegment.Reply>(incoming.segments[0]).messageId)
        assertEquals("REFIDX_c2c==", incoming.replyTo?.messageId)
        assertNull(incoming.replyTo?.senderId)
    }

    @Test
    fun `非引用消息不产生回复段与引用目标`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_C2C_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":11,
                      "t":"C2C_MESSAGE_CREATE",
                      "d":{
                        "id":"msg-plain",
                        "author":{"user_openid":"user-openid"},
                        "content":"普通消息",
                        "message_type":0,
                        "message_scene":{"source":"default","ext":["msg_idx=REFIDX_self=="]},
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals(0, incoming.segments.filterIsInstance<IncomingMessageSegment.Reply>().size)
        assertNull(incoming.replyTo)
    }

    @Test
    fun `引用消息缺少 ref_msg_idx 时回退 msg_elements 索引`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":12,
                      "t":"GROUP_MESSAGE_CREATE",
                      "d":{
                        "id":"group-msg-quote-fallback",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid"},
                        "content":"收到",
                        "message_type":103,
                        "msg_elements":[
                          {
                            "msg_idx":"REFIDX_quoted==",
                            "content":"被引用内容",
                            "author":{"member_openid":"quoted-member"}
                          }
                        ],
                        "message_scene":{"source":"default","ext":["msg_idx=REFIDX_self=="]},
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals("REFIDX_quoted==", assertIs<IncomingMessageSegment.Reply>(incoming.segments[0]).messageId)
        assertEquals("REFIDX_quoted==", incoming.replyTo?.messageId)
        assertEquals("quoted-member", incoming.replyTo?.senderId)
        assertEquals("被引用内容", incoming.replyTo?.let(QqBotIncomingMessageMapper::quotedContent)?.text)
    }

    @Test
    fun `引用只读取索引匹配的消息元素和附件`() {
        fun incoming(elementIndex: String, referenceIndex: String = "REFIDX_quoted==") = assertNotNull(QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {"op":0,"s":12,"t":"GROUP_MESSAGE_CREATE","d":{
                      "id":"ordinary-event","group_openid":"group-openid","author":{"member_openid":"member"},
                      "content":"/db remember plan","message_type":103,
                      "message_scene":{"ext":["msg_idx=REFIDX_current==","ref_msg_idx=$referenceIndex"]},
                      "msg_elements":[{"msg_idx":"$elementIndex","content":"plan","attachments":[
                        {"content_type":"image/png","url":"https://cdn.example.test/image.png"},
                        {"content_type":"video/mp4","url":"https://cdn.example.test/clip.mp4"}
                      ]}]
                    }}
                """.trimIndent(),
            ),
        ))

        val event = incoming("REFIDX_quoted==")
        assertEquals("ordinary-event", event.messageId)
        val reference = assertNotNull(event.replyTo)
        assertEquals("REFIDX_quoted==", reference.platformReferenceId)
        val content = assertNotNull(QqBotIncomingMessageMapper.quotedContent(reference))
        assertEquals("plan", content.text)
        assertEquals("https://cdn.example.test/image.png", assertIs<IncomingMessageSegment.Image>(content.segments[1]).url)
        assertIs<IncomingMessageSegment.Video>(content.segments[2])

        val mismatchedReference = assertNotNull(incoming("REFIDX_other==").replyTo)
        assertEquals("REFIDX_quoted==", mismatchedReference.platformReferenceId)
        assertNull(QqBotIncomingMessageMapper.quotedContent(mismatchedReference))

        val temporaryReference = assertNotNull(incoming("REFIDX_quoted==", "TMP_quoted").replyTo)
        assertEquals("TMP_quoted", temporaryReference.messageId)
        assertEquals("REFIDX_quoted==", temporaryReference.platformReferenceId)
        assertEquals(content, QqBotIncomingMessageMapper.quotedContent(temporaryReference))
    }

    @Test
    fun `引用卡片和结构化消息时不保存平台生成的摘要`() {
        for ((type, expected) in listOf(3 to "ark", 101 to "parallel_message", 102 to "chat_record")) {
            val reference = IncomingMessageReference(
                messageId = "REFIDX_quoted==",
                rawPayload = """{"message_type":$type,"content":"平台生成的摘要"}""",
            )
            val content = assertNotNull(QqBotIncomingMessageMapper.quotedContent(reference))
            assertEquals("", content.text)
            assertEquals(expected, assertIs<IncomingMessageSegment.Unknown>(content.segments.single()).segmentType)
        }
    }

    @Test
    fun `非引用类型带 msg_elements 时不误判为引用`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":13,
                      "t":"GROUP_MESSAGE_CREATE",
                      "d":{
                        "id":"group-msg-record",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid"},
                        "content":"",
                        "message_type":102,
                        "msg_elements":[
                          {"msg_idx":"REFIDX_record==","content":"=== 消息 1 ==="}
                        ],
                        "message_scene":{"source":"default","ext":["msg_idx=REFIDX_self=="]},
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals(0, incoming.segments.filterIsInstance<IncomingMessageSegment.Reply>().size)
        assertNull(incoming.replyTo)
    }

    @Test
    fun `畸形 message_scene 与 msg_elements 不会抛异常`() {
        val incoming = QqBotIncomingMessageMapper.toIncomingMessage(
            QqBotIncomingEvent(
                type = QQBOT_C2C_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":14,
                      "t":"C2C_MESSAGE_CREATE",
                      "d":{
                        "id":"msg-malformed",
                        "author":{"user_openid":"user-openid"},
                        "content":"你好",
                        "message_type":103,
                        "msg_elements":[123,"not-an-object"],
                        "message_scene":{"source":"default","ext":[1,{"a":1},"ref_msg_idx="]},
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        requireNotNull(incoming)
        assertEquals("你好", incoming.text)
        assertEquals(1, incoming.segments.size)
        assertNull(incoming.replyTo)
    }

    @Test
    fun `普通消息事件提取消息自身的引用索引`() {
        val reference = QqBotIncomingMessageMapper.toReplyReference(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_AT_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":21,
                      "t":"GROUP_AT_MESSAGE_CREATE",
                      "d":{
                        "id":"group-msg-1",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid"},
                        "content":"你好",
                        "message_type":0,
                        "message_scene":{"source":"default","ext":["msg_idx=REFIDX_self=="]},
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        assertEquals(QqBotReplyReference(messageId = "group-msg-1", messageIndex = "REFIDX_self=="), reference)
    }

    @Test
    fun `有引用时取本条消息自身的索引而非被引用索引`() {
        // ref_msg_idx 是"本条消息所引用那条消息"的索引（格式 TMP_...），
        // 而引用回复本条消息需要的是它自身的 msg_idx（REFIDX_...==），两者不能混用
        val reference = QqBotIncomingMessageMapper.toReplyReference(
            QqBotIncomingEvent(
                type = QQBOT_GROUP_MESSAGE_CREATE,
                botAccountId = "bot-app-id",
                rawPayload = """
                    {
                      "op":0,
                      "s":22,
                      "t":"GROUP_MESSAGE_CREATE",
                      "d":{
                        "id":"group-msg-2",
                        "group_openid":"group-openid",
                        "author":{"member_openid":"member-openid"},
                        "content":"收到",
                        "message_type":103,
                        "message_scene":{
                          "source":"default",
                          "ext":[
                            "ref_msg_idx=TMP_xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
                            "msg_idx=REFIDX_self=="
                          ]
                        },
                        "timestamp":"2026-06-19T04:00:00Z"
                      }
                    }
                """.trimIndent(),
            ),
        )

        assertEquals("REFIDX_self==", reference?.messageIndex)
        assertEquals("group-msg-2", reference?.messageId)
    }

    @Test
    fun `非消息事件或缺少索引时不产生引用记录`() {
        assertNull(
            QqBotIncomingMessageMapper.toReplyReference(
                QqBotIncomingEvent(
                    type = QQBOT_GROUP_ADD_ROBOT,
                    botAccountId = "bot-app-id",
                    rawPayload = """
                        {
                          "op":0,
                          "s":23,
                          "t":"GROUP_ADD_ROBOT",
                          "d":{"group_openid":"group-openid","timestamp":1789480672}
                        }
                    """.trimIndent(),
                ),
            ),
        )

        // 消息事件但缺少 message_scene.ext.msg_idx：无法引用，返回 null
        assertNull(
            QqBotIncomingMessageMapper.toReplyReference(
                QqBotIncomingEvent(
                    type = QQBOT_GROUP_AT_MESSAGE_CREATE,
                    botAccountId = "bot-app-id",
                    rawPayload = """
                        {
                          "op":0,
                          "s":24,
                          "t":"GROUP_AT_MESSAGE_CREATE",
                          "d":{
                            "id":"group-msg-3",
                            "group_openid":"group-openid",
                            "author":{"member_openid":"member-openid"},
                            "content":"没有索引",
                            "message_type":0,
                            "timestamp":"2026-06-19T04:00:00Z"
                          }
                        }
                    """.trimIndent(),
                ),
            ),
        )
    }
}
