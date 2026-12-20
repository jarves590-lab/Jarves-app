package com.jarvis.assistant.memory

import java.util.Locale

/**
 * Bilingual Bengali (বাংলা) <-> Banglish <-> English phonetic & synonym canonicalizer.
 * Enables sub-millisecond cross-script matching for contact names, aliases, places, UI labels,
 * and memory retrieval without heavyweight embedding models.
 */
object TransliterationNormalizer {

    private val CANONICAL_SYNONYMS: Map<String, String> = mapOf(
        // Kinship & honorifics
        "bhai" to "bhai", "vai" to "bhai", "bhaiya" to "bhai", "vaiya" to "bhai", "brother" to "bhai",
        "apu" to "apu", "apa" to "apu", "bon" to "apu", "sister" to "apu", "didi" to "apu",
        "ammu" to "mother", "amma" to "mother", "ma" to "mother", "maa" to "mother", "mom" to "mother", "mother" to "mother",
        "abbu" to "father", "abba" to "father", "baba" to "father", "dad" to "father", "father" to "father",
        "bondhu" to "friend", "dost" to "friend", "friend" to "friend",
        "boss" to "boss", "sir" to "sir", "ostad" to "boss",
        // Common Bangladesh / Bengali cities & words
        "chittagong" to "chattogram", "chattagram" to "chattogram", "chattogram" to "chattogram", "ctg" to "chattogram",
        "dhaka" to "dhaka", "dacca" to "dhaka",
        "sylhet" to "sylhet", "silhet" to "sylhet",
        "rajshahi" to "rajshahi", "khulna" to "khulna", "barishal" to "barishal", "barisal" to "barishal",
        "comilla" to "cumilla", "cumilla" to "cumilla", "mymensingh" to "mymensingh", "rangpur" to "rangpur",
        // Common actions & UI nouns
        "pathao" to "send", "pathiye" to "send", "pathan" to "send", "send" to "send",
        "kholo" to "open", "khulo" to "open", "open" to "open",
        "bondho" to "close", "off" to "off", "close" to "close",
        "chalu" to "on", "on" to "on",
        "khujo" to "search", "khojo" to "search", "search" to "search",
        "banao" to "create", "toiri" to "create", "create" to "create",
        "chobi" to "photo", "photo" to "photo", "image" to "photo", "picture" to "photo",
        "kagoj" to "document", "doc" to "document", "document" to "document", "file" to "file",
        "barta" to "message", "msg" to "message", "message" to "message",
        "thikana" to "address", "address" to "address", "basha" to "home", "bari" to "home", "home" to "home",
        "jonmodin" to "birthday", "birthday" to "birthday", "bday" to "birthday",
        "pochondo" to "favorite", "priyo" to "favorite", "favourite" to "favorite", "favorite" to "favorite",
        "khabar" to "food", "food" to "food", "biryani" to "biryani", "biriyani" to "biryani", "kacchi" to "kacchi",
        "cha" to "tea", "chaa" to "tea", "tea" to "tea", "kofi" to "coffee", "coffee" to "coffee",
        // Bilingual Bengali-phonetic <-> English nouns for cross-script recall
        "nam" to "name", "naam" to "name", "name" to "name",
        "sahar" to "city", "sahare" to "city", "shohor" to "city", "shohore" to "city", "city" to "city",
        "sakal" to "morning", "sakale" to "morning", "shokal" to "morning", "morning" to "morning",
        "mayer" to "mother", "abbur" to "father", "babar" to "father",
        "riport" to "report", "report" to "report",
        "farmyat" to "format", "farmyate" to "format", "format" to "format",
        "janmadin" to "birthday", "priya" to "favorite",
        "programing" to "programming", "programming" to "programming",
        "bhasa" to "language", "language" to "language",
        "basa" to "home", "basar" to "home",
        "rautar" to "router", "router" to "router",
        "lyaptap" to "laptop", "laptop" to "laptop",
        "madel" to "model", "model" to "model",
        "afis" to "office", "afiser" to "office", "office" to "office",
        "imeil" to "email", "email" to "email",
        "debh" to "dev", "dev" to "dev", "bild" to "build", "build" to "build",
        "futbal" to "football", "football" to "football", "dal" to "team", "team" to "team",
        "saptahante" to "weekend", "weekend" to "weekend", "pari" to "reading", "reading" to "reading",
        "bhayes" to "voice", "voice" to "voice",
        "gram" to "village", "gramer" to "village", "village" to "village",
        "jela" to "district", "jelay" to "district", "district" to "district",
        "kalar" to "color", "color" to "color", "thim" to "theme", "theme" to "theme",
        "mobail" to "mobile", "mobile" to "mobile", "databes" to "database", "database" to "database",
        "atamesan" to "automation", "automation" to "automation",
        "oyarkflo" to "workflow", "oarkflo" to "workflow", "workflow" to "workflow",
        "kuriyar" to "courier", "courier" to "courier",
        "iutiub" to "youtube", "iutiube" to "youtube", "youtube" to "youtube",
        "plelist" to "playlist", "playlist" to "playlist",
        "tapmatra" to "Celsius", "tapmatrar" to "Celsius", "ekak" to "unit", "unit" to "unit",
        "jaruri" to "emergency", "emergency" to "emergency",
        "byakap" to "backup", "backup" to "backup",
        "kantakt" to "contact", "contact" to "contact",
        "seb" to "saved", "sebh" to "saved", "saved" to "saved",
        "faile" to "file"
    )

