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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ReconnectService : Service() {

    companion object {
        const val PROFILE_A2DP_SINK = 11
        const val PROFILE_HEADSET_CLIENT = 16
        const val CHECK_EVERY_MS = 15_000L
        val logLines = ArrayDeque<String>()

        fun log(msg: String) {
            val t = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            synchronized(logLines) {
                logLines.addFirst("$t  $msg")
                while (logLines.size > 40) logLines.removeLast()
            }
            android.util.Log.d("BtReconnect", msg)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val proxies = mutableMapOf<Int, BluetoothProfile>()
    private var adapter: BluetoothAdapter? = null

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
            log("событие: ${i.action?.substringAfterLast('.')}")
            // любое событие: проверяем быстрее, не ждём следующего тика
            handler.removeCallbacks(tick)
            handler.postDelayed(tick, 3000)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            try { check() } catch (e: Exception) { log("ошибка: ${e.message}") }
            handler.postDelayed(this, CHECK_EVERY_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val ch = NotificationChannel("bt", "BT Reconnect", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        startForeground(1, notification("Запущено"))

        adapter = BluetoothAdapter.getDefaultAdapter()
        val a = adapter ?: run { log("bluetooth-адаптера нет"); stopSelf(); return }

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
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_POWER_CONNECTED)
        })
        handler.postDelayed(tick, 3000)
    }

    private fun check() {
        val a = adapter ?: return
        if (!a.isEnabled) {
            log("bluetooth выключен, включаю")
            a.enable()
            return
        }
        val mac = getSharedPreferences("p", MODE_PRIVATE).getString("mac", null) ?: return
        val device = a.getRemoteDevice(mac)

        var connected = 0
        for ((id, proxy) in proxies) {
            val state = proxy.getConnectionState(device)
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> connected++
                BluetoothProfile.STATE_DISCONNECTED -> {
                    log("профиль $id отключён, подключаю")
                    connectViaReflection(proxy, device)
                }
                else -> {} // уже подключается
            }
        }
        updateNotification(if (connected > 0) "Подключено" else "Ищу телефон")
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        proxies.forEach { (id, p) -> adapter?.closeProfileProxy(id, p) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
