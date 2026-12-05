package com.yiqiu.shirohaquiz.ai

import android.content.Context
import com.google.gson.Gson
import com.squareup.okhttp3.mockwebserver.MockResponse
import com.squareup.okhttp3.mockwebserver.MockWebServer
import com.yiqiu.shirohaquiz.importer.model.Option
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.importer.model.QuestionType
import com.yiqiu.shirohaquiz.state.QuizRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.TimeUnit

class ShirohaAiClientTest {

    private lateinit var mockServer: MockWebServer
    private val gson = Gson()

    @Before
    fun setUp() {
        mockServer = MockWebServer()
        mockServer.start()
        // 启用流式模式，使测试走流式路径
        QuizRepository.setAiStreamEnabled(RuntimeEnvironment.getApplication(), true)
    }

    @After
    fun tearDown() {
        mockServer.shutdown()
        // 重置流式模式，不影响其他测试
        QuizRepository.setAiStreamEnabled(RuntimeEnvironment.getApplication(), false)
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
        val sseChunks = listOf(
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"首先\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"根据\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"题干\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"分析如下:\"}}]}\n\n",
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

        val client = ShirohaAiClient
        val question = buildQuestion()
        val userAnswer = listOf("A")
        val knowledgeSnippets = listOf("相关知识片段")

        val result = client.analyzeSingleQuestion(
            context = RuntimeEnvironment.getApplication(),
            apiBaseUrl = mockServer.url("/v1").toString(),
            apiKey = "test-key",
            modelName = "test-model",
            question = question,
            userAnswer = userAnswer,
            knowledgeSnippets = knowledgeSnippets,
            timeoutSeconds = 10
        )

        assertTrue("正文增量到达: ${result.analysis}", result.analysis.startsWith("首先根据题干分析如下"))
        assertEquals("A", result.suggestedAnswer)
        assertTrue(result.matchesLocalAnswer!!)
        assertEquals("HIGH", result.confidence)
        assertFalse(result.needsReview)
        assertEquals(listOf("A", "B", "C", "D"), result.options)
    }

    @Test
    fun `5s no delta triggers fallback to non-stream`() {
        val streamingResponse = MockResponse()
            .addHeader("Content-Type", "text/event-stream")
            .setChunkDelay(6, TimeUnit.SECONDS)
            .setBody("data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null}}]}\n\n")
        mockServer.enqueue(streamingResponse)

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

        val client = ShirohaAiClient
        val question = buildQuestion()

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

        assertEquals("A", result.suggestedAnswer)
        assertEquals("降级后的解析内容", result.analysis)
    }

    @Test
    fun `non-sse response triggers fallback`() {
        val errorResponse = MockResponse()
            .setBody("错误页面")
            .addHeader("Content-Type", "text/html")
        mockServer.enqueue(errorResponse)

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

        val client = ShirohaAiClient
        val question = buildQuestion()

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

        assertEquals("B", result.suggestedAnswer)
        assertEquals("非SSE降级", result.analysis)
        assertTrue(result.needsReview)
    }

    @Test
    fun `half package marker split across chunks`() {
        val sseChunks = listOf(
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"正文内容\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"<<<JSO\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"N>>>\\n{\\\"questionId\\\":\\\"q_001\\\"\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"suggestedAnswer\\\":\\\"C\\\"}\n<<<END>>>\n\"}}]}\n\n",
            "data: [DONE]\n\n"
        )
        enqueueStreamingResponse(*sseChunks.toTypedArray())

        val client = ShirohaAiClient
        val question = buildQuestion()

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

        assertEquals("C", result.suggestedAnswer)
    }

    @Test
    fun `plain text contains marker characters`() {
        val sseChunks = listOf(
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"教学示例：<<<JSON>>> 不要用\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" 真实标记 <<<JSON>>>\n{\"questionId\":\"q_002\"\"}}]}\n\n",
            "data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"\\\"suggestedAnswer\\\":\\\"D\\\"}\n<<<END>>>\n\"}}]}\n\n",
            "data: [DONE]\n\n"
        )
        enqueueStreamingResponse(*sseChunks.toTypedArray())

        val client = ShirohaAiClient
        val question = buildQuestion().copy(id = "q_002")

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

        assertEquals("D", result.suggestedAnswer)
    }

    @Test
    fun `second failure goes to failed terminal state`() {
        val streamingResponse = MockResponse()
            .addHeader("Content-Type", "text/event-stream")
            .setBody("data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"开始\"}}]}\n\n")
            .setChunkDelay(6, TimeUnit.SECONDS)
        mockServer.enqueue(streamingResponse)

        val fallbackError = MockResponse()
            .setResponseCode(500)
            .setBody("服务器错误")
        mockServer.enqueue(fallbackError)

        val client = ShirohaAiClient
        val question = buildQuestion()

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

        assertTrue("应保留已收正文: ${result.analysis}", result.analysis.contains("开始"))
        assertTrue("结构化字段留空", result.suggestedAnswer.isBlank() || result.suggestedAnswer == "")
        assertTrue("标记服务不可用", result.warning.contains("服务不可用"))
        assertTrue("structuredMissing 为真", result.structuredMissing)
    }
}
