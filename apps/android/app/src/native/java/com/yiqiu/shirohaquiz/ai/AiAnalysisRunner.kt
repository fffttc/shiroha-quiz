package com.yiqiu.shirohaquiz.ai

import android.content.Context
import android.util.Log
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.state.QuizRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * AI 补解析执行层：纯业务逻辑，不含 UI/通知/前台服务（留给批 3）。
 * 所有公开方法需显式传入 Context，不持有 appContext。
 * 支持多题并发排队，串行处理，每题独立状态。
 */
sealed interface AiAnalysisState {
    object Idle : AiAnalysisState
    data class Running(val questionId: String) : AiAnalysisState
    data class Success(val questionId: String, val analysis: AiSingleQuestionAnalysis) : AiAnalysisState
    data class Failed(val questionId: String, val error: String) : AiAnalysisState
    data class Cancelled(val questionId: String) : AiAnalysisState
}

/** 存储每个请求的完整参数，供 worker 处理时使用 */
private data class RequestParams(
    val context: Context,
    val questionId: String,
    val question: Question,
    val userAnswer: List<String>,
    val knowledgeSnippets: List<String>,
    val apiBaseUrl: String,
    val apiKey: String,
    val modelName: String,
    val timeoutSeconds: Int
)

object AiAnalysisRunner {

    /** 标注专用快模型：nemotron-3.5-lightning-30b，非推理型、极快、无 thinking 开销 */
    private const val ANNOTATE_MODEL = "nvidia/nemotron-3.5-lightning-30b-a3b"
    /** 标注超时：90 秒，给足余量避免网络抖动误判 */
    private const val ANNOTATE_TIMEOUT_SECONDS = 90

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 每题独立状态：key=questionId，value=该题当前状态 */
    private val _states = MutableStateFlow<Map<String, AiAnalysisState>>(emptyMap())
    val states: StateFlow<Map<String, AiAnalysisState>> = _states

    /** 串行队列：最多缓存 5 个题目，FIFO 处理，并发度=1 */
    private val queue = Channel<String>(capacity = 5)

    /** 正在运行的任务：key=questionId -> Job */
    private val jobs = mutableMapOf<String, Job>()

    /** 存储每个请求的完整参数，供 worker 处理时使用 */
    private val requestParams = mutableMapOf<String, RequestParams>()

