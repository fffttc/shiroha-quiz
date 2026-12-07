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
        // 第0条：来源说明，仅供判断相关性，不得直接当作出处引用
        result.add("【片段来源说明】列表里的【片段N｜来源:{docTitle}｜科目:{subject}｜章:{chapter}｜节:{section}｜页码:{page】】仅供你判断片段相关性，**不得当出处引用**。出处只能照抄正文中的「章·节 p.N」原文。")
        // 先取本章节（相关度优先），再补跨章（至少 1 条，若有候选）
        for (hit in sameChapter) {
            if (result.size >= topK + 1) break
            result.add("【片段${result.size}｜来源:${hit.docTitle}｜科目:${hit.subject}｜章:${hit.chapter ?: "无"}｜节:${hit.section ?: "无"}｜页码:${hit.page ?: "无"}】${hit.text.take(300)}")
        }
        var crossAdded = false
        for (hit in otherChapter) {
            if (result.size >= topK + 1) break
            result.add("【片段${result.size}｜来源:${hit.docTitle}｜科目:${hit.subject}｜章:${hit.chapter ?: "无"}｜节:${hit.section ?: "无"}｜页码:${hit.page ?: "无"}】${hit.text.take(300)}")
            crossAdded = true
        }
        // 若本章节已满 topK 且有跨章候选但尚未加入，替换掉最后一条本章节
        if (result.size == topK + 1 && sameChapter.size >= topK && otherChapter.isNotEmpty() && !crossAdded) {
            result.removeAt(topK)
            result.add("【片段${topK}｜来源:${otherChapter.first().docTitle}｜科目:${otherChapter.first().subject}｜章:${otherChapter.first().chapter ?: "无"}｜节:${otherChapter.first().section ?: "无"}｜页码:${otherChapter.first().page ?: "无"}】${otherChapter.first().text.take(300)}")
        }
        result
    }.getOrDefault(emptyList())
}
