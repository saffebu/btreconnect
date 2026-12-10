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
            val f: File = ReconnectService.fileFor(this@MainActivity)
            logView.text = try {
                if (f.exists()) f.readLines().takeLast(80).asReversed().joinToString("\n") else ""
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
            text = "\nНажми на телефон, чтобы назначить его основным или запасным:"
        })

        listView = ListView(this)
        listView.setOnItemClickListener { _, _, pos, _ -> askRole(devices[pos]) }
        root.addView(listView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val swap = Button(this).apply {
            text = "Поменять основной и запасной местами"
            setOnClickListener { swapRoles() }
        }
        root.addView(swap, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        logView = TextView(this).apply { textSize = 12f }
        val scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        setContentView(root)

        devices = BluetoothAdapter.getDefaultAdapter()?.bondedDevices
            ?.toList()?.sortedBy { it.name ?: "" } ?: emptyList()
        render()
        if (Prefs.primary(this) != null || Prefs.secondary(this) != null) startService(false)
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
            .setItems(arrayOf("Сделать основным", "Сделать запасным", "Убрать из настроек")) { _, which ->
                var p = Prefs.primary(this)
                var s = Prefs.secondary(this)
                when (which) {
                    0 -> { if (s == d.address) s = p; p = d.address }
                    1 -> { if (p == d.address) p = s; s = d.address }
                    2 -> { if (p == d.address) p = null; if (s == d.address) s = null }
                }
                if (p == s) s = null
                Prefs.set(this, p, s)
                render()
                if (p != null || s != null) startService(false)
            }
            .show()
    }

    private fun swapRoles() {
        val p = Prefs.primary(this)
        val s = Prefs.secondary(this)
        if (p == null || s == null) {
            Toast.makeText(this, "Выбери и основной, и запасной телефон", Toast.LENGTH_SHORT).show()
            return
        }
        Prefs.set(this, s, p)
        render()
        startService(true)
    }

    private fun startService(switchNow: Boolean) {
        startForegroundService(
            Intent(this, ReconnectService::class.java).putExtra("switch_now", switchNow)
        )
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }
}