    /** 单例 worker 协程：串行消费队列，并发度=1 */
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        for (qid in queue) {
            process(qid)
        }
    }

    /** 标注专用快模型：nemotron-3.5-lightning-30b，非推理型、极快、无 thinking 开销 */
    private const val ANNOTATE_MODEL = "nvidia/nemotron-3.5-lightning-30b-a3b"
    /** 标注超时：90 秒，给足余量避免网络抖动误判 */
    private const val ANNOTATE_TIMEOUT_SECONDS = 90

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 发起单题补解析（去重：同一题正在跑时直接返回）。
     * 签名对齐 ShirohaAiClient.analyzeSingleQuestion：
     *   context: Context,
     *   apiBaseUrl: String,
     *   apiKey: String,
     *   modelName: String,
     *   question: Question,
     *   userAnswer: List<String> = emptyList(),
     *   knowledgeSnippets: List<String> = emptyList(),
     *   timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
     */
    fun requestSingle(
        context: Context,
        questionId: String,
        question: Question,
        userAnswer: List<String> = emptyList(),
        knowledgeSnippets: List<String> = emptyList(),
        apiBaseUrl: String = QuizRepository.aiApiBaseUrl,
        apiKey: String = QuizRepository.aiApiKey,
        modelName: String = QuizRepository.aiModelName,
        timeoutSeconds: Int = QuizRepository.aiTimeoutSeconds
    ) {
        // 同一题若已在跑，直接返回（去重）
        if (jobs[questionId]?.isActive == true) return

        // 入队：队列满则标记失败，不静默
        if (!queue.trySend(questionId)) {
            _states.update { it + (questionId to AiAnalysisState.Failed(questionId, "排队已满，请稍后再试")) }
            return
        }

        // 存储请求参数供 worker 使用
        requestParams[questionId] = RequestParams(
            context = context,
            questionId = questionId,
            question = question,
            userAnswer = userAnswer,
            knowledgeSnippets = knowledgeSnippets,
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            timeoutSeconds = timeoutSeconds
        )

        // 置 Running 状态
        _states.update { it + (questionId to AiAnalysisState.Running(questionId)) }

        // 创建占位 Job（实际处理由 worker 完成，这里仅记录用于取消）
        jobs[questionId] = scope.launch {
            // 实际处理由 worker 完成，这里仅做标记
        }
    }

    /** 核心处理逻辑：由 worker 串行调用 */
    private fun process(questionId: String) {
        val job = jobs[questionId] ?: return
        if (!job.isActive) {
            jobs.remove(questionId)
            requestParams.remove(questionId)
            return
        }

        val params = requestParams[questionId] ?: return
        val context = params.context
        val questionId = params.questionId
        val question = params.question
        val userAnswer = params.userAnswer
        val knowledgeSnippets = params.knowledgeSnippets
        val apiBaseUrl = params.apiBaseUrl
        val apiKey = params.apiKey
        val modelName = params.modelName
        val timeoutSeconds = params.timeoutSeconds

        // 标记任务为运行中
        jobs[questionId] = scope.launch {
            processQuestion(
                context = context,
                questionId = questionId,
                question = question,
                userAnswer = userAnswer,
                knowledgeSnippets = knowledgeSnippets,
                apiBaseUrl = apiBaseUrl,
                apiKey = apiKey,
                modelName = modelName,
                timeoutSeconds = timeoutSeconds
            )
        }
    }

    /** 核心分析逻辑（提取自原 requestSingle，改为可复用） */
    private suspend fun analyze(
        context: Context,
        questionId: String,
        question: Question,
        userAnswer: List<String>,
        knowledgeSnippets: List<String>,
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        timeoutSeconds: Int
    ): AiSingleQuestionAnalysis? {
        return withTimeoutOrNull((timeoutSeconds + 45) * 1000L) {
            runCatching {
                ShirohaAiClient.analyzeSingleQuestion(
                    context = context.applicationContext,
                    apiBaseUrl = apiBaseUrl,
                    apiKey = apiKey,
                    modelName = modelName,
                    question = question,
                    userAnswer = userAnswer,
                    knowledgeSnippets = knowledgeSnippets,
                    timeoutSeconds = timeoutSeconds
                )
            }.getOrElse { e ->
                if (e is IOException || e is SocketTimeoutException) {
                    Log.w("AiAnalysisRunner", "analyze failed, retry once: ${e.message}")
                    delay(2000)
                    runCatching {
                        ShirohaAiClient.analyzeSingleQuestion(
                            context = context.applicationContext,
                            apiBaseUrl = apiBaseUrl,
                            apiKey = apiKey,
                            modelName = modelName,
                            question = question,
                            userAnswer = userAnswer,
                            knowledgeSnippets = knowledgeSnippets,
                            timeoutSeconds = timeoutSeconds
                        )
                    }.getOrElse { throw it }
                } else {
                    throw e
                }
            }
        }

    /** 标注重点词：每次生成成功后必须尝试标注（除非已包含标记） */
    private suspend fun annotateIfNeeded(
        context: Context,
        questionId: String,
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        analysis: AiSingleQuestionAnalysis
    ): AiSingleQuestionAnalysis {
        val text = analysis.analysis
        // 已包含任一标记 → 跳过
        if (text.contains("**") || text.contains("__") || text.contains("~~") || text.contains("++")) {
            return analysis
        }

        // 必须尝试标注
        val annotated = runCatching {
            // 先用快模型
            runCatching {
                ShirohaAiClient.annotateKeyTerms(
                    context = context.applicationContext,
                    apiBaseUrl = apiBaseUrl,
                    apiKey = apiKey,
                    modelName = ANNOTATE_MODEL,
                    analysisText = analysis.analysis,
                    timeoutSeconds = ANNOTATE_TIMEOUT_SECONDS
                )
            }.getOrElse { e ->
                // 快模型失败（含 4xx/5xx/超时）→ 回退用户模型重试一次
                Log.d("AiAnalysisRunner", "annotate fast model failed, fallback to user model: ${e.message}")
                runCatching {
                    ShirohaAiClient.annotateKeyTerms(
                        context = context.applicationContext,
                        apiBaseUrl = apiBaseUrl,
                        apiKey = apiKey,
                        modelName = modelName,
                        analysisText = analysis.analysis,
                        timeoutSeconds = ANNOTATE_TIMEOUT_SECONDS
                    )
                }.getOrDefault(analysis.analysis)
            }.getOrDefault(analysis.analysis)

        // 标注成功（有任一标记且内容变化）→ 返回标注后的 analysis
        if (annotated != analysis.analysis &&
            (annotated.contains("**") || annotated.contains("__") ||
             annotated.contains("~~") || annotated.contains("++"))) {
            return analysis.copy(analysis = annotated)
        }
        // 失败/无变化/无标记：记录日志，保留原文
        Log.w("AiAnalysisRunner", "annotate failed: no valid markers or content unchanged")
        return analysis
    }

    /** 完整处理流程：分析 -> 标注 -> 更新状态 */
    private suspend fun processQuestion(
        context: Context,
        questionId: String,
        question: Question,
        userAnswer: List<String>,
        knowledgeSnippets: List<String>,
        apiBaseUrl: String,
        apiKey: String,
        modelName: String,
        timeoutSeconds: Int
    ) {
        _states.update { it + (questionId to AiAnalysisState.Running(questionId)) }

        val analysis = analyze(context, questionId, question, userAnswer, knowledgeSnippets,
            apiBaseUrl, apiKey, modelName, timeoutSeconds)

        if (analysis == null) {
            _states.update { it + (questionId to AiAnalysisState.Failed(questionId, "生成超时（已重试 1 次），请重试")) }
            requestParams.remove(questionId)
            jobs.remove(questionId)
            return
        }

        // 先把原始解析推给 UI，保证首屏秒出
        _states.update { it + (questionId to AiAnalysisState.Success(questionId, analysis)) }

        // 异步标注重点词（每次生成都必须尝试，按 questionId 独立）
        scope.launch {
            try {
                val annotated = annotateIfNeeded(
                    context = context.applicationContext,
                    questionId = questionId,
                    apiBaseUrl = apiBaseUrl,
                    apiKey = apiKey,
                    modelName = ANNOTATE_MODEL, // 标注用快模型
                    analysis = analysis
                )

                // 标注成功（有任一标记且内容变化）→ 更新草稿，保持其它字段不变
                if (annotated != analysis.analysis &&
                    (annotated.contains("**") || annotated.contains("__") ||
                     annotated.contains("~~") || annotated.contains("++"))) {
                    _states.update { it + (questionId to AiAnalysisState.Success(questionId, analysis.copy(analysis = annotated))) }
                } else {
                    Log.w("AiAnalysisRunner", "annotate failed: no valid markers or content unchanged")
                }
            } catch (e: Exception) {
                Log.w("AiAnalysisRunner", "annotate exception: ${e.message}")
            }
        }

        requestParams.remove(questionId)
        jobs.remove(questionId)
    }

    /** 核心处理逻辑：由 worker 串行调用 */
    private fun process(questionId: String) {
        val job = jobs[questionId] ?: return
        if (!job.isActive) {
            jobs.remove(questionId)
            requestParams.remove(questionId)
            return
        }
        // 实际处理在 processQuestion 中完成，这里只是确保 job 被跟踪
    }

    /** 发起单题补解析（去重：同一题正在跑时直接返回）。
     * 签名对齐 ShirohaAiClient.analyzeSingleQuestion：
     *   context: Context,
     *   apiBaseUrl: String,
     *   apiKey: String,
     *   modelName: String,
     *   question: Question,
     *   userAnswer: List<String> = emptyList(),
     *   knowledgeSnippets: List<String> = emptyList(),
     *   timeoutSeconds: Int = DEFAULT_AI_TIMEOUT_SECONDS
     */
    fun requestSingle(
        context: Context,
        questionId: String,
        question: Question,
        userAnswer: List<String> = emptyList(),
        knowledgeSnippets: List<String> = emptyList(),
        apiBaseUrl: String = QuizRepository.aiApiBaseUrl,
        apiKey: String = QuizRepository.aiApiKey,
        modelName: String = QuizRepository.aiModelName,
        timeoutSeconds: Int = QuizRepository.aiTimeoutSeconds
    ) {
        // 同一题若已在跑，直接返回（去重）
        if (jobs[questionId]?.isActive == true) return

        // 入队：队列满则标记失败，不静默
        if (!queue.trySend(questionId)) {
            _states.update { it + (questionId to AiAnalysisState.Failed(questionId, "排队已满，请稍后再试")) }
            return
        }

        // 存储请求参数供 worker 使用
        requestParams[questionId] = RequestParams(
            context = context,
            questionId = questionId,
            question = question,
            userAnswer = userAnswer,
            knowledgeSnippets = knowledgeSnippets,
            apiBaseUrl = apiBaseUrl,
            apiKey = apiKey,
            modelName = modelName,
            timeoutSeconds = timeoutSeconds
        )

        // 置 Running 状态
        _states.update { it + (questionId to AiAnalysisState.Running(questionId)) }

        // 创建占位 Job（实际处理由 worker 完成，这里仅记录用于取消）
        jobs[questionId] = scope.launch {
            // 实际处理由 worker 完成，这里仅做标记
        }
    }

    /** 取消所有进行中的补解析 */
    fun cancel(context: Context) {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        requestParams.clear()
        _states.update { emptyMap() }
    }
}