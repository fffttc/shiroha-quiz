package com.yiqiu.shirohaquiz.ai

import android.content.Context
import com.yiqiu.shirohaquiz.importer.model.Question
import com.yiqiu.shirohaquiz.state.QuizRepository

/**
 * 知识库检索入口：把「题干 + 选项 + 我的作答」当查询，取回最相关的若干资料片段，
 * 交给 AI 补解析时一并参考。任何失败都静默降级为空列表，不能影响正常补解析。
 */
object KnowledgeRetrieval {

    /**
     * 知识库检索入口：把「题干 + 选项 + 我的作答」当查询，取回最相关的若干资料片段，
     * 交给 AI 补解析时一并参考。任何失败都静默降级为空列表，不能影响正常补解析。
     *
     * @param topK 返回片段数上限，默认 8。同一 subject 范围内全部章节均可命中（不限当前章节）。
     *             单段仍限 300 字，总条数不超过 topK。若命中跨章片段，至少保留 1 条。
     */
    suspend fun snippets(
        context: Context,
        question: Question,
        userAnswer: List<String> = emptyList(),
        topK: Int = 8,
        subject: String? = null,
        useVector: Boolean = false
    ): List<String> = runCatching {
        if (KnowledgeBase.totalChunks(context) == 0) return emptyList()
        val query = buildString {
            append(question.question).append('\n')
            question.options.forEach { append(it.text).append('\n') }
            if (userAnswer.isNotEmpty()) append("我的作答：").append(userAnswer.joinToString(","))
        }
        // 放宽章节限制：subject 不再用于过滤，同一 subject 范围内全部章节均可命中
        val hits = KnowledgeBase.search(
            context = context,
            subject = null,
            query = query,
            apiBaseUrl = QuizRepository.aiApiBaseUrl,
            apiKey = QuizRepository.aiApiKey,
            embeddingModel = QuizRepository.aiEmbeddingModel,
            topK = topK * 2, // 多取一倍，以便从中挑出跨章片段
            useVector = useVector
        )
        val questionCategory = question.category
        val sameChapter = hits.filter { it.subject == questionCategory }
        val otherChapter = hits.filter { it.subject != questionCategory }
        val result = mutableListOf<String>()
        // 先取本章节（相关度优先），再补跨章（至少 1 条，若有候选）
        for (hit in sameChapter) {
            if (result.size >= topK) break
            result.add("[${hit.docTitle}·${hit.subject}] ${hit.text.take(300)}")
        }
        var crossAdded = false
        for (hit in otherChapter) {
            if (result.size >= topK) break
            result.add("[${hit.docTitle}·${hit.subject}] ${hit.text.take(300)}")
            crossAdded = true
        }
        // 若本章节已满 topK 且有跨章候选但尚未加入，替换掉最后一条本章节
        if (result.size == topK && sameChapter.size >= topK && otherChapter.isNotEmpty() && !crossAdded) {
            result.removeAt(topK - 1)
            result.add("[${otherChapter.first().docTitle}·${otherChapter.first().subject}] ${otherChapter.first().text.take(300)}")
        }
        result
    }.getOrDefault(emptyList())
}
