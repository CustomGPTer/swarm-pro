// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.check

import kotlin.math.pow

/**
 * How a real attacker orders their guesses at a phone PIN: the most-used PINs first,
 * then patterns (repeats, runs, shapes on the keypad), then dates, then everything else.
 * guesses() is the number of tries it would take to reach this PIN in that order.
 */
object PinModel {
    // Most-used PINs, most common first (published PIN-frequency studies).
    private val top4 = listOf(
        "1234", "1111", "0000", "1212", "7777", "1004", "2000", "4444", "2222", "6969",
        "9999", "3333", "5555", "6666", "1122", "1313", "8888", "4321", "2001", "1010",
        "2580", "0852", "1590", "7410", "1478", "2468", "1357", "9876", "5683", "0007",
    )
    private val top6 = listOf(
        "123456", "111111", "000000", "121212", "123123", "654321", "666666", "112233", "696969", "159753",
        "147258", "123321", "222222", "555555", "999999", "888888", "333333", "444444", "777777", "101010",
        "258258", "147147", "789456", "123654", "147852", "987654", "102030", "131313", "456789", "246810",
    )

    fun isPin(s: String) = s.length in 4..16 && s.all { it in '0'..'9' }

    /** True when the PIN reads as a year or a date, the first thing someone who knows you would try. */
    fun isDateLike(pin: String): Boolean = dateKind(pin) != null

    fun patternName(pin: String): String? = when {
        pin.toSet().size == 1 -> "The same digit repeated"
        isRun(pin, 1) || isRun(pin, -1) -> "Digits in order"
        repeats(pin) -> "A repeating pattern"
        keypadWalk(pin) -> "A shape on the keypad"
        pin.length >= 4 && pin == pin.reversed() -> "A mirror pattern"
        else -> null
    }

    fun dateKind(pin: String): String? {
        if (!isPin(pin)) return null
        fun num(a: Int, b: Int) = pin.substring(a, b).toInt()
        fun dm(day: Int, month: Int) = month in 1..12 && day in 1..daysIn(month)
        return when (pin.length) {
            4 -> when {
                num(0, 4) in 1940..2035 -> "A year"
                dm(num(0, 2), num(2, 4)) || dm(num(2, 4), num(0, 2)) -> "A day and month"
                else -> null
            }
            6 -> when {
                dm(num(0, 2), num(2, 4)) || dm(num(2, 4), num(0, 2)) || dm(num(4, 6), num(2, 4)) -> "A date"
                num(2, 6) in 1940..2035 && num(0, 2) in 1..12 -> "A month and year"
                else -> null
            }
            8 -> when {
                (dm(num(0, 2), num(2, 4)) || dm(num(2, 4), num(0, 2))) && num(4, 8) in 1900..2035 -> "A date"
                num(0, 4) in 1900..2035 && dm(num(6, 8), num(4, 6)) -> "A date"
                else -> null
            }
            else -> null
        }
    }

    private fun daysIn(month: Int) = intArrayOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)[month - 1]

    private fun isRun(s: String, step: Int) = s.length >= 3 && s.zipWithNext().all { (a, b) -> ((b - a) + 10) % 10 == (step + 10) % 10 }
    private fun repeats(s: String) = (1..s.length / 2).any { p -> s.length % p == 0 && s.indices.all { s[it] == s[it % p] } }

    // Phone keypad positions: 1 2 3 / 4 5 6 / 7 8 9 / _ 0 _
    private val pos = mapOf('1' to (0 to 0), '2' to (0 to 1), '3' to (0 to 2), '4' to (1 to 0), '5' to (1 to 1), '6' to (1 to 2),
        '7' to (2 to 0), '8' to (2 to 1), '9' to (2 to 2), '0' to (3 to 1))
    private fun keypadWalk(s: String): Boolean = s.length >= 4 && s.zipWithNext().all { (a, b) ->
        val (r1, c1) = pos.getValue(a); val (r2, c2) = pos.getValue(b)
        a != b && kotlin.math.abs(r1 - r2) <= 1 && kotlin.math.abs(c1 - c2) <= 1
    }

    /** Tries needed to reach this PIN when an attacker works through PINs in the order above. */
    fun guesses(pin: String): Double {
        val n = pin.length
        val space = 10.0.pow(n)
        val list = if (n == 4) top4 else if (n == 6) top6 else emptyList()
        val i = list.indexOf(pin)
        if (i >= 0) return (i + 1).toDouble()
        patternName(pin)?.let {
            // Repeats and runs are a few dozen PINs; keypad shapes and mirrors run to a few thousand.
            return when (it) {
                "The same digit repeated", "Digits in order", "A repeating pattern" -> 40.0 + 20
                "A mirror pattern" -> 40.0 + 10.0.pow(n / 2.0) / 2
                else -> 40.0 + 10.0 * 5.0.pow(n - 1) / 2
            }.coerceAtMost(space / 2)
        }
        dateKind(pin)?.let {
            val dates = when (n) { 4 -> 96.0 + 732; 6 -> 3 * 366.0 * 100; else -> 3 * 366.0 * 136 }
            return (300.0 + dates / 2).coerceAtMost(space / 2)
        }
        // Not on any list: a full search of every PIN of this length, after the lists above.
        return space / 2 + 2000
    }

    /** How a PIN is rated when it guards a phone, where the lock screen limits the speed of guessing. */
    fun score(guesses: Double) = when {
        guesses < 200 -> 0
        guesses < 3_000 -> 1
        guesses < 100_000 -> 2
        guesses < 10_000_000 -> 3
        else -> 4
    }
}
