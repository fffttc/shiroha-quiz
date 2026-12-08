package com.yiqiu.shirohaquiz.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.Result
import kotlin.math.sqrt

/**
 * 知识库：按科目导入 Markdown/纯文本，切块后用 embedding 建索引，供 AI 补解析检索。
 *
 * 存储格式（files/knowledge/index.json）：
 * {
 *   "subjects": { "分析化学": { "docs": [{"id","title","addedAt","chunks"}] } },
 *   "chunks": [{"id","subject","docId","text","vec":"<base64 of float32 little-endian>"}]
 * }
 */
object KnowledgeBase {

    data class DocInfo(val id: String, val title: String, val addedAt: Long, val chunkCount: Int, val vectorized: Boolean = false)
    data class ChunkPiece(val text: String, val chapter: String = "", val section: String = "", val page: String = "")
    data class Hit(val subject: String, val docTitle: String, val text: String, val score: Float, val chapter: String = "", val section: String = "", val page: String = "")
    data class ImportResult(val chunks: Int, val vectorized: Boolean, val docId: String)
    data class RebuildResult(val built: Int, val remaining: Int)

    private const val CHUNK_SIZE = 600
    private const val CHUNK_OVERLAP = 100
    private const val TOP_K = 5

    private fun dir(context: Context): File =
        File(context.filesDir, "knowledge").apply { mkdirs() }

    private fun indexFile(context: Context): File = File(dir(context), "index.json")

    private fun load(context: Context): JSONObject {
        val f = indexFile(context)
        if (!f.exists()) return JSONObject().put("subjects", JSONObject()).put("chunks", JSONArray())
        return runCatching { JSONObject(f.readText()) }
            .getOrElse { JSONObject().put("subjects", JSONObject()).put("chunks", JSONArray()) }
    }

    private fun save(context: Context, root: JSONObject) {
        val f = indexFile(context)
        val tmp = File(f.parentFile, "index.json.tmp")
        tmp.writeText(root.toString())
        if (f.exists()) f.delete()
        tmp.renameTo(f)
    }

    fun subjects(context: Context): List<String> {
        val subs = load(context).optJSONObject("subjects") ?: return emptyList()
        return subs.keys().asSequence().toList()
    }

