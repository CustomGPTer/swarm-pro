// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.check

import java.util.Locale
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** The eight people and machines that might try to crack a password, in two groups, slowest first in each. */
enum class ScenarioId { FRIEND, THIEF, POLICE, ONLINE, LEAK_SLOW, FILE, GPU, FARM }

/**
 * The two kinds of attack. On the phone, every guess runs through the phone itself, which slows it down.
 * A leaked password file or a copied file can be attacked on any computer, as fast as the hardware allows.
 */
enum class Group(val title: String, val sub: String) {
    PHONE("If someone has your phone", "Every guess has to go through the phone itself, and the phone slows them down."),
    LEAK("If your password leaks or a file is copied", "A website's stolen password file or a copied file can be attacked on any computer, as fast as the hardware allows."),
}

/** One way of guessing: either a fixed speed, or a phone lock screen that makes you wait after wrong tries. */
sealed interface GuessModel {
    /** Guesses per second, with nothing slowing the attacker down. */
    data class Rate(val perSecond: Double) : GuessModel
    /** A phone lock screen: the phone's security chip adds waits after wrong tries. */
    data class LockScreen(val secondsPerTry: Double) : GuessModel
}

data class Line(val label: String?, val model: GuessModel, val personal: Boolean = false)

data class Scenario(
    val id: ScenarioId,
    val title: String,
    val who: String,
    val lines: List<Line>,
    /** Plain-English explanation shown under "How we worked this out". */
    val method: String,
) {
    val group: Group get() = if (id == ScenarioId.FRIEND || id == ScenarioId.THIEF || id == ScenarioId.POLICE) Group.PHONE else Group.LEAK
}

data class LineResult(val label: String?, val seconds: Double, val guesses: Double)
data class Outcome(val scenario: Scenario, val lines: List<LineResult>) {
    /** The quickest line decides the card's colour. */
    val fastest: Double get() = lines.minOf { it.seconds }
}

object Scenarios {
    const val YEAR = 31_557_600.0
    const val UNIVERSE_SECONDS = 13.8e9 * YEAR

    val all: List<Scenario> = listOf(
        Scenario(
            ScenarioId.FRIEND, "Friend or partner", "Someone who knows you, trying your phone's lock screen by hand",
            listOf(Line(null, GuessModel.LockScreen(3.0), personal = true)),
            "They know your birthday, your family's names and your pets, so they try those first. " +
                "Each try is typed by hand (about 3 seconds). Android makes them wait 30 seconds after every 5 wrong tries, " +
                "then after the 30th try the waits double every 10 tries, up to a day per try after 140 tries.",
        ),
        Scenario(
            ScenarioId.THIEF, "Thief with your phone", "A stranger who has your phone and plenty of time",
            listOf(Line(null, GuessModel.LockScreen(3.0))),
            "They start with the most common PINs and passwords, then patterns and dates. " +
                "The same lock-screen waits apply: 30 seconds after every 5 wrong tries, growing to a day per try. " +
                "Some phones can also wipe themselves after too many wrong tries.",
        ),
        Scenario(
            ScenarioId.POLICE, "Police forensic lab", "A lab with specialist phone-cracking equipment",
            listOf(
                Line("Up-to-date phone", GuessModel.LockScreen(0.0)),
                Line("Older or unpatched phone", GuessModel.Rate(12.5)),
            ),
            "On an up-to-date phone, the security chip enforces the lock-screen waits even for a lab, so they can only try in the same slow order. " +
                "On an older or unpatched phone, a flaw can let the lab skip the waits. Then the phone's own key-stretching " +
                "(about 80 milliseconds per try) limits them to roughly 12 guesses a second.",
        ),
        Scenario(
            ScenarioId.ONLINE, "Online account attack", "A hacker trying to log in to one of your accounts on a website",
            listOf(Line(null, GuessModel.Rate(100.0 / 3600))),
            "Most websites slow down or block repeated wrong logins, so an attacker gets about 100 guesses an hour. " +
                "Turning on two-step login stops this attack even if the password is guessed.",
        ),
        Scenario(
            ScenarioId.LEAK_SLOW, "Leaked database (well protected)", "A hacker who stole a website's password file, stored with slow hashing",
            listOf(Line(null, GuessModel.Rate(1e4))),
            "Good websites store passwords with deliberately slow hashing (such as bcrypt). " +
                "With one powerful graphics card that allows about 10,000 guesses a second, offline, with no limits.",
        ),
        Scenario(
            ScenarioId.FILE, "Encrypted file or backup", "Someone with a copy of a password-protected file, ZIP or backup",
            listOf(Line(null, GuessModel.Rate(1e5))),
            "Encrypted files and backups use key-stretching to slow guessing down. A gaming PC manages about " +
                "100,000 guesses a second against a typical protected ZIP or backup. Weaker file formats are much faster to attack.",
        ),
        Scenario(
            ScenarioId.GPU, "Gaming graphics card", "A hacker with a high-end graphics card and a badly protected leaked password file",
            listOf(Line(null, GuessModel.Rate(1e11))),
            "Old or careless websites store passwords with fast hashing (such as MD5 or SHA-1). " +
                "One modern gaming graphics card can test about 100 billion of those a second.",
        ),
        Scenario(
            ScenarioId.FARM, "Cracking farm", "A criminal group or government agency with racks of graphics cards",
            listOf(Line(null, GuessModel.Rate(1e14))),
            "A farm of around a thousand graphics cards against fast hashing: about 100 trillion guesses a second. " +
                "This is the upper end of what is realistic today.",
        ),
    )

