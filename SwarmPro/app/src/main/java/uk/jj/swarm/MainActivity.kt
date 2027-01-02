// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import uk.jj.swarm.engine.Crawler
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.BackgroundTransfers
import uk.jj.swarm.secure.SecurePrefs
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import uk.jj.swarm.play.Music
import uk.jj.swarm.ui.*

class MainActivity : androidx.fragment.app.FragmentActivity() {
    companion object {
        @JvmStatic var openingOff = false
        /** 1.9.9: goes up each time [letGoOfVault] has the screen made again, so what was open before isn't brought back. */
        private var remade = 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_SECURE)
        if (!Prefs.recoveryRequired && !Prefs.lockSetupRequired && Prefs.onboarded) {
            BackgroundTransfers.open()
            Engine.start(this)
        }
        val firstStart = savedInstanceState == null && !openingOff && intent?.action == Intent.ACTION_MAIN
        handle(intent)
        setContent {
            SwarmTheme {
                var opening by remember { mutableStateOf(firstStart) }
                val locked by AppLock.locked.collectAsState()
                val recovery by SecurePrefs.recovery.collectAsState()
                val review by SecurePrefs.postEraseReview.collectAsState()
                val erasing by SecurePrefs.erasing.collectAsState()
                val tick by Prefs.tick.collectAsState()
                val setup = remember(tick, review, erasing) { Prefs.lockSetupRequired }
                val restricted = locked || recovery || review || erasing || setup
                LaunchedEffect(tick, restricted) {
                    if (restricted || Prefs.lockOn) window.addFlags(FLAG_SECURE)
                    else window.clearFlags(FLAG_SECURE)
                }
                ManualBackupHost(enabled = !restricted && !Prefs.recoveryRequired)
                Box(Modifier.fillMaxSize()) {
                    when {
                        recovery || review || erasing -> RecoveryScreen(recovery, erasing)
                        locked -> LockScreen()
                        opening -> OpeningScreen("Swarm Pro", "Torrent search and downloads", MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.onSurface,
                            androidx.compose.ui.graphics.Color(0xFFD9A92E), androidx.compose.ui.graphics.Color(0xFF141416), onFinished = { opening = false })
                        setup -> FirstLockSetup()
                        else -> key(remade) { Root() }   // starts at the home screen after the lock, as it always has
                    }
                }
            }
        }
    }

    @Composable private fun RecoveryScreen(failed: Boolean, erasing: Boolean) {
        val restartForBrowser by SecurePrefs.restartForBrowser.collectAsState()
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(32.dp).systemBarsPadding().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
                Text(when { failed -> "Private storage unavailable"; restartForBrowser -> "Close to finish browser cleanup"; erasing -> "Erasing private data…"; else -> "Private data erased" }, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(16.dp))
                Text(when {
                    failed -> "Swarm Pro has stopped network activity. It could not open or update protected data safely. Unlock your phone, check free space, then reopen the app to retry. Clearing app data deletes your vault."
                    restartForBrowser -> "Android may still have browser files open. Close Swarm Pro, then reopen it to finish and verify deletion. Transfers stay blocked until cleanup is complete."
                    erasing -> "Transfers are blocked. If interrupted, cleanup will retry next time you open Swarm Pro."
                    else -> "Your vault, private downloads, history, credentials and the DHT index have been removed. Public files and exported copies remain. Review your settings when you reopen Swarm Pro. Network restrictions remain in place. If you used a proxy, enter its details again before connecting."
                })
                if (!erasing || failed || restartForBrowser) Button(onClick = {
                    if (failed || restartForBrowser || SecurePrefs.completeReview()) {
                        finishAffinity()
                        android.os.Process.killProcess(android.os.Process.myPid())
                    } else SecurePrefs.requireRecovery()
                }, modifier = Modifier.padding(top = 16.dp)) { Text(when { failed -> "Close and retry on next launch"; restartForBrowser -> "Close Swarm Pro"; else -> "Acknowledge and close" }) }
            }
        }
    }

    /**
     * 1.9.9: the lock screen takes over as soon as Swarm Pro locks, but the screen toolkit and Android keep links to parts
     * of the screen before it, words and all. If that has been a list of the vault, this has Android make the screen again
     * from new, as it does when the phone's settings change. Only while Swarm Pro is locked and out of sight, and not while
     * a backup that has been chosen is waiting to carry on. A file picker that is open still gets its answer back here.
     */
    internal fun letGoOfVault() {
        if (!AppLock.locked.value || !VaultScreens.seen || VaultJobs.running || backupOpen || isFinishing || isDestroyed ||
            lifecycle.currentState != androidx.lifecycle.Lifecycle.State.CREATED) return
        VaultScreens.seen = false
        remade++
        recreate()
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handle(intent) }

    private fun handle(i: Intent?) {
        if (Prefs.recoveryRequired) return
        i ?: return
        i.getStringExtra("openHash")?.takeIf { it.matches(Regex("[a-fA-F0-9]{40}|[a-fA-F0-9]{64}")) }?.let { Ui.openHash.value = it; i.removeExtra("openHash"); return }
        when (i.action) {
            Intent.ACTION_VIEW -> {
                val d = i.data ?: return
                i.data = null
                // Swarm Pro 1.3: asks first (IncomingDialog), once Swarm Pro is unlocked.
                Ui.incoming.value = if (d.scheme == "magnet" || d.scheme == "http" || d.scheme == "https") Ui.Incoming(d.toString(), null, "Link") else Ui.Incoming(null, d, "File")
            }
            Intent.ACTION_SEND -> {
                val t = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
                i.removeExtra(Intent.EXTRA_TEXT)
                Ui.incoming.value = Ui.Incoming(t, null, "Shared")
            }
        }
    }

    override fun onStart() {
        if (!Prefs.recoveryRequired) AppLock.checkForeground()
        super.onStart()
        if (BackgroundTransfers.allowed()) {
            Crawler.want("ui", true)
            Crawler.want("always", Prefs.crawlMode == 3)
        }
    }
    override fun onStop() { super.onStop(); Crawler.want("ui", false) }
}