    fun docs(context: Context, subject: String): List<DocInfo> {
        val root = load(context)
        val subs = root.optJSONObject("subjects") ?: return emptyList()
        val s = subs.optJSONObject(subject) ?: return emptyList()
        val arr = s.optJSONArray("docs") ?: return emptyList()
        val chunks = root.optJSONArray("chunks") ?: JSONArray()
        // 收集所有 chunk 中 vec 为空的 docId：该 doc 下若任一 chunk 无 vec，则视为未建向量
        val docsWithoutVec = mutableSetOf<String>()
        (0 until chunks.length()).forEach { i ->
            chunks.optJSONObject(i)?.let { c ->
                val docId = c.optString("docId")
                if (docId.isNotEmpty() && c.optString("vec").isEmpty()) {
                    docsWithoutVec.add(docId)
                }
            }
        }
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                DocInfo(
                    id = it.optString("id"),
                    title = it.optString("title"),
                    addedAt = it.optLong("addedAt"),
                    chunkCount = it.optInt("chunks"),
                    vectorized = !docsWithoutVec.contains(it.optString("id"))
                )
            }
        }
    }

    fun totalChunks(context: Context): Int = load(context).optJSONArray("chunks")?.length() ?: 0

    /** 把长文切成带重叠的块。 */
    fun chunk(text: String): List<String> {
        val clean = text.replace("\r\n", "\n").trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= CHUNK_SIZE) return listOf(clean)
        val out = ArrayList<String>()
        var start = 0
        while (start < clean.length) {
            val end = minOf(start + CHUNK_SIZE, clean.length)
            var cut = end
            // 尽量在段落/句号处断开
            if (end < clean.length) {
                val window = clean.substring(start, end)
                val idx = window.lastIndexOfAny(charArrayOf('\n', '。', '；', '.', ';'))
                if (idx > CHUNK_SIZE / 2) cut = start + idx + 1
            }
            out.add(clean.substring(start, cut).trim())
            if (cut >= clean.length) break
            start = maxOf(cut - CHUNK_OVERLAP, start + 1)
        }
        return out.filter { it.isNotBlank() }
    }

    /**
     * 带章/节/页定位的切块：逐行扫描 `# 第N章`/`## 第N章`/`第N章` 章标题、
     * `## 第N节`/`第N节` 节标记、`第N页`/`**第N页` 页标记，每块携带当时所在的章/节/页。
     * 标题行本身也计入块正文（供检索命中），不丢弃。
     * 全文无任何标记时回退现有 600 字切块，三字段留空，不报错。
     */
    fun chunkWithPos(text: String): List<ChunkPiece> {
        val clean = text.replace("\r\n", "\n").trim()
        if (clean.isEmpty()) return emptyList()
        if (!HAS_POS_MARKER.containsMatchIn(clean)) {
            return chunk(clean).map { ChunkPiece(it, "", "", "") }
        }
        val out = ArrayList<ChunkPiece>()
        val lines = clean.lines()
        var cur = StringBuilder()
        var curChap = ""
        var curSec = ""
        var curPage = ""
        fun flush() {
            val t = cur.toString().trim()
            if (t.isNotEmpty()) out.add(ChunkPiece(t, curChap, curSec, curPage))
            cur.setLength(0)
        }
        fun applyMarkers(line: String) {
            val chap = CHAPTER_MARKER.find(line)?.groupValues?.getOrNull(1)
            if (chap != null) { curChap = "第${chap}章"; curSec = ""; curPage = ""; return }
            val sec = SECTION_MARKER.find(line)?.groupValues?.getOrNull(1)
            if (sec != null) { curSec = "第${sec}节"; curPage = ""; return }
            val page = PAGE_MARKER.find(line)?.groupValues?.getOrNull(1)
            if (page != null) curPage = "第${page}页"
        }
        for (line in lines) {
            applyMarkers(line)
            if (cur.length + line.length + 1 > CHUNK_SIZE && cur.isNotEmpty()) flush()
            cur.append(line).append('\n')
        }
        flush()
        return out.filter { it.text.isNotBlank() }
    }

    private val CHAPTER_MARKER = Regex("""第([0-9一二三四五六七八九十百千]+)章""")
    private val SECTION_MARKER = Regex("""第([0-9一二三四五六七八九十百千]+)节""")
    private val PAGE_MARKER = Regex("""第([0-9]+)页""")
    private val HAS_POS_MARKER = Regex("""第([0-9一二三四五六七八九十百千]+)[章节]|第[0-9]+页""")

    /**
     * 导入一篇文档：切块 → 调 embedding → 落库。
     * 返回 (块数, 文档 id)。失败抛异常，由调用方提示。
     */
    fun importDocument(
        context: Context,
        subject: String,
        title: String,
        text: String,
        apiBaseUrl: String,
        apiKey: String,
        embeddingModel: String
    ): ImportResult {
        val pieces = chunkWithPos(text)
        require(pieces.isNotEmpty()) { "文档内容为空，无法导入。" }

        val root = load(context)
        val subjects = root.optJSONObject("subjects") ?: JSONObject().also { root.put("subjects", it) }
        val subjectObj = subjects.optJSONObject(subject) ?: JSONObject()
            .put("docs", JSONArray()).also { subjects.put(subject, it) }
        val docs = subjectObj.optJSONArray("docs") ?: JSONArray().also { subjectObj.put("docs", it) }
        val chunks = root.optJSONArray("chunks") ?: JSONArray().also { root.put("chunks", it) }

        val docId = "doc_" + System.currentTimeMillis()
        val firstChunkIndex = chunks.length()
        pieces.forEachIndexed { i, piece ->
            chunks.put(
                JSONObject()
                    .put("id", "${docId}_$i")
                    .put("subject", subject)
                    .put("docId", docId)
                    .put("docTitle", title)
                    .put("text", piece.text)
                    .put("chapter", piece.chapter)
                    .put("section", piece.section)
                    .put("page", piece.page)
                    .put("vec", "")
                    .put("vectorized", false)
            )
        }
        docs.put(
            JSONObject()
                .put("id", docId)
                .put("title", title)
                .put("addedAt", System.currentTimeMillis())
                .put("chunks", pieces.size)
                .put("vectorized", false)
        )
        save(context, root)

        // 尝试建向量（失败不抛异常，保持 vectorized=false）
        var vectorized = false
        runCatching {
            val vectors = ShirohaAiClient.embedTexts(apiBaseUrl, apiKey, embeddingModel, pieces.map { it.text }, inputType = "passage")
            require(vectors.size == pieces.size) { "向量数量与文本块不一致。" }
            for (i in pieces.indices) {
                val c = chunks.optJSONObject(firstChunkIndex + i) ?: continue
                c.put("vec", encode(vectors[i]))
                c.put("vectorized", true)
            }
            val lastDoc = docs.optJSONObject(docs.length() - 1) ?: return@runCatching
            lastDoc.put("vectorized", true)
            save(context, root)
            vectorized = true
        }.getOrElse { }

        return ImportResult(pieces.size, vectorized, docId)
    }

    /** 给已有文档补建向量（断点续传）：只补没有 vec 的 chunk，每批成功后立即写 index.json，中断不丢进度。onProgress 在开始前与每批成功后调用。 */
    fun rebuildVectors(
        context: Context,
        docId: String,
        apiBaseUrl: String,
        apiKey: String,
        embeddingModel: String,
        batchSize: Int = 8,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): Result<RebuildResult> {
        val root = load(context)
        val chunks = root.optJSONArray("chunks") ?: return Result.failure(IllegalStateException("没有可用的文本块"))

        // 收集该 docId 且尚未建向量的 chunk（vec 为空的才重算，已有 vec 的跳过）
        val targetIndices = mutableListOf<Int>()
        val texts = mutableListOf<String>()
        var alreadyVecCount = 0
        for (i in 0 until chunks.length()) {
            val c = chunks.optJSONObject(i) ?: continue
            if (c.optString("docId") == docId) {
                if (c.optString("vec").isBlank()) {
                    val text = c.optString("text")
                    if (text.isNotBlank()) {
                        targetIndices.add(i)
                        texts.add(text)
                    }
                } else {
                    alreadyVecCount++
                }
            }
        }

        val remainingTotal = targetIndices.size
        if (remainingTotal == 0) {
            markDocVectorized(root, context, docId) ?: return Result.failure(IllegalStateException("未找到文档条目：$docId"))
            onProgress?.invoke(alreadyVecCount, alreadyVecCount)
            return Result.success(RebuildResult(built = 0, remaining = alreadyVecCount))
        }

        // 开始前先上报 (0, total)，让界面立刻有反应
        onProgress?.invoke(0, remainingTotal)

        // 分批处理，每批成功后立即写 index.json
        val batches = texts.chunked(batchSize)
        var built = 0
        batches.forEachIndexed { batchIndex, batch ->
            val batchNo = batchIndex + 1
            val totalBatches = batches.size
            val batchVecs = runCatching {
                ShirohaAiClient.embedTexts(apiBaseUrl, apiKey, embeddingModel, batch, inputType = "passage", batchSize = batchSize)
            }.getOrElse {
                return Result.failure(IllegalStateException("网络中断（第 $batchNo/$totalBatches 批失败，已成功 $built 块）。可再点一次继续，会从断点接着补。"))
            }

            if (batchVecs.size != batch.size) {
                return Result.failure(IllegalStateException("向量数量不匹配：期望 ${batch.size}，实际 ${batchVecs.size}"))
            }

            // 立即写回本批次并落盘
            for (i in batch.indices) {
                val chunkIdx = targetIndices[batchIndex * batchSize + i]
                val c = chunks.optJSONObject(chunkIdx) ?: continue
                c.put("vec", encode(batchVecs[i]))
                c.put("vectorized", true)
            }
            save(context, root)
            built += batch.size
            onProgress?.invoke(built, remainingTotal)
        }

        // 全部补完后文档 vectorized=true
        val subjects = root.optJSONObject("subjects") ?: return Result.failure(IllegalStateException("没有科目数据"))
        var docFound = false
        subjects.keys().forEach { subjName ->
            val subjectObj = subjects.optJSONObject(subjName) ?: return@forEach
            val docs = subjectObj.optJSONArray("docs") ?: return@forEach
            for (i in 0 until docs.length()) {
                val d = docs.optJSONObject(i) ?: continue
                if (d.optString("id") == docId) {
                    d.put("vectorized", true)
                    docFound = true
                }
            }
        }

        if (!docFound) return Result.failure(IllegalStateException("未找到文档条目：$docId"))
        save(context, root)
        return Result.success(RebuildResult(built = built, remaining = alreadyVecCount))
    }

    private fun markDocVectorized(root: JSONObject, context: Context, docId: String): Boolean {
        val subjects = root.optJSONObject("subjects") ?: return false
        var found = false
        subjects.keys().forEach { subjName ->
            val subjectObj = subjects.optJSONObject(subjName) ?: return@forEach
            val docs = subjectObj.optJSONArray("docs") ?: return@forEach
            for (i in 0 until docs.length()) {
                val d = docs.optJSONObject(i) ?: continue
                if (d.optString("id") == docId) {
                    d.put("vectorized", true)
                    found = true
                }
            }
        }
        if (found) save(context, root)
        return found
    }

    fun deleteDocument(context: Context, subject: String, docId: String) {
        val root = load(context)
        val subjects = root.optJSONObject("subjects") ?: return
        val subjectObj = subjects.optJSONObject(subject) ?: return
        val docs = subjectObj.optJSONArray("docs") ?: return
        val keptDocs = JSONArray()
        for (i in 0 until docs.length()) {
            val d = docs.optJSONObject(i) ?: continue
            if (d.optString("id") != docId) keptDocs.put(d)
        }
        subjectObj.put("docs", keptDocs)
        val chunks = root.optJSONArray("chunks") ?: return
        val keptChunks = JSONArray()
        for (i in 0 until chunks.length()) {
            val c = chunks.optJSONObject(i) ?: continue
            if (c.optString("docId") != docId) keptChunks.put(c)
        }
        root.put("chunks", keptChunks)
        save(context, root)
    }

    /** 检索：给定查询文本，先取向量，再按余弦相似度取 topK；向量不可用时降级为中文二元组重叠打分。 */
    fun search(
        context: Context,
        subject: String?,
        query: String,
        apiBaseUrl: String,
        apiKey: String,
        embeddingModel: String,
        topK: Int = TOP_K,
        useVector: Boolean = false
    ): List<Hit> {
        if (query.isBlank()) return emptyList()
        val root = load(context)
        val chunks = root.optJSONArray("chunks") ?: return emptyList()
        if (chunks.length() == 0) return emptyList()
        val qVec = if (useVector) {
            runCatching {
                ShirohaAiClient.embedTexts(apiBaseUrl, apiKey, embeddingModel, listOf(query), inputType = "query").firstOrNull()
            }.getOrNull()
        } else null
        val scored = ArrayList<Triple<Float, String, JSONObject>>()
        for (i in 0 until chunks.length()) {
            val c = chunks.optJSONObject(i) ?: continue
            if (subject != null && c.optString("subject") != subject) continue
            val score = if (qVec != null) {
                val v = decode(c.optString("vec")) ?: continue
                cosine(qVec, v)
            } else {
                bigramOverlapScore(query, c.optString("text"))
            }
            scored.add(Triple(score, c.optString("text"), c))
        }
        return scored.sortedByDescending { it.first }.take(topK).map {
            Hit(it.third.optString("subject"), it.third.optString("docTitle"), it.second, it.first,
                it.third.optString("chapter"), it.third.optString("section"), it.third.optString("page"))
        }
    }

    /** 中文二元组重叠打分：查询向量不可用时的降级检索。 */
    private fun bigramOverlapScore(query: String, text: String): Float {
        val qBigrams = bigrams(query)
        if (qBigrams.isEmpty()) return 0f
        val tBigrams = bigrams(text)
        if (tBigrams.isEmpty()) return 0f
        return qBigrams.intersect(tBigrams).size.toFloat() / qBigrams.size
    }

    private fun bigrams(s: String): Set<String> {
        val out = mutableSetOf<String>()
        for (i in 0 until s.length - 1) out.add(s.substring(i, i + 2))
        return out
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]
        }
        val d = sqrt(na) * sqrt(nb)
        return if (d == 0f) 0f else dot / d
    }

    private fun encode(v: FloatArray): String {
        val bytes = ByteArray(v.size * 4)
        for (i in v.indices) {
            val bits = java.lang.Float.floatToIntBits(v[i])
            bytes[i * 4] = (bits and 0xFF).toByte()
            bytes[i * 4 + 1] = ((bits shr 8) and 0xFF).toByte()
            bytes[i * 4 + 2] = ((bits shr 16) and 0xFF).toByte()
            bytes[i * 4 + 3] = ((bits shr 24) and 0xFF).toByte()
        }
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    private fun decode(s: String): FloatArray? {
        if (s.isBlank()) return null
        val bytes = runCatching { android.util.Base64.decode(s, android.util.Base64.NO_WRAP) }.getOrNull() ?: return null
        if (bytes.size % 4 != 0) return null
        val out = FloatArray(bytes.size / 4)
        for (i in out.indices) {
            val b0 = bytes[i * 4].toInt() and 0xFF
            val b1 = bytes[i * 4 + 1].toInt() and 0xFF
            val b2 = bytes[i * 4 + 2].toInt() and 0xFF
            val b3 = bytes[i * 4 + 3].toInt() and 0xFF
            out[i] = java.lang.Float.intBitsToFloat(b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24))
        }
        return out
    }
}
