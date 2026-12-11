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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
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
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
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
import uk.jj.swarm.secure.Vault

/**
 * Swarm Pro: app lock. Since 1.2 the PIN (4 to 12 digits) is never stored: it unlocks the vault key through Argon2id,
 * sealed by the phone's security chip (see [uk.jj.swarm.secure.Keyring]), with growing waits after wrong PINs and an
 * optional erase after 10. Fingerprint or face unlock needs a strong match and releases the same key.
 * Swarm Pro locks five seconds after it goes out of sight, and the vault key is wiped from memory then.
 * Downloads carry on while it's locked.
 */
object AppLock {
    val locked = MutableStateFlow(false)
    @Volatile private var watching = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val lockLater = Runnable { lock() }
    private lateinit var app: Context

    fun init(ctx: Context) {
        app = ctx.applicationContext
        Keyring.init(app)
        if (watching) return
        watching = true
        // A lock left on with no PIN record at all can't be opened: treat it as off.
        if (Prefs.lockOn && !Keyring.configured && Prefs.getS("lockHash", "").isEmpty()) Prefs.setB("lockOn", false)
        if (Prefs.lockOn) locked.value = true
        try {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) { if (Prefs.lockOn) main.postDelayed(lockLater, 5_000) }
                override fun onStart(owner: LifecycleOwner) { main.removeCallbacks(lockLater) }
            })
        } catch (e: Exception) { }
    }

    /** Locks now and wipes the vault key from memory. */
    fun lock() { if (Prefs.lockOn) { Keyring.lockNow(); locked.value = true } }

    /** Swarm Pro 1.1.3 and earlier kept a quick SHA-256 hash of the PIN. It is checked once, then replaced. */
    private fun legacyHash(pin: String, salt: String): String =
        MessageDigest.getInstance("SHA-256").digest((salt + ":" + pin).toByteArray()).joinToString("") { "%02x".format(it) }
    private fun legacyCheck(pin: String): Boolean {
        val salt = Prefs.getS("lockSalt", ""); val h = Prefs.getS("lockHash", "")
        return salt.isNotEmpty() && h.isNotEmpty() && MessageDigest.isEqual(legacyHash(pin, salt).toByteArray(), h.toByteArray())
    }

    /** Tries a PIN on the lock screen. Slow on purpose (about a second): call it off the main thread. */
    fun tryPin(pin: String): Keyring.Result {
        if (!Keyring.configured) {
            val g = Keyring.guard
            val wait = g.remaining(); if (wait > 0) return Keyring.Result.Wait(wait)
            if (!legacyCheck(pin)) { if (g.failed()) { eraseAll(); g.resetAfterErase(); return Keyring.Result.Erased }; return Keyring.Result.Wrong(g.remaining()) }
            Keyring.create(pin)
            Prefs.setS("lockHash", ""); Prefs.setS("lockSalt", "")
            locked.value = false
            return Keyring.Result.Ok
        }
        val r = Keyring.unlock(pin) { eraseAll() }
        if (r is Keyring.Result.Ok) locked.value = false
        return r
    }

    /** Turns the lock on with a new PIN. Slow (Argon2id): call off the main thread. */
    fun turnOn(pin: String) { Keyring.create(pin); Prefs.setI("lockLen", pin.length); Prefs.setB("lockOn", true) }

    /** Turns the lock off. Refused while the vault holds files, since the vault key goes with the PIN. */
    fun turnOff(): Boolean {
        if (Vault.count(app) > 0) return false
        Keyring.destroy(); Prefs.setB("lockOn", false); Prefs.setS("lockHash", ""); Prefs.setS("lockSalt", ""); locked.value = false
        return true
    }

    fun changePin(pin: String) { Keyring.changePin(pin); Prefs.setI("lockLen", pin.length) }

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
        val c = BioKey.unlockCipher(act) ?: return
        prompt(act, "Unlock Swarm Pro", null, "Use PIN", BiometricPrompt.CryptoObject(c), { r ->
            val ok = r.cryptoObject?.cipher?.let { BioKey.finishUnlock(act, it) } ?: false
            if (ok) { locked.value = false; onOk() } else uk.jj.swarm.Ui.say("Fingerprint didn't unlock it. Use your PIN.")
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
        prompt(act, "Confirm it's you", "To take this file out of Swarm Pro", "Use PIN", null, { onOk() }, onPin)

    /**
     * After too many wrong PINs, with Erase turned on: the vault, every private download (with its torrent), and the
     * search and play history go. Torrents saved to public folders, and files already in your gallery, are not touched.
     * The app lock is then off.
     */
    fun eraseAll() {
        val c = app
        try { Vault.wipe(c) } catch (e: Exception) { }
        try { for (r in uk.jj.swarm.engine.Engine.registry()) if (uk.jj.swarm.engine.Engine.isPrivate(r.hash)) uk.jj.swarm.engine.Engine.remove(r.hash, true) } catch (e: Throwable) { }
        try { for (root in Store.privateRoots(c)) Store.wipe(c, root.listFiles()?.filter { it.name != ".nomedia" } ?: emptyList()) } catch (e: Throwable) { }
        try { Db.get(c).store.eraseHistory() } catch (e: Throwable) { }
        Keyring.destroy()
        Prefs.setB("lockOn", false); Prefs.setS("lockHash", ""); Prefs.setS("lockSalt", "")
        locked.value = false
        uk.jj.swarm.Ui.say("Too many wrong PINs: Swarm Pro erased its private files and turned the app lock off")
    }

    fun describe(r: Keyring.Result): String = when (r) {
        is Keyring.Result.Ok -> ""
        is Keyring.Result.Wrong -> if (r.waitMs > 0) "That PIN isn't right. Wait ${Guard.describe(r.waitMs)} before trying again." else "That PIN isn't right. Try again."
        is Keyring.Result.Wait -> "Too many wrong PINs. Try again in ${Guard.describe(r.waitMs)}."
        is Keyring.Result.Erased -> "Too many wrong PINs. Swarm Pro has erased its private files."
        is Keyring.Result.NoMemory -> "Not enough free memory to check the PIN. Close other apps and try again."
    }
}

/** The lock screen: the PIN pad, and a fingerprint button when fingerprint unlock is set up. */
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
    val len = Prefs.getI("lockLen", 4)
    LaunchedEffect(Unit) { if (bio && act != null && waitUntil <= SystemClock.elapsedRealtime()) AppLock.askBiometric(act) {} }
    androidx.activity.compose.BackHandler { (ctx as? android.app.Activity)?.moveTaskToBack(true) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(waitUntil) { while (SystemClock.elapsedRealtime() < waitUntil) { now = SystemClock.elapsedRealtime(); kotlinx.coroutines.delay(500) }; now = SystemClock.elapsedRealtime() }
    val waiting = now < waitUntil
    fun tryPin(p: String) {
        if (p.length < len || checking) return
        checking = true
        scope.launch {
            val r = withContext(Dispatchers.Default) { AppLock.tryPin(p) }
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
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
            Text("Swarm Pro is locked", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
            Text(when { checking -> "Checking…"; waiting -> "Too many wrong PINs. Try again in ${Guard.describe(waitUntil - now)}."; note.isNotEmpty() -> note; else -> "Enter your PIN" },
                fontSize = 14.sp, color = if (note.isNotEmpty() && !checking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Box(Modifier.height(64.dp), contentAlignment = Alignment.Center) {
                if (checking) CircularProgressIndicator(Modifier.size(28.dp))
                else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    repeat(maxOf(len, pin.length)) { i -> Box(Modifier.size(14.dp).clip(CircleShape).background(if (i < pin.length) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) }
                }
            }
            val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "bio", "0", "del")
            keys.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                    row.forEach { k ->
                        Box(Modifier.size(72.dp).clip(CircleShape).background(if (k == "bio" && !bio) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surfaceVariant)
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
            Text("Downloads carry on while Swarm Pro is locked.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
        }
    }
}

/** Setting a new PIN: typed twice. */
@Composable
fun SetPinDialog(onDone: (String) -> Unit, onCancel: () -> Unit) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onCancel, title = { Text("Choose a PIN") }, text = {
        Column {
            Text("4 to 12 numbers; 6 or more is safer. The PIN is also the key to your vault. There's no way to get it back if you forget it: only clearing Swarm Pro's data in Android Settings, which deletes the vault and your private downloads. Pick one you'll remember.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(first, { if (it.length <= 12 && it.all(Char::isDigit)) first = it; err = "" }, label = { Text("PIN") }, singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
            OutlinedTextField(second, { if (it.length <= 12 && it.all(Char::isDigit)) second = it; err = "" }, label = { Text("Same PIN again") }, singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (err.isNotEmpty()) Text(err, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }, confirmButton = {
        TextButton(onClick = {
            err = when { first.length < 4 -> "Use at least 4 numbers"; first != second -> "The two PINs don't match"; else -> "" }
            if (err.isEmpty()) onDone(first)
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
    var askPin by remember { mutableStateOf(!(Prefs.lockBio && BioKey.enrolled(ctx) && AppLock.strongBiometric(ctx) && act != null)) }
    LaunchedEffect(Unit) {
        if (!Prefs.lockOn) { onOk(); return@LaunchedEffect }
        if (!askPin && act != null) AppLock.confirmBiometric(act, onOk) { askPin = true }
    }
    if (!Prefs.lockOn || !askPin) return
    var pin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!checking) onCancel() }, title = { Text("Confirm it's you") }, text = {
        Column {
            Text("Enter your Swarm Pro PIN to take this file out.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(pin, { if (it.length <= 12 && it.all(Char::isDigit)) pin = it; err = "" }, label = { Text("PIN") }, singleLine = true, enabled = !checking,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
            if (checking) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            if (err.isNotEmpty()) Text(err, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }, confirmButton = {
        TextButton(enabled = !checking && pin.length >= 4, onClick = {
            checking = true
            scope.launch {
                val r = withContext(Dispatchers.Default) { Keyring.verify(pin) { AppLock.eraseAll() } }
                checking = false
                if (r is Keyring.Result.Ok) onOk() else if (r is Keyring.Result.Erased) onCancel() else { err = AppLock.describe(r); pin = "" }
            }
        }) { Text("Confirm") }
    }, dismissButton = { TextButton(enabled = !checking, onClick = onCancel) { Text("Cancel") } })
}

/** Swarm Pro: shows the app on the home screen as "Files" with a plain folder icon, or as Swarm Pro. */
object Disguise {
    private const val NORMAL = "uk.jj.swarm.LauncherNormal"
    private const val FILES = "uk.jj.swarm.LauncherFiles"

    fun apply(ctx: Context, on: Boolean) {
        val pm = ctx.packageManager
        fun set(cls: String, enabled: Boolean) = pm.setComponentEnabledSetting(ComponentName(ctx.packageName, cls),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        try { set(if (on) FILES else NORMAL, true); set(if (on) NORMAL else FILES, false); Prefs.setB("disguise", on) } catch (e: Exception) { }
    }
}

/** Swarm Pro: what other people see. Asks ipinfo.io once, only when tapped. */
object LeakCheck {
    data class Result(val ip: String, val place: String, val provider: String, val vpn: Boolean)

    suspend fun run(): Result? = withContext(Dispatchers.IO) {
        val body = Http.text("https://ipinfo.io/json") ?: return@withContext null
        try {
            val o = JSONObject(body)
            val place = listOf(o.optString("city"), o.optString("country")).filter { it.isNotBlank() }.joinToString(", ")
            val org = o.optString("org").replace(Regex("^AS\\d+\\s+"), "")
            Result(o.optString("ip"), place, org, uk.jj.swarm.engine.Net.vpn)
        } catch (e: Exception) { null }
    }
}
