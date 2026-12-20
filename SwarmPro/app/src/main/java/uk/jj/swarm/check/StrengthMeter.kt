// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.check

import android.content.Context
import java.util.concurrent.Executors

/**
 * The Password Checker app's strength engine, used to show how long a PIN or password would hold.
 * The same Analyzer, scenarios and PIN rules as Password Checker, so the rating and crack times match that app.
 * Everything runs on the phone; nothing typed is stored or sent anywhere. It informs and never blocks a choice.
 */
object StrengthMeter {
    @Volatile private var analyzer: Analyzer? = null
    val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "strength-meter").apply { isDaemon = true } }

    /** What the meter shows: 0-4 score, its label, and two crack times in plain words. */
    class Reading(val score: Int, val label: String, val onPhone: String, val copiedFile: String, val fraction: Float, val advice: String)

    private fun get(context: Context): Analyzer = analyzer ?: synchronized(this) {
        analyzer ?: run {
            val app = context.applicationContext
            val words = app.assets.open("strength/eff_words.txt").bufferedReader().useLines { s -> s.mapNotNull { it.substringAfter('\t', "").takeIf(String::isNotBlank) }.toHashSet() }
            val leaked = HashMap<String, Int>(140_000)
            app.assets.open("strength/leaked.txt").bufferedReader().useLines { s ->
                var rank = 0
                s.forEach { line -> val p = line.trimEnd('\r'); if (p.isNotEmpty()) { rank++; leaked.putIfAbsent(p, rank) } }
            }
            Analyzer(words, leaked).also { it.warmUp(); analyzer = it }
        }
    }

    /** Loads the word lists ahead of time so the first reading is quick. */
    fun preload(context: Context) { if (analyzer == null) { val app = context.applicationContext; worker.execute { runCatching { get(app) } } } }

    /** Null for an empty value or if the lists could not be read. Call off the main thread. */
    fun read(context: Context, secret: String): Reading? {
        val a = runCatching { get(context).analyse(secret) }.getOrNull() ?: return null
        fun time(id: ScenarioId) = a.outcomes.firstOrNull { it.scenario.id == id }?.fastest
        val thief = time(ScenarioId.THIEF); val file = time(ScenarioId.FILE)
        val shortest = listOfNotNull(thief, file).minOrNull() ?: 0.0
        val advice = a.findings.firstOrNull { it.severe }?.text ?: a.findings.firstOrNull { !it.good }?.text ?: ""
        return Reading(a.score, a.label, thief?.let(Scenarios::short) ?: "—", file?.let(Scenarios::short) ?: "—", Scenarios.barFraction(shortest), advice)
    }

    /** Bar colour for a score, red to teal, readable on light and dark. */
    fun colour(score: Int): Int = intArrayOf(0xFFD64545.toInt(), 0xFFE07B39.toInt(), 0xFFC9A227.toInt(), 0xFF3F9E5B.toInt(), 0xFF1F9E99.toInt())[score.coerceIn(0, 4)]
}
