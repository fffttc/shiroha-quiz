package com.yiqiu.shirohaquiz.ui.components

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yiqiu.shirohaquiz.ai.ShirohaAiClient
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.state.QuizRepository
import com.yiqiu.shirohaquiz.ui.theme.ShirohaColors
import com.yiqiu.shirohaquiz.ui.theme.ShirohaDimens
import com.yiqiu.shirohaquiz.ui.theme.ShirohaRadius
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun AiAnalysisFillPanel(
    question: Question,
    currentAnalysis: String,
    onApplyAnalysis: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = QuizRepository.aiAnalysisEnabled,
    bankId: String? = null,
    onSavePersonalAnalysis: ((Question, String) -> Unit)? = null
) {
    if (!enabled) return

    val ctx = LocalContext.current
    val qid = question.id
    // 直接读取应用级流式状态，Compose 自动观察 mutableStateMapOf 变化并重组
    val isRunning by remember(qid) {
        mutableStateOf(QuizRepository.streamRunning[qid] ?: false)
    }
    val streamText by remember(qid) {
        mutableStateOf(QuizRepository.streamText[qid] ?: "")
    }
    var suggestion by remember(qid) { mutableStateOf<String?>(null) }
    var errorText by remember(qid) { mutableStateOf<String?>(null) }
    // 8 秒兜底定时器
    var fallbackTimer by remember(qid) { mutableStateOf<Job?>(null) }

    // 组件卸载或 qid 变化时取消兜底定时器，防止内存泄漏
    DisposableEffect(qid) {
        onDispose {
            fallbackTimer?.cancel()
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        ActionPillButton(
            icon = Icons.Rounded.AutoAwesome,
            text = when {
                isRunning -> "AI 解析生成中"
                currentAnalysis.trim().isBlank() -> "AI 补解析"
                else -> "AI 优化解析"
            },
            primary = false,
            enabled = !isRunning,
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp),
            fillWidthContent = true,
            onClick = {
                val apiBaseUrl = QuizRepository.aiApiBaseUrl
                val apiKey = QuizRepository.aiApiKey
                val modelName = QuizRepository.aiModelName
                val draftQuestion = question.copy(analysis = currentAnalysis.trim())
                when {
                    !QuizRepository.isAiConfigured() -> {
                        errorText = "请先在 我的 → AI 设置 中配置接口。"
                    }
                    draftQuestion.answer.isEmpty() -> {
                        errorText = "请先填写答案，再生成解析。"
                    }
                    draftQuestion.question.trim().isBlank() -> {
                        errorText = "请先填写题干，再生成解析。"
                    }
                    else -> {
                        errorText = null
                        suggestion = null
                        // 取消旧的兜底定时器
                        fallbackTimer?.cancel()
                        // 调用应用级流式补解析
                        QuizRepository.startStreamAnalysis(
                            context = ctx,
                            question = draftQuestion,
                            bankId = bankId ?: "",
                            apiBaseUrl = apiBaseUrl,
                            apiKey = apiKey,
                            modelName = modelName,
                            timeoutSeconds = QuizRepository.aiTimeoutSeconds
                        )
                        // 8 秒兜底：若流式启动后 streamText 仍为空，回落到旧批量路径
                        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
                        fallbackTimer = scope.launch {
                            delay(8000)
                            if (QuizRepository.streamRunning[qid] == true && QuizRepository.streamText[qid].isNullOrBlank()) {
                                runFallback(ctx, draftQuestion, bankId ?: "")
                            }
                        }
                    }
                }
            }
        )
    }

    // 优先显示流式增量文本，其次显示已落库的 personalAnalysis，最后显示本地 suggestion
    val displayText = streamText.takeIf { it.isNotBlank() }
        ?: question.personalAnalysis?.takeIf { it.isNotBlank() }
        ?: suggestion

    if (isRunning) {
        NoticeCard("AI 正在根据题干、选项和答案生成解析建议，请稍候……", warning = false)
    }
    errorText?.takeIf { it.isNotBlank() }?.let { message ->
        NoticeCard("AI 补解析失败：$message", warning = true)
    }
    displayText?.takeIf { it.isNotBlank() }?.let { text ->
        AiAnalysisSuggestionCard(
            analysis = text,
            onApply = {
                bankId?.let { bid ->
                    onSavePersonalAnalysis?.invoke(question, bid)
                }
                errorText = null
            }
        )
    }
    }

    // 旧批量路径兜底（不改原逻辑，仅在流式失败/超时时调用）
    fun runFallback(ctx: Context, draftQuestion: Question, bankId: String) {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
        scope.launch {
            val apiBaseUrl = QuizRepository.aiApiBaseUrl
            val apiKey = QuizRepository.aiApiKey
            val modelName = QuizRepository.aiModelName
            val result = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    ShirohaAiClient.generateAnalysis(
                        apiBaseUrl = apiBaseUrl,
                        apiKey = apiKey,
                        modelName = modelName,
                        questions = listOf(draftQuestion),
                        timeoutSeconds = QuizRepository.aiTimeoutSeconds
                    ).firstOrNull()
                }
            }
            result.onSuccess { item ->
                val text = item?.analysis.orEmpty().trim()
                if (text.isBlank()) {
                    errorText = "AI 没有返回可用解析。"
                } else {
                    suggestion = text
                    if (bankId.isNotBlank()) {
                        runCatching {
                            QuizRepository.updateQuestion(ctx, bankId, question.copy(personalAnalysis = text))
                        }
                    }
                    val polishModel = QuizRepository.aiPolishModel
                    if (text.isNotBlank() && bankId.isNotBlank() && polishModel.isNotBlank()) {
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate).launch {
                            runCatching {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    ShirohaAiClient.polishAnalysis(
                                        apiBaseUrl = QuizRepository.aiApiBaseUrl,
                                        apiKey = QuizRepository.aiApiKey,
                                        modelName = polishModel,
                                        questionText = question.question,
                                        optionsText = question.options.joinToString("\n") { "${it.key}. ${it.text}" },
                                        answerText = question.answer.joinToString(" "),
                                        draft = text
                                    )
                                }
                            }.onSuccess { polished ->
                                if (polished.isNotBlank()) {
                                    runCatching {
                                        QuizRepository.updateQuestion(ctx, bankId, question.copy(personalAnalysis = polished))
                                    }
                                }
                            }
                        }
                    }
                }
            }.onFailure { error ->
                errorText = error.message ?: "请检查接口配置或网络。"
            }
        }
    }
}