@Composable
fun Root() {
    val ctx = LocalContext.current
    var onboarded by remember { mutableStateOf(Prefs.onboarded) }
    if (!onboarded) {
        Onboarding {
            if (!Prefs.lockSetupRequired && Prefs.setBChecked("onboarded", true) && !Prefs.recoveryRequired) {
                (ctx.applicationContext as? App)?.startAfterSetup()
                BackgroundTransfers.open()
                Engine.start(ctx)
                Crawler.want("ui", true)
                onboarded = true
            } else SecurePrefs.requireRecovery()
        }
        return
    }
    val export by Ui.pendingExport.collectAsState()
    DisposableEffect(Unit) { onDispose { Ui.pendingExport.value = null } }
    export?.let { action ->
        ConfirmItsYou({ if (Ui.pendingExport.compareAndSet(action, null)) action() },
            { Ui.pendingExport.compareAndSet(action, null) })
    }
    val nav = rememberNavController()
    val snack = remember { SnackbarHostState() }
    // 1.9.4: this used to clear the message it was keyed on, which cancelled it, so a message only flashed up.
    LaunchedEffect(Unit) {
        Ui.message.filterNotNull().collectLatest {
            val opens = Ui.messageOpens; Ui.messageOpens = null
            Ui.message.compareAndSet(it, null)
            val r = snack.showSnackbar(it, actionLabel = if (opens != null) "View" else null, withDismissAction = opens != null,
                duration = if (opens != null || it.length > 80) SnackbarDuration.Long else SnackbarDuration.Short)
            if (r == SnackbarResult.ActionPerformed && opens != null) Ui.openHash.value = opens
        }
    }
    val open by Ui.openHash.collectAsState()
    LaunchedEffect(open) { open?.let { Ui.openHash.value = null; nav.navigate("detail/$it") } }
    val go by Ui.go.collectAsState()
    LaunchedEffect(go) { go?.let { Ui.go.value = null; if (it == "back") nav.popBackStack() else nav.navigate(it) } }
    val engineMsg by Engine.events.collectAsState()
    LaunchedEffect(engineMsg) { engineMsg?.let { Engine.events.value = null; Ui.say(it) } }


    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        NavHost(nav, startDestination = "home") {
            composable("home") { Home(nav) }
            composable("detail/{hash}") { e -> DetailScreen(e.arguments?.getString("hash") ?: "", nav) }
            composable("result") { ResultScreen(nav) }
            composable("settings") { SettingsScreen(nav) }
            composable("sources") { SourcesScreen(nav) }
            composable("rss") { RssScreen(nav) }
            composable("watch") { WatchScreen(nav) }
            composable("create") { CreateScreen(nav) }
            composable("about") { AboutScreen(nav) }
            composable("stats") { uk.jj.swarm.ui.StatsScreen(nav) }
            composable("browser") { BrowserScreen(nav) }
            composable("help") { uk.jj.swarm.ui.HelpScreen(nav) }
            composable("vault") { uk.jj.swarm.ui.VaultScreen(nav) }
            composable("pictures") { uk.jj.swarm.ui.PicturesScreen(nav, null) }
            composable("pictures/{hash}") { e -> uk.jj.swarm.ui.PicturesScreen(nav, e.arguments?.getString("hash")) }
        }
        uk.jj.swarm.ui.ImageViewerHost()
        uk.jj.swarm.ui.SealNoticeHost()
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 86.dp))
    }
    IncomingDialog()
}

