// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import uk.jj.swarm.Db
import uk.jj.swarm.Prefs
import uk.jj.swarm.Fmt
import uk.jj.swarm.MainActivity
import uk.jj.swarm.R

object Notify {
    const val CH_PROGRESS = "progress"
    const val CH_DONE = "done"
    const val CH_ALERTS = "alerts"
    const val CH_VPN = "vpn"
    const val ID_PROGRESS = 1
    private var lastText = ""

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Download progress", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_ALERTS, "Watchlist and feeds", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_VPN, "VPN alerts", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun open(ctx: Context, hash: String? = null): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (hash != null) i.putExtra("openHash", hash)
        return PendingIntent.getActivity(ctx, hash?.hashCode() ?: 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun svc(ctx: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getService(ctx, code, Intent(ctx, TorrentService::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun build(ctx: Context, title: String, text: String): Notification =
        NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setContentIntent(open(ctx))
            .addAction(0, "Pause all", svc(ctx, TorrentService.ACT_PAUSE, 1))
            .addAction(0, "Resume all", svc(ctx, TorrentService.ACT_RESUME, 2))
            .addAction(0, "Stop", svc(ctx, TorrentService.ACT_EXIT, 3))
            .build()

    fun progress(ctx: Context, g: Global, blocked: String?, need: Boolean) {
        if (!TorrentService.running) return
        val title = when {
            blocked != null -> blocked
            g.downloading > 0 -> "${g.downloading} downloading" + if (g.seeding > 0) ", ${g.seeding} seeding" else ""
            g.seeding > 0 -> "${g.seeding} seeding"
            Crawler.running.value -> "Building the DHT index"
            need -> "Waiting"
            else -> "Idle"
        }
        val text = "↓ ${Fmt.speed(g.dl)}   ↑ ${Fmt.speed(g.ul)}"
        val key = "$title|$text"
        if (key == lastText) return
        lastText = key
        try { ctx.getSystemService(NotificationManager::class.java).notify(ID_PROGRESS, build(ctx, title, text)) } catch (e: Exception) { }
    }

    /** Clears a torrent's "Download complete" notification, for example when the torrent is deleted. */
    fun cancelDone(ctx: Context, hash: String) { try { ctx.getSystemService(NotificationManager::class.java).cancel(hash.hashCode()) } catch (e: Exception) { } }

    fun cancelProgress(ctx: Context) { try { ctx.getSystemService(NotificationManager::class.java).cancel(ID_PROGRESS) } catch (e: Exception) { } }

    /**
     * Swarm Pro 1.3 security: with the app lock on, notifications never show what you downloaded or searched for
     * (on the lock screen or in the notification shade), only that something happened.
     */
    private fun hide(text: String) = if (uk.jj.swarm.Prefs.lockOn) "Open Swarm Pro to see it." else text

    fun completed(ctx: Context, name: String, hash: String) {
        try {
            val shown = hide(name)
            val n = NotificationCompat.Builder(ctx, CH_DONE).setSmallIcon(R.drawable.ic_stat)
                .setVisibility(if (uk.jj.swarm.Prefs.lockOn) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE)
                .setContentTitle("Download complete").setContentText(shown).setStyle(NotificationCompat.BigTextStyle().bigText(shown))
                .setAutoCancel(true).setContentIntent(open(ctx, hash)).build()
            ctx.getSystemService(NotificationManager::class.java).notify(hash.hashCode(), n)
        } catch (e: Exception) { }
    }

    /** [private]: the title and text name downloads or searches, so they are hidden while the app lock is on. */
    fun alert(ctx: Context, id: Int, title: String, text: String, channel: String = CH_ALERTS, private: Boolean = false) {
        try {
            val t = if (private && uk.jj.swarm.Prefs.lockOn) "New downloads in Swarm Pro" else title
            val x = if (private) hide(text) else text
            val n = NotificationCompat.Builder(ctx, channel).setSmallIcon(R.drawable.ic_stat)
                .setVisibility(if (private && uk.jj.swarm.Prefs.lockOn) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE)
                .setContentTitle(t).setContentText(x).setStyle(NotificationCompat.BigTextStyle().bigText(x))
                .setAutoCancel(true).setContentIntent(open(ctx)).build()
            ctx.getSystemService(NotificationManager::class.java).notify(id, n)
        } catch (e: Exception) { }
    }
}

/** A deliberate Stop survives process death, sticky restarts and reboot. Only opening
 * the app again clears it. Per-download pause choices are never changed by this switch. */
object BackgroundTransfers {
    private const val STOPPED = "stopped18"
    private const val ID = 7703
    @Volatile private var halted = false
    @Volatile private var opened = false
    @Volatile var bootOnly = false; private set

    fun stopped() = halted || Prefs.getB(STOPPED, false)
    fun allowed(): Boolean = runCatching { !Prefs.recoveryRequired && !Prefs.lockSetupRequired && Prefs.onboarded && !stopped() }.getOrDefault(false)

    @Synchronized fun open() {
        if (Prefs.lockSetupRequired || Prefs.recoveryRequired) return
        if (stopped() && !Prefs.setBChecked(STOPPED, false)) return
        halted = false
        opened = true
        bootOnly = false
        Net.refresh()
    }

    @Synchronized fun stop(ctx: Context) {
        Prefs.init(ctx.applicationContext)
        halted = true
        opened = false
        bootOnly = false
        WebGate.onRecovery()
        if (!Prefs.recoveryRequired && !Prefs.getB(STOPPED, false)) Prefs.setBChecked(STOPPED, true)
        try { ctx.stopService(Intent(ctx, TorrentService::class.java)) } catch (_: Exception) { }
        Notify.cancelProgress(ctx)
        try { ctx.getSystemService(NotificationManager::class.java).cancel(ID) } catch (_: Exception) { }
    }

    @Synchronized fun prepareBoot(ctx: Context): Boolean {
        if (opened || !allowed() || !Prefs.getB("resumeBoot", true)) return false
        if (Db.get(ctx).torrents().none { !it.completed && !it.userPaused }) return false
        if (!allowed()) return false
        bootOnly = true
        return true
    }

    fun prompt(ctx: Context) {
        if (allowed()) Notify.alert(ctx, ID, "Swarm Pro", "Open the app to resume transfers.")
    }
}

/** Android may defer or refuse a service launch. Never start torrent work on a failed launch. */
class DownloadBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val c = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                Prefs.init(c)
                if (BackgroundTransfers.prepareBoot(c)) {
                    try {
                        ContextCompat.startForegroundService(c, Intent(c, TorrentService::class.java).setAction(TorrentService.ACT_BOOT))
                    } catch (_: Exception) { BackgroundTransfers.prompt(c) }
                }
            } catch (_: Exception) { BackgroundTransfers.prompt(c) } finally { pending?.finish() }
        }.start()
    }
}

