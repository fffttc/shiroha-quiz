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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * AI 补解析执行层：纯业务逻辑，不含 UI/通知/前台服务（留给批 3）。
 * 所有公开方法需显式传入 Context，不持有 appContext。
 */
sealed interface AiAnalysisState {
    object Idle : AiAnalysisState
    data class Running(val questionId: String) : AiAnalysisState
    data class Success(val questionId: String, val analysis: AiSingleQuestionAnalysis) : AiAnalysisState
    data class Failed(val questionId: String, val error: String) : AiAnalysisState
    data class Cancelled(val questionId: String) : AiAnalysisState
}

object AiAnalysisRunner {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<AiAnalysisState>(AiAnalysisState.Idle)
    val state: StateFlow<AiAnalysisState> = _state

    private var currentJob: Job? = null
    private var currentQuestionId: String? = null

    /**
     * 发起单题补解析（去重：同一题正在跑时直接返回）。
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
        if (currentJob?.isActive == true && currentQuestionId == questionId) {
            // 上一次请求未收尾（挂起/取消但 state 未改），先取消旧任务并恢复 Idle，再开新请求；
            // 不再静默 return，避免 state 永远停在 Running 导致 UI 一直「生成中」。
            currentJob?.cancel()
            currentJob = null
            currentQuestionId = null
            _state.value = AiAnalysisState.Idle
        }

        currentJob?.cancel()
        currentQuestionId = questionId
        _state.value = AiAnalysisState.Running(questionId)

        currentJob = scope.launch {
            try {
                val analysis = withTimeoutOrNull((timeoutSeconds + 15) * 1000L) {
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
                }
                if (analysis == null) {
                    _state.value = AiAnalysisState.Failed(questionId, "生成超时，请重试")
                } else {
                    val annotated = ShirohaAiClient.annotateKeyTerms(
                    context = context.applicationContext,
                    apiBaseUrl = apiBaseUrl,
                    apiKey = apiKey,
                    modelName = modelName,
                    analysisText = analysis.analysis,
                    timeoutSeconds = timeoutSeconds
                )
                _state.value = AiAnalysisState.Success(questionId, analysis.copy(analysis = annotated))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AiAnalysisRunner", "failed: ${e.message}")
                _state.value = AiAnalysisState.Failed(questionId, e.message ?: "未知错误")
            } finally {
                if (currentQuestionId == questionId) {
                    currentJob = null
                    currentQuestionId = null
                }
            }
        }
    }

    /**
     * 取消当前进行中的补解析。
     * 仅 cancel 当前 job，不影响后续任务；不再操作前台服务（留给批 3）。
     */
    fun cancel(context: Context) {
        currentJob?.cancel()
        currentJob = null
        currentQuestionId?.let { id ->
            _state.value = AiAnalysisState.Cancelled(id)
        }
        currentQuestionId = null
    }
}