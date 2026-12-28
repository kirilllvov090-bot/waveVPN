package com.wavevpn.app.domain.parser

import java.util.Locale

data class CountryMatch(
    val code: String,
    val flag: String,
    val displayName: String
)

/**
 * Reliable country & France geo-detector using server name, flag emojis,
 * city/provider hints, and host/SNI suffixes.
 */
object CountryDetector {

    private val franceFlag = "\uD83C\uDDEB\uD83C\uDDF7" // 🇫🇷

    private val franceExactTokens = setOf(
        "fr", "fra", "france", "french", "франция", "франц",
        "paris", "париж", "marseille", "марсель", "lyon", "лион",
        "strasbourg", "страсбург", "roubaix", "gravelines", "bordeaux",
        "lille", "toulouse", "nice", "nantes", "rennes", "montpellier",
        "par", "mrs", "rbx", "gra", "sbg", "cdg"
    )

    private val franceCodePrefixRegex = Regex("""(?:^|[\s\-_\[\]().|/:])fr(?:[\s\-_\[\]().|/:0-9]|$)""", RegexOption.IGNORE_CASE)

    private data class CountryRule(
        val code: String,
        val flag: String,
        val displayName: String,
        val keywords: List<String>
    )

    private val countryRules = listOf(
        CountryRule(
            code = "FR",
            flag = franceFlag,
            displayName = "Франция",
            keywords = listOf("france", "french", "франц", "paris", "париж", "marseille", "марсель", "lyon", "лион", "roubaix", "gravelines", "strasbourg", "bordeaux")
        ),
        CountryRule("EU", "\uD83C\uDDEA\uD83C\uDDFA", "Европа", listOf("europe", "европа", "белые списки", "whitelist")),
        CountryRule("DE", "\uD83C\uDDE9\uD83C\uDDEA", "Германия", listOf("germany", "герман", "frankfurt", "франкфурт", "berlin", "munich", "falkenstein", "nuremberg", "hetzner-de", "de-")),
        CountryRule("NL", "\uD83C\uDDF3\uD83C\uDDF1", "Нидерланды", listOf("netherlands", "holland", "нидерланд", "голлан", "amsterdam", "амстердам", "rotterdam", "nl-")),
        CountryRule("US", "\uD83C\uDDFA\uD83C\uDDF8", "США", listOf("united states", "usa", "сша", "america", "new york", "los angeles", "dallas", "miami", "seattle", "chicago", "ashburn", "silicon")),
        CountryRule("GB", "\uD83C\uDDEC\uD83C\uDDE7", "Великобритания", listOf("united kingdom", "britain", "великобритан", "англия", "london", "лондон", "manchester", "uk-")),
        CountryRule("FI", "\uD83C\uDDEB\uD83C\uDDEE", "Финляндия", listOf("finland", "финлянд", "финск", "helsinki", "хельсинки", "tampere", "espoo", "hetzner-fi", "fi-")),
        CountryRule("SE", "\uD83C\uDDF8\uD83C\uDDEA", "Швеция", listOf("sweden", "швеция", "stockholm", "стокгольм", "se-")),
        CountryRule("CH", "\uD83C\uDDE8\uD83C\uDDED", "Швейцария", listOf("switzerland", "швейцар", "zurich", "цюрих", "geneva", "ch-")),
        CountryRule("SG", "\uD83C\uDDF8\uD83C\uDDEC", "Сингапур", listOf("singapore", "сингапур", "sg-")),
        CountryRule("JP", "\uD83C\uDDEF\uD83C\uDDF5", "Япония", listOf("japan", "япония", "tokyo", "токио", "osaka", "jp-")),
        CountryRule("CA", "\uD83C\uDDE8\uD83C\uDDE6", "Канада", listOf("canada", "канада", "toronto", "montreal", "vancouver")),
        CountryRule("PL", "\uD83C\uDDF5\uD83C\uDDF1", "Польша", listOf("poland", "польш", "польск", "warsaw", "варшав", "gdansk", "гданьск", "krakow", "краков", "pl-")),
        CountryRule("TR", "\uD83C\uDDF9\uD83C\uDDF7", "Турция", listOf("turkey", "турция", "istanbul", "стамбул", "ankara")),
        CountryRule("IT", "\uD83C\uDDEE\uD83C\uDDF9", "Италия", listOf("italy", "италия", "milan", "милан", "rome", "рим")),
        CountryRule("ES", "\uD83C\uDDEA\uD83C\uDDF8", "Испания", listOf("spain", "испания", "madrid", "мадрид", "barcelona")),
        CountryRule("AT", "\uD83C\uDDE6\uD83C\uDDF9", "Австрия", listOf("austria", "австрия", "vienna", "вена")),
        CountryRule("CZ", "\uD83C\uDDE8\uD83C\uDDFF", "Чехия", listOf("czech", "чехия", "prague", "прага")),
        CountryRule("LV", "\uD83C\uDDF1\uD83C\uDDFB", "Латвия", listOf("latvia", "латвия", "riga", "рига")),
        CountryRule("EE", "\uD83C\uDDEA\uD83C\uDDEA", "Эстония", listOf("estonia", "эстон", "tallinn", "таллин", "ee-")),
        CountryRule("LT", "\uD83C\uDDF1\uD83C\uDDF9", "Литва", listOf("lithuania", "литва", "vilnius", "вильнюс")),
        CountryRule("NO", "\uD83C\uDDF3\uD83C\uDDF4", "Норвегия", listOf("norway", "норвегия", "oslo", "осло")),
        CountryRule("IE", "\uD83C\uDDEE\uD83C\uDDEA", "Ирландия", listOf("ireland", "ирландия", "dublin", "дублин")),
        CountryRule("HK", "\uD83C\uDDED\uD83C\uDDF0", "Гонконг", listOf("hong kong", "hongkong", "гонконг")),
        CountryRule("KR", "\uD83C\uDDF0\uD83C\uDDF7", "Южная Корея", listOf("korea", "корея", "seoul", "сеул")),
        CountryRule("AU", "\uD83C\uDDE6\uD83C\uDDFA", "Австралия", listOf("australia", "австралия", "sydney", "melbourne")),
        CountryRule("AE", "\uD83C\uDDE6\uD83C\uDDEA", "ОАЭ", listOf("dubai", "дубай", "uae", "оаэ", "emirates")),
        CountryRule("KZ", "\uD83C\uDDF0\uD83C\uDDFF", "Казахстан", listOf("kazakhstan", "казахстан", "almaty", "astana")),
        CountryRule("RU", "\uD83C\uDDF7\uD83C\uDDFA", "Россия", listOf("russia", "россия", "moscow", "москва", "spb")),
        CountryRule("UA", "\uD83C\uDDFA\uD83C\uDDE6", "Украина", listOf("ukraine", "украина", "kyiv", "kiev")),
        CountryRule("BR", "\uD83C\uDDE7\uD83C\uDDF7", "Бразилия", listOf("brazil", "бразилия", "sao paulo")),
        CountryRule("IN", "\uD83C\uDDEE\uD83C\uDDF3", "Индия", listOf("india", "индия", "mumbai", "bangalore"))
    )

