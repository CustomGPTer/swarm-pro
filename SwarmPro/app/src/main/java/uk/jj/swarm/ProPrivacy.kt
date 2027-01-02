// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import android.app.Activity
import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uk.jj.swarm.search.Http
import java.security.MessageDigest
import kotlinx.coroutines.launch
import uk.jj.swarm.secure.BioKey
import uk.jj.swarm.secure.Guard
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.PresenceKey
import uk.jj.swarm.secure.SealBox
import uk.jj.swarm.secure.SecurePrefs
import uk.jj.swarm.secure.Vault

/**
 * Swarm Pro: app lock. A PIN (4 to 12 digits) or, since 1.2.3, a password (6 to 64 characters). Since 1.2 neither is
 * ever stored: it unlocks the vault key through Argon2id,
 * sealed by the phone's security chip (see [uk.jj.swarm.secure.Keyring]), with growing waits after wrong PINs and an
 * optional erase after 10. Fingerprint or face unlock needs a strong match and releases the same key.
 * Swarm Pro locks five seconds after it goes out of sight, and the vault key is wiped from memory then.
 * Downloads carry on while it's locked.
 */
object AppLock {
    val locked = MutableStateFlow(false)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private const val LOCK_DELAY = 5_000L
    @Volatile private var hiddenAt = -1L
    private val lockLater = Runnable { if (hiddenAt >= 0) lock() }
    internal fun expired(now: Long, since: Long) = since >= 0 && now - since >= LOCK_DELAY

    fun checkForeground() {
        val since = hiddenAt
        if (expired(SystemClock.elapsedRealtime(), since)) lock()
        hiddenAt = -1L
        main.removeCallbacks(lockLater)
    }
    fun becameHidden() {
        if (hiddenAt < 0) hiddenAt = SystemClock.elapsedRealtime()
        // 1.9.9: if the screen has just gone off, the phone may fall asleep before the five seconds are up.
        if (::app.isInitialized && Prefs.lockOn && Keyring.unlocked) uk.jj.swarm.secure.MemoryCare.stayAwake(app, LOCK_DELAY + 3_000)
        main.removeCallbacks(lockLater)
        main.postDelayed(lockLater, (LOCK_DELAY - (SystemClock.elapsedRealtime() - hiddenAt)).coerceAtLeast(0))
    }
    private lateinit var app: Context

