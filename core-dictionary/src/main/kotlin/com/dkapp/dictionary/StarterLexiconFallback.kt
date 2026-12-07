package com.dkapp.dictionary

import android.content.Context
import org.json.JSONArray
import java.io.InputStream

/**
 * 内置 <30KB 的 92 词丹麦五大高频场景引导词库：
 * 保证用户在未导入 187.84MB 完整外部词库前，词典首页不空屏，且所有场景词与词条检索均可立即响应。
 */
class StarterLexiconFallback private constructor(
    private val topicItems: List<TopicWordItem>,
    private val entries: List<LexiconEntry>
) {

    fun listTopicItems(topic: SurvivalTopic): List<TopicWordItem> =
        topicItems.filter { it.topic == topic }.sortedBy { it.sortOrder }

    fun allEntries(): List<LexiconEntry> = entries

    fun getById(id: Long): LexiconEntry? = entries.firstOrNull { it.id == id }

    fun lookupExactLemma(lemmaLower: String): LexiconEntry? =
        entries.firstOrNull { it.lemma.equals(lemmaLower, ignoreCase = true) }

    fun search(rawQuery: String, langFilter: DictLangFilter, limit: Int): List<LexiconEntry> {
        if (langFilter == DictLangFilter.EN) return emptyList()
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val qAscii = LexiconQueryNormalizer.foldAsciiBtree(q)
        val isCjk = LexiconQueryNormalizer.containsCjk(q)

        val scored = mutableListOf<Pair<Int, LexiconEntry>>()
        for (entry in entries) {
            val lLow = entry.lemma.lowercase()
            val lAscii = LexiconQueryNormalizer.foldAsciiBtree(lLow)
            val tierScore = when {
                lLow == q -> 0
                entry.inflections.any { it.form.equals(q, ignoreCase = true) } -> 1
                lAscii == qAscii || lAscii.startsWith(qAscii) -> 2
                lLow.startsWith(q) -> 3
                isCjk && entry.zhSummary.contains(q) -> 4
                !isCjk && entry.enSummary.lowercase().contains(q) -> 5
                else -> -1
            }
            if (tierScore >= 0) {
                val matchedInfl = if (tierScore == 1) {
                    entry.inflections.firstOrNull { it.form.equals(q, ignoreCase = true) }
                } else null
                scored += tierScore to entry.copy(
                    matchedInflectionForm = matchedInfl?.form,
                    matchedInflectionTag = matchedInfl?.tag,
                    matchTier = if (tierScore == 1) DictMatchTier.INFLECTION else DictMatchTier.STARTER_FALLBACK
                )
            }
        }
        return scored.sortedWith(compareBy<Pair<Int, LexiconEntry>> { it.first }.thenBy { it.second.lemma.length })
            .map { it.second }
            .distinctBy { it.id }
            .take(limit)
    }

    companion object {
        private const val ASSET_PATH = "dictionary/dk_starter_95.json"

        fun fromContext(context: Context): StarterLexiconFallback =
            context.assets.open(ASSET_PATH).use { fromStream(it) }

        fun fromStream(stream: InputStream): StarterLexiconFallback {
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONArray(text)
            val topics = mutableListOf<TopicWordItem>()
            val entryMap = LinkedHashMap<Long, LexiconEntry>()

            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val topic = SurvivalTopic.fromKey(obj.optString("k")) ?: continue
                val order = obj.optInt("o", i + 1)
                val eid = obj.optLong("id", (i + 1).toLong())
                val lemma = obj.optString("l")
                val pos = obj.optString("p", "noun")
                val gender = obj.optString("g", "").takeIf { it.isNotBlank() && it != "null" }
                val ipa = obj.optString("i", "").takeIf { it.isNotBlank() && it != "null" }
                val zh = obj.optString("z", "")
                val en = obj.optString("e", "")
                val noteZh = obj.optString("nz", zh)
                val noteEn = obj.optString("ne", en)

                val forms = mutableListOf<LexiconInflectionForm>()
                val fArr = obj.optJSONArray("f")
                if (fArr != null) {
                    for (j in 0 until fArr.length()) {
                        val pair = fArr.optJSONArray(j) ?: continue
                        val formStr = pair.optString(0)
                        val tagStr = pair.optString(1)
                        if (formStr.isNotBlank()) {
                            forms += LexiconInflectionForm(formStr, tagStr)
                        }
                    }
                }

                topics += TopicWordItem(
                    topic = topic,
                    sortOrder = order,
                    entryId = eid,
                    lemma = lemma,
                    pos = pos,
                    gender = gender,
                    ipa = ipa,
                    zhSummary = zh,
                    enSummary = en,
                    sceneNoteZh = noteZh,
                    sceneNoteEn = noteEn,
                    isFromStarterFallback = true
                )

                entryMap.putIfAbsent(
                    eid,
                    LexiconEntry(
                        id = eid,
                        lang = "da",
                        lemma = lemma,
                        pos = pos,
                        gender = gender,
                        ipa = ipa,
                        freqRank = 50 + order,
                        tags = "Starter,Survival",
                        zhSummary = zh,
                        enSummary = en,
                        senses = listOf(
                            LexiconSense(
                                pos = pos,
                                zh = zh.ifBlank { noteZh },
                                en = en.ifBlank { noteEn },
                                examples = emptyList()
                            )
                        ),
                        inflections = forms,
                        matchTier = DictMatchTier.STARTER_FALLBACK,
                        isFromStarterFallback = true
                    )
                )
            }
            return StarterLexiconFallback(topics, entryMap.values.toList())
        }
    }
}
