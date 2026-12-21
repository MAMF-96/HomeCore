package com.homecore.smarthome.assist

/**
 * Normalises spoken / typed text before intent matching, for English and Arabic alike: lower case, punctuation removed,
 * Arabic diacritics (tashkeel) and tatweel dropped, letter variants folded (أ إ آ ٱ → ا, ى → ي, ة → ه, ؤ → و, ئ → ي),
 * Arabic-Indic and Persian digits turned into ASCII, and `%` split off as its own word.
 */
object TextNormalizer {
    private val ARABIC_FOLD = mapOf(
        'أ' to 'ا', 'إ' to 'ا', 'آ' to 'ا', 'ٱ' to 'ا', 'ى' to 'ي', 'ة' to 'ه', 'ؤ' to 'و', 'ئ' to 'ي', 'ک' to 'ك', 'ی' to 'ي',
    )

    fun normalize(input: String): String {
        val sb = StringBuilder(input.length + 8)
        for (raw in input) {
            val c = raw.lowercaseChar()
            when {
                c in '\u064B'..'\u065F' || c == '\u0670' || c == '\u0640' -> {} // tashkeel, superscript alef, tatweel
                c in '\u0660'..'\u0669' -> sb.append('0' + (c - '\u0660'))
                c in '\u06F0'..'\u06F9' -> sb.append('0' + (c - '\u06F0'))
                c == '%' || c == '٪' -> sb.append(" % ")
                c == '\'' || c == '’' -> {} // "what's" → "whats"
                c.isLetterOrDigit() -> sb.append(ARABIC_FOLD[c] ?: c)
                c == '.' && sb.isNotEmpty() && sb.last().isDigit() -> sb.append('.') // 21.5
                else -> sb.append(' ')
            }
        }
        return sb.toString().split(' ').filter { it.isNotEmpty() }.joinToString(" ") { it.trimEnd('.') }.trim()
    }

    fun tokens(input: String): List<String> = normalize(input).split(' ').filter { it.isNotEmpty() }

    /** True when [s] contains Arabic letters. */
    fun isArabic(s: String): Boolean = s.any { it in '\u0600'..'\u06FF' }

    /** Arabic clitic prefixes stripped to compare words (`بالمطبخ` → `مطبخ`, `والضوء` → `ضوء`). Longest first. */
    private val PREFIXES = listOf("وبال", "وال", "بال", "فال", "كال", "لل", "ال", "و", "ب", "ل")

    /** The word and the forms it takes without Arabic clitic prefixes (only for words long enough to keep a stem). */
    fun variants(word: String): List<String> {
        if (!isArabic(word)) return listOf(word)
        val out = LinkedHashSet<String>()
        out += word
        for (p in PREFIXES) if (word.startsWith(p) && word.length - p.length >= 2) out += word.removePrefix(p)
        return out.toList()
    }

    /** Folds a phrase for name comparison: normalised, Arabic article / clitics removed, English articles dropped. */
    fun key(phrase: String): String = tokens(phrase)
        .filter { it !in STOP_WORDS }
        .joinToString(" ") { w -> if (isArabic(w)) variants(w).last() else w.removeSuffix("'s") }

    private val STOP_WORDS = setOf("the", "a", "an", "my", "our")
}

/** Edit distance (Levenshtein) between two short strings. */
internal fun editDistance(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var prevPrev = IntArray(b.length + 1)
    var prev = IntArray(b.length + 1) { it }
    var cur = IntArray(b.length + 1)
    for (i in 1..a.length) {
        cur[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            // Adjacent transposition ("cieling") counts as one edit (optimal string alignment).
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) cur[j] = minOf(cur[j], prevPrev[j - 2] + 1)
        }
        val t = prevPrev; prevPrev = prev; prev = cur; cur = t
    }
    return prev[b.length]
}

/** 1.0 for equal strings, falling towards 0 with the edit distance relative to the longer one. */
internal fun similarity(a: String, b: String): Double {
    val n = maxOf(a.length, b.length)
    return if (n == 0) 1.0 else 1.0 - editDistance(a, b).toDouble() / n
}

/** Spoken numbers (`twenty five`, `خمسه وعشرين`, `50`) → value; null when [tokens] is not exactly one number. */
object NumberWords {
    private val EN = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
        "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17,
        "eighteen" to 18, "nineteen" to 19, "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70,
        "eighty" to 80, "ninety" to 90, "hundred" to 100, "half" to 50,
    )

    // Normalised spellings (ة → ه, أ → ا).
    private val AR = mapOf(
        "صفر" to 0, "واحد" to 1, "واحده" to 1, "اثنين" to 2, "اثنان" to 2, "اتنين" to 2, "ثلاثه" to 3, "ثلاث" to 3, "تلاته" to 3, "اربعه" to 4, "اربع" to 4,
        "خمسه" to 5, "خمس" to 5, "سته" to 6, "ست" to 6, "سبعه" to 7, "سبع" to 7, "ثمانيه" to 8, "تمانيه" to 8, "ثمان" to 8, "تسعه" to 9, "تسع" to 9,
        "عشره" to 10, "عشر" to 10, "عشرين" to 20, "عشرون" to 20, "ثلاثين" to 30, "تلاتين" to 30, "اربعين" to 40, "خمسين" to 50, "ستين" to 60,
        "سبعين" to 70, "ثمانين" to 80, "تمانين" to 80, "تسعين" to 90, "ميه" to 100, "مائه" to 100, "مئه" to 100, "نص" to 50,
    )

    fun parse(tokens: List<String>): Double? {
        if (tokens.isEmpty() || tokens.size > 3) return null
        if (tokens.size == 1) tokens[0].toDoubleOrNull()?.let { return it }
        val words = tokens.filter { it != "and" && it != "و" }.map { t -> if (t.startsWith("و") && t.length > 2 && t !in AR) t.drop(1) else t }
        if (words.isEmpty()) return null
        var total = 0
        for (w in words) total += EN[w] ?: AR[w] ?: return null
        // "twenty five" or "خمسه وعشرين" are sums; reject things like "five five".
        if (words.size > 1 && words.map { EN[it] ?: AR[it]!! }.let { v -> v.count { it < 10 } > 1 || v.count { it >= 10 } > 1 }) return null
        return total.toDouble()
    }
}