    @Synchronized fun init(ctx: Context) {
        val application = ctx.applicationContext
        if (::app.isInitialized && app === application) return
        main.removeCallbacks(lockLater)
        hiddenAt = -1L
        app = application
        Keyring.init(app)
        uk.jj.swarm.secure.MemoryCare.busy = { uk.jj.swarm.ui.VaultJobs.running }
        // 1.4: records kept under the vault key are written just before it is wiped, and read back just after it is
        // available again; files sealed while locked are listed, and the vault's sealing key is made if it is missing.
        Keyring.beforeLock = { try { Db.get(app).store.lockSection() } catch (e: Throwable) { }; try { uk.jj.swarm.ui.Pictures.wipe() } catch (e: Throwable) { } }
        // Remove any legacy plaintext sharing copies before opening private screens.
        VaultActions.clearShared(app)
        Keyring.afterUnlock = {
            try { Db.get(app).store.unlockSection() } catch (e: Throwable) { }
            try { SealBox.ensure(app) } catch (e: Throwable) { }
            VaultActions.clearShared(app)
            try { val n = Vault.adopt(app); if (n > 0) Ui.say(if (n == 1) "1 download was sealed into the vault while Swarm Pro was locked" else "$n downloads were sealed into the vault while Swarm Pro was locked") } catch (e: Throwable) { }
        }
        locked.value = Prefs.lockOn || SecurePrefs.inErasure || SecurePrefs.recoveryRequired
        if (SecurePrefs.inErasure && !SecurePrefs.recoveryRequired) {
            Thread({ eraseAll(coldStart = true) }, "swarm-erase-retry").start()
        }
        try {
            // Mark the instant the last visible window disappears. The process lifecycle
            // observer has an extra grace period, especially noticeable across device sleep.
            (app as Application).registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                private val visible = mutableSetOf<Activity>()
                override fun onActivityStarted(activity: Activity) {
                    if (app !== application) return
                    if (visible.isEmpty()) checkForeground()
                    visible.add(activity)
                }
                override fun onActivityStopped(activity: Activity) {
                    if (app !== application) return
                    visible.remove(activity)
                    if (visible.isEmpty()) becameHidden()
                }
                override fun onActivityCreated(activity: Activity, state: Bundle?) {
                    if (app !== application || activity !is MainActivity) return
                    val screen = java.lang.ref.WeakReference(activity)
                    uk.jj.swarm.secure.MemoryCare.screens = { screen.get()?.letGoOfVault() }
                }
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) { visible.remove(activity) }
            })
        } catch (_: Exception) { if (!uk.jj.swarm.secure.Crypto.testRun) SecurePrefs.requireRecovery() }
    }

    /** Locks now and wipes the vault key from memory. */
    fun lock() {
        if (!Prefs.lockOn) return
        locked.value = true
        uk.jj.swarm.secure.ExpiringShareProvider.revoke(app)
        Keyring.lockNow()
        uk.jj.swarm.ui.Pictures.wipe()
        PrivacyHooks.onLock()
    }

    /** Swarm Pro 1.1.3 and earlier kept a quick SHA-256 hash of the PIN. It is checked once, then replaced. */
    private fun legacyHash(pin: String, salt: String): String =
        MessageDigest.getInstance("SHA-256").digest((salt + ":" + pin).toByteArray()).joinToString("") { "%02x".format(it) }
    private fun legacyCheck(pin: String): Boolean {
        val salt = Prefs.getS("lockSalt", ""); val h = Prefs.getS("lockHash", "")
        return salt.isNotEmpty() && h.isNotEmpty() && MessageDigest.isEqual(legacyHash(pin, salt).toByteArray(), h.toByteArray())
    }

    /** Tries a PIN on the lock screen. Slow on purpose (about a second): call it off the main thread. */
    fun tryPin(pin: String, layerKey: ByteArray? = null): Keyring.Result {
        if (SecurePrefs.networkBlocked) return Keyring.Result.Unavailable
        if (!Keyring.configured) {
            if (Prefs.getS("lockHash", "").isEmpty()) { SecurePrefs.requireRecovery(); return Keyring.Result.Unavailable }
            val g = Keyring.guard
            val wait = g.remaining(); if (wait > 0) return Keyring.Result.Wait(wait)
            if (!legacyCheck(pin)) {
                if (g.failed()) {
                    eraseAll()
                    return if (SecurePrefs.recoveryRequired) Keyring.Result.Unavailable else Keyring.Result.Erased
                }
                return Keyring.Result.Wrong(g.remaining())
            }
            try { Keyring.create(pin) } catch (_: Exception) { return Keyring.Result.Unavailable }
            if (!SecurePrefs.persist { remove("lockHash"); remove("lockSalt") }) return Keyring.Result.Unavailable
            if (hiddenAt >= 0 || !Keyring.unlocked) { lock(); return Keyring.Result.Unavailable }
            locked.value = false
            return Keyring.Result.Ok
        }
        val r = try { Keyring.unlock(pin, layerKey) { eraseAll() } } catch (_: Exception) { Keyring.Result.Unavailable }
        if (r is Keyring.Result.Ok) {
            if (hiddenAt >= 0 || SecurePrefs.networkBlocked || !Keyring.unlocked) { lock(); return Keyring.Result.Unavailable }
            locked.value = false
        }
        return r
    }

    /** True when the lock uses a password rather than a PIN (1.2.3). */
    val isPassword: Boolean get() = Prefs.getS("lockType", "pin") == "password"
    /** "PIN" or "password", for messages. */
    val word: String get() = if (isPassword) "password" else "PIN"

    private fun remember(secret: String, password: Boolean) {
        check(SecurePrefs.persist {
            putBoolean("lockOn", true)
            putBoolean("initialLockComplete", true)
            remove("startingLock")
            putString("lockType", if (password) "password" else "pin")
            putInt("lockLen", if (password) 0 else secret.length)
        })
        Prefs.tick.value++
    }

    /** Turns the lock on with a new PIN or password. Slow (Argon2id): call off the main thread. */
    @Synchronized fun turnOn(secret: String, password: Boolean = false) {
        check(!SecurePrefs.networkBlocked && !Prefs.lockOn && !Keyring.configured)
        require(if (password) secret.length in 6..64 && secret.isNotBlank() && '\n' !in secret
            else secret.length in 4..12 && secret.all { it in '0'..'9' })
        // Stage only the input type and PIN length. No credential is saved. On an
        // interruption SecurePrefs can reconcile a successfully created identity.
        check(SecurePrefs.persist {
            putBoolean("startingLock", true)
            putString("lockType", if (password) "password" else "pin")
            putInt("lockLen", if (password) 0 else secret.length)
        })
        try {
            Keyring.create(secret)
            remember(secret, password)
            if (hiddenAt >= 0 || !Keyring.unlocked) lock()
        } catch (e: Exception) {
            if (Keyring.configured) {
                locked.value = true
                SecurePrefs.requireRecovery()
                Keyring.lockNow()
            } else SecurePrefs.persist { remove("startingLock"); remove("lockType"); remove("lockLen") }
            throw e
        }
    }

    /** Turns the lock off. Refused while the vault holds files, since the vault key goes with the PIN. */
    fun turnOff(): Boolean {
        if (!Keyring.unlocked || Vault.count(app) > 0 || SecurePrefs.networkBlocked) return false
        // 1.4: the search history, play positions and downloaded-before list go back into the main encrypted file first.
        return try {
            val store = Db.get(app).store
            store.leaveLockedMode()
            check(store.flush())
            VaultActions.clearShared(app)
            Keyring.destroy()
            check(!Keyring.configured)
            SealBox.wipe(app)
            store.finishLeaving()
            check(SecurePrefs.persist {
                putBoolean("lockOn", false); remove("lockHash"); remove("lockSalt"); remove("lockLen"); remove("lockType")
            })
            Prefs.tick.value++
            locked.value = false
            true
        } catch (_: Exception) { SecurePrefs.requireRecovery(); false }
    }

    /** A new PIN or password for the same vault key (it can switch between the two). */
    fun changePin(secret: String, password: Boolean = isPassword) { Keyring.changePin(secret); remember(secret, password) }

    // ---- 1.4: the optional fingerprint step ----

    const val PRESENCE_LOST = "This phone's screen lock was removed or reset, so the phone deleted the key for the fingerprint step. Swarm Pro's lock and vault can't be opened any more. The only way on is to erase Swarm Pro's private files and start again."

    /** True when the phone asks for a fingerprint or its screen lock before the PIN or password is tried. */
    val presenceOn: Boolean get() = try { Keyring.presenceRequired } catch (e: Throwable) { false }

    private fun presenceAuthenticators(): Int =
        if (android.os.Build.VERSION.SDK_INT >= 30) BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        else BiometricManager.Authenticators.BIOMETRIC_STRONG

    /** The phone can run the fingerprint step: a screen lock on Android 11 and later, a fingerprint or face unlock on Android 10. */
    fun presenceAvailable(ctx: Context): Boolean = try {
        BiometricManager.from(ctx).canAuthenticate(presenceAuthenticators()) == BiometricManager.BIOMETRIC_SUCCESS
    } catch (e: Exception) { false }

    private fun promptPresence(act: FragmentActivity, title: String, sub: String, cipher: javax.crypto.Cipher, onOk: (javax.crypto.Cipher) -> Unit, onNo: (String?) -> Unit) {
        try {
            val p = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { val c = result.cryptoObject?.cipher; if (c != null) onOk(c) else onNo("The phone did not release the key") }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val quiet = errorCode == BiometricPrompt.ERROR_USER_CANCELED || errorCode == BiometricPrompt.ERROR_CANCELED || errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    onNo(if (quiet) null else errString.toString())
                }
            })
            val b = BiometricPrompt.PromptInfo.Builder().setTitle(title).setSubtitle(sub).setAllowedAuthenticators(presenceAuthenticators())
            if (android.os.Build.VERSION.SDK_INT < 30) b.setNegativeButtonText("Cancel")
            p.authenticate(b.build(), BiometricPrompt.CryptoObject(cipher))
        } catch (e: Exception) { onNo(e.message ?: "The phone could not ask") }
    }

    /** Asks the phone to release the fingerprint step's key. [onFail] gets a message (null when cancelled) and whether the key has gone for good. */
    fun askPresence(act: FragmentActivity, onKey: (ByteArray) -> Unit, onFail: (String?, Boolean) -> Unit) {
        val wrapped = try { Keyring.presenceWrapped() } catch (e: Exception) { onFail("The lock record could not be read. Try again.", false); return }
        when (val o = PresenceKey.openCipher(wrapped)) {
            is PresenceKey.Opening.Lost -> onFail(PRESENCE_LOST, true)
            is PresenceKey.Opening.Failed -> onFail(if (!presenceAvailable(act)) PRESENCE_LOST else "The fingerprint step is unavailable: ${o.message}", !presenceAvailable(act))
            is PresenceKey.Opening.Ready -> promptPresence(act, "Unlock Swarm Pro", "Confirm it's you before your $word is tried", o.cipher, { c ->
                try { onKey(c.doFinal(wrapped.copyOfRange(12, wrapped.size))) } catch (e: Exception) { onFail("The phone could not release the key. Try again.", false) }
            }, { msg -> onFail(msg, false) })
        }
    }

    /**
     * Turns the fingerprint step on (Swarm Pro must be unlocked). Asks twice: once to lock the new layer key with the
     * chip key, once to prove it opens again. Nothing changes unless both work. [onDone] gets null when it is on.
     */
    fun turnOnPresence(act: FragmentActivity, onDone: (String?) -> Unit) {
        if (!presenceAvailable(act)) { onDone(if (android.os.Build.VERSION.SDK_INT >= 30) "Set a screen lock (PIN, pattern or password) on this phone first. A fingerprint is optional." else "Set up a fingerprint or face unlock on this phone first."); return }
        if (!Keyring.chipBound) { onDone("The lock is not sealed by this phone's security chip, so the fingerprint step can't be used."); return }
        val layer = uk.jj.swarm.secure.Crypto.random(32)
        fun fail(msg: String?) { layer.fill(0); if (!presenceOn) PresenceKey.delete(); onDone(msg ?: "The fingerprint step was not turned on") }
        val lockCipher = try { PresenceKey.enrolCipher() } catch (e: Exception) { fail("This phone could not make the key for the fingerprint step."); return }
        promptPresence(act, "Turn on the fingerprint step", "Step 1 of 2: lock the extra key", lockCipher, { c ->
            val wrapped = try { c.iv + c.doFinal(layer) } catch (e: Exception) { fail("The phone could not lock the key"); return@promptPresence }
            when (val o = PresenceKey.openCipher(wrapped)) {
                is PresenceKey.Opening.Ready -> promptPresence(act, "Turn on the fingerprint step", "Step 2 of 2: check it opens again", o.cipher, { c2 ->
                    try {
                        val back = c2.doFinal(wrapped.copyOfRange(12, wrapped.size))
                        val same = back.contentEquals(layer); back.fill(0)
                        check(same) { "The phone did not return the key" }
                        Keyring.enablePresence(wrapped, layer); layer.fill(0)
                        Prefs.setB("lockBio", false)
                        onDone(null)
                    } catch (e: Exception) { fail(e.message) }
                }, { msg -> fail(msg) })
                else -> fail("The phone could not reopen the key")
            }
        }, { msg -> fail(msg) })
    }

    /** Turns the fingerprint step off (Swarm Pro must be unlocked). */
    fun turnOffPresence(): Boolean = try { Keyring.disablePresence(); true } catch (e: Exception) { false }

    /** The phone has a fingerprint or face unlock strong enough to release the vault key. */
    fun strongBiometric(ctx: Context): Boolean = try {
        BiometricManager.from(ctx).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    } catch (e: Exception) { false }

    private fun prompt(act: FragmentActivity, title: String, sub: String?, negative: String, crypto: BiometricPrompt.CryptoObject?, onOk: (BiometricPrompt.AuthenticationResult) -> Unit, onNo: () -> Unit = {}) {
        try {
            val p = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { onOk(result) }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) { onNo() }
            })
            val info = BiometricPrompt.PromptInfo.Builder().setTitle(title).apply { if (sub != null) setSubtitle(sub) }.setNegativeButtonText(negative)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG).build()
            if (crypto != null) p.authenticate(info, crypto) else p.authenticate(info)
        } catch (e: Exception) { onNo() }
    }

    /** Unlocks with a fingerprint: the match releases the vault key. */
    fun askBiometric(act: FragmentActivity, onOk: () -> Unit) {
        val c = BioKey.unlockCipher(act) ?: run {
            if (Prefs.lockBio) { Prefs.setB("lockBio", false); uk.jj.swarm.Ui.say("Fingerprint unlock was turned off because the phone's fingerprints changed. Use your $word, then turn it on again in Settings.") }
            return
        }
        prompt(act, "Unlock Swarm Pro", null, "Use $word", BiometricPrompt.CryptoObject(c), { r ->
            val ok = hiddenAt < 0 && !SecurePrefs.networkBlocked && (r.cryptoObject?.cipher?.let { BioKey.finishUnlock(act, it) } ?: false)
            if (ok) { locked.value = false; onOk() } else uk.jj.swarm.Ui.say("Fingerprint didn't unlock it. Use your $word.")
        })
    }

    /** Sets up fingerprint unlock (Swarm Pro must be unlocked). */
    fun enrolBiometric(act: FragmentActivity, onDone: (Boolean) -> Unit) {
        val c = try { BioKey.enrolCipher() } catch (e: Exception) { onDone(false); return }
        prompt(act, "Use your fingerprint for Swarm Pro", "Touch the sensor to turn it on", "Not now", BiometricPrompt.CryptoObject(c), { r ->
            val ok = try { r.cryptoObject?.cipher?.let { BioKey.finishEnrol(act, it); true } ?: false } catch (e: Exception) { false }
            Prefs.setB("lockBio", ok); onDone(ok)
        }, { onDone(false) })
    }

    /** "Confirm it's you" with a fingerprint (no key released), for moving files out of Swarm Pro. */
    fun confirmBiometric(act: FragmentActivity, onOk: () -> Unit, onPin: () -> Unit) =
        prompt(act, "Confirm it's you", "Confirm this action in Swarm Pro", "Use $word", null, { onOk() }, onPin)

    /** Called only by the final confirmation, after verifying the same unlocked session. */
    internal fun eraseConfirmed(session: Long, hadLock: Boolean): Boolean {
        if (hiddenAt >= 0 || locked.value || Keyring.epoch != session || Prefs.lockOn != hadLock ||
            (hadLock && !Keyring.unlocked) || Prefs.lockSetupRequired || !SecurePrefs.reserveErasure()) return false
        locked.value = true
        // Composition will be removed now. The erasure must outlive that screen.
        try { Thread({ eraseAll() }, "swarm-private-erase").start() }
        catch (_: Throwable) { SecurePrefs.requireRecovery() }
        return true
    }

    /** Shared by manual erase, failed-credential erase and interrupted erase recovery. */
    @Synchronized fun eraseAll(coldStart: Boolean = false) {
        val c = app
        locked.value = true
        try {
            SecurePrefs.beginErasure(c)
            uk.jj.swarm.engine.BackgroundTransfers.stop(c)
            uk.jj.swarm.secure.PrivateDisk.init(c)
            Keyring.lockNow()
            PrivacyHooks.onErase()
            check(VaultActions.clearShared(c))
            check(uk.jj.swarm.engine.Engine.erasePrivate(c))
            check(AutoSeal.drainForErase(c))
            check(SafeExport.recover(c))
            for (root in Store.privateRoots(c)) {
                val files = checkNotNull(root.listFiles()).filter { it.name != ".nomedia" }
                check(Store.wipe(c, files).isEmpty())
                check(checkNotNull(root.listFiles()).all { it.name == ".nomedia" })
            }
            check(uk.jj.swarm.secure.PrivateDisk.purgeAll())
            Vault.wipe(c)
            check(checkNotNull(Vault.root(c).listFiles()).isEmpty())
            SealBox.wipe(c)
            val store = Db.get(c).store
            check(store.eraseSensitive())
            check(Db.get(c).clearPrivateCaches())
            check(Db.get(c).dhtErase())
            Keyring.destroy()
            check(!Keyring.configured && !Keyring.unlocked)
            for (name in listOf("secure/sealbox.pub", "secure/sealbox.key", "secure/bio", "crash.txt")) {
                val f = java.io.File(c.filesDir, name)
                check(!f.exists() || f.delete())
            }
            Keyring.guard.setErase(false)
            Keyring.guard.resetAfterErase()
            check(!Keyring.guard.eraseEnabled && Keyring.guard.failures == 0)
            val browserPending = PrivateEraseCleanup.clear(c, coldStart)
            SecurePrefs.finishErasure(c, browserPending) { PrivateEraseCleanup.replaceKey(c, store) }
            if (!browserPending) locked.value = false
        } catch (_: Throwable) {
            SecurePrefs.requireRecovery()
            locked.value = true
        }
    }

    fun describe(r: Keyring.Result): String { val w = word; return when (r) {
        is Keyring.Result.Ok -> ""
        is Keyring.Result.Unavailable -> "Swarm Pro could not verify the lock. Unlock the phone, then try again. No attempt was counted."
        is Keyring.Result.Wrong -> if (r.waitMs > 0) "That $w isn't right. Wait ${Guard.describe(r.waitMs)} before trying again." else "That $w isn't right. Try again."
        is Keyring.Result.Wait -> "Too many wrong ${w}s. Try again in ${Guard.describe(r.waitMs)}."
        is Keyring.Result.Erased -> "Too many wrong ${w}s. Private erasure has started. Check its status before continuing."
        is Keyring.Result.NoMemory -> "Not enough free memory to check the $w. Close other apps and try again."
        is Keyring.Result.NeedPresence -> "Confirm with your fingerprint or screen lock first, then your $w is tried."
    } }
}

