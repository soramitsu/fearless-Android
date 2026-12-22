package jp.co.soramitsu.testshared

import android.content.SharedPreferences

/**
 * SharedPreferences as Android keeps them on a device that can lose the app at any moment. Every change is in memory
 * at once. A change made with apply reaches the file later, in order; a commit writes the whole map, and with it every
 * earlier change. [possibleFiles] lists what a kill now may leave in the file and [killed] starts again from one of
 * them, as a new process does.
 */
class CrashableSharedPreferences(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
    private val memory = LinkedHashMap(initial)
    private val unwritten = mutableListOf<Map<String, Any?>>()
    private var file: Map<String, Any?> = initial.toMap()

    /** The file can no longer be written: a commit still changes memory, and returns false. */
    var storageFull = false

    /** Called with every state a kill may leave in the file once a change has been made. */
    var onChange: (() -> Unit)? = null

    val values: Map<String, Any?> get() = synchronized(this) { memory.toMap() }

    /** What the file may hold if the app is killed now, oldest first. */
    fun possibleFiles(): List<Map<String, Any?>> = synchronized(this) { listOf(file) + unwritten }

    /** The same storage in a new process, after a kill that lost every change not yet written. */
    fun killed(left: Map<String, Any?> = possibleFiles().first()) = CrashableSharedPreferences(left)

    override fun getAll(): MutableMap<String, *> = synchronized(this) { LinkedHashMap(memory) }
    override fun getString(key: String?, defValue: String?): String? = read(key, defValue)
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = read(key, defValues)
    override fun getInt(key: String?, defValue: Int): Int = read(key, defValue)
    override fun getLong(key: String?, defValue: Long): Long = read(key, defValue)
    override fun getFloat(key: String?, defValue: Float): Float = read(key, defValue)
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = read(key, defValue)
    override fun contains(key: String?): Boolean = synchronized(this) { key in memory }
    override fun edit(): SharedPreferences.Editor = ChangeEditor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    @Suppress("UNCHECKED_CAST")
    private fun <T> read(key: String?, default: T): T = synchronized(this) {
        if (memory[key] == null) default else memory[key] as T
    }

    private inner class ChangeEditor : SharedPreferences.Editor {
        private val changes = linkedMapOf<String, Any?>()
        private var clearFirst = false

        override fun putString(key: String, value: String?) = change(key, value)
        override fun putStringSet(key: String, values: MutableSet<String>?) = change(key, values?.toSet())
        override fun putInt(key: String, value: Int) = change(key, value)
        override fun putLong(key: String, value: Long) = change(key, value)
        override fun putFloat(key: String, value: Float) = change(key, value)
        override fun putBoolean(key: String, value: Boolean) = change(key, value)
        override fun remove(key: String) = change(key, null)
        override fun clear(): SharedPreferences.Editor = also { clearFirst = true }

        override fun apply() {
            synchronized(this@CrashableSharedPreferences) {
                changeMemory()
                unwritten += memory.toMap()
            }
            onChange?.invoke()
        }

        override fun commit(): Boolean {
            val written = synchronized(this@CrashableSharedPreferences) {
                changeMemory()
                if (storageFull) {
                    // The file never holds this state, unless a later write succeeds and brings it along.
                    false
                } else {
                    file = memory.toMap()
                    unwritten.clear()
                    true
                }
            }
            onChange?.invoke()
            return written
        }

        private fun change(key: String, value: Any?): SharedPreferences.Editor = also { changes[key] = value }

        private fun changeMemory() {
            if (clearFirst) memory.clear()
            changes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
        }
    }
}
