// The node agent as a foreground service — the whole reason for the Kotlin rewrite:
// Android keeps a foreground service alive, while Termux (a background app) was killed by
// the phantom-process reaper and could not launch activities at all.
package com.mediacenter.tv.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.os.IBinder
import android.util.Base64
import com.mediacenter.tv.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File

class AgentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var http: HttpServer? = null
    private var torrents: Torrents? = null
    private var relay: RtRelay? = null
    private var backend: LocalBackend? = null
    private var sources: Sources? = null
    private var commandsSub: ListenerRegistration? = null
    private val observers = mutableListOf<FileObserver>()
    private var scanJob: Job? = null
    private lateinit var config: Config
    private lateinit var db: Db

    companion object {
        const val CHANNEL = "agent"
        const val NOTIF_ID = 42
        @Volatile var running = false

        // @JvmStatic: MainActivity is still Java and calls AgentService.start(this)
        @JvmStatic
        @JvmOverloads
        fun start(ctx: Context, cfgBase64: String? = null) {
            val i = Intent(ctx, AgentService::class.java)
            if (cfgBase64 != null) i.putExtra("cfg", cfgBase64)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // A TV "turned off" by the remote is standby: the system suspends CPU and Wi-Fi and the
    // node vanishes from Firestore. These locks keep the agent reachable through standby —
    // provided the TV's own power settings allow networked standby (fast start / network
    // standby); against a true suspend they are powerless.
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, notification("Запускаюсь…"))
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "mediacenter:agent")
                .apply { setReferenceCounted(false); acquire() }
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
            wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mediacenter:agent")
                .apply { setReferenceCounted(false); acquire() }
        }
        PlaybackGuard.start(this, scope)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Provisioning: `--es cfg <base64 json>` writes the node config on first run.
        var reconfigured = false
        intent?.getStringExtra("cfg")?.let { b64 ->
            val text = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            val old = Config.load(this)?.json?.toString()
            if (Config.save(this, text) && old != JSONObject(text).toString()) {
                Log.i("config: обновлён — перезапускаю агента")
                reconfigured = true
            }
        }
        // Смена конфига (например, медиатека переехала на флешку) должна применяться сразу,
        // без переустановки приложения: гасим подписки и поднимаем агента заново.
        if (reconfigured && running) { shutdownParts(); running = false }
        if (!running) { running = true; scope.launch { boot() } }
        return START_STICKY
    }

    private suspend fun boot() {
        val cfg = Config.load(this)
        if (cfg == null) {
            Log.i("config: нет agent-config.json — QR-регистрация")
            notify("Регистрация: наведи камеру телефона на QR")
            enrollLoop()
            return
        }
        config = cfg
        Storage.ensureDirs(this)
        try {
            db = if (config.isLocal) LocalDb.get(this) else FireDb(Fire.init(this, config))
        } catch (e: Exception) {
            Log.e("firebase: ${e.message}")
            notify("Firebase: ${e.message}")
            running = false
            delay(15000)
            scope.launch { boot() }   // сеть могла ещё не подняться после включения
            return
        }

        val devRef = db.collection("devices").document(config.deviceId)
        val base = hashMapOf<String, Any?>(
            "online" to true,
            "version" to appVersion(),
            "branch" to "android",
            "lanIp" to lanIp(),
            "tvPort" to config.localPort,
            "adbPort" to AdbPort.port,
            "disk" to disk(),
            "lastSeen" to FieldValue.serverTimestamp()
        )
        // Offline the TV must still come up from the local cache: never block boot on the server.
        // get() falls back to the cache; if even that fails, leave the name alone (it may have been
        // renamed on the dashboard), and the registration write is queued until the network is back.
        val existing = withTimeoutOrNull(15_000) { runCatching { devRef.get().await() }.getOrNull() }
        if (existing != null && (!existing.exists() || existing.getString("name").isNullOrEmpty()))
            base["name"] = config.deviceName
        if (!devRef.set(base, SetOptions.merge()).settle())
            Log.e("device: server unreachable — starting offline, registration will sync later")
        Log.i("device registered: ${config.deviceName} (${config.deviceId})")

        http = HttpServer(this, db, config, scope,
            onPlay = { item, url, pkg, subtitles, fromStart -> launchPlayer(item, url, pkg, subtitles, fromStart) },
            onOpenUrl = { url -> openUrl(url) },
            onStorageChanged = { rescan() }
        ).also { it.startAll(); it.resumeCopyJobs() }
        AdbPort.start(this, scope)
        // Интерфейс приезжает сам, без переустановки APK: скачали новую версию — перезагрузили
        // страницы на ноде.
        if (!config.webUpdate) WebUpdater.dir(this).deleteRecursively()
        else WebUpdater.start(this, scope) {
            http?.reloadClients()
            // Плюс широковещательный сигнал активности: SSE спит, когда вкладка в фоне, и
            // старые страницы про команду «reload» ещё не знают.
            sendBroadcast(Intent("com.mediacenter.tv.UI_UPDATED").setPackage(packageName))
        }

        // Страница в WebView стартует раньше сервера и в этот момент получает ответ из
        // офлайн-кэша (service worker). Сообщаем активности, что агент готов, — она перезагрузит
        // страницу, иначе после обновления APK телевизор крутил бы старый интерфейс.
        sendBroadcast(Intent("com.mediacenter.tv.AGENT_READY").setPackage(packageName))

        if (db.isLocal) {
            sources = Sources(this, scope).also { it.start() }
            backend = LocalBackend(this, db, config, scope).also { it.start() }
        }
        // Self-update from GitHub releases in both modes: nodes away from home have no adb either.
        AppUpdater.start(this, scope)
        KeyServiceGuard.restore(this)
        torrents = Torrents(this, db, config, scope).also { it.start() }
        relay = RtRelay(this, db, config, scope).also { it.start() }
        commandsSub = Commands.watch(this, db, config, scope) { /* library listener refreshes UI */ }

        rescan()
        watchFolders()
        heartbeat(devRef)
        notify("Нода ${config.deviceName} работает")
    }

    // "4.0 (121)": the build number is what tells nodes apart after self-updates.
    private fun appVersion(): String = try {
        "${packageManager.getPackageInfo(packageName, 0).versionName ?: "app"} (${AppUpdater.installedCode(this)})"
    } catch (_: Exception) { "app" }

    // Место — по РЕАЛЬНО выбранным носителям (медиатека на флешке), а не по mediaRoot из
    // конфига: телевизор показывал «свободно 2 ГБ» своей встроенной памяти при пустой
    // терабайтной флешке. Носителей может быть несколько — суммируем.
    private fun disk(): Map<String, Long>? = try {
        val vols = Storage.activeVolumes(this)
        if (vols.isEmpty()) {
            val st = android.os.StatFs(config.mediaRoot(this).path)
            mapOf("freeBytes" to st.availableBytes, "totalBytes" to st.totalBytes)
        } else {
            var free = 0L; var total = 0L
            for (v in vols) {
                val st = android.os.StatFs(v.dir.path)
                free += st.availableBytes; total += st.totalBytes
            }
            mapOf("freeBytes" to free, "totalBytes" to total)
        }
    } catch (_: Exception) { null }

    private fun heartbeat(devRef: DocumentReference) {
        scope.launch {
            while (true) {
                try {
                    val ok = devRef.set(mapOf(
                        "online" to true, "lanIp" to lanIp(), "disk" to disk(),
                        // Порт беспроводной отладки меняется после каждой перезагрузки, и его
                        // приходилось диктовать руками. Пусть нода сама его сообщает.
                        "adbPort" to AdbPort.port,
                        "lastSeen" to FieldValue.serverTimestamp()), SetOptions.merge()).settle(20_000)
                    // Offline the write only queues; report the cloud icon honestly.
                    if (!ok) throw Exception("server did not confirm in 20 s (offline?)")
                    http?.firebaseOk = true
                    http?.lastFirebaseOk = System.currentTimeMillis()
                } catch (e: Exception) {
                    http?.firebaseOk = false
                    Log.e("heartbeat: ${e.message}")
                }
                delay(30_000)
            }
        }
    }

    private fun rescan() {
        scanJob?.cancel()
        scanJob = scope.launch {
            // Не сканируем, пока идёт закачка — ВКЛЮЧАЯ первые секунды после рестарта, когда
            // торренты ещё не подняты и busy() честно врёт «свободен». Иначе частично
            // скачанный файл попадал в медиатеку голой плиткой с кнопкой «Смотреть».
            // Правду о незавершённых закачках знает Firestore — сверяемся с ним.
            while (torrents?.busy() == true || hasActiveDownloads()) delay(5000)
            try { Library.sync(this@AgentService, db, config) }
            catch (e: Exception) { Log.e("scan: ${e.message}") }
        }
    }

    private suspend fun hasActiveDownloads(): Boolean = runCatching {
        db.collection("downloads").whereEqualTo("target", config.deviceId).get().await()
            .documents.any { it.getString("status") !in setOf("done", "error") }
    }.getOrDefault(false)

    // fs.watch equivalent + a periodic sweep, exactly like the Node agent's watcher.js:
    // FileObserver misses nested changes on Android, so the poll is the reliable baseline.
    private fun watchFolders() {
        Storage.scanDirs(this).values.flatten().forEach { dir ->
            dir.mkdirs()
            val obs = object : FileObserver(dir.path, CREATE or DELETE or MOVED_TO or MOVED_FROM or CLOSE_WRITE) {
                override fun onEvent(event: Int, path: String?) { debouncedRescan() }
            }
            obs.startWatching()
            observers.add(obs)
        }
        scope.launch {
            // Тот же цикл сторожит и появление новой флешки: воткнули — папки создаются,
            // медиатека на ней подхватывается сама, без единого нажатия.
            var knownVolumes = Storage.volumes(this@AgentService).map { it.id }.toSet()
            while (true) {
                delay(60_000)
                val now = Storage.volumes(this@AgentService).map { it.id }.toSet()
                if (torrents?.busy() == true) continue      // не мешаем активной передаче
                if (now != knownVolumes) {
                    Log.i("storage: носители изменились (${knownVolumes.joinToString()} → ${now.joinToString()})")
                    knownVolumes = now
                    Storage.ensureDirs(this@AgentService)
                }
                rescan()
            }
        }
    }

    private var debounceJob: Job? = null
    private fun debouncedRescan() {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(2000)
            // Во время закачки файл меняется постоянно: сканировать нечего, а Firestore-запросы
            // и обход дерева отнимают у передачи и процессор, и сеть. Подождём завершения.
            while (torrents?.busy() == true) delay(5000)
            rescan()
        }
    }

    // Player and links are launched through MainActivity: a service may not start activities
    // from the background on Android 12+, but the visible activity may.
    private fun launchPlayer(item: JSONObject, url: String, pkg: String, subtitles: String?, fromStart: Boolean) {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("playUrl", url)
            putExtra("playPkg", pkg)
            putExtra("playTitle", item.optString("title"))
            putExtra("playSubtitles", subtitles)
            putExtra("playFromStart", fromStart)
            putExtra("playItemId", item.optString("id"))
            putExtra("playPosition", if (fromStart) 0L else item.optLong("position", 0))
        }
        runCatching { startActivity(i) }.onFailure { Log.e("play: ${it.message}") }
    }

    private fun openUrl(url: String) {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("openUrl", url)
        }
        runCatching { startActivity(i) }.onFailure {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    private fun notification(text: String): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "MediaCenter", NotificationManager.IMPORTANCE_MIN)
            ch.setShowBadge(false)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("MediaCenter")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun notify(text: String) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, notification(text))
    }

    // Остановка рабочих частей без убийства сервиса — для перезапуска после смены конфига.
    private fun shutdownParts() {
        observers.forEach { it.stopWatching() }
        observers.clear()
        commandsSub?.remove(); commandsSub = null
        relay?.stop(); relay = null
        backend?.stop(); backend = null
        sources?.stop(); sources = null
        torrents?.stop(); torrents = null
        http?.stopAll(); http = null
    }

    // No config: MainActivity is showing the enrollment QR (tv/enroll.html). We poll the
    // `enroll` Cloud Function with the same token until the owner approves it in the
    // dashboard; the function then hands over the full agent config exactly once.
    private suspend fun enrollLoop() {
        val token = Config.enrollToken(this)
        val name = android.net.Uri.encode(android.os.Build.MODEL ?: "TV")
        val url = "https://us-central1-${Config.ENROLL_PROJECT}.cloudfunctions.net/enroll" +
            "?token=$token&name=$name"
        Log.i("enroll: жду одобрения (токен ${token.take(6)}…)")
        while (running) {
            // Провижен мог прийти интентом (--es cfg) — тогда новый boot уже запущен, выходим.
            if (Config.load(this) != null) return
            try {
                val r = httpFetch(url, timeoutMs = 15000)
                if (r.status == 200) {
                    val o = JSONObject(String(r.body, Charsets.UTF_8))
                    val cfgJson = if (o.optString("status") == "approved") o.optJSONObject("config") else null
                    if (cfgJson != null && Config.save(this, cfgJson.toString())) {
                        Config.clearEnrollToken(this)
                        Log.i("enroll: конфиг получен — стартую")
                        boot()
                        return
                    }
                }
            } catch (e: Exception) { Log.e("enroll: ${e.message}") }
            kotlinx.coroutines.delay(5000)
        }
    }

    override fun onDestroy() {
        running = false
        observers.forEach { it.stopWatching() }
        commandsSub?.remove()
        relay?.stop()
        backend?.stop()
        sources?.stop()
        torrents?.stop()
        http?.stopAll()
        runCatching {
            db.collection("devices").document(config.deviceId)
                .set(mapOf("online" to false, "lastSeen" to FieldValue.serverTimestamp()), SetOptions.merge())
        }
        PlaybackGuard.stop()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        scope.cancel()
        super.onDestroy()
    }
}

class BootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // After a self-update the new build must come up on its own — nobody is there with adb.
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Log.i("boot: starting agent")
            AgentService.start(ctx)
        }
    }
}
