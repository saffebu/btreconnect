package ru.local.btreconnect

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var logView: TextView
    private val handler = Handler(Looper.getMainLooper())

    private val refresh = object : Runnable {
        override fun run() {
            synchronized(ReconnectService.logLines) {
                logView.text = ReconnectService.logLines.joinToString("\n")
            }
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("p", MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        status = TextView(this).apply { textSize = 18f }
        root.addView(status)
        root.addView(TextView(this).apply { text = "\nВыбери свой iPhone из списка спаренных:" })

        val devices = BluetoothAdapter.getDefaultAdapter()?.bondedDevices?.toList() ?: emptyList()
        val list = ListView(this)
        list.adapter = ArrayAdapter(
            this, android.R.layout.simple_list_item_1,
            devices.map { "${it.name}\n${it.address}" }
        )
        list.setOnItemClickListener { _, _, pos, _ ->
            prefs.edit()
                .putString("mac", devices[pos].address)
                .putString("name", devices[pos].name)
                .apply()
            updateStatus()
            startService()
        }
        root.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        logView = TextView(this).apply { textSize = 12f }
        val scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        setContentView(root)
        updateStatus()
        if (prefs.contains("mac")) startService()
    }

    private fun updateStatus() {
        val name = getSharedPreferences("p", MODE_PRIVATE).getString("name", null)
        status.text = if (name != null) "Телефон: $name" else "Телефон не выбран"
    }

    private fun startService() {
        startForegroundService(Intent(this, ReconnectService::class.java))
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }
}
