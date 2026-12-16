package ru.local.btreconnect

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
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
    private lateinit var logView: TextView
    private lateinit var listView: ListView
    private var devices: List<BluetoothDevice> = emptyList()
    private val handler = Handler(Looper.getMainLooper())

    private val refresh = object : Runnable {
        override fun run() {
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        status = TextView(this).apply { textSize = 16f }
        root.addView(status)
        root.addView(TextView(this).apply {
            text = "\nНажми на телефон: подключить сейчас, сделать основным или запасным:"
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
        row.addView(button("Подключить сейчас") { sendCmd("check_now") },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("Переключить телефон") { switchPhone() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("Очистить выбор") { clearAll() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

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

        devices = BluetoothAdapter.getDefaultAdapter()?.bondedDevices
            ?.toList()?.sortedBy { it.name ?: "" } ?: emptyList()
        render()
        if (Prefs.primary(this) != null || Prefs.secondary(this) != null) sendCmd(null)
    }

    private fun nameOf(mac: String?): String =
        mac?.let { m -> devices.firstOrNull { it.address == m }?.name ?: m } ?: "не выбран"

    private fun render() {
        val p = Prefs.primary(this)
        val s = Prefs.secondary(this)
        status.text = "Основной: ${nameOf(p)}\nЗапасной: ${nameOf(s)}"
        listView.adapter = ArrayAdapter(
            this, android.R.layout.simple_list_item_1,
            devices.map {
                val tag = when (it.address) {
                    p -> "   [основной]"
                    s -> "   [запасной]"
                    else -> ""
                }
                "${it.name}\n${it.address}$tag"
            }
        )
    }

    private fun askRole(d: BluetoothDevice) {
        AlertDialog.Builder(this)
            .setTitle(d.name ?: d.address)
            .setItems(
                arrayOf("Подключить сейчас", "Сделать основным", "Сделать запасным", "Убрать из настроек")
            ) { _, which ->
                if (which == 0) {
                    sendCmd("connect", d.address)
                } else {
                    var p = Prefs.primary(this)
                    var s = Prefs.secondary(this)
                    when (which) {
                        1 -> { if (s == d.address) s = p; p = d.address }
                        2 -> { if (p == d.address) p = s; s = d.address }
                        3 -> { if (p == d.address) p = null; if (s == d.address) s = null }
                    }
                    if (p == s) s = null
                    Prefs.set(this, p, s)
                    render()
                    if (p != null || s != null) sendCmd(null)
                }
            }
            .show()
    }

    // Переключение: основной и запасной меняются местами, активным становится новый основной
    private fun switchPhone() {
        val p = Prefs.primary(this)
        val s = Prefs.secondary(this)
        if (p == null || s == null) {
            Toast.makeText(this, "Для переключения выбери и основной, и запасной телефон",
                Toast.LENGTH_LONG).show()
            return
        }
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
            .setMessage("Основной и запасной телефон будут сброшены, фоновая служба остановится. " +
                "Сами пары на ГУ не удаляются.")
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

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }
}
