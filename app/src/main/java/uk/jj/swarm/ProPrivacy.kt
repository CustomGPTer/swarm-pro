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
 * Swarm Pro: app lock. A PIN (4 to 12 digits) or, since 1.2.3, a password (6 to 64 characters). Since 1.2 neither is
 * ever stored: it unlocks the vault key through Argon2id,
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

    /** True when the lock uses a password rather than a PIN (1.2.3). */
    val isPassword: Boolean get() = Prefs.getS("lockType", "pin") == "password"
    /** "PIN" or "password", for messages. */
    val word: String get() = if (isPassword) "password" else "PIN"

    private fun remember(secret: String, password: Boolean) {
        Prefs.setS("lockType", if (password) "password" else "pin")
        Prefs.setI("lockLen", if (password) 0 else secret.length)
    }

    /** Turns the lock on with a new PIN or password. Slow (Argon2id): call off the main thread. */
    fun turnOn(secret: String, password: Boolean = false) { Keyring.create(secret); remember(secret, password); Prefs.setB("lockOn", true) }

    /** Turns the lock off. Refused while the vault holds files, since the vault key goes with the PIN. */
    fun turnOff(): Boolean {
        if (Vault.count(app) > 0) return false
        Keyring.destroy(); Prefs.setB("lockOn", false); Prefs.setS("lockHash", ""); Prefs.setS("lockSalt", ""); Prefs.setS("lockType", "pin"); locked.value = false
        return true
    }

    /** A new PIN or password for the same vault key (it can switch between the two). */
    fun changePin(secret: String, password: Boolean = isPassword) { Keyring.changePin(secret); remember(secret, password) }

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
            val ok = r.cryptoObject?.cipher?.let { BioKey.finishUnlock(act, it) } ?: false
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
        prompt(act, "Confirm it's you", "To take this file out of Swarm Pro", "Use $word", null, { onOk() }, onPin)

    /**
     * After too many wrong PINs, with Erase turned on: the vault, every private download (with its torrent), and the
     * search and play history go. Torrents saved to public folders, and files already in your gallery, are not touched.
     * The app lock is then off.
     */
    fun eraseAll() {
        val c = app
        try { Vault.wipe(c) } catch (e: Exception) { }
        try { uk.jj.swarm.engine.Engine.erasePrivate() } catch (e: Throwable) { }
        try { for (root in Store.privateRoots(c)) Store.wipe(c, root.listFiles()?.filter { it.name != ".nomedia" } ?: emptyList()) } catch (e: Throwable) { }
        try { Db.get(c).store.eraseHistory() } catch (e: Throwable) { }
        Keyring.destroy()
        val w = word
        Prefs.setB("lockOn", false); Prefs.setS("lockHash", ""); Prefs.setS("lockSalt", ""); Prefs.setS("lockType", "pin")
        locked.value = false
        uk.jj.swarm.Ui.say("Too many wrong ${w}s: Swarm Pro erased its private files and turned the app lock off")
    }

    fun describe(r: Keyring.Result): String { val w = word; return when (r) {
        is Keyring.Result.Ok -> ""
        is Keyring.Result.Wrong -> if (r.waitMs > 0) "That $w isn't right. Wait ${Guard.describe(r.waitMs)} before trying again." else "That $w isn't right. Try again."
        is Keyring.Result.Wait -> "Too many wrong ${w}s. Try again in ${Guard.describe(r.waitMs)}."
        is Keyring.Result.Erased -> "Too many wrong ${w}s. Swarm Pro has erased its private files."
        is Keyring.Result.NoMemory -> "Not enough free memory to check the $w. Close other apps and try again."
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
            }
            Text("Downloads carry on while Swarm Pro is locked.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
        }
    }
}

/** Choosing a PIN or a password: typed twice. [onDone] gets it and whether it is a password. */
@Composable
fun SetPinDialog(onDone: (String, Boolean) -> Unit, onCancel: () -> Unit) {
    var password by remember { mutableStateOf(AppLock.isPassword && Prefs.lockOn) }
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    fun ok(t: String) = if (password) t.length <= 64 && !t.contains('\n') else t.length <= 12 && t.all(Char::isDigit)
    val kb = androidx.compose.foundation.text.KeyboardOptions(keyboardType = if (password) androidx.compose.ui.text.input.KeyboardType.Password else androidx.compose.ui.text.input.KeyboardType.NumberPassword, autoCorrectEnabled = false)
    val vt = if (shown) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation()
    AlertDialog(onDismissRequest = onCancel, title = { Text(if (password) "Choose a password" else "Choose a PIN") }, text = {
        Column {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!password, { if (password) { password = false; first = ""; second = ""; err = "" } }, label = { Text("PIN") })
                FilterChip(password, { if (!password) { password = true; first = ""; second = ""; err = "" } }, label = { Text("Password") })
            }
            Text((if (password) "6 to 64 characters: letters, numbers, spaces or symbols. Longer is safer." else "4 to 12 numbers; 6 or more is safer.") +
                " It is also the key to your vault. There's no way to get it back if you forget it: only clearing Swarm Pro's data in Android Settings, which deletes the vault and your private downloads. Pick one you'll remember.",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            OutlinedTextField(first, { if (ok(it)) first = it; err = "" }, label = { Text(if (password) "Password" else "PIN") }, singleLine = true,
                visualTransformation = vt, keyboardOptions = kb, modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                trailingIcon = { IconButton(onClick = { shown = !shown }) { Icon(if (shown) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (shown) "Hide" else "Show") } })
            OutlinedTextField(second, { if (ok(it)) second = it; err = "" }, label = { Text(if (password) "Same password again" else "Same PIN again") }, singleLine = true,
                visualTransformation = vt, keyboardOptions = kb, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (err.isNotEmpty()) Text(err, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }, confirmButton = {
        TextButton(onClick = {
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
            val password = AppLock.isPassword
            Text("Enter your Swarm Pro ${AppLock.word} to take this file out.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                val r = withContext(Dispatchers.Default) { Keyring.verify(pin) { AppLock.eraseAll() } }
                checking = false
                if (r is Keyring.Result.Ok) onOk() else if (r is Keyring.Result.Erased) onCancel() else { err = AppLock.describe(r); pin = "" }
            }
        }) { Text("Confirm") }
    }, dismissButton = { TextButton(enabled = !checking, onClick = onCancel) { Text("Cancel") } })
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
