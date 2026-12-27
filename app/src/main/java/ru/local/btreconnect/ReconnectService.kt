package ru.local.btreconnect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Помощник для ГУ. Bluetooth сам не включает и не выключает: этим управляет ГУ.
 * Действует, только когда Bluetooth включён, экран включён и прошла пауза после включения.
 * Если что-то уже подключено, ничего не трогает.
 */
class ReconnectService : Service() {

    companion object {
        const val PROFILE_A2DP_SINK = 11
        const val PROFILE_HEADSET_CLIENT = 16
        const val GRACE_MS = 60_000L    // пауза после включения экрана и Bluetooth
        const val WAIT_MS = 5_000L      // как часто проверяем состояние, пока на паузе
        const val FAST_MS = 15_000L     // первые 10 минут без связи
        const val MEDIUM_MS = 30_000L   // до часа
        const val SLOW_MS = 60_000L     // дальше

        private var file: File? = null
        @Volatile var fileEnabled = false
        @Volatile var stateText = "служба не запущена"
        val memLines = ArrayDeque<String>()

        fun fileFor(c: Context): File = File(c.filesDir, "log.txt")

        // Вызывается и из службы, и из экрана приложения
        fun setup(c: Context) {
            file = fileFor(c)
            fileEnabled = Prefs.logToFile(c)
        }

        // Журнал всегда живёт в памяти. В файл пишется только если включена галочка.
        fun log(msg: String) {
            android.util.Log.d("BtReconnect", msg)
            val t = SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date())
            synchronized(memLines) {
                memLines.addFirst("$t  $msg")
                while (memLines.size > 60) memLines.removeLast()
            }
            if (!fileEnabled) return
            val f = file ?: return
            try {
                if (f.length() > 200_000) {
                    val keep = f.readLines().takeLast(800)
                    f.writeText(keep.joinToString("\n") + "\n")
                }
                f.appendText("$t  $msg\n")
            } catch (e: Exception) {
                // журнал не должен ломать работу
            }
        }

        fun bondName(s: Int): String = when (s) {
            BluetoothDevice.BOND_NONE -> "нет пары"
            BluetoothDevice.BOND_BONDING -> "спаривание"
            BluetoothDevice.BOND_BONDED -> "спарен"
            else -> "?"
        }

        fun reasonName(code: Int): String = when (code) {
            1 -> "ошибка аутентификации"
            2 -> "пара отклонена"
            3 -> "спаривание отменено"
            4 -> "устройство недоступно"
            5 -> "шёл поиск устройств"
            6 -> "тайм-аут"
            7 -> "слишком много попыток"
            8 -> "отмена со стороны телефона"
            9 -> "пару удалили (пользователь или система)"
            else -> "неизвестно"
        } + " (код $code)"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val proxies = mutableMapOf<Int, BluetoothProfile>()
    private var adapter: BluetoothAdapter? = null

    // Все паузы считаются по монотонным часам: время на ГУ может прыгать после запуска
    private var screenOn = false
    private var btOn = false
    private var shuttingDown = false
    private var readyAt = 0L
    private var lastGate = ""
    private var idleSince = 0L
    private var idleTicks = 0
    private var wasConnected = false
    private var firstTrack = true
    private var lastAttemptAt = -1_000_000L
    private var lastAcquireAt = 0L
    private var notBondedLogged = false
    private var noProxyLogged = false

