package ru.local.btreconnect

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var stateLine: TextView
    private lateinit var logView: TextView
    private lateinit var listView: ListView
    private var devices: List<BluetoothDevice> = emptyList()
    private val handler = Handler(Looper.getMainLooper())

    private val refresh = object : Runnable {
        override fun run() {
            stateLine.text = "Состояние: ${ReconnectService.stateText}\n" +
                "Подключилось само: ${Prefs.statSelf(this@MainActivity)}, " +
                "с помощью приложения: ${Prefs.statOurs(this@MainActivity)}"
            logView.text = try {
                if (Prefs.logToFile(this@MainActivity)) {
                    val f: File = ReconnectService.fileFor(this@MainActivity)
                    if (f.exists()) f.readLines().takeLast(80).asReversed().joinToString("\n") else ""
                } else {
                    synchronized(ReconnectService.memLines) {
                        ReconnectService.memLines.joinToString("\n")
                    }
                }
            } catch (e: Exception) { "" }
            handler.postDelayed(this, 2000)
        }
    }

    // Следим за изменением пар, чтобы список сразу обновлялся
    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val st = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
            val prev = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
            loadDevices()
            render()
            val msg = when {
                st == BluetoothDevice.BOND_BONDED -> "Пара создана"
                st == BluetoothDevice.BOND_NONE && prev == BluetoothDevice.BOND_BONDING ->
                    "Спаривание не удалось или отменено"
                st == BluetoothDevice.BOND_NONE && prev == BluetoothDevice.BOND_BONDED -> "Пара удалена"
                else -> null
            }
            if (msg != null) Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ReconnectService.setup(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        root.addView(TextView(this).apply {
            text = versionText()
            textSize = 12f
            setTextColor(Color.GRAY)
        })
        status = TextView(this).apply { textSize = 16f }
        root.addView(status)
        stateLine = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.DKGRAY)
            // долгое нажатие сбрасывает счётчики
            setOnLongClickListener {
                Prefs.resetStats(this@MainActivity)
                Toast.makeText(this@MainActivity, "Счётчики сброшены", Toast.LENGTH_SHORT).show()
                true
            }
        }
        root.addView(stateLine)
        root.addView(TextView(this).apply {
            text = "\nНажми на телефон: подключить сейчас, сделать основным или резервным, разорвать пару:"
        })

        listView = ListView(this)
        listView.setOnItemClickListener { _, _, pos, _ -> askRole(devices[pos]) }
        root.addView(listView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            textSize = 13f
            setOnClickListener { onClick() }
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("Подключить сейчас") { connectNow() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("Переключить телефон") { switchPhone() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("Очистить выбор") { clearAll() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(button("Спарить новый телефон") { startPairing() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val backupCheck = CheckBox(this).apply {
            text = "Использовать резервный телефон"
            isChecked = Prefs.useBackup(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setUseBackup(this@MainActivity, checked)
                render()
            }
        }
        root.addView(backupCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val enhCheck = CheckBox(this).apply {
            text = "Усиленное переключение: на время смены запрещать старому телефону подключаться"
            isChecked = Prefs.enhancedSwitch(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setEnhancedSwitch(this@MainActivity, checked)
            }
        }
        root.addView(enhCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val logCheck = CheckBox(this).apply {
            text = "Сохранять журнал в файл (переживёт перезагрузку ГУ)"
            isChecked = Prefs.logToFile(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setLogToFile(this@MainActivity, checked)
                ReconnectService.fileEnabled = checked
                if (!checked) ReconnectService.fileFor(this@MainActivity).delete()
            }
        }
        root.addView(logCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        logView = TextView(this).apply { textSize = 12f }
        val scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        setContentView(root)

        loadDevices()
        render()
        if (Prefs.primary(this) != null) sendCmd(null)
    }

    private fun versionText(): String = try {
        val i = packageManager.getPackageInfo(packageName, 0)
        "BT Reconnect ${i.versionName} (сборка ${i.longVersionCode})"
    } catch (e: Exception) {
        "BT Reconnect"
    }

    private fun loadDevices() {
        devices = BluetoothAdapter.getDefaultAdapter()?.bondedDevices
            ?.toList()?.sortedBy { it.name ?: "" } ?: emptyList()
    }

    private fun nameOf(mac: String?): String =
        mac?.let { m -> devices.firstOrNull { it.address == m }?.name ?: m } ?: "не выбран"

    private fun render() {
        val p = Prefs.primary(this)
        val s = Prefs.secondary(this)
        val backupOn = Prefs.useBackup(this)
        status.text = "Основной: ${nameOf(p)}\n" +
            "Резервный: " + if (backupOn) nameOf(s) else "не используется (галочка снята)"
        listView.adapter = ArrayAdapter(
            this, android.R.layout.simple_list_item_1,
            devices.map {
                val tag = when {
                    it.address == p -> "   [основной]"
                    it.address == s && backupOn -> "   [резервный]"
                    else -> ""
                }
                "${it.name}\n${it.address}$tag"
            }
        )
    }

    private fun btReady(): Boolean {
        val ok = BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        if (!ok) {
            Toast.makeText(this, "Bluetooth выключен. Его включает и выключает ГУ",
                Toast.LENGTH_LONG).show()
        }
        return ok
    }

    private fun connectNow() {
        if (btReady()) sendCmd("check_now")
    }

    private fun askRole(d: BluetoothDevice) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        fun act(label: String, f: () -> Unit) { actions.add(label to f) }

        act("Подключить сейчас") { if (btReady()) sendCmd("connect", d.address) }
        act("Сделать основным") {
            var p = Prefs.primary(this)
            var s = Prefs.secondary(this)
            if (s == d.address) s = p
            p = d.address
            saveRoles(p, s)
        }
        if (Prefs.useBackup(this)) {
            act("Сделать резервным") {
                var p = Prefs.primary(this)
                var s = Prefs.secondary(this)
                if (p == d.address) p = s
                s = d.address
                saveRoles(p, s)
            }
        }
        act("Убрать из настроек") {
            var p = Prefs.primary(this)
            var s = Prefs.secondary(this)
            if (p == d.address) p = null
            if (s == d.address) s = null
            saveRoles(p, s)
        }
        act("Разорвать пару") { confirmUnpair(d) }

        AlertDialog.Builder(this)
            .setTitle(d.name ?: d.address)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun saveRoles(primary: String?, secondary: String?) {
        val s = if (primary == secondary) null else secondary
        Prefs.set(this, primary, s)
        render()
        if (primary != null) sendCmd(null)
    }

    // ---------- Разрыв пары ----------

    private fun confirmUnpair(d: BluetoothDevice) {
        val who = d.name ?: d.address
        AlertDialog.Builder(this)
            .setTitle("Разорвать пару с $who?")
            .setMessage(
                "Пара будет удалена с ГУ. Чтобы снова пользоваться этим телефоном, " +
                    "его придётся спарить заново. На самом телефоне ГУ из списка лучше тоже удалить."
            )
            .setPositiveButton("Разорвать") { _, _ ->
                ReconnectService.log("по кнопке в приложении: разрываю пару с $who")
                val ok = try {
                    d.javaClass.getMethod("removeBond").invoke(d) as? Boolean ?: false
                } catch (e: Exception) {
                    ReconnectService.log("removeBond() не вышел: ${e.javaClass.simpleName}")
                    false
                }
                if (!ok) {
                    Toast.makeText(
                        this,
                        "Не получилось. Удали пару в системных настройках bluetooth",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ---------- Сопряжение ----------

    private fun startPairing() {
        val a = BluetoothAdapter.getDefaultAdapter()
        if (a == null || !a.isEnabled) {
            Toast.makeText(this, "Bluetooth выключен. Его включает и выключает ГУ",
                Toast.LENGTH_SHORT).show()
            return
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            // Android требует это разрешение для поиска bluetooth-устройств
            requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), 1)
            return
        }
        showScanDialog(a)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 1) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startPairing()
        } else {
            Toast.makeText(
                this, "Без разрешения на геолокацию Android не даёт искать устройства",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showScanDialog(a: BluetoothAdapter) {
        val found = mutableListOf<BluetoothDevice>()
        val labels = mutableListOf<String>()
        val listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 0)
        }
        box.addView(TextView(this).apply {
            text = "Включи bluetooth на телефоне и оставь открытыми его настройки bluetooth, " +
                "иначе он не будет виден. Если телефон не нашёлся, нажми «Сделать ГУ видимым» " +
                "и найди ГУ в списке на телефоне."
            textSize = 13f
        })
        val lv = ListView(this)
        lv.adapter = listAdapter
        box.addView(lv, LinearLayout.LayoutParams(MATCH_PARENT, 600))

        val dialog = AlertDialog.Builder(this)
            .setTitle("Поиск телефонов…")
            .setView(box)
            .setNeutralButton("Сделать ГУ видимым") { _, _ ->
                startActivity(
                    Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                )
            }
            .setNegativeButton("Закрыть", null)
            .create()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                            ?: return
                        if (d.bondState == BluetoothDevice.BOND_BONDED) return
                        if (found.any { it.address == d.address }) return
                        found.add(d)
                        labels.add("${d.name ?: "без имени"}\n${d.address}")
                        listAdapter.notifyDataSetChanged()
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED ->
                        dialog.setTitle("Поиск завершён, найдено: ${found.size}")
                }
            }
        }

        lv.setOnItemClickListener { _, _, pos, _ ->
            val d = found[pos]
            val who = d.name ?: d.address
            a.cancelDiscovery()
            dialog.dismiss()
            Toast.makeText(
                this, "Подтверди пару на телефоне и на ГУ", Toast.LENGTH_LONG
            ).show()
            ReconnectService.log("по кнопке в приложении: создаю пару с $who")
            if (!d.createBond()) {
                Toast.makeText(this, "Не удалось начать спаривание", Toast.LENGTH_LONG).show()
            }
        }

        dialog.setOnDismissListener {
            try { a.cancelDiscovery() } catch (e: Exception) { }
            try { unregisterReceiver(receiver) } catch (e: Exception) { }
        }

        registerReceiver(receiver, IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        })
        dialog.show()
        if (!a.startDiscovery()) {
            dialog.setTitle("Не удалось начать поиск")
        }
    }

    // ---------- Остальное ----------

    // Переключение: основной и резервный меняются местами, активным становится новый основной
    private fun switchPhone() {
        val p = Prefs.primary(this)
        val s = Prefs.secondary(this)
        if (!Prefs.useBackup(this)) {
            Toast.makeText(this, "Включи галочку «Использовать резервный телефон»",
                Toast.LENGTH_LONG).show()
            return
        }
        if (p == null || s == null) {
            Toast.makeText(
                this, "Для переключения выбери и основной, и резервный телефон",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (!btReady()) return
        Prefs.set(this, s, p)
        render()
        sendCmd("activate_primary")
    }

    // Очистка: сбрасываем выбранные телефоны и останавливаем службу
    private fun clearAll() {
        if (Prefs.primary(this) == null && Prefs.secondary(this) == null) {
            Toast.makeText(this, "Выбор уже пуст", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Очистить выбор телефонов?")
            .setMessage(
                "Основной и резервный телефон будут сброшены, фоновая служба остановится. " +
                    "Сами пары на ГУ не удаляются."
            )
            .setPositiveButton("Очистить") { _, _ ->
                Prefs.set(this, null, null)
                stopService(Intent(this, ReconnectService::class.java))
                render()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun sendCmd(cmd: String?, mac: String? = null) {
        val i = Intent(this, ReconnectService::class.java)
        if (cmd != null) i.putExtra("cmd", cmd)
        if (mac != null) i.putExtra("mac", mac)
        startForegroundService(i)
    }

    override fun onResume() {
        super.onResume()
        registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        loadDevices()
        render()
        handler.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(bondReceiver) } catch (e: Exception) { }
        handler.removeCallbacks(refresh)
    }
}
