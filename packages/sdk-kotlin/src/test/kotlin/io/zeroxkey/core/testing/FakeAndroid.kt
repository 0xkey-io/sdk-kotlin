package io.zeroxkey.core.testing

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import io.zeroxkey.crypto.generateP256KeyPair
import io.zeroxkey.stamper.Stamper
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/** An app context whose preferences live in memory. */
class FakeContext : ContextWrapper(null) {
    private val files = ConcurrentHashMap<String, SharedPreferences>()

    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        files.getOrPut(name) { FakePreferences() }
}

private class FakePreferences : SharedPreferences {
    private val values: MutableMap<String, String> = ConcurrentHashMap()

    override fun getAll(): Map<String, *> = values.toMap()
    override fun getString(key: String, defValue: String?): String? = values[key] ?: defValue
    override fun contains(key: String): Boolean = key in values
    override fun edit(): SharedPreferences.Editor = Editor()

    override fun getStringSet(key: String, defValues: Set<String>?) = throw UnsupportedOperationException()
    override fun getInt(key: String, defValue: Int) = throw UnsupportedOperationException()
    override fun getLong(key: String, defValue: Long) = throw UnsupportedOperationException()
    override fun getFloat(key: String, defValue: Float) = throw UnsupportedOperationException()
    override fun getBoolean(key: String, defValue: Boolean) = throw UnsupportedOperationException()
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    private inner class Editor : SharedPreferences.Editor {
        private val changes = mutableListOf<() -> Unit>()

        override fun putString(key: String, value: String?) = apply {
            changes += { if (value == null) values.remove(key) else values[key] = value }
        }
        override fun remove(key: String) = apply { changes += { values.remove(key) } }
        override fun clear() = apply { changes += { values.clear() } }
        override fun commit(): Boolean { changes.forEach { it() }; return true }
        override fun apply() { commit() }

        override fun putStringSet(key: String, values: Set<String>?) = throw UnsupportedOperationException()
        override fun putInt(key: String, value: Int) = throw UnsupportedOperationException()
        override fun putLong(key: String, value: Long) = throw UnsupportedOperationException()
        override fun putFloat(key: String, value: Float) = throw UnsupportedOperationException()
        override fun putBoolean(key: String, value: Boolean) = throw UnsupportedOperationException()
    }
}

/**
 * Session keys in memory instead of AndroidKeyStore. The store interface is internal to the stamper
 * module, so it is implemented and installed by reflection.
 */
class FakeSessionKeys : AutoCloseable {
    val privateKeys: MutableMap<String, String> = ConcurrentHashMap()

    init {
        val store = Class.forName("io.zeroxkey.stamper.internal.keys.SessionKeyStore")
        val signer = Class.forName("io.zeroxkey.stamper.internal.keys.SoftwareSessionKeySigner")
            .getConstructor(String::class.java, String::class.java)
        install(Proxy.newProxyInstance(store.classLoader, arrayOf(store)) { _, method, args ->
            val key = args?.firstOrNull() as? String
            when (method.name) {
                "generate" -> generateP256KeyPair().let { (_, compressed, private) ->
                    privateKeys[compressed] = private
                    compressed
                }
                "signer" -> privateKeys[key]?.let { signer.newInstance(key, it) }
                "contains" -> key in privateKeys
                "list" -> privateKeys.keys.toList()
                "delete" -> { privateKeys.remove(key); null }
                "securityLevel" -> null
                else -> throw UnsupportedOperationException(method.name)
            }
        })
    }

    override fun close() = install(null)

    private fun install(store: Any?) = Stamper::class.java.getDeclaredField("storeOverride")
        .apply { isAccessible = true }.set(null, store)
}