    // Переключение телефонов
    private var swActive = false
    private var swTarget: BluetoothDevice? = null
    private var swOlds: List<BluetoothDevice> = emptyList()
    private var swEnhanced = false
    private var swTries = 0
    private var swPhase = "disc"
    private var swPhaseStart = 0L
    private var swDiscRetried = false
    private var swLastLog = 0L
    private var restoreNotBefore = 0L

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            proxies[profile] = proxy
            log("профиль $profile доступен")
        }
        override fun onServiceDisconnected(profile: Int) {
            proxies.remove(profile)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val dev = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            val who = if (dev != null) nameOf(dev) else "?"
            when (i.action) {
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val now = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    val prev = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                    val reason = i.getIntExtra("android.bluetooth.device.extra.REASON", -1)
                    var line = "ПАРА с $who: ${bondName(prev)} -> ${bondName(now)}"
                    if (now == BluetoothDevice.BOND_NONE) line += ", причина: ${reasonName(reason)}"
                    log(line)
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> log("связь с $who: есть")
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> log("связь с $who: потеряна")
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    log("bluetooth: " + when (st) {
                        BluetoothAdapter.STATE_ON -> "включён"
                        BluetoothAdapter.STATE_OFF -> "выключен"
                        BluetoothAdapter.STATE_TURNING_ON -> "включается"
                        BluetoothAdapter.STATE_TURNING_OFF -> "выключается"
                        else -> "состояние $st"
                    })
                }
                Intent.ACTION_SCREEN_ON -> log("событие: экран включился")
                Intent.ACTION_SCREEN_OFF -> log("событие: экран выключился")
                Intent.ACTION_POWER_CONNECTED -> log("событие: питание подключено")
                Intent.ACTION_POWER_DISCONNECTED -> log("событие: питание отключено")
                Intent.ACTION_SHUTDOWN, "android.intent.action.QUICKBOOT_POWEROFF" -> {
                    log("событие: ГУ выключается")
                    shuttingDown = true
                }
                else -> {
                    // Состояния профилей: видно, кто и когда подключается и отключается
                    val act = i.action
                    if (act != null && act.endsWith("CONNECTION_STATE_CHANGED") && dev != null) {
                        val st = i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                        val prev = i.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
                        val prof = when {
                            act.contains("a2dp-sink") -> "A2DP-приёмник"
                            act.contains("headsetclient") -> "громкая связь"
                            act.contains("a2dp") -> "A2DP"
                            act.contains("headset") -> "Headset"
                            else -> "профиль"
                        }
                        log("$prof: $who: ${stateName(prev)} -> ${stateName(st)}")
                    }
                }
            }
            refreshState()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            try {
                refreshState()
                trackConnection()
                maybeRestore()
                if (lastGate == "open" && !swActive) checkConnection()
            } catch (e: Exception) {
                log("ошибка: ${e.message}")
            }
            handler.postDelayed(this, if (lastGate == "open") nextDelay() else WAIT_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        setup(this)
        val t = SystemClock.elapsedRealtime()
        readyAt = t + GRACE_MS
        idleSince = t
        stateText = "запуск"

        val ch = NotificationChannel("bt", "BT Reconnect", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        startForeground(1, notification("Запущено"))

        adapter = BluetoothAdapter.getDefaultAdapter()
        val a = adapter ?: run { log("bluetooth-адаптера нет"); stopSelf(); return }

        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        log("служба запущена, версия $ver")
        for (mac in listOfNotNull(Prefs.primary(this), Prefs.secondary(this)).distinct()) {
            val d = a.getRemoteDevice(mac)
            log("при старте: ${nameOf(d)}: ${bondName(d.bondState)}")
        }

        registerReceiver(receiver, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction("android.intent.action.QUICKBOOT_POWEROFF")
            addAction("android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED")
            addAction("android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED")
            addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
            addAction("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED")
        })
        refreshState()
        handler.postDelayed(tick, 3000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cmd = intent?.getStringExtra("cmd")
        val mac = intent?.getStringExtra("mac")
        when (cmd) {
            "check_now" -> manualConnect(null)
            "connect" -> if (mac != null) manualConnect(mac)
            "activate_primary" -> startSwitch()
        }
        return START_STICKY
    }

    // ---------- Состояние и паузы ----------

    private fun gate(): String = when {
        shuttingDown -> "shutdown"
        !btOn -> "bt_off"
        !screenOn -> "screen_off"
        SystemClock.elapsedRealtime() < readyAt -> "waiting"
        else -> "open"
    }

    private fun gateText(g: String): String = when (g) {
        "shutdown" -> "пауза: ГУ выключается"
        "bt_off" -> "пауза: Bluetooth не включён"
        "screen_off" -> "пауза: экран выключен"
        "waiting" -> "жду ${GRACE_MS / 1000} с после включения"
        else -> "работаю"
    }

    // Читаем реальное состояние экрана и Bluetooth, а не только события
    private fun refreshState() {
        val a = adapter ?: return
        val t = SystemClock.elapsedRealtime()
        val screen = try {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        } catch (e: Exception) { true }
        val bt = a.state == BluetoothAdapter.STATE_ON

        if (screen && !screenOn) {
            readyAt = t + GRACE_MS
            shuttingDown = false
        }
        screenOn = screen

        if (bt && !btOn) {
            btOn = true
            readyAt = t + GRACE_MS
            acquireProxies()
        } else if (!bt && btOn) {
            btOn = false
            closeProxies()
            wasConnected = false
        }

        val g = gate()
        if (g != lastGate) {
            lastGate = g
            stateText = gateText(g)
            log("состояние: $stateText")
            updateNotification(stateText.replaceFirstChar { it.uppercase() })
            if (g == "open") {
                idleSince = t
                idleTicks = 0
            }
        }
    }

    // После каждого включения Bluetooth запрашиваем профили заново
    private fun acquireProxies() {
        val a = adapter ?: return
        closeProxies()
        lastAcquireAt = SystemClock.elapsedRealtime()
        // Сначала роли автомобильного ГУ (приёмник звука и громкая связь)
        val sink = a.getProfileProxy(this, listener, PROFILE_A2DP_SINK)
        val hfp = a.getProfileProxy(this, listener, PROFILE_HEADSET_CLIENT)
        log("A2DP_SINK: $sink, HEADSET_CLIENT: $hfp")
        if (!sink && !hfp) {
            a.getProfileProxy(this, listener, BluetoothProfile.A2DP)
            a.getProfileProxy(this, listener, BluetoothProfile.HEADSET)
            log("ролей ГУ нет, пробую обычные A2DP и HEADSET")
        }
    }

    private fun closeProxies() {
        proxies.forEach { (id, p) ->
            try { adapter?.closeProfileProxy(id, p) } catch (e: Exception) { }
        }
        proxies.clear()
    }

    private fun nextDelay(): Long {
        val idle = SystemClock.elapsedRealtime() - idleSince
        return when {
            idle < 10 * 60_000L -> FAST_MS
            idle < 60 * 60_000L -> MEDIUM_MS
            else -> SLOW_MS
        }
    }

    // ---------- Подключение ----------

    private fun anyConnected(): Boolean =
        proxies.values.any { it.connectedDevices.isNotEmpty() }

    private fun anyConnecting(): Boolean =
        proxies.values.any {
            it.getDevicesMatchingConnectionStates(intArrayOf(BluetoothProfile.STATE_CONNECTING)).isNotEmpty()
        }

    private fun hasState(d: BluetoothDevice, state: Int): Boolean =
        proxies.values.any { it.getConnectionState(d) == state }

    // Считаем, сколько раз телефон подключился сам, а сколько после нашей попытки
    private fun trackConnection() {
        if (!btOn || proxies.isEmpty()) return
        val connected = anyConnected()
        if (firstTrack) {
            wasConnected = connected
            firstTrack = false
            return
        }
        if (connected && !wasConnected) {
            val ours = SystemClock.elapsedRealtime() - lastAttemptAt < 90_000L
            Prefs.addStat(this, ours)
            log(if (ours) "подключилось после нашей попытки" else "подключилось само (ГУ или телефон)")
        }
        wasConnected = connected
    }

    // Основной телефон, а при включённой галочке ещё и резервный
    private fun candidates(a: BluetoothAdapter): List<BluetoothDevice> {
        val macs = listOfNotNull(
            Prefs.primary(this),
            if (Prefs.useBackup(this)) Prefs.secondary(this) else null
        ).distinct()
        return macs.map { a.getRemoteDevice(it) }
    }

    private fun checkConnection() {
        val a = adapter ?: return
        val all = candidates(a)
        if (all.isEmpty()) return

        if (proxies.isEmpty()) {
            if (!noProxyLogged) {
                log("профили Bluetooth недоступны, жду")
                noProxyLogged = true
            }
            if (SystemClock.elapsedRealtime() - lastAcquireAt > 30_000L) acquireProxies()
            return
        }
        noProxyLogged = false

        // Подключаем только тех, кто сейчас спарен с ГУ
        val devices = all.filter { it.bondState == BluetoothDevice.BOND_BONDED }
        if (devices.isEmpty()) {
            if (!notBondedLogged) {
                log("выбранные телефоны не спарены с ГУ, подключаться не буду. Спарь телефон заново")
                notBondedLogged = true
            }
            updateNotification("Телефон не спарен")
            return
        }
        notBondedLogged = false

        when {
            anyConnected() -> {
                // Что-то уже подключено: ничего не трогаем, приоритеты решает ГУ
                idleSince = SystemClock.elapsedRealtime()
                idleTicks = 0
                val d = proxies.values.flatMap { it.connectedDevices }.firstOrNull()
                updateNotification("Подключено: " + (if (d != null) nameOf(d) else "телефон"))
            }
            anyConnecting() -> updateNotification("Подключаюсь…")
            else -> {
                // три попытки основного, четвёртая резервного (если он включён галочкой)
                val target = if (devices.size > 1 && idleTicks % 4 == 3) devices[1] else devices[0]
                idleTicks++
                log("никто не подключён, пробую ${nameOf(target)}")
                lastAttemptAt = SystemClock.elapsedRealtime()
                connectAll(target)
                updateNotification("Ищу телефон")
            }
        }
    }

    // Ручное подключение: работает и во время паузы, но только если Bluetooth включён
    private fun manualConnect(mac: String?) {
        val a = adapter ?: return
        refreshState()
        if (!btOn) {
            log("Bluetooth не включён, подключать нечем (его включает ГУ)")
            return
        }
        if (proxies.isEmpty()) {
            log("профили ещё не готовы, попробуй через пару секунд")
            if (SystemClock.elapsedRealtime() - lastAcquireAt > 10_000L) acquireProxies()
            return
        }
        val list = if (mac != null) listOf(a.getRemoteDevice(mac)) else candidates(a)
        val bonded = list.filter { it.bondState == BluetoothDevice.BOND_BONDED }
        if (bonded.isEmpty()) {
            log("нет спаренных телефонов для подключения")
            return
        }
        if (mac == null && anyConnected()) {
            log("уже что-то подключено, ничего не делаю")
            return
        }
        val target = bonded[0]
        log("ручное подключение: ${nameOf(target)}")
        lastAttemptAt = SystemClock.elapsedRealtime()
        connectAll(target)
    }

    // ---------- Переключение телефонов ----------

    private fun stateName(st: Int): String = when (st) {
        BluetoothProfile.STATE_CONNECTED -> "подключён"
        BluetoothProfile.STATE_CONNECTING -> "подключается"
        BluetoothProfile.STATE_DISCONNECTING -> "отключается"
        BluetoothProfile.STATE_DISCONNECTED -> "отключён"
        else -> "?"
    }

    // Состояние телефона по каждому профилю, например "11:подключён, 16:отключён"
    private fun describe(d: BluetoothDevice): String =
        proxies.entries.joinToString(", ") { e -> "${e.key}:${stateName(e.value.getConnectionState(d))}" }

    private fun snapshot(): String {
        val names = proxies.values.flatMap { it.connectedDevices }.map { nameOf(it) }.distinct()
        return if (names.isEmpty()) "никто не подключён" else "подключено: " + names.joinToString(", ")
    }

    // Ручное переключение: активным становится основной, другой телефон отключается.
    // Процедура с проверкой: отключили старый, дождались, подключили новый, дождались, повторили при неудаче.
    private fun startSwitch() {
        val a = adapter ?: return
        refreshState()
        if (swActive) {
            log("переключение уже идёт")
            return
        }
        if (!btOn || proxies.isEmpty()) {
            log("Bluetooth не готов, переключить нельзя")
            return
        }
        val devices = listOfNotNull(Prefs.primary(this), Prefs.secondary(this)).distinct()
            .map { a.getRemoteDevice(it) }
            .filter { it.bondState == BluetoothDevice.BOND_BONDED }
        if (devices.isEmpty()) {
            log("нет спаренных телефонов для переключения")
            return
        }
        val target = devices[0]
        val olds = devices.drop(1)
        log("ПЕРЕКЛЮЧЕНИЕ: цель ${nameOf(target)} [${describe(target)}]" +
            olds.joinToString("") { "; старый ${nameOf(it)} [${describe(it)}]" })

        val oldConnected = olds.any { hasState(it, BluetoothProfile.STATE_CONNECTED) }
        if (hasState(target, BluetoothProfile.STATE_CONNECTED) && !oldConnected) {
            log("уже подключён только ${nameOf(target)}, менять нечего")
            return
        }

        swActive = true
        swTarget = target
        swOlds = olds
        swEnhanced = Prefs.enhancedSwitch(this)
        swTries = 0
        lastAttemptAt = SystemClock.elapsedRealtime()
        updateNotification("Переключаю телефон")
        if (swEnhanced && olds.isNotEmpty()) {
            restorePriorities() // если что-то осталось от прошлого раза
            blockPriorities(olds)
        } else {
            log("усиленное переключение выключено")
        }
        beginDisconnect()
    }

    private fun beginDisconnect() {
        swPhase = "disc"
        swPhaseStart = SystemClock.elapsedRealtime()
        swDiscRetried = false
        swOlds.forEach { old ->
            if (hasState(old, BluetoothProfile.STATE_CONNECTED)) {
                log("отключаю ${nameOf(old)}")
                disconnectAll(old)
            }
        }
        handler.removeCallbacks(swPoll)
        handler.postDelayed(swPoll, 1000)
    }

    private val swPoll = object : Runnable {
        override fun run() {
            if (!swActive) return
            val t = swTarget
            if (t == null) {
                finishSwitch(false, "нет цели")
                return
            }
            if (!btOn || proxies.isEmpty()) {
                finishSwitch(false, "Bluetooth стал недоступен")
                return
            }
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - swPhaseStart
            val oldBusy = swOlds.any { hasState(it, BluetoothProfile.STATE_CONNECTED) }

            if (swPhase == "disc") {
                if (oldBusy && !swDiscRetried && elapsed > 5_000L) {
                    swDiscRetried = true
                    log("старый телефон ещё подключён, отправляю отключение повторно")
                    swOlds.forEach { if (hasState(it, BluetoothProfile.STATE_CONNECTED)) disconnectAll(it) }
                }
                if (!oldBusy || elapsed > 10_000L) {
                    if (oldBusy) {
                        log("старый телефон не отключился за 10 с" +
                            swOlds.joinToString("") { " [${nameOf(it)}: ${describe(it)}]" })
                    } else {
                        log("старый телефон отключён за ${elapsed / 1000} с")
                    }
                    swPhase = "conn"
                    swPhaseStart = now
                    log("подключаю ${nameOf(t)}")
                    connectAll(t)
                }
            } else {
                if (hasState(t, BluetoothProfile.STATE_CONNECTED)) {
                    finishSwitch(true, "${nameOf(t)} подключён за ${elapsed / 1000} с")
                    return
                }
                if (elapsed > 15_000L) {
                    swTries++
                    if (swTries < 3) {
                        log("попытка $swTries не удалась [${describe(t)}], повторяю")
                        beginDisconnect()
                        return
                    }
                    finishSwitch(false, "${nameOf(t)} не подключился за 3 попытки [${describe(t)}]")
                    return
                }
            }
            if (now - swLastLog > 3000L) {
                swLastLog = now
                log("жду: цель [${describe(t)}]" +
                    swOlds.joinToString("") { "; старый ${nameOf(it)} [${describe(it)}]" })
            }
            handler.postDelayed(this, 1000)
        }
    }

    private fun finishSwitch(ok: Boolean, why: String) {
        swActive = false
        handler.removeCallbacks(swPoll)
        log(if (ok) "ПЕРЕКЛЮЧЕНИЕ УДАЛОСЬ: $why" else "ПЕРЕКЛЮЧЕНИЕ НЕ УДАЛОСЬ: $why")
        updateNotification(if (ok) "Переключено" else "Переключение не удалось")
        // Наблюдаем, что произойдёт дальше без нашего вмешательства (например, вернёт ли GUHub прежний телефон)
        handler.postDelayed({ log("через 30 с после переключения: ${snapshot()}") }, 30_000L)
        handler.postDelayed({ log("через 60 с после переключения: ${snapshot()}") }, 60_000L)
        if (swEnhanced) {
            val delay = if (ok) 15_000L else 3_000L
            restoreNotBefore = SystemClock.elapsedRealtime() + delay
            handler.postDelayed({ restorePriorities() }, delay)
        }
    }

    // ---------- Временный запрет подключения старому телефону ----------

    private fun getPriorityReflect(p: BluetoothProfile, d: BluetoothDevice): Int = try {
        val m = p.javaClass.getMethod("getPriority", BluetoothDevice::class.java)
        (m.invoke(p, d) as? Int) ?: -1
    } catch (e: Exception) {
        -1
    }

    private fun setPriorityReflect(p: BluetoothProfile, d: BluetoothDevice, value: Int): Boolean = try {
        val m = p.javaClass.getMethod("setPriority", BluetoothDevice::class.java, Int::class.javaPrimitiveType)
        (m.invoke(p, d, value) as? Boolean) ?: false
    } catch (e: Exception) {
        log("setPriority не вышел: ${e.javaClass.simpleName} ${e.cause?.message ?: e.message}")
        false
    }

    private fun blockPriorities(list: List<BluetoothDevice>) {
        val saved = StringBuilder(Prefs.pendingRestore(this))
        for (d in list) {
            for ((id, p) in proxies) {
                val prev = getPriorityReflect(p, d)
                val ok = setPriorityReflect(p, d, 0)
                log("запрет подключения ${nameOf(d)} в профиле $id: было $prev, результат $ok")
                if (ok) saved.append("$id|${d.address}|$prev;")
            }
        }
        Prefs.setPendingRestore(this, saved.toString())
    }

    private fun restorePriorities() {
        val pending = Prefs.pendingRestore(this)
        if (pending.isEmpty()) return
        val a = adapter ?: return
        if (!btOn || proxies.isEmpty()) {
            log("не могу вернуть разрешения подключения: профили недоступны, сделаю позже")
            return
        }
        val remain = StringBuilder()
        for (rec in pending.split(";").filter { it.isNotBlank() }) {
            val parts = rec.split("|")
            if (parts.size != 3) continue
            val id = parts[0].toIntOrNull() ?: continue
            val prev = parts[2].toIntOrNull() ?: -1
            val p = proxies[id]
            if (p == null) {
                remain.append(rec).append(';')
                continue
            }
            val target = if (prev < 0) 100 else prev
            val ok = setPriorityReflect(p, a.getRemoteDevice(parts[1]), target)
            log("возвращаю разрешение подключения ${parts[1]} в профиле $id: $target, результат $ok")
            if (!ok) remain.append(rec).append(';')
        }
        Prefs.setPendingRestore(this, remain.toString())
        if (remain.isNotEmpty()) restoreNotBefore = SystemClock.elapsedRealtime() + 30_000L
    }

    private fun maybeRestore() {
        if (swActive || !btOn || !screenOn || proxies.isEmpty()) return
        if (Prefs.pendingRestore(this).isEmpty()) return
        if (SystemClock.elapsedRealtime() < restoreNotBefore) return
        restorePriorities()
    }

    private fun nameOf(d: BluetoothDevice): String {
        val n = try { d.name } catch (e: Exception) { null }
        return n ?: d.address
    }

    private fun connectAll(d: BluetoothDevice) {
        proxies.values.forEach { connectViaReflection(it, d) }
    }

    private fun disconnectAll(d: BluetoothDevice) {
        proxies.values.forEach { proxy ->
            if (proxy.getConnectionState(d) == BluetoothProfile.STATE_CONNECTED) {
                try {
                    val m = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                    m.isAccessible = true
                    val ok = m.invoke(proxy, d)
                    log("disconnect() вернул $ok")
                } catch (e: Exception) {
                    log("disconnect() не вышел: ${e.javaClass.simpleName} ${e.cause?.message ?: e.message}")
                }
            }
        }
    }

    private fun connectViaReflection(proxy: BluetoothProfile, device: BluetoothDevice) {
        try {
            val m = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
            m.isAccessible = true
            val ok = m.invoke(proxy, device)
            log("connect() вернул $ok")
        } catch (e: Exception) {
            log("connect() не вышел: ${e.javaClass.simpleName} ${e.cause?.message ?: e.message}")
        }
    }

    private fun notification(text: String): Notification =
        Notification.Builder(this, "bt")
            .setContentTitle("BT Reconnect")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(1, notification(text))
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        try { restorePriorities() } catch (_: Exception) {}
        closeProxies()
        stateText = "служба остановлена"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
