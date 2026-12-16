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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ReconnectService : Service() {

    companion object {
        const val PROFILE_A2DP_SINK = 11
        const val PROFILE_HEADSET_CLIENT = 16
        const val FAST_MS = 15_000L     // первые 10 минут после потери связи
        const val MEDIUM_MS = 30_000L   // до часа
        const val SLOW_MS = 60_000L     // дальше

        private var file: File? = null
        @Volatile var fileEnabled = false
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

    private var lastTickAt = 0L
    private var lastGoodAt = 0L        // когда последний раз была связь или событие возврата в машину
    private var idleTicks = 0          // сколько проверок подряд никто не подключён
    private var backupTicks = 0        // сколько проверок подряд работает запасной
    private var notBondedLogged = false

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
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    log("связь с $who: есть")
                    lastGoodAt = System.currentTimeMillis()
                }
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
                Intent.ACTION_SCREEN_ON, Intent.ACTION_POWER_CONNECTED -> {
                    log("событие: ${i.action?.substringAfterLast('.')}")
                    lastGoodAt = System.currentTimeMillis()
                }
            }
            // ускоряем проверку, но не чаще чем раз в 5 секунд
            if (System.currentTimeMillis() - lastTickAt > 5000) {
                handler.removeCallbacks(tick)
                handler.postDelayed(tick, 3000)
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            lastTickAt = System.currentTimeMillis()
            try { checkConnection() } catch (e: Exception) { log("ошибка: ${e.message}") }
            handler.postDelayed(this, nextDelay())
        }
    }

    // Чем дольше нет связи, тем реже пробуем: не долбим bluetooth всю ночь
    private fun nextDelay(): Long {
        val idle = System.currentTimeMillis() - lastGoodAt
        return when {
            idle < 10 * 60_000L -> FAST_MS
            idle < 60 * 60_000L -> MEDIUM_MS
            else -> SLOW_MS
        }
    }

    override fun onCreate() {
        super.onCreate()
        setup(this)
        lastGoodAt = System.currentTimeMillis()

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

        // Сначала роли автомобильного ГУ (приёмник звука и громкая связь)
        val sink = a.getProfileProxy(this, listener, PROFILE_A2DP_SINK)
        val hfp = a.getProfileProxy(this, listener, PROFILE_HEADSET_CLIENT)
        log("A2DP_SINK: $sink, HEADSET_CLIENT: $hfp")
        if (!sink && !hfp) {
            // запасной вариант: обычные телефонные профили
            a.getProfileProxy(this, listener, BluetoothProfile.A2DP)
            a.getProfileProxy(this, listener, BluetoothProfile.HEADSET)
            log("ролей ГУ нет, пробую обычные A2DP и HEADSET")
        }

        registerReceiver(receiver, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_POWER_CONNECTED)
        })
        handler.postDelayed(tick, 3000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cmd = intent?.getStringExtra("cmd")
        val mac = intent?.getStringExtra("mac")
        when (cmd) {
            "check_now" -> {
                lastGoodAt = System.currentTimeMillis()
                handler.removeCallbacks(tick)
                handler.post(tick)
            }
            "connect" -> if (mac != null) connectNow(mac)
            "activate_primary" -> activatePrimary()
        }
        return START_STICKY
    }

    // Ручное подключение выбранного телефона
    private fun connectNow(mac: String) {
        val a = adapter ?: return
        if (proxies.isEmpty()) { log("профили ещё не готовы, попробуй через пару секунд"); return }
        val d = a.getRemoteDevice(mac)
        if (d.bondState != BluetoothDevice.BOND_BONDED) {
            log("${nameOf(d)} не спарен с ГУ, подключить нельзя")
            return
        }
        lastGoodAt = System.currentTimeMillis()
        log("ручное подключение: ${nameOf(d)}")
        connectAll(d)
    }

    // Переключение: делаем активным основной телефон, остальные выбранные отключаем
    private fun activatePrimary() {
        val a = adapter ?: return
        if (proxies.isEmpty()) { log("профили ещё не готовы, попробуй через пару секунд"); return }
        val devices = listOfNotNull(Prefs.primary(this), Prefs.secondary(this)).distinct()
            .map { a.getRemoteDevice(it) }
            .filter { it.bondState == BluetoothDevice.BOND_BONDED }
        if (devices.isEmpty()) { log("нет спаренных телефонов для переключения"); return }
        val target = devices[0]
        lastGoodAt = System.currentTimeMillis()
        devices.drop(1).forEach { other ->
            if (hasState(other, BluetoothProfile.STATE_CONNECTED)) {
                log("отключаю ${nameOf(other)}")
                disconnectAll(other)
            }
        }
        if (hasState(target, BluetoothProfile.STATE_CONNECTED)) {
            log("${nameOf(target)} уже подключён")
        } else {
            log("переключаю на ${nameOf(target)}")
            handler.postDelayed({ connectAll(target) }, 1500)
        }
    }

    private fun hasState(d: BluetoothDevice, state: Int): Boolean =
        proxies.values.any { it.getConnectionState(d) == state }

    private fun nameOf(d: BluetoothDevice): String {
        val n = try { d.name } catch (e: Exception) { null }
        return n ?: d.address
    }

    private fun connectAll(d: BluetoothDevice) {
        proxies.values.forEach { connectViaReflection(it, d) }
    }

    private fun checkConnection() {
        val a = adapter ?: return
        if (!a.isEnabled) {
            log("bluetooth выключен, включаю")
            a.enable()
            return
        }
        // телефоны по приоритету: сначала основной, потом запасной
        val macs = listOfNotNull(Prefs.primary(this), Prefs.secondary(this)).distinct()
        if (macs.isEmpty()) return
        if (proxies.isEmpty()) {
            log("профили ещё не готовы, жду")
            return
        }
        // Подключаем только тех, кто сейчас спарен с ГУ. Если пара пропала,
        // не шлём телефону запросы каждые несколько секунд, ждём, пока спарят заново.
        val devices = macs.map { a.getRemoteDevice(it) }
            .filter { it.bondState == BluetoothDevice.BOND_BONDED }
        if (devices.isEmpty()) {
            if (!notBondedLogged) {
                log("выбранные телефоны не спарены с ГУ, подключаться не буду. Спарь телефон заново")
                notBondedLogged = true
            }
            updateNotification("Телефон не спарен")
            return
        }
        notBondedLogged = false

        val first = devices[0]
        val active = devices.firstOrNull { hasState(it, BluetoothProfile.STATE_CONNECTED) }

        when {
            active != null -> {
                idleTicks = 0
                lastGoodAt = System.currentTimeMillis()
                // дотягиваем профили, которые у подключённого телефона отвалились
                proxies.forEach { (id, proxy) ->
                    if (proxy.getConnectionState(active) == BluetoothProfile.STATE_DISCONNECTED) {
                        log("профиль $id у ${nameOf(active)} отключён, подключаю")
                        connectViaReflection(proxy, active)
                    }
                }
                if (active != first) {
                    // работает запасной: раз в минуту пробуем вернуть основной
                    backupTicks++
                    val time = backupTicks % 4 == 0
                    if (time && !hasState(first, BluetoothProfile.STATE_CONNECTING)) {
                        log("сейчас запасной, пробую вернуть ${nameOf(first)}")
                        connectAll(first)
                    }
                } else {
                    backupTicks = 0
                }
                updateNotification("Подключено: ${nameOf(active)}")
            }
            devices.any { hasState(it, BluetoothProfile.STATE_CONNECTING) } ->
                updateNotification("Подключаюсь…")
            else -> {
                backupTicks = 0
                // три попытки основного, четвёртая запасного, и так по кругу
                val target = if (devices.size > 1 && idleTicks % 4 == 3) devices[1] else first
                idleTicks++
                log("никто не подключён, пробую ${nameOf(target)}")
                connectAll(target)
                updateNotification("Ищу телефон")
            }
        }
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
        proxies.forEach { (id, p) -> adapter?.closeProfileProxy(id, p) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
