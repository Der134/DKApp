package com.dkapp.dictionary

/**
 * 多词短语自动吸附器：
 * 从字幕或拍图点选单个单词时，探测包含该词的相邻 2–3 词固定搭配（如 `i stedet for`、`check ind`、`look forward to`），
 * 让半屏速查卡顶部同时提供 `[短语] / [单词]` 一键切换胶囊。
 */
object PhraseSnapper {

    fun detectCandidates(
        tappedWord: String,
        context: LookupContext,
        lookupExactPhrase: (String) -> LexiconEntry?
    ): List<PhraseCandidate> {
        val cleanTapped = tappedWord.trim()
        if (cleanTapped.isEmpty()) return emptyList()

        val tokens = context.lineTokens
        val idx = context.tokenIndex
        val candidates = mutableListOf<PhraseCandidate>()
        val seenLower = LinkedHashSet<String>()

        if (tokens.isNotEmpty() && idx in tokens.indices) {
            // 先 3-gram，再 2-gram，保证最长固定搭配优先匹配
            for (winSize in listOf(3, 2)) {
                val minStart = (idx - winSize + 1).coerceAtLeast(0)
                val maxStart = idx.coerceAtMost(tokens.size - winSize)
                for (start in minStart..maxStart) {
                    val end = start + winSize - 1
                    val phrase = tokens.subList(start, end + 1).joinToString(" ").trim()
                    val key = phrase.lowercase()
                    if (key in seenLower || phrase.contains('\n')) continue
                    val entry = lookupExactPhrase(key)
                    if (entry != null) {
                        seenLower += key
                        candidates += PhraseCandidate(
                            text = entry.lemma,
                            isPhrase = true,
                            startTokenIdx = start,
                            endTokenIdx = end,
                            hitEntry = entry
                        )
                    }
                }
            }
        }

        val singleKey = cleanTapped.lowercase()
        if (singleKey !in seenLower) {
            candidates += PhraseCandidate(
                text = cleanTapped,
                isPhrase = false,
                startTokenIdx = idx,
                endTokenIdx = idx,
                hitEntry = lookupExactPhrase(singleKey)
            )
        }
        return candidates
    }
}