    // Android's lock-screen waits (the security chip's retry timeout), in seconds, applied after the k-th wrong try.
    private fun waitAfter(k: Int): Double = when {
        k <= 10 -> if (k % 5 == 0) 30.0 else 0.0
        k < 30 -> 30.0
        k < 140 -> 30.0 * (1 shl ((k - 30) / 10))
        else -> 86_400.0
    }

    /** Seconds to make [tries] attempts on a lock screen. */
    fun lockScreenSeconds(tries: Double, perTry: Double): Double {
        val n = max(1.0, tries)
        var t = n * perTry
        val upto = min(n, 140.0).toInt()
        for (k in 1 until upto) t += waitAfter(k)
        if (n > 140) t += (n - 140) * 86_400.0
        return t
    }

    fun seconds(model: GuessModel, guesses: Double): Double = when (model) {
        is GuessModel.Rate -> max(1.0, guesses) / model.perSecond
        is GuessModel.LockScreen -> lockScreenSeconds(guesses, model.secondsPerTry)
    }

    fun outcomes(guesses: Double, personalGuesses: Double): List<Outcome> = all.map { s ->
        Outcome(s, s.lines.map { l ->
            val g = if (l.personal) personalGuesses else guesses
            LineResult(l.label, seconds(l.model, g), g)
        })
    }

    /** 0 = red (under an hour) … 4 = teal (over 10,000 years). */
    fun band(seconds: Double) = when {
        seconds < 3_600 -> 0
        seconds < 30 * 86_400 -> 1
        seconds < 10 * YEAR -> 2
        seconds < 10_000 * YEAR -> 3
        else -> 4
    }

    /** Position on a log scale from 1 second to the age of the universe, 0..1. */
    fun barFraction(seconds: Double): Float =
        (log10(max(1.0, seconds)) / log10(UNIVERSE_SECONDS)).toFloat().coerceIn(0.02f, 1f)

    fun human(seconds: Double): String {
        fun n(v: Double, unit: String): String {
            val r = if (v < 10) (v * 10).roundToLong() / 10.0 else v.roundToLong().toDouble()
            val s = if (r == r.roundToLong().toDouble()) r.roundToLong().toString() else String.format(Locale.UK, "%.1f", r)
            return "$s $unit" + if (s == "1") "" else "s"
        }
        val y = seconds / YEAR
        return when {
            seconds < 1 -> "Instantly"
            seconds < 60 -> n(seconds, "second")
            seconds < 3_600 -> n(seconds / 60, "minute")
            seconds < 86_400 -> n(seconds / 3_600, "hour")
            seconds < 30.44 * 86_400 -> n(seconds / 86_400, "day")
            seconds < YEAR -> n(seconds / (30.44 * 86_400), "month")
            y < 1_000 -> n(y, "year")
            y < 1e6 -> bigYears(y / 1e3, "thousand")
            y < 1e9 -> bigYears(y / 1e6, "million")
            y < 13.8e9 -> bigYears(y / 1e9, "billion")
            else -> "Longer than the universe has existed"
        }
    }

    /** Short form for tight spaces, e.g. the compare table and the share card. */
    fun short(seconds: Double): String = if (seconds / YEAR >= 13.8e9) "Forever" else human(seconds)

    private fun bigYears(v: Double, word: String): String {
        val s = if (v < 10) String.format(Locale.UK, "%.1f", v).removeSuffix(".0") else String.format(Locale.UK, "%,d", v.roundToLong())
        return "$s $word years"
    }

    /** "about 2.4 million guesses" and so on. */
    fun guessWords(g: Double): String {
        val v = max(1.0, g)
        fun f(x: Double) = if (x < 10) String.format(Locale.UK, "%.1f", x).removeSuffix(".0") else String.format(Locale.UK, "%,d", x.roundToLong())
        return when {
            v < 2 -> "1 guess"
            v < 1e3 -> "${v.roundToLong()} guesses"
            v < 1e6 -> "${String.format(Locale.UK, "%,d", v.roundToLong())} guesses"
            v < 1e9 -> "${f(v / 1e6)} million guesses"
            v < 1e12 -> "${f(v / 1e9)} billion guesses"
            v < 1e15 -> "${f(v / 1e12)} trillion guesses"
            else -> "10^${log10(v).toInt()} guesses"
        }
    }
}
