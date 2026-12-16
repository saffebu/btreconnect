package ru.local.btreconnect

import android.content.Context

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("p", Context.MODE_PRIVATE)

    // "mac" остался от версии 1.0: старый выбор считаем основным телефоном
    fun primary(c: Context): String? =
        p(c).getString("primary_mac", null) ?: p(c).getString("mac", null)

    fun secondary(c: Context): String? = p(c).getString("secondary_mac", null)

    fun set(c: Context, primary: String?, secondary: String?) {
        p(c).edit()
            .remove("mac")
            .putString("primary_mac", primary)
            .putString("secondary_mac", secondary)
            .apply()
    }

    // Сохранение журнала в файл по умолчанию выключено
    fun logToFile(c: Context): Boolean = p(c).getBoolean("log_file", false)

    fun setLogToFile(c: Context, value: Boolean) {
        p(c).edit().putBoolean("log_file", value).apply()
    }
}
