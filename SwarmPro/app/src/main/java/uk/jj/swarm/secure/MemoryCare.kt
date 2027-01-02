// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey

/**
 * 1.9.9: a key for one encryption job that leaves no copy behind.
 *
 * Android's ciphers ask a key for its bytes and keep what they are given. With the usual SecretKeySpec those copies stay
 * in memory after the job, until Android next tidies up. This one remembers every copy it hands out, and [close] wipes
 * them all. After that it refuses to be used, so nothing can be encrypted with a blank key by mistake.
 */
internal class WipeableKey(key: ByteArray, private val algorithm: String = "AES") : SecretKey, AutoCloseable {
    @Transient private val own = key.clone()
    @Transient private val given = ArrayList<ByteArray>(2)
    @Transient private var closed = false
    override fun getAlgorithm() = algorithm
    override fun getFormat() = "RAW"
    @Synchronized override fun getEncoded(): ByteArray {
        check(!closed) { "This key has been wiped" }
        return own.clone().also { given += it }
    }
    @Synchronized override fun close() {
        closed = true
        own.fill(0)
        given.forEach { it.fill(0) }
        given.clear()
    }
    private fun writeObject(@Suppress("UNUSED_PARAMETER") out: java.io.ObjectOutputStream) { throw java.io.NotSerializableException("WipeableKey") }
}

/**
 * 1.9.9: clears what would otherwise stay in memory once Swarm Pro has locked.
 *
 * Keys and decrypted blocks are wiped where they are used. What can't be wiped by hand (file names, text that was on
 * screen, pieces of a video the player has finished with) is only marked as free by Android, and can sit there until the
 * space is needed again. So after each lock this asks Android to clear up, and if the vault has been used it also writes
 * blanks over the free space. It reads nothing, keeps nothing and writes nothing to storage.
 */
internal object MemoryCare {
    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "swarm-memory-care").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 } }
    private val queued = AtomicBoolean()
    /** Vault names or contents have been through memory since the last time it was blanked. */
    @Volatile private var used = false
    /** True while a vault job is still finishing behind the lock screen: look again until it is done. */
    @Volatile var busy: () -> Boolean = { false }
    /** Has the screen made again if it has shown the vault. Run on the main thread. */
    @Volatile var screens: () -> Unit = {}
    /** PC tests: how many times each part has run. */
    @Volatile var passes = 0; private set
    @Volatile var blanked = 0; private set

    fun vaultUsed() { used = true }

    /** Keeps the phone awake for the few seconds it takes to lock and clear up, in case the screen has just gone off. */
    fun stayAwake(ctx: Context, ms: Long) {
        try { ctx.applicationContext.getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "swarmpro:lock")?.apply { setReferenceCounted(false); acquire(ms) } } catch (_: Throwable) { }
    }

    /** Called each time the vault key is wiped. Returns at once; the work is done in the background. */
    fun afterLock(ctx: Context) {
        val app = ctx.applicationContext
        if (!queued.compareAndSet(false, true)) return
        stayAwake(app, 15_000)
        worker.execute { queued.set(false); pass(app, last = false) }
        // Again once Android has finished closing the player and its screens.
        worker.schedule({ pass(app, last = true) }, 3, TimeUnit.SECONDS)
    }

    private fun pass(app: Context, last: Boolean) {
        try {
            val epoch = Keyring.epoch
            if (Keyring.unlocked) return            // opened again already; the next lock does it
            passes++
            settle()
            if (busy()) { if (last) worker.schedule({ pass(app, true) }, 20, TimeUnit.SECONDS); return }
            // Anything read after an unlock from here on has a later epoch, so this can't touch it.
            Vault.forgetNames(epoch)
            collect()
            if (!used) return
            if (last) used = false
            forgetText()
            uk.jj.swarm.play.SecureFd.rinse(app)
            collect()
            blank()
            blanked++
        } catch (_: Throwable) { }
    }

    /** Waits (not for ever) for whatever is already queued on the main thread, such as the player closing, then [screens]. */
    private fun settle() {
        if (Looper.myLooper() == Looper.getMainLooper()) return
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { try { screens() } catch (_: Throwable) { } finally { done.countDown() } }
        done.await(3, TimeUnit.SECONDS)
    }

    /** Twice, because things that hold memory outside Android's own heap are let go by the first and freed by the second. */
    private fun collect() { Runtime.getRuntime().gc(); Thread.sleep(150); Runtime.getRuntime().gc() }

    /** Android remembers the last 5,000 words it has drawn, letter for letter. Measuring that many numbers replaces them. */
    private fun forgetText() {
        val b = StringBuilder(64 * 1024)
        for (i in 0 until 5_400) { b.append(100_000 + i); repeat(i % 7) { b.append("0123456") }; b.append(' ') }
        Paint().measureText(b.toString())
    }

    /**
     * Writes blanks over free native memory. A small blank picture takes a piece of free memory and clears it. Android keeps
     * free memory sorted by size, so this takes pieces of each size in turn until Android has to fetch new memory, which
     * means the free ones are used up, then gives them back. A few short threads follow because Android also keeps a
     * little aside for each thread.
     */
    private fun blank() {
        fill(6_000, 24L * 1024 * 1024, untilGrown = true)
        repeat(4) { Thread({ try { fill(48, 512L * 1024, untilGrown = false) } catch (_: Throwable) { } }, "swarm-memory-care").apply { start(); join(4_000) } }
    }

    /** Every size Android's own memory keeper hands out (from Android 11), then steps between them for other phones. */
    private val SIZES = (intArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x80, 0xa0, 0xb0, 0xd0, 0x110, 0x150, 0x1b0, 0x240, 0x310, 0x440, 0x660, 0x820,
        0xa00, 0xc20, 0x1000, 0x1200, 0x1bc0, 0x2200, 0x2d80, 0x3780, 0x4000, 0x4800, 0x5a00, 0x7300, 0x8200, 0x10000).toList() +
        generateSequence(112) { it + maxOf(16, it / 128 * 16) }.takeWhile { it < 65_536 } +
        listOf(98_304, 135_168, 200_704, 266_240, 528_384, 1_052_672)).distinct().sorted()
    /** More than Android fetches at a time, so one unrelated piece elsewhere doesn't end a size early. */
    private const val GROWN = 512L * 1024
    /** What each blank picture costs besides its contents, which mustn't be taken for new memory of the size being filled. */
    private const val EXTRA = 512L

    private fun fill(most: Int, budget: Long, untilGrown: Boolean) {
        val held = ArrayList<Bitmap>(256)
        for (size in SIZES) {
            if (Keyring.unlocked) { used = true; return }   // in use again: never slow that down
            val before = Debug.getNativeHeapSize()
            val limit = (budget / size).coerceIn(4, most.toLong()).toInt()
            try {
                while (held.size < limit) {
                    repeat(minOf(limit - held.size, 32)) { held += Bitmap.createBitmap(size, 1, Bitmap.Config.ALPHA_8) }
                    if (untilGrown && Debug.getNativeHeapSize() - before > GROWN + held.size * EXTRA) break
                }
            } catch (_: OutOfMemoryError) { }
            finally { held.forEach { it.recycle() }; held.clear() }
        }
    }
}
