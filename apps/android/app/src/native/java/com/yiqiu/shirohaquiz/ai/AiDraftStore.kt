package com.yiqiu.shirohaquiz.ai

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.lang.reflect.Type

/**
 * 补解析草稿侧车存储：只保存草稿文本到 SharedPreferences（不写题库、不改 analysis、不碰 personalAnalysis）。
 * 文件名：ai_drafts；key = sessionKey（bankId#qid#occ）；value = JSON 字符串（包含 text + timestamp）。
 * 超过 200 条按时间戳淘汰最早条目。
 */
object AiDraftStore {
    private const val PREFS_NAME = "ai_drafts"
    private const val MAX_DRAFTS = 200
    private val gson = Gson()

    /** 保存草稿文本（sessionKey + 草稿文本） */
    fun save(context: Context, sessionKey: String, text: String) {
        if (sessionKey.isBlank() || text.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val map = loadAll(prefs)
        val entry = DraftEntry(text = text, timestamp = System.currentTimeMillis())
        map[sessionKey] = entry
        // 保留最新 MAX_DRAFTS 条
        if (map.size > MAX_DRAFTS) {
            val oldestKey = map.entries.minByOrNull { it.value.timestamp }?.key
            oldestKey?.let { map.remove(it) }
        }
        saveAll(prefs, map)
    }

    /** 读取草稿文本 */
    fun load(context: Context, sessionKey: String): String? {
        if (sessionKey.isBlank()) return null
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val map = loadAll(prefs)
        return map[sessionKey]?.text
    }

    /** 清除指定 sessionKey 的草稿 */
    fun clear(context: Context, sessionKey: String) {
        if (sessionKey.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val map = loadAll(prefs)
        map.remove(sessionKey)
        saveAll(prefs, map)
    }

    /** 清除所有草稿（调试用） */
    fun clearAll(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
    }

    private data class DraftEntry(
        val text: String,
        val timestamp: Long
    )

    private fun loadAll(prefs: SharedPreferences): MutableMap<String, DraftEntry> {
        val json = prefs.getString("drafts", "{}")
        val type: Type = object : TypeToken<MutableMap<String, DraftEntry>>() {}.type
        return gson.fromJson(json, type) ?: mutableMapOf()
    }

    private fun saveAll(prefs: SharedPreferences, map: MutableMap<String, DraftEntry>) {
        val json = gson.toJson(map)
        prefs.edit().putString("drafts", json).apply()
    }
}