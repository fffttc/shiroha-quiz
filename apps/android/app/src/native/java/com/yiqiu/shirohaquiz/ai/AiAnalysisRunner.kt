package com.yiqiu.shirohaquiz.ai

import android.content.Context
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.state.QuizRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * AI 补解析执行层：纯业务逻辑，不含 UI/通知/前台服务（留给批 3）。
 * 所有公开方法需显式传入 Context，不持有 appContext。
 */
sealed interface AiAnalysisState {
    data class Idle() : AiAnalysisState
    data class Running(val questionId: String) : AiAnalysisState
    data class Success(val questionId: String, val analysis: AiSingleQuestionAnalysis) : AiAnalysisState
    data class Failed(val questionId: String, val error: String) : AiAnalysisState
    data class Cancelled(val questionId: String) : AiAnalysisState
}

object AiAnalysisRunner {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<AiAnalysisState>(AiAnalysisState.Idle())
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
        if (currentJob?.isActive == true && currentQuestionId == questionId) return

        currentJob?.cancel()
        currentQuestionId = questionId
        _state.value = AiAnalysisState.Running(questionId)

        currentJob = scope.launch {
            try {
                val analysis = ShirohaAiClient.analyzeSingleQuestion(
                    context = context.applicationContext,
                    apiBaseUrl = apiBaseUrl,
                    apiKey = apiKey,
                    modelName = modelName,
                    question = question,
                    userAnswer = userAnswer,
                    knowledgeSnippets = knowledgeSnippets,
                    timeoutSeconds = timeoutSeconds
                )

                // 落库：写 question.analysis（练习页读的就是 analysis，PracticeScreen.kt:3943）
                val saved = QuizRepository.updateCurrentPracticeQuestionAnalysis(analysis.analysis)

                if (saved) {
                    _state.value = AiAnalysisState.Success(questionId, analysis)
                } else {
                    _state.value = AiAnalysisState.Failed(questionId, "保存失败：未找到源题库")
                }
            } catch (e: Exception) {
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