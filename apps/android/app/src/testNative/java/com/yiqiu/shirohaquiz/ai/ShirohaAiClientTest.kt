package com.yiqiu.shirohaquiz.ai

import com.google.gson.Gson
import com.squareup.okhttp3.mockwebserver.MockResponse
import com.squareup.okhttp3.mockwebserver.MockWebServer
import com.yiqiu.shirohaquiz.importer.model.Option
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.importer.model.QuestionType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class ShirohaAiClientTest {

    private lateinit var mockServer: MockWebServer
    private val gson = Gson()

    @Before
    fun setUp() {
        mockServer = MockWebServer()
        mockServer.start()
    }

    @After
    fun tearDown() {
        mockServer.shutdown()
    }

    private fun buildQuestion(): Question {
        return Question(
            id = "q_test_001",
            number = "1",
            type = QuestionType.SINGLE,
            question = "测试题干：某药物的作用机制是？",
            options = listOf(
                Option("A", "选项A"),
                Option("B", "选项B"),
                Option("C", "选项C"),
                Option("D", "选项D")
            ),
            answer = listOf("A"),
            analysis = "",
            category = "测试分类",
            subject = "药理学",
            grade = "研究生",
            difficulty = "中等",
            knowledgePoints = listOf("受体"),
            tags = listOf(),
            source = "测试来源"
        )
    }

    private fun enqueueStreamingResponse(vararg chunks: String) {
        val response = MockResponse()
        chunks.forEach { chunk ->
            response.addChunk(chunk)
        }
        response.addHeader("Content-Type", "text/event-stream")
        mockServer.enqueue(response)
    }

    private fun enqueueNonStreamingResponse(json: String) {
        val response = MockResponse()
            .setBody(json)
            .addHeader("Content-Type", "application/json")
        mockServer.enqueue(response)
    }

    @Test
    fun `streaming delta accumulates and structured block parsed`() {
        // Arrange: 3 个 delta + 空 delta + 结构化块分片 + [DONE]
        val sseChunks = listOf(
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"首先\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"根据\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"题干\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"分析如下："}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\n<<<JSON>>>\n\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"questionId\\\":\\\"q_test_001\\\"\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"suggestedAnswer\\\":\\\"A\\\""}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"matchesLocalAnswer\\\":true\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"analysis\\\":\\\"A. 选项A：对＋理由\\\\nB. 选项B：错＋理由\\\"\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"confidence\\\":\\\"HIGH\\\""}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"needsReview\\\":false\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"warning\\\":\\\"\\\""}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"options\\\":[\\\"A\\\",\\\"B\\\",\\\"C\\\",\\\"D\\\"]\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"}\\n<<<END>>>\n\"}}]}\n\n",
            "data: [DONE]\n\n"
        )
        enqueueStreamingResponse(*sseChunks.toTypedArray())

        val client = createTestClient()
        val question = buildQuestion()
        val userAnswer = listOf("A")
        val knowledgeSnippets = listOf("相关知识片段")

        // Act
        val result = client.analyzeSingleQuestion(
            context = com.yiqiu.shirohaquiz.state.QuizRepository.getContextForTest(),
            apiBaseUrl = mockServer.url("/v1").toString(),
            apiKey = "test-key",
            modelName = "test-model",
            question = question,
            userAnswer = userAnswer,
            knowledgeSnippets = knowledgeSnippets,
            timeoutSeconds = 10
        )

        // Assert
        assertTrue("正文增量到达: ${result.analysis}", result.analysis.startsWith("首先根据题干分析如下"))
        assertEquals("A", result.suggestedAnswer)
        assertTrue(result.matchesLocalAnswer!!)
        assertEquals("HIGH", result.confidence)
        assertFalse(result.needsReview)
        assertEquals(listOf("A", "B", "C", "D"), result.options)
    }

    @Test
    fun `5s no delta triggers fallback to non-stream`() {
        // Arrange: 流式响应 5 秒无 delta，然后降级到非流式
        val streamingResponse = MockResponse()
            .addHeader("Content-Type", "text/event-stream")
            .setChunkDelay(6, TimeUnit.SECONDS)
            .setBody("data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null}}]}\n\n")
        mockServer.enqueue(streamingResponse)

        // 降级非流式响应
        val fallbackJson = gson.toJson(mapOf(
            "id" to "cmpl-2",
            "choices" to listOf(mapOf(
                "index" to 0,
                "message" to mapOf(
                    "role" to "assistant",
                    "content" to """{"questionId":"q_test_001","suggestedAnswer":"A","matchesLocalAnswer":true,"analysis":"降级后的解析内容","confidence":"MEDIUM","needsReview":false,"warning":"","options":["A","B","C","D"]}"""
                ),
                "finish_reason" to "stop"
            ))
        ))
        enqueueNonStreamingResponse(fallbackJson)

        val client = createTestClient()
        val question = buildQuestion()

        // Act
        val result = client.analyzeSingleQuestion(
            context = com.yiqiu.shirohaquiz.state.QuizRepository.getContextForTest(),
            apiBaseUrl = mockServer.url("/v1").toString(),
            apiKey = "test-key",
            modelName = "test-model",
            question = question,
            userAnswer = listOf("A"),
            knowledgeSnippets = emptyList(),
            timeoutSeconds = 10
        )

        // Assert: 走非流式路径、产出同数据结构
        assertEquals("A", result.suggestedAnswer)
        assertEquals("降级后的解析内容", result.analysis)
    }

    @Test
    fun `non-sse response triggers fallback`() {
        // Arrange: 响应 Content-Type 非 text/event-stream
        val errorResponse = MockResponse()
            .setBody("错误页面")
            .addHeader("Content-Type", "text/html")
        mockServer.enqueue(errorResponse)

        // 降级非流式
        val fallbackJson = gson.toJson(mapOf(
            "id" to "cmpl-3",
            "choices" to listOf(mapOf(
                "index" to 0,
                "message" to mapOf(
                    "role" to "assistant",
                    "content" to """{"questionId":"q_test_001","suggestedAnswer":"B","matchesLocalAnswer":false,"analysis":"非SSE降级","confidence":"LOW","needsReview":true,"warning":"非SSE响应","options":["A","B"]}"""
                ),
                "finish_reason" to "stop"
            ))
        ))
        enqueueNonStreamingResponse(fallbackJson)

        val client = createTestClient()
        val question = buildQuestion()

        // Act
        val result = client.analyzeSingleQuestion(
            context = com.yiqiu.shirohaquiz.state.QuizRepository.getContextForTest(),
            apiBaseUrl = mockServer.url("/v1").toString(),
            apiKey = "test-key",
            modelName = "test-model",
            question = question,
            userAnswer = listOf("A"),
            knowledgeSnippets = emptyList(),
            timeoutSeconds = 10
        )

        // Assert
        assertEquals("B", result.suggestedAnswer)
        assertEquals("非SSE降级", result.analysis)
        assertTrue(result.needsReview)
    }

    @Test
    fun `half package marker split across chunks`() {
        // Arrange: 标记 <<<JSON>>> 被拆在两个 chunk 之间
        val sseChunks = listOf(
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"正文内容\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"<<<JSO\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"N>>>\\n{\\\"questionId\\\":\\\"q_001\\\"\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"suggestedAnswer\\\":\\\"C\\\"}\n<<<END>>>\n\"}}]}\n\n",
            "data: [DONE]\n\n"
        )
        enqueueStreamingResponse(*sseChunks.toTypedArray())

        val client = createTestClient()
        val question = buildQuestion()

        // Act
        val result = client.analyzeSingleQuestion(
            context = com.yiqiu.shirohaquiz.state.QuizRepository.getContextForTest(),
            apiBaseUrl = mockServer.url("/v1").toString(),
            apiKey = "test-key",
            modelName = "test-model",
            question = question,
            userAnswer = emptyList(),
            knowledgeSnippets = emptyList(),
            timeoutSeconds = 10
        )

        // Assert: 滑动缓冲正确拼接标记
        assertEquals("C", result.suggestedAnswer)
    }

    @Test
    fun `plain text contains marker characters`() {
        // Arrange: 正文中出现标记字符，以最后一个为准
        val sseChunks = listOf(
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"教学示例：<<<JSON>>> 不要用\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" 真实标记 <<<JSON>>>\n{\"questionId\":\"q_002\"\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"suggestedAnswer\\\":\\\"D\\\"}\n<<<END>>>\n\"}}]}\n\n",
            "data: [DONE]\n\n"
        )
        enqueueStreamingResponse(*sseChunks.toTypedArray())

        val client = createTestClient()
        val question = buildQuestion().copy(id = "q_002")

        // Act
        val result = client.analyzeSingleQuestion(
            context = com.yiqiu.shirohaquiz.state.QuizRepository.getContextForTest(),
            apiBaseUrl = mockServer.url("/v1").toString(),
            apiKey = "test-key",
            modelName = "test-model",
            question = question,
            userAnswer = emptyList(),
            knowledgeSnippets = emptyList(),
            timeoutSeconds = 10
        )

        // Assert: 以最后一个标记起算
        assertEquals("D", result.suggestedAnswer)
    }

    @Test
    fun `second failure goes to failed terminal state`() {
        // Arrange: 流式失败 -> 降级非流式也失败
        val streamingResponse = MockResponse()
            .addHeader("Content-Type", "text/event-stream")
            .setBody("data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"开始\"}}]}\n\n")
            .setChunkDelay(6, TimeUnit.SECONDS)
        mockServer.enqueue(streamingResponse)

        val fallbackError = MockResponse()
            .setResponseCode(500)
            .setBody("服务器错误")
        mockServer.enqueue(fallbackError)

        val client = createTestClient()
        val question = buildQuestion()

        // Act
        val result = client.analyzeSingleQuestion(
            context = com.yiqiu.shirohaquiz.state.QuizRepository.getContextForTest(),
            apiBaseUrl = mockServer.url("/v1").toString(),
            apiKey = "test-key",
            modelName = "test-model",
            question = question,
            userAnswer = emptyList(),
            knowledgeSnippets = emptyList(),
            timeoutSeconds = 10
        )

        // Assert: 第 2 次失败 -> failed 终态（保留已渲染正文、字段留空、标「服务不可用」）
        assertTrue("应保留已收正文: ${result.analysis}", result.analysis.contains("开始"))
        assertTrue("结构化字段留空", result.suggestedAnswer.isBlank() || result.suggestedAnswer == "")
        assertTrue("标记服务不可用", result.warning.contains("服务不可用"))
        assertTrue("structuredMissing 为真", result.structuredMissing)
    }

    private fun createTestClient(): ShirohaAiClient {
        // 由于 ShirohaAiClient 是 object，我们需要通过反射或测试专用的构造方式
        // 这里直接返回单例，测试时通过 MockWebServer 拦截网络请求
        return ShirohaAiClient
    }
}