private data class TabDef(val label: String, val icon: ImageVector)

private val TABS = listOf(
    TabDef("Torrents", Icons.Filled.CloudDownload), TabDef("Search", Icons.Filled.TravelExplore), TabDef("DHT", Icons.Filled.Hub),
    TabDef("Video", Icons.Filled.Movie), TabDef("Music", Icons.Filled.LibraryMusic),
)

@Composable
fun Home(nav: NavHostController) {
    val ctx = LocalContext.current
    val tab by Ui.tab.collectAsState()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var exit by remember { mutableStateOf(false) }
    val openMenu: () -> Unit = { scope.launch { drawer.open() } }
    val music by Music.state.collectAsState()

    BackHandler(enabled = true) {
        when {
            drawer.isOpen -> scope.launch { drawer.close() }
            tab != 0 -> Ui.tab.value = 0
            else -> exit = true
        }
    }

    ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = drawer.isOpen, drawerContent = {
        ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surface) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(Modifier.padding(start = 24.dp, top = 28.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Honeycomb(Modifier.size(64.dp, 50.dp))
                    Spacer(Modifier.width(10.dp))
                    Column { Text("Swarm Pro", fontSize = 24.sp, fontWeight = FontWeight.Bold); Text("Version ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                @Composable fun item(icon: ImageVector, label: String, route: String) = NavigationDrawerItem(
                    icon = { Icon(icon, null) }, label = { Text(label) }, selected = false,
                    onClick = { scope.launch { drawer.close() }; nav.navigate(route) }, modifier = Modifier.padding(horizontal = 12.dp))
                item(Icons.Filled.Settings, "Settings", "settings")
                item(Icons.Filled.PhotoLibrary, "Pictures", "pictures")
                item(Icons.Filled.EnhancedEncryption, "Vault", "vault")
                item(Icons.Filled.Dns, "Search sources", "sources")
                item(Icons.Filled.RssFeed, "RSS feeds", "rss")
                item(Icons.Filled.NotificationsActive, "Watchlist", "watch")
                item(Icons.Filled.AddBox, "Create a torrent", "create")
                item(Icons.Filled.BarChart, "Stats", "stats")
                item(Icons.Filled.Public, "Browser", "browser")
                item(Icons.Filled.Info, "About and backup", "about")
                item(Icons.AutoMirrored.Filled.HelpOutline, "Help", "help")
                HorizontalDivider(Modifier.padding(vertical = 8.dp, horizontal = 24.dp))
                NavigationDrawerItem(icon = { Icon(Icons.AutoMirrored.Filled.ExitToApp, null) }, label = { Text("Exit") }, selected = false,
                    onClick = { scope.launch { drawer.close() }; exit = true }, modifier = Modifier.padding(horizontal = 12.dp))
            }
        }
    }) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                Column {
                    if (music.active) MiniPlayer(music)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                        TABS.forEachIndexed { i, t ->
                            NavigationBarItem(selected = tab == i, onClick = { Ui.tab.value = i }, icon = { Icon(t.icon, t.label) },
                                label = { Text(t.label, fontSize = 11.sp, maxLines = 1) },
                                colors = NavigationBarItemDefaults.colors(selectedIconColor = MaterialTheme.colorScheme.primary, selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer, unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant, unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant))
                        }
                    }
                }
            },
        ) { pad ->
            Box(Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())) {
                when (tab) {
                    0 -> TorrentsScreen(nav, openMenu)
                    1 -> SearchScreen(nav, openMenu)
                    2 -> DhtScreen(nav, openMenu)
                    3 -> VideoScreen(openMenu)
                    else -> MusicScreen(openMenu)
                }
            }
        }
    }

    if (exit) AlertDialog(onDismissRequest = { exit = false },
        title = { Text("Close Swarm Pro?") },
        text = { Text("Keep downloading with the current VPN and network rules, or stop all transfers until you open the app again.") },
        confirmButton = { TextButton(onClick = {
            exit = false
            (ctx as? ComponentActivity)?.finishAndRemoveTask()
        }) { Text("Keep downloading") } },
        dismissButton = {
            TextButton(onClick = { exit = false }) { Text("Cancel") }
            TextButton(onClick = {
                exit = false
                BackgroundTransfers.stop(ctx)
                (ctx as? ComponentActivity)?.finishAffinity()
                Thread { Engine.shutdown() }.start()
            }) { Text("Exit and stop everything") }
        })
}