    fun isFranceServer(name: String, host: String = "", sni: String = "", explicitCountry: String = ""): Boolean {
        val normExplicit = explicitCountry.trim()
        if (normExplicit.isNotEmpty()) {
            return normExplicit.equals("FR", ignoreCase = true) ||
                normExplicit.equals("France", ignoreCase = true)
        }
        // Respect explicit flag emoji in server name: e.g. 🇩🇪 server with a .fr Reality SNI is NOT France
        val flagCode = extractFlagCode(name)
        if (flagCode != null) {
            return flagCode == "FR"
        }
        if (name.contains(franceFlag)) return true

        // Only inspect server name and actual host (never Reality camouflage SNI!)
        val combined = "$name $host".lowercase(Locale.ROOT)
        if (franceCodePrefixRegex.containsMatchIn(name)) return true
        if (host.lowercase(Locale.ROOT).endsWith(".fr")) {
            return true
        }
        val tokens = combined.split(Regex("""[\s\-_\[\]().|/:,@#]+""")).filter { it.isNotBlank() }
        if (tokens.any { it in franceExactTokens }) return true
        if (combined.contains("france") || combined.contains("франц") || combined.contains("paris") || combined.contains("париж")) {
            return true
        }
        return false
    }

    private val russiaFlag = "\uD83C\uDDF7\uD83C\uDDFA" // 🇷🇺

    private val russiaMoscowExactTokens = setOf(
        "ru", "rus", "russia", "russian", "россия", "рф",
        "moscow", "москва", "msk", "mow", "мск",
        "spb", "спб", "питер", "saint-petersburg", "petersburg", "петербург",
        "novosibirsk", "новосибирск", "nsk",
        "ekaterinburg", "екатеринбург", "ekb",
        "kazan", "казань", "sochi", "сочи", "samara", "самара", "krasnodar", "краснодар"
    )

    private val russiaCodePrefixRegex = Regex("""(?:^|[\s\-_\[\]().|/:])(ru|msk|mow|рф)(?:[\s\-_\[\]().|/:0-9]|$)""", RegexOption.IGNORE_CASE)

    private val moscowExactTokens = setOf(
        "moscow", "москва", "msk", "mow", "мск"
    )

