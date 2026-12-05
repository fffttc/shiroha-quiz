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
        val ctx = RuntimeEnvironment.getApplication()
        QuizRepository.setAiStreamEnabled(ctx, true)
        // 验证流式模式已启用
        assertTrue("流式模式应已启用", QuizRepository.aiStreamEnabled)
    }

    @After
    fun tearDown() {
        mockServer.shutdown()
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
    fun `SSE 多帧 delta 拼出完整正文`() {
        // Arrange: 多帧 delta + 空 delta + 结构化块分片 + [DONE]
        val sseChunks = arrayOf(
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"role":"assistant","content":null}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"首先"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"根据"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"题干"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"分析如下："}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\n<<<JSON>>>\n"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"{\"questionId\":\"q_test_001\""}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"suggestedAnswer\":\"A\""}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"matchesLocalAnswer\":true"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"analysis\":\"A. 选项A：对＋理由\\nB. 选项B：错＋理由\""}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"confidence\":\"HIGH\""}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"needsReview\":false"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"warning\":\"\""}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"options\":[\"A\",\"B\",\"C\",\"D\"]"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"}\n<<<END>>>\n"}}]}

""",
            """data: [DONE]

"""
        )
        enqueueStreamingResponse(*sseChunks)

        val client = ShirohaAiClient
        val question = buildQuestion()
        val userAnswer = listOf("A")
        val knowledgeSnippets = listOf("相关知识片段")

        // Act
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

        // Assert: 正文增量累积正确，结构化块解析正确
        assertTrue("正文增量累积: ${result.analysis}", result.analysis.startsWith("首先根据题干分析如下"))
        assertEquals("A", result.suggestedAnswer)
        assertTrue(result.matchesLocalAnswer!!)
        assertEquals("HIGH", result.confidence)
        assertFalse(result.needsReview)
        assertEquals(listOf("A", "B", "C", "D"), result.options)
    }

    @Test
    fun `正文后的结构化块解析`() {
        // Arrange: 正文后紧跟 <<<JSON>>>...<<<END>>> 块
        val sseChunks = arrayOf(
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"role":"assistant","content":null}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"分析完成。"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\n<<<JSON>>>\n"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"{\"questionId\":\"q_002\","}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"suggestedAnswer\":\"B\""}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"matchesLocalAnswer\":false"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"analysis\":\"B. 选项B：对＋理由\"}}"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"confidence\":\"MEDIUM\""}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"needsReview\":true"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"warning\":\"需人工复核\""}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"\"options\":[\"A\",\"B\"]"}}]}

""",
            """data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"}\n<<<END>>>\n"}}]}

""",
            """data: [DONE]

"""
        )
        enqueueStreamingResponse(*sseChunks)

        val client = ShirohaAiClient
        val question = buildQuestion().copy(id = "q_002")

        // Act
        val result = client.analyzeSingleQuestion(
            context = RuntimeEnvironment.getApplication(),
            apiBaseUrl = mockServer.url("/v1").toString(),
            apiKey = "test-key",
            modelName = "test-model",
            question = question,
            userAnswer = emptyList(),
            knowledgeSnippets = emptyList(),
            timeoutSeconds = 10
        )

        // Assert: 结构化块字段正确解析
        assertEquals("B", result.suggestedAnswer)
        assertFalse(result.matchesLocalAnswer!!)
        assertEquals("MEDIUM", result.confidence)
        assertTrue(result.needsReview)
        assertEquals("需人工复核", result.warning)
    }

    @Test
    fun `无 delta 超时触发降级`() {
        // Arrange: 流式响应 6 秒无 delta，触发 5 秒超时降级到非流式
        val streamingResponse = MockResponse()
            .addHeader("Content-Type", "text/event-stream")
            .setChunkDelay(6, TimeUnit.SECONDS)
            .setBody("""data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"role":"assistant","content":null}}]}

""")
        mockServer.enqueue(streamingResponse)

        // 降级非流式响应
        val fallbackJson = """{
    "id": "cmpl-2",
    "choices": [{
        "index": 0,
        "message": {
            "role": "assistant",
            "content": "{\"questionId\":\"q_test_001\",\"suggestedAnswer\":\"A\",\"matchesLocalAnswer\":true,\"analysis\":\"降级后的解析内容\",\"confidence\":\"MEDIUM\",\"needsReview\":false,\"warning\":\"\",\"options\":[\"A\",\"B\",\"C\",\"D\"]}"
        },
        "finish_reason": "stop"
    }]
}"""
        enqueueNonStreamingResponse(fallbackJson)

        val client = ShirohaAiClient
        val question = buildQuestion()

        // Act
        val result = client.analyzeSingleQuestion(
            context = RuntimeEnvironment.getApplication(),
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
}