@Composable
private fun MiniPlayer(s: uk.jj.swarm.play.MusicState) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.MusicNote, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp).clickable { Ui.tab.value = 4 }) {
                Text(s.title.ifBlank { "Playing" }, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                if (s.artist.isNotBlank()) Text(s.artist, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { Music.prev() }) { Icon(Icons.Filled.SkipPrevious, "Previous") }
            IconButton(onClick = { Music.toggle() }) { Icon(if (s.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause") }
            IconButton(onClick = { Music.next() }) { Icon(Icons.Filled.SkipNext, "Next") }
            IconButton(onClick = { Music.stop() }) { Icon(Icons.Filled.Close, "Stop") }
        }
    }
}

fun hasAllFiles(): Boolean = try { Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager() } catch (e: Exception) { false }

fun askAllFiles(ctx: Context) {
    try {
        if (Build.VERSION.SDK_INT >= 30) ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName)))
    } catch (e: Exception) { try { ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (x: Exception) { } }
}

fun batteryExempt(ctx: Context): Boolean = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

@Composable
fun Onboarding(onDone: () -> Unit) {
    val ctx = LocalContext.current
    var crawl by remember { mutableStateOf(false) }
    var strict by remember { mutableStateOf(Prefs.vpnMode == 2) }
    var refresh by remember { mutableIntStateOf(0) }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }
    BasicAlertDialog(onDismissRequest = {}) {
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(22.dp).verticalScroll(rememberScrollState())) {
                Text("Welcome to Swarm Pro", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("These permissions are optional. You can change them later in Android settings.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
                key(refresh) {
                    Step("1", "Notifications and media", "Shows download progress, and lets the Video and Music tabs list your files.") {
                        val list = buildList {
                            if (Build.VERSION.SDK_INT >= 33) { add(Manifest.permission.POST_NOTIFICATIONS); add(Manifest.permission.READ_MEDIA_VIDEO); add(Manifest.permission.READ_MEDIA_AUDIO) }
                            else add(Manifest.permission.READ_EXTERNAL_STORAGE)
                        }
                        perms.launch(list.toTypedArray())
                    }
                    Step("2", if (hasAllFiles()) "File access allowed" else "File access", "Optional for shared files and Gallery exports. Downloads stay in Swarm Pro without this permission.") { askAllFiles(ctx) }
                    Step("3", if (batteryExempt(ctx)) "Background running: allowed" else "Background running", "Helps downloads continue with the screen off. Android may still restrict background work.") {
                        try { settings.launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName))) } catch (e: Exception) { }
                    }
                }
                Text("Private storage protects files on this phone. BitTorrent can upload pieces to peers while downloading or seeding. Peers can see your connection’s IP address. Only download content you have the right to share.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(strict, { strict = it })
                    Text("Require a VPN before connecting", fontSize = 14.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(crawl, { crawl = it })
                    Text("Run the optional DHT crawler while the app is open. It contacts other peers to index public torrents and uses extra data.", fontSize = 14.sp)
                }
                Button(onClick = {
                    Prefs.setI("vpnMode", if (strict) 2 else 1)
                    Prefs.setI("crawlMode", if (crawl) 2 else 0)
                    onDone()
                }, modifier = Modifier.fillMaxWidth().padding(top = 14.dp), shape = RoundedCornerShape(24.dp)) { Text("Done") }
            }
        }
    }
}

@Composable
private fun Step(n: String, title: String, body: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surface).clickable(onClick = onClick).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(28.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) { Text(n, color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
        Column(Modifier.weight(1f).padding(start = 12.dp)) { Text(title, fontWeight = FontWeight.Medium, fontSize = 15.sp); Text(body, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}


/** Swarm Pro 1.3 security: a torrent from another app or a web page is only added once you say so. */
@Composable
fun IncomingDialog() {
    val inc by Ui.incoming.collectAsState()
    val i = inc ?: return
    val ctx = LocalContext.current
    AlertDialog(onDismissRequest = { Ui.incoming.value = null },
        title = { Text("Add this torrent?") },
        text = { Text("${i.originHost?.let { "Sent by the page at $it" } ?: "Sent by another app or web page"}\n\n${i.describe()}\n\nAdding it starts the download.") },
        confirmButton = { TextButton(onClick = {
            Ui.incoming.value = null
            (ctx as? ComponentActivity)?.lifecycleScope?.launch {
                val msg = if (i.uri != null) Actions.addUri(ctx, i.uri) else Actions.addAny(ctx, i.text ?: "", i.label)
                Ui.tab.value = 0; Ui.say(msg)
            }
        }) { Text("Add") } },
        dismissButton = { TextButton(onClick = { Ui.incoming.value = null }) { Text("Cancel") } })
}