/** The lock screen: the PIN pad or a password box, and a fingerprint button when fingerprint unlock is set up. */
@Composable
fun LockScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var waitUntil by remember { mutableLongStateOf(SystemClock.elapsedRealtime() + Keyring.guard.remaining()) }
    val act = ctx as? FragmentActivity
    val bio = remember { Prefs.lockBio && BioKey.enrolled(ctx) && AppLock.strongBiometric(ctx) }
    val password = AppLock.isPassword
    val len = if (password) 1 else Prefs.getI("lockLen", 4)
    LaunchedEffect(Unit) { if (bio && act != null && waitUntil <= SystemClock.elapsedRealtime()) AppLock.askBiometric(act) {} }
    androidx.activity.compose.BackHandler { (ctx as? android.app.Activity)?.moveTaskToBack(true) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(waitUntil) { while (SystemClock.elapsedRealtime() < waitUntil) { now = SystemClock.elapsedRealtime(); kotlinx.coroutines.delay(500) }; now = SystemClock.elapsedRealtime() }
    val waiting = now < waitUntil
    var keyLost by remember { mutableStateOf(false) }
    var eraseAsk by remember { mutableStateOf(false) }
    fun tryPin(p: String, layerKey: ByteArray? = null) {
        if (p.length < len || checking) return
        // 1.4 fingerprint step: the phone releases the lock's extra key first, and only then is the PIN or password tried.
        if (layerKey == null && AppLock.presenceOn) {
            if (act == null) { note = "The fingerprint step can't run here. Open Swarm Pro from its icon."; return }
            checking = true
            AppLock.askPresence(act, { k -> checking = false; tryPin(p, k) }, { msg, lost -> checking = false; pin = ""; note = msg ?: ""; keyLost = lost })
            return
        }
        checking = true
        scope.launch {
            val r = withContext(Dispatchers.Default) { try { AppLock.tryPin(p, layerKey) } catch (_: Exception) { Keyring.Result.Unavailable } finally { layerKey?.fill(0) } }
            checking = false; pin = ""
            note = AppLock.describe(r)
            when (r) {
                is Keyring.Result.Wrong -> if (r.waitMs > 0) waitUntil = SystemClock.elapsedRealtime() + r.waitMs
                is Keyring.Result.Wait -> waitUntil = SystemClock.elapsedRealtime() + r.waitMs
                is Keyring.Result.Ok -> {
                    // After the 1.2 update the fingerprint has to be set up again, once, because it now releases the vault key.
                    if (act != null && Prefs.lockBio && !BioKey.enrolled(ctx) && AppLock.strongBiometric(ctx) && !Prefs.getB("bioAsked12", false)) {
                        Prefs.setB("bioAsked12", true); AppLock.enrolBiometric(act) { ok -> if (ok) uk.jj.swarm.Ui.say("Fingerprint unlock is on") }
                    }
                }
                else -> {}
            }
        }
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        // On a short screen (sideways, split in two, a large display size) the keys are smaller, the pad goes beside the
        // words where there is room, and everything scrolls, so no key is ever out of reach.
        val room = maxHeight
        val short = !password && room < 640.dp
        val beside = short && maxWidth > maxHeight && maxWidth >= 480.dp
        val head: @Composable ColumnScope.() -> Unit = {
            if (!short) Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
            Text("Swarm Pro is locked", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
            Text(when { checking -> "Checking…"; waiting -> "Too many wrong ${AppLock.word}s. Try again in ${Guard.describe(waitUntil - now)}."; note.isNotEmpty() -> note; else -> "Enter your ${AppLock.word}" },
                fontSize = 14.sp, color = if (note.isNotEmpty() && !checking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            if (password) {
                var shown by remember { mutableStateOf(false) }
                val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                LaunchedEffect(Unit) { if (!bio) try { focus.requestFocus() } catch (e: Exception) { } }
                OutlinedTextField(pin, { if (it.length <= 64 && !it.contains('\n')) { pin = it; note = "" } }, label = { Text("Password") }, singleLine = true,
                    enabled = !waiting && !checking,
                    visualTransformation = if (shown) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password, imeAction = androidx.compose.ui.text.input.ImeAction.Done, autoCorrectEnabled = false),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { if (pin.isNotEmpty()) tryPin(pin) }),
                    trailingIcon = { IconButton(onClick = { shown = !shown }) { Icon(if (shown) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (shown) "Hide password" else "Show password") } },
                    modifier = Modifier.fillMaxWidth().padding(top = 20.dp).focusRequester(focus))
                Box(Modifier.height(64.dp), contentAlignment = Alignment.Center) {
                    if (checking) CircularProgressIndicator(Modifier.size(28.dp))
                    else Button(onClick = { tryPin(pin) }, enabled = pin.isNotEmpty() && !waiting) { Text("Unlock") }
                }
                if (bio) OutlinedButton(onClick = { if (act != null) AppLock.askBiometric(act) {} }, enabled = !waiting && !checking) {
                    Icon(Icons.Filled.Fingerprint, null); Text("  Use fingerprint")
                }
            } else {
            Box(Modifier.height(if (short) 44.dp else 64.dp), contentAlignment = Alignment.Center) {
                if (checking) CircularProgressIndicator(Modifier.size(28.dp))
                else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    repeat(maxOf(len, pin.length)) { i -> Box(Modifier.size(14.dp).clip(CircleShape).background(if (i < pin.length) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) }
                }
            }
            }
        }
        val pad: @Composable ColumnScope.() -> Unit = {
            val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "bio", "0", "del")
            keys.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.padding(vertical = if (short) 4.dp else 8.dp)) {
                    row.forEach { k ->
                        Box(Modifier.size(if (short) 56.dp else 72.dp).clip(CircleShape).background(if (k == "bio" && !bio) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surfaceVariant)
                            .clickable(enabled = !waiting && !checking && !(k == "bio" && !bio)) {
                                when (k) {
                                    "del" -> pin = pin.dropLast(1)
                                    "bio" -> if (act != null) AppLock.askBiometric(act) {}
                                    else -> if (pin.length < 12) { pin += k; note = ""; tryPin(pin) }
                                }
                            }.semantics { contentDescription = when (k) { "del" -> "Delete"; "bio" -> "Use fingerprint"; else -> k } },
                            contentAlignment = Alignment.Center) {
                            when (k) {
                                "del" -> Icon(Icons.AutoMirrored.Filled.Backspace, null)
                                "bio" -> if (bio) Icon(Icons.Filled.Fingerprint, null, modifier = Modifier.size(30.dp))
                                else -> Text(k, fontSize = 26.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
        val foot: @Composable ColumnScope.() -> Unit = {
            if (AppLock.presenceOn && !keyLost) Text("Fingerprint step is on: the phone asks for your fingerprint or screen lock, then your ${AppLock.word} is tried.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 12.dp))
            if (keyLost) OutlinedButton(onClick = { eraseAsk = true }, modifier = Modifier.padding(top = 12.dp)) { Text("Erase and start again") }
            Text("Downloads carry on while Swarm Pro is locked.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = if (short) 8.dp else 16.dp))
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = room).padding(if (short) 12.dp else 24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            if (beside) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) { head(); foot() }
                Column(horizontalAlignment = Alignment.CenterHorizontally) { pad() }
            } else { head(); if (!password) pad(); foot() }
        }
        }
    }
    if (eraseAsk) uk.jj.swarm.ui.ChoiceDialog("Erase and start again?", "Cancel", "Erase", { eraseAsk = false }, { eraseAsk = false; scope.launch { withContext(Dispatchers.Default) { AppLock.eraseAll() } } }) {
        Text("This permanently deletes your vault, private downloads, search and play history, feeds, sources, stored credentials and the DHT index. It resets the app lock. Public files remain. You must review your network settings before connecting again.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    }
}

/**
 * 1.4: how long the PIN or password being typed would hold: a coloured bar, the rating and two crack times, from the
 * Password Checker app's engine. It informs and never blocks a choice.
 */
@Composable
fun StrengthLine(secret: String) {
    val ctx = LocalContext.current
    var reading by remember { mutableStateOf<uk.jj.swarm.check.StrengthMeter.Reading?>(null) }
    LaunchedEffect(secret) {
        if (secret.isEmpty()) { reading = null; return@LaunchedEffect }
        kotlinx.coroutines.delay(150)
        reading = withContext(Dispatchers.Default) { uk.jj.swarm.check.StrengthMeter.read(ctx.applicationContext, secret) }
    }
    val r = reading
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).semantics { contentDescription = if (r == null) "Strength: not rated yet" else "Strength: ${r.label}" }) {
        LinearProgressIndicator(progress = { r?.fraction ?: 0f }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
            color = if (r == null) MaterialTheme.colorScheme.outlineVariant else androidx.compose.ui.graphics.Color(uk.jj.swarm.check.StrengthMeter.colour(r.score)))
        if (r == null) Text("Type it to see how long it would hold.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        else {
            Text(r.label, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
            Text("Thief with your phone: ${r.onPhone}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Guessing on a computer: ${r.copiedFile}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (r.advice.isNotBlank()) Text(r.advice, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Choosing a PIN or a password: typed twice. [onDone] gets it and whether it is a password. */
@Composable
fun SetPinDialog(onDone: (String, Boolean) -> Unit, onCancel: () -> Unit) {
    val chipOk by produceState<Boolean?>(null) { value = withContext(Dispatchers.IO) { Keyring.chipWorks() } }
    var password by remember { mutableStateOf(AppLock.isPassword && Prefs.lockOn) }
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    fun ok(t: String) = if (password) t.length <= 64 && !t.contains('\n') else t.length <= 12 && t.all { it in '0'..'9' }
    val kb = androidx.compose.foundation.text.KeyboardOptions(keyboardType = if (password) androidx.compose.ui.text.input.KeyboardType.Password else androidx.compose.ui.text.input.KeyboardType.NumberPassword, autoCorrectEnabled = false)
    val vt = if (shown) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation()
    AlertDialog(properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        onDismissRequest = onCancel, title = { Text(if (password) "Choose a password" else "Choose a PIN") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (chipOk == true) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!password, { if (password) { password = false; first = ""; second = ""; err = "" } }, label = { Text("PIN") })
                FilterChip(password, { if (!password) { password = true; first = ""; second = ""; err = "" } }, label = { Text("Password") })
            }
            else if (chipOk == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Text("Android Keystore is currently unavailable. Close and try again after unlocking the phone.",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
            Text((if (password) "Use 6 to 64 characters. Longer is safer." else "Use 4 to 12 digits. We recommend 6 or more.") +
                " This unlocks your vault. If you forget it, clearing Swarm Pro’s data to start again deletes your vault and private downloads.",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            OutlinedTextField(first, { if (ok(it)) first = it; err = "" }, label = { Text(if (password) "Password" else "PIN") }, singleLine = true,
                visualTransformation = vt, keyboardOptions = kb, modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                trailingIcon = { IconButton(onClick = { shown = !shown }) { Icon(if (shown) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (shown) "Hide" else "Show") } })
            StrengthLine(first)
            OutlinedTextField(second, { if (ok(it)) second = it; err = "" }, label = { Text(if (password) "Same password again" else "Same PIN again") }, singleLine = true,
                visualTransformation = vt, keyboardOptions = kb, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (err.isNotEmpty()) Text(err, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }, confirmButton = {
        TextButton(enabled = chipOk == true, onClick = {
            err = when {
                password && first.length < 6 -> "Use at least 6 characters"
                password && first.isBlank() -> "Use letters, numbers or symbols, not only spaces"
                !password && first.length < 4 -> "Use at least 4 numbers"
                first != second -> if (password) "The two passwords don't match" else "The two PINs don't match"
                else -> ""
            }
            if (err.isEmpty()) onDone(first, password)
        }) { Text("Save") }
    }, dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } })
}

/**
 * "Confirm it's you" before a file leaves Swarm Pro: fingerprint if it's set up, otherwise the PIN. With the app lock
 * off there is nothing to confirm, and [onOk] runs straight away.
 */
@Composable
fun ConfirmItsYou(onOk: () -> Unit, onCancel: () -> Unit) {
    val ctx = LocalContext.current
    val act = ctx as? FragmentActivity
    val scope = rememberCoroutineScope()
    val session = remember { Keyring.epoch }
    var present by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { present = false } }
    fun accept() {
        if (present && !SecurePrefs.networkBlocked && !AppLock.locked.value &&
            Keyring.epoch == session && (!Prefs.lockOn || Keyring.unlocked)) onOk()
        else if (present) onCancel()
    }
    var askPin by remember { mutableStateOf(!(Prefs.lockBio && BioKey.enrolled(ctx) && AppLock.strongBiometric(ctx) && act != null)) }
    LaunchedEffect(Unit) {
        if (!Prefs.lockOn) { accept(); return@LaunchedEffect }
        if (!askPin && act != null) AppLock.confirmBiometric(act, { accept() }) { askPin = true }
    }
    if (!Prefs.lockOn || !askPin) return
    var pin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    AlertDialog(properties = androidx.compose.ui.window.DialogProperties(securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!checking) onCancel() }, title = { Text("Confirm it's you") }, text = {
        Column {
            val password = AppLock.isPassword
            Text("Enter your Swarm Pro ${AppLock.word} to confirm this action.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(pin, { if (if (password) it.length <= 64 && !it.contains('\n') else it.length <= 12 && it.all(Char::isDigit)) pin = it; err = "" }, label = { Text(if (password) "Password" else "PIN") }, singleLine = true, enabled = !checking,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = if (password) androidx.compose.ui.text.input.KeyboardType.Password else androidx.compose.ui.text.input.KeyboardType.NumberPassword, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
            if (checking) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            if (err.isNotEmpty()) Text(err, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }, confirmButton = {
        TextButton(enabled = !checking && pin.length >= (if (AppLock.isPassword) 6 else 4), onClick = {
            checking = true
            scope.launch {
                val r = withContext(Dispatchers.Default) {
                    try { Keyring.verify(pin) { AppLock.eraseAll() } } catch (_: Exception) { Keyring.Result.Unavailable }
                }
                checking = false
                if (r is Keyring.Result.Ok) accept() else if (r is Keyring.Result.Erased) onCancel() else { err = AppLock.describe(r); pin = "" }
            }
        }) { Text("Confirm") }
    }, dismissButton = { TextButton(enabled = !checking, onClick = onCancel) { Text("Cancel") } })
}


/** Swarm Pro: what other people see. Asks ipinfo.io once, only when tapped. */
object LeakCheck {
    data class Result(val ip: String, val place: String, val provider: String, val vpn: Boolean)

    suspend fun run(): Result? = withContext(Dispatchers.IO) {
        val body = try { Http.open.newCall(okhttp3.Request.Builder().url("https://ipinfo.io/json").header("User-Agent", Http.UA).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } } catch (e: Exception) { null } ?: return@withContext null
        try {
            val o = JSONObject(body)
            val place = listOf(o.optString("city"), o.optString("country")).filter { it.isNotBlank() }.joinToString(", ")
            val org = o.optString("org").replace(Regex("^AS\\d+\\s+"), "")
            Result(o.optString("ip"), place, org, uk.jj.swarm.engine.Net.vpn)
        } catch (e: Exception) { null }
    }
}
