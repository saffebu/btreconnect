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

    // Резервный телефон работает только при включённой галочке
    fun useBackup(c: Context): Boolean = p(c).getBoolean("use_backup", false)

    fun setUseBackup(c: Context, value: Boolean) {
        p(c).edit().putBoolean("use_backup", value).apply()
    }

    // Сохранение журнала в файл по умолчанию выключено
    fun logToFile(c: Context): Boolean = p(c).getBoolean("log_file", false)

    fun setLogToFile(c: Context, value: Boolean) {
        p(c).edit().putBoolean("log_file", value).apply()
    }

    // Счётчики: сколько раз телефон подключился сам и сколько с помощью приложения
    fun statSelf(c: Context): Int = p(c).getInt("stat_self", 0)

    fun statOurs(c: Context): Int = p(c).getInt("stat_ours", 0)

    fun addStat(c: Context, ours: Boolean) {
        val key = if (ours) "stat_ours" else "stat_self"
        p(c).edit().putInt(key, p(c).getInt(key, 0) + 1).apply()
    }

    fun resetStats(c: Context) {
        p(c).edit().remove("stat_self").remove("stat_ours").apply()
    }

    // Усиленное переключение: на время смены телефона запрещаем старому подключаться
    fun enhancedSwitch(c: Context): Boolean = p(c).getBoolean("enhanced_switch", true)

    fun setEnhancedSwitch(c: Context, value: Boolean) {
        p(c).edit().putBoolean("enhanced_switch", value).apply()
    }

    // Что нужно вернуть после временного запрета: "профиль|адрес|было;..."
    fun pendingRestore(c: Context): String = p(c).getString("pending_restore", "") ?: ""

    fun setPendingRestore(c: Context, value: String) {
        p(c).edit().putString("pending_restore", value).apply()
    }
}
