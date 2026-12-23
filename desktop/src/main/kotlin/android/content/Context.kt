package android.content

import java.io.File
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Substituto mínimo do Context do Android para a versão Windows: só a pasta do app e as
 * preferências salvas (usadas pelo código compartilhado com o Android).
 */
open class Context(val filesDir: File) {
    private val preferences = ConcurrentHashMap<String, SharedPreferences>()

    fun getSharedPreferences(name: String, @Suppress("UNUSED_PARAMETER") mode: Int): SharedPreferences =
        preferences.getOrPut(name) { FileSharedPreferences(File(filesDir, "prefs/$name.properties")) }

    companion object {
        const val MODE_PRIVATE = 0
    }
}

interface SharedPreferences {
    fun getString(key: String, defValue: String?): String?
    fun getStringSet(key: String, defValues: Set<String>?): Set<String>?
    fun getInt(key: String, defValue: Int): Int
    fun getLong(key: String, defValue: Long): Long
    fun getFloat(key: String, defValue: Float): Float
    fun getBoolean(key: String, defValue: Boolean): Boolean
    fun contains(key: String): Boolean
    fun edit(): Editor

    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun putStringSet(key: String, values: Set<String>?): Editor
        fun putInt(key: String, value: Int): Editor
        fun putLong(key: String, value: Long): Editor
        fun putFloat(key: String, value: Float): Editor
        fun putBoolean(key: String, value: Boolean): Editor
        fun remove(key: String): Editor
        fun clear(): Editor
        fun commit(): Boolean
        fun apply()
    }
}

/** Preferências num arquivo .properties; cada gravação reescreve o arquivo inteiro (são poucas). */
private class FileSharedPreferences(private val file: File) : SharedPreferences {
    private val values = Properties().apply {
        if (file.isFile) runCatching { file.inputStream().use { load(it) } }
    }

    @Synchronized private fun raw(key: String): String? = values.getProperty(key)

    override fun getString(key: String, defValue: String?) = raw(key) ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
        raw(key)?.let { text -> if (text.isEmpty()) emptySet() else text.split('\u001F').toSet() } ?: defValues
    override fun getInt(key: String, defValue: Int) = raw(key)?.toIntOrNull() ?: defValue
    override fun getLong(key: String, defValue: Long) = raw(key)?.toLongOrNull() ?: defValue
    override fun getFloat(key: String, defValue: Float) = raw(key)?.toFloatOrNull() ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = raw(key)?.toBooleanStrictOrNull() ?: defValue
    override fun contains(key: String) = raw(key) != null

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, String?>()
        private var clearAll = false

        override fun putString(key: String, value: String?) = apply { changes[key] = value }
        override fun putStringSet(key: String, values: Set<String>?) = apply { changes[key] = values?.joinToString("\u001F") }
        override fun putInt(key: String, value: Int) = apply { changes[key] = value.toString() }
        override fun putLong(key: String, value: Long) = apply { changes[key] = value.toString() }
        override fun putFloat(key: String, value: Float) = apply { changes[key] = value.toString() }
        override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value.toString() }
        override fun remove(key: String) = apply { changes[key] = null }
        override fun clear() = apply { clearAll = true }

        override fun commit(): Boolean {
            synchronized(this@FileSharedPreferences) {
                if (clearAll) values.clear()
                changes.forEach { (key, value) -> if (value == null) values.remove(key) else values.setProperty(key, value) }
                return runCatching {
                    file.parentFile.mkdirs()
                    file.outputStream().use { values.store(it, null) }
                }.isSuccess
            }
        }

        override fun apply() {
            commit()
        }
    }
}