/** Keeps the process alive while torrents are active. All the work happens in [Engine]. */
class TorrentService : Service() {
    companion object {
        const val ACT_BOOT = "uk.jj.swarm.RESUME_UNFINISHED"
        const val ACT_PAUSE = "uk.jj.swarm.PAUSE_ALL"
        const val ACT_RESUME = "uk.jj.swarm.RESUME_ALL"
        const val ACT_EXIT = "uk.jj.swarm.EXIT"
        @Volatile var running = false
        @Volatile private var startAsked = 0L
        @Volatile private var idleTicks = 0

        /** Called every second by the engine: starts the service when there is work, stops it after 15 idle seconds. */
        fun sync(ctx: Context, want: Boolean) {
            if (want && BackgroundTransfers.allowed()) {
                idleTicks = 0
                if (!running && System.currentTimeMillis() - startAsked > 8000) {
                    startAsked = System.currentTimeMillis()
                    try { ContextCompat.startForegroundService(ctx, Intent(ctx, TorrentService::class.java)) }
                    catch (e: Exception) { Log.w("Swarm Pro", "cannot start service from background: ${e.message}") }
                }
            } else if (running && ++idleTicks > 15) {
                try { ctx.stopService(Intent(ctx, TorrentService::class.java)) } catch (e: Exception) { }
            }
        }
    }

    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Notify.channels(this)
        val n = Notify.build(this, "Swarm Pro", "Starting…")
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(Notify.ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(Notify.ID_PROGRESS, n)
            running = true
        } catch (_: Exception) {
            BackgroundTransfers.prompt(this)
            stopSelf()
            return
        }
        if (!BackgroundTransfers.allowed()) { stopSelf(); return }
        try {
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "swarm:downloads").apply { setReferenceCounted(false); acquire() }
            @Suppress("DEPRECATION")
            wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "swarm:wifi").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACT_EXIT) {
            Thread {
                BackgroundTransfers.stop(applicationContext)
                if (Engine.isStarted) Engine.shutdown()
            }.start()
            return START_NOT_STICKY
        }
        if (!running || !BackgroundTransfers.allowed()) { stopSelf(); return START_NOT_STICKY }
        if (action == ACT_BOOT || intent == null) {
            Thread {
                val resume = try {
                    if (action == ACT_BOOT) BackgroundTransfers.prepareBoot(applicationContext)
                    else Db.get(applicationContext).torrents().any { !it.userPaused && !(it.completed && it.seedDone) }
                } catch (_: Exception) { false }
                if (resume && BackgroundTransfers.allowed() && running) Engine.start(applicationContext)
                else if (!Engine.isStarted) stopSelf(startId)
            }.start()
        } else {
            Engine.start(this)
            if (action == ACT_PAUSE || action == ACT_RESUME) Thread {
                var n = 0
                while (!Engine.ready.value && n++ < 100 && BackgroundTransfers.allowed()) Thread.sleep(100)
                if (Engine.ready.value && BackgroundTransfers.allowed()) {
                    if (action == ACT_PAUSE) Engine.pauseAll() else Engine.resumeAll()
                }
            }.start()
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android's data sync budget expired. Release the service immediately and
        // preserve resume state instead of trying to restart in the background.
        stopSelf()
        BackgroundTransfers.prompt(this)
        Thread {
            BackgroundTransfers.stop(applicationContext)
            if (Engine.isStarted) Engine.shutdown()
        }.start()
    }

    override fun onDestroy() {
        running = false
        try { wake?.release() } catch (e: Exception) { }
        try { wifi?.release() } catch (e: Exception) { }
        super.onDestroy()
    }
}