    private val STOP_WORDS = setOf(
        "the", "a", "an", "is", "are", "was", "were", "to", "in", "on", "at", "for", "of", "and", "or",
        "my", "me", "i", "you", "your", "what", "who", "where", "when", "which", "how", "do", "does", "did",
        "amar", "ami", "tumi", "tomar", "ki", "ke", "kothay", "kokhon", "kivabe", "eta", "ota", "ta", "ti",
        "ke", "re", "er", "te", "ar", "ebong", "ba", "holo", "ache", "chilo", "bolo", "bolto", "koro"
    )

    /**
     * Converts mixed Bengali/English text into normalized Latin lower-case words + phonetic stems.
     */
    fun canonicalTokens(text: String, dropStopWords: Boolean = true): Set<String> {
        if (text.isBlank()) return emptySet()
        val latinized = transliterateBengaliToLatin(text).lowercase(Locale.US)
        val rawWords = latinized
            .replace(Regex("""[^a-z0-9\s]"""), " ")
            .split(Regex("""\s+"""))
            .map { it.trim() }
            .filter { it.length >= 2 }

        val out = LinkedHashSet<String>(rawWords.size * 2)
        for (word in rawWords) {
            if (dropStopWords && word in STOP_WORDS) continue
            addWordAndStems(word, out)
            // Also strip common Bengali genitive/locative/accusative case suffixes (-er, -ke, -te, -re, -r, -e)
            for (suffix in BENGALI_CASE_SUFFIXES) {
                if (word.length >= suffix.length + 3 && word.endsWith(suffix)) {
                    val stripped = word.dropLast(suffix.length)
                    if (!dropStopWords || stripped !in STOP_WORDS) {
                        addWordAndStems(stripped, out)
                    }
                }
            }
        }
        return out
    }

    private fun addWordAndStems(word: String, out: MutableSet<String>) {
        val syn = CANONICAL_SYNONYMS[word]?.lowercase(Locale.US) ?: word
        out.add(syn)
        val stem = phoneticSkeleton(syn)
        if (stem.length >= 2) {
            out.add(stem)
        }
    }

    private val BENGALI_CASE_SUFFIXES = listOf("er", "ke", "te", "re", "ay", "r", "e")

    /**
     * Computes fuzzy similarity in [0, 1] between two Bengali/Banglish/English names or labels.
     */
    fun nameSimilarity(a: String, b: String): Float {
        val normA = transliterateBengaliToLatin(a).lowercase(Locale.US).replace(Regex("""[^a-z0-9\s]"""), " ").trim()
        val normB = transliterateBengaliToLatin(b).lowercase(Locale.US).replace(Regex("""[^a-z0-9\s]"""), " ").trim()
        if (normA.isEmpty() || normB.isEmpty()) return 0f
        if (normA == normB) return 1.0f

        val skelA = normA.split(Regex("""\s+""")).joinToString(" ") { phoneticSkeleton(CANONICAL_SYNONYMS[it] ?: it) }
        val skelB = normB.split(Regex("""\s+""")).joinToString(" ") { phoneticSkeleton(CANONICAL_SYNONYMS[it] ?: it) }
        if (skelA == skelB) return 0.96f

        val tokA = canonicalTokens(a, dropStopWords = false)
        val tokB = canonicalTokens(b, dropStopWords = false)
        val overlap = if (tokA.isNotEmpty() && tokB.isNotEmpty()) {
            tokA.intersect(tokB).size.toFloat() / minOf(tokA.size, tokB.size).coerceAtLeast(1)
        } else {
            0f
        }
        val editSim = 1f - (levenshtein(skelA, skelB).toFloat() / maxOf(skelA.length, skelB.length).coerceAtLeast(1))
        return maxOf(editSim, overlap * 0.88f).coerceIn(0f, 1f)
    }

