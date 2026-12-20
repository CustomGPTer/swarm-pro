// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.check

import com.nulabinc.zxcvbn.Pattern
import com.nulabinc.zxcvbn.Zxcvbn
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** A note shown under the result. [good] notes are green ticks; the rest are things to fix. */
data class Finding(val text: String, val severe: Boolean = false, val good: Boolean = false)

/** One piece of the password as an attacker sees it, e.g. "Common word" for "monkey". */
data class Part(val kind: String, val token: String)

data class Analysis(
    val length: Int,
    val isPin: Boolean,
    /** Guesses an attacker needs, working in the smartest order. */
    val guesses: Double,
    /** Guesses for someone who knows you and tries your dates and names first. */
    val personalGuesses: Double,
    val score: Int,
    val leakedRank: Int?,
    val findings: List<Finding>,
    val parts: List<Part>,
    val outcomes: List<Outcome>,
    /** Digits only, 4 or more: PIN mode up to 16 digits, otherwise rated as a password. Shows the explainer note. */
    val numeric: Boolean = false,
) {
    val label: String get() = LABELS[score]
    val bits: Double get() = log2(max(1.0, guesses)) + 1

    companion object {
        val LABELS = listOf("Very weak", "Weak", "Fair", "Strong", "Very strong")
    }
}

/**
 * Works out how many guesses a password needs, from three independent checks, keeping the lowest:
 *  1. Password Vault's checker (common passwords, repeats, keyboard runs, dates and dictionary words);
 *  2. the zxcvbn pattern matcher (names, words, l33t swaps, keyboard shapes, years, sequences);
 *  3. the 100,000 most-leaked passwords and, for PINs, the order attackers try PINs in.
 * Everything runs on the phone. Nothing is stored or sent anywhere.
 */
class Analyzer(private val words: Set<String>, private val leaked: Map<String, Int>) {
    private val zxcvbn by lazy { Zxcvbn() }

    /** Loads zxcvbn's dictionaries ahead of time, so the first check is instant. */
    fun warmUp() { runCatching { zxcvbn.measure("warm up 1") } }