/** Home-screen widget: current speeds, active count, pause / resume all. */
class SwarmWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) { refresh(context) }

    companion object {
        private var last = ""
        fun refresh(ctx: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(ctx)
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, SwarmWidget::class.java))
                if (ids.isEmpty()) return
                val g = Engine.global.value
                val line1 = "↓ ${Fmt.speed(g.dl)}   ↑ ${Fmt.speed(g.ul)}"
                val line2 = Engine.blocked.value ?: "${g.downloading} downloading · ${g.seeding} seeding"
                if ("$line1|$line2" == last) return
                last = "$line1|$line2"
                val rv = RemoteViews(ctx.packageName, R.layout.widget)
                rv.setTextViewText(R.id.w_speed, line1)
                rv.setTextViewText(R.id.w_status, line2)
                val fl = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                rv.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(ctx, 10, Intent(ctx, MainActivity::class.java), fl))
                rv.setOnClickPendingIntent(R.id.w_pause, PendingIntent.getForegroundService(ctx, 11, Intent(ctx, TorrentService::class.java).setAction(TorrentService.ACT_PAUSE), fl))
                rv.setOnClickPendingIntent(R.id.w_resume, PendingIntent.getForegroundService(ctx, 12, Intent(ctx, TorrentService::class.java).setAction(TorrentService.ACT_RESUME), fl))
                mgr.updateAppWidget(ids, rv)
            } catch (e: Exception) { }
        }
    }
}