    private val moscowCodePrefixRegex = Regex(
        """(?:^|[\s\-_\[\]().|/:])(msk|mow|мск)(?:[\s\-_\[\]().|/:0-9]|$)""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns true specifically if the server is located in Moscow (MSK/MOW/Москва),
     * while allowing non-Moscow Russian servers (e.g. Saint-Petersburg, Novosibirsk) to participate
     * when requested.
     */
    fun isMoscowServer(name: String, host: String = ""): Boolean {
        val combined = "$name $host".lowercase(Locale.ROOT)
        if (combined.contains("москв") || combined.contains("moscow")) {
            return true
        }
        if (moscowCodePrefixRegex.containsMatchIn(name) || moscowCodePrefixRegex.containsMatchIn(host)) {
            return true
        }
        val tokens = combined.split(Regex("""[\s\-_\[\]().|/:,@#]+""")).filter { it.isNotBlank() }
        return tokens.any { it in moscowExactTokens }
    }

    /**
     * Returns true if the server is in Moscow / Russia based on countryCode, flag emoji, name, or host.
     */
    fun isRussiaOrMoscow(name: String, host: String = "", countryCode: String = ""): Boolean {
        if (countryCode.equals("RU", ignoreCase = true)) return true
        if (name.contains(russiaFlag)) return true
        val flagCode = extractFlagCode(name)
        if (flagCode == "RU") return true

        val lowerHost = host.trim().lowercase(Locale.ROOT)
        if (lowerHost.endsWith(".ru") || lowerHost.endsWith(".su") || lowerHost.endsWith(".рф")) {
            return true
        }
        val combined = "$name $host".lowercase(Locale.ROOT)
        if (combined.contains("москв") || combined.contains("moscow") || combined.contains("росси") || combined.contains("russia")) {
            return true
        }
        if (russiaCodePrefixRegex.containsMatchIn(name)) return true

        val tokens = combined.split(Regex("""[\s\-_\[\]().|/:,@#]+""")).filter { it.isNotBlank() }
        return tokens.any { it in russiaMoscowExactTokens }
    }

    fun detect(name: String, host: String = "", sni: String = "", explicitCountry: String = ""): CountryMatch {
        // 1. Check explicit ISO2 code first
        val normalizedExplicit = explicitCountry.trim().uppercase(Locale.ROOT)
        if (normalizedExplicit.length == 2 && normalizedExplicit.all { it in 'A'..'Z' }) {
            val found = countryRules.firstOrNull { it.code == normalizedExplicit }
            return CountryMatch(
                code = normalizedExplicit,
                flag = found?.flag ?: isoToFlagEmoji(normalizedExplicit),
                displayName = found?.displayName ?: normalizedExplicit
            )
        }

        // 2. Check regional indicator flag emoji in name (authoritative over heuristics)
        extractFlagCode(name)?.let { code ->
            val found = countryRules.firstOrNull { it.code == code }
            return CountryMatch(
                code = code,
                flag = found?.flag ?: isoToFlagEmoji(code),
                displayName = found?.displayName ?: code
            )
        }

        // 3. Dedicated France heuristic on name + host
        if (isFranceServer(name, host, sni, explicitCountry)) {
            return CountryMatch("FR", franceFlag, "Франция")
        }

        val combined = "$name $host".lowercase(Locale.ROOT)
        for (rule in countryRules) {
            if (rule.keywords.any { combined.contains(it) }) {
                return CountryMatch(rule.code, rule.flag, rule.displayName)
            }
        }

        // 4. Check standalone 2-letter token matching known country codes
        val tokens = name.uppercase(Locale.ROOT).split(Regex("""[\s\-_\[\]().|/:,@#0-9]+""")).filter { it.length == 2 }
        for (token in tokens) {
            val found = countryRules.firstOrNull { it.code == token }
            if (found != null) {
                return CountryMatch(found.code, found.flag, found.displayName)
            }
        }

        return CountryMatch("UN", "\uD83C\uDF10", "Сервер")
    }

    fun isoToFlagEmoji(countryCode: String): String {
        val clean = countryCode.trim().uppercase(Locale.ROOT)
        if (clean.length != 2 || clean.any { it !in 'A'..'Z' }) return "\uD83C\uDF10"
        val first = Character.toChars(0x1F1E6 + (clean[0] - 'A'))
        val second = Character.toChars(0x1F1E6 + (clean[1] - 'A'))
        return String(first) + String(second)
    }

    private fun extractFlagCode(text: String): String? {
        var i = 0
        while (i < text.length) {
            val cp1 = text.codePointAt(i)
            val len1 = Character.charCount(cp1)
            if (cp1 in 0x1F1E6..0x1F1FF && i + len1 < text.length) {
                val cp2 = text.codePointAt(i + len1)
                if (cp2 in 0x1F1E6..0x1F1FF) {
                    val c1 = ('A'.code + (cp1 - 0x1F1E6)).toChar()
                    val c2 = ('A'.code + (cp2 - 0x1F1E6)).toChar()
                    return "$c1$c2"
                }
            }
            i += len1
        }
        return null
    }
}