    fun analyse(password: String): Analysis? {
        if (password.isEmpty()) return null
        val isPin = PinModel.isPin(password)
        val findings = mutableListOf<Finding>()
        val parts = mutableListOf<Part>()

        // 2. zxcvbn, limited to the first 100 characters (anything longer is far beyond any attack).
        val zx = zxcvbn.measure(password.take(100))
        var guesses = zx.guesses
        // zxcvbn counts each random character as only 10 choices. For runs of 4 or more random characters,
        // count them properly: up to 26 choices each, or the full 95 for long runs that mix letters, digits and symbols.
        var lift = 0.0
        for (m in zx.sequence) {
            if (m.pattern != Pattern.Bruteforce || m.token.length < 4) continue
            val len = m.token.length
            val p = pool(m.token.toString())
            val choices = if (len >= 8 && p >= 62) p else min(p, 26.0)
            lift += len * log10(choices) - log10(max(1.0, m.guesses ?: 10.0.pow(len)))
        }
        if (lift > 0) guesses = 10.0.pow(min(300.0, log10(max(1.0, guesses)) + lift))
        var personal = Double.MAX_VALUE
        var personalHit = false
        for (m in zx.sequence) {
            val kind = when (m.pattern) {
                Pattern.Dictionary -> when (m.dictionaryName) {
                    "passwords" -> "Common password"
                    "male_names", "female_names" -> { personalHit = true; "First name" }
                    "surnames" -> { personalHit = true; "Surname" }
                    "us_tv_and_film" -> "Film or TV word"
                    else -> "Dictionary word"
                }.let { k -> if (m.l33t) "$k with swapped letters" else if (m.reversed) "$k backwards" else k }
                Pattern.Spatial -> "Keyboard pattern"
                Pattern.Repeat -> "Repeated characters"
                Pattern.Sequence -> "Sequence"
                Pattern.Regex -> { personalHit = true; "Recent year" }
                Pattern.Date -> { personalHit = true; "Date" }
                else -> if (m.token.length <= 2 && m.token.none { it.isLetterOrDigit() }) "Separator" else if (m.token.length <= 2) "Extra characters" else "Random characters"
            }
            parts += Part(kind, m.token.toString())
        }

        // 1. Password Vault's checker. Its pattern rules cap the estimate when they spot something predictable.
        // (PINs use Password Vault's own obvious-PIN rule below instead of its password rules.)
        val pv = PasswordEngine.assess(password, null, words)
        // Password Vault's keyboard rule fires on any 4-key run inside a longer password (the "erty" in "liberty").
        // Only use it when the pattern matcher also sees a real keyboard run or sequence, or the password is short.
        val keyboardOnly = pv.advice.startsWith("Avoid predictable letter") && password.length > 8 &&
            zx.sequence.none { (it.pattern == Pattern.Spatial || it.pattern == Pattern.Sequence) && it.token.length >= 4 }
        val pvFlagged = !isPin && !keyboardOnly && pv.advice != PV_DEFAULT_ADVICE && !pv.advice.startsWith("Manual assessment")
        if (pvFlagged) {
            val wordRule = pv.advice.startsWith("Human-selected words") || pv.advice.startsWith("This appears to combine")
            if (wordRule) {
                // Several words from the 7,776-word list: assume the attacker knows the list and tries every combination.
                val n = (pv.bits / 8).roundToInt().coerceAtLeast(2)
                guesses = min(guesses, 7776.0.pow(n) / 2)
                findings += Finding(if (n >= 6) "Built from list words. That's fine when a generator picks them at random." else pv.advice)
            } else {
                guesses = min(guesses, 2.0.pow(max(0.0, pv.bits - 1)))
                findings += Finding(pv.advice, severe = pv.level <= 2)
            }
        }

        // 3. The leaked-password list (the UK National Cyber Security Centre's 100,000 most common).
        val rank = leaked[password] ?: leaked[password.lowercase()]?.let { it * 3 }
        if (rank != null) {
            guesses = min(guesses, rank.toDouble())
            findings.add(0, Finding("Found in lists of leaked passwords that hackers try first.", severe = true))
        }

        if (isPin) {
            // A PIN is judged by the order attackers try PINs in, Password Vault's obvious-PIN rule and the leaked list.
            // (zxcvbn reads many random 6-digit numbers as dates, so it is not used for PINs.)
            var pinGuesses = PinModel.guesses(password)
            if (PasswordEngine.obviousPin(password)) pinGuesses = min(pinGuesses, 60.0)
            guesses = min(pinGuesses, rank?.toDouble() ?: pinGuesses)
            personalHit = false
            if (PinModel.isDateLike(password)) { personalHit = true; personal = 6.0 }
            PinModel.patternName(password)?.let { findings += Finding("$it. Attackers try these straight after the most common PINs.", severe = true) }
            PinModel.dateKind(password)?.let { findings += Finding("$it. Birthdays and years are among the first things anyone tries.", severe = true) }
            if (password.length <= 4) findings += Finding("Use 6 digits or more. Every extra digit makes guessing 10 times slower.")
            parts.clear()
            parts += Part(PinModel.patternName(password) ?: PinModel.dateKind(password) ?: if (rank != null) "Common PIN" else "${password.length}-digit PIN", password)
        }
        guesses = max(1.0, guesses)
        // Someone who knows you tries your names, dates and years first: roughly 50 times faster.
        if (personalHit && personal == Double.MAX_VALUE) personal = guesses / 50
        personal = max(1.0, min(personal, guesses))

        // Rated against the attackers on the cards: Very strong holds out for decades against a graphics card,
        // Strong for centuries against a well-protected leak, Fair for days against it, Weak only online.
        val score = if (isPin) PinModel.score(guesses) else when {
            guesses < 1e4 -> 0
            guesses < 1e10 -> 1
            guesses < 1e14 -> 2
            guesses < 1e20 -> 3
            else -> 4
        }

        // zxcvbn's own advice, in plain UK English.
        if (!isPin) {
            zx.feedback.warning?.takeIf { it.isNotBlank() }?.let { findings += Finding(ukEnglish(it), severe = score <= 1) }
            zx.feedback.suggestions.forEach { findings += Finding(ukEnglish(it)) }
            if (password.length < 12 && score <= 2) findings += Finding("Use at least 14 characters. Length makes far more difference than symbols.")
            if (personalHit) findings += Finding("Names, dates and years connected to you are the first things people who know you will try.")
        }
        if (score >= 3) findings += Finding(if (isPin) "Good PIN. Keep it to yourself and don't reuse it as a card PIN." else "Good password. Use it for one account only.", good = true)
        zx.wipe()

        // One warning about common passwords is enough.
        val commonWords = listOf("common", "top-10", "top-100")
        var said = false
        val clean = findings.distinctBy { it.text }.filter { f ->
            val isCommon = !f.good && commonWords.any { f.text.contains(it, ignoreCase = true) } && !f.text.startsWith("Found in lists")
            if (!isCommon) true else if (rank != null || said) false else { said = true; true }
        }
        val numeric = password.length >= 4 && password.all { it in '0'..'9' }
        return Analysis(password.length, isPin, guesses, personal, score, rank, clean, parts, Scenarios.outcomes(guesses, personal), numeric)
    }

    private fun pool(t: String): Double {
        var n = 0.0
        if (t.any { it in 'a'..'z' }) n += 26
        if (t.any { it in 'A'..'Z' }) n += 26
        if (t.any { it in '0'..'9' }) n += 10
        if (t.any { it.code in 32..126 && !it.isLetterOrDigit() }) n += 33
        if (t.any { it.code > 126 }) n += 100
        return max(n, 10.0)
    }

    companion object {
        const val PV_DEFAULT_ADVICE = "Use a unique, randomly generated password for each account."

        fun ukEnglish(s: String) = s
            .replace("Capitalization doesn't help very much.", "Capital letters don't help much.")
            .replace("Predictable substitutions like '@' instead of 'a' don't help very much.", "Swaps like @ for a don't fool anyone. Attackers try them automatically.")
            .replace("No need for symbols, digits, or uppercase letters.", "You don't need symbols or capitals if the password is long enough.")
            .replace("Use a few words, avoid common phrases.", "Use several random words, not a well-known phrase.")
            .replace("Add another word or two. Uncommon words are better.", "Add another word or two. Unusual words are better.")
            .replace("All-uppercase is almost as easy to guess as all-lowercase.", "All capitals is almost as easy to guess as all lower case.")
    }
}