    /**
     * Folds common Bengali/English transliteration variations ("rohim" == "rahim",
     * "vai" == "bhai", "korim" == "karim", "sadia" == "shadia", "mehedi" == "mahadi")
     * into a shared phonetic skeleton.
     */
    fun phoneticSkeleton(word: String): String {
        if (word.length <= 2) return word
        var s = word.lowercase(Locale.US)
            .replace("bh", "v")
            .replace("ph", "f")
            .replace("sh", "s")
            .replace("chh", "ch")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("dh", "d")
            .replace("th", "t")
            .replace("ee", "i")
            .replace("oo", "u")
            .replace("ou", "o")
            .replace("ow", "o")
            .replace("ia", "iya")
            .replace("z", "j")
            .replace("y", "i")
        // Fold interchangeable Bengali 'o'/'a' vowels (e.g. rohim <-> rahim, korim <-> karim, tanvir)
        s = s.replace('o', 'a')
        // Collapse repeated adjacent letters ("ammma" -> "ama", "rahimm" -> "rahim")
        val sb = StringBuilder(s.length)
        var prev = '\u0000'
        for (ch in s) {
            if (ch != prev) {
                sb.append(ch)
                prev = ch
            }
        }
        return sb.toString()
    }

    fun transliterateBengaliToLatin(input: String): String {
        val sb = StringBuilder(input.length * 2)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch in '০'..'৯') {
                sb.append(('0'.code + (ch.code - '০'.code)).toChar())
                i++
                continue
            }
            val rawNext = if (i + 1 < input.length) input[i + 1] else '\u0000'
            val hasNukta = rawNext == '\u09BC'
            val step = if (hasNukta) 2 else 1
            val afterConsonant = if (i + step < input.length) input[i + step] else '\u0000'

            val mappedConsonant = if (hasNukta) {
                when (ch) {
                    'য' -> "y"
                    'ড', 'ঢ' -> "r"
                    else -> mapBengaliConsonant(ch)
                }
            } else {
                mapBengaliConsonant(ch)
            }
            if (mappedConsonant != null) {
                sb.append(mappedConsonant)
                // Inherent vowel 'a' unless followed by hasant (্), vowel sign, or word boundary consonant
                val nextIsVowelSign = isBengaliVowelSign(afterConsonant)
                val nextIsHasant = afterConsonant == '্'
                val atWordEnd = afterConsonant == '\u0000' || afterConsonant.isWhitespace() || (!isBengaliChar(afterConsonant))
                if (!nextIsVowelSign && !nextIsHasant && !atWordEnd) {
                    sb.append('a')
                }
                i += step
                continue
            }
            val mappedVowel = mapBengaliVowelOrSign(ch)
            if (mappedVowel != null) {
                sb.append(mappedVowel)
                i++
                continue
            }
            if (ch == '্' || ch == '\u09BC') {
                i++
                continue
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun isBengaliChar(c: Char): Boolean = c.code in 0x0980..0x09FF

    private fun isBengaliVowelSign(c: Char): Boolean = c in setOf('া', 'ি', 'ী', 'ু', 'ূ', 'ৃ', 'ে', 'ৈ', 'ো', 'ৌ')

    private fun mapBengaliConsonant(c: Char): String? = when (c) {
        'ক' -> "k"
        'খ' -> "kh"
        'গ' -> "g"
        'ঘ' -> "gh"
        'ঙ', 'ং' -> "ng"
        'চ' -> "ch"
        'ছ' -> "chh"
        'জ', 'য' -> "j"
        'ঝ' -> "jh"
        'ঞ' -> "n"
        'ট', 'ত', 'ৎ' -> "t"
        'ঠ', 'থ' -> "th"
        'ড', 'দ' -> "d"
        'ঢ', 'ধ' -> "dh"
        'ণ', 'ন' -> "n"
        'প' -> "p"
        'ফ' -> "f"
        'ব' -> "b"
        'ভ' -> "bh"
        'ম' -> "m"
        'র', '\u09DC', '\u09DD' -> "r"
        'ল' -> "l"
        'শ', 'ষ', 'স' -> "s"
        'হ' -> "h"
        '\u09DF' -> "y"
        'ঁ' -> "n"
        'ঃ' -> "h"
        else -> null
    }

    private fun mapBengaliVowelOrSign(c: Char): String? = when (c) {
        'অ' -> "a"
        'আ', 'া' -> "a"
        'ই', 'ঈ', 'ি', 'ী' -> "i"
        'উ', 'ঊ', 'ু', 'ূ' -> "u"
        'ঋ', 'ৃ' -> "ri"
        'এ', 'ে' -> "e"
        'ঐ', 'ৈ' -> "oi"
        'ও', 'ো' -> "o"
        'ঔ', 'ৌ' -> "ou"
        else -> null
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }
}
