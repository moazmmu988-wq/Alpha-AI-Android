package com.alphaai.assistant

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * A SharedPreferences that cannot crash the app.
 *
 * A preferences file can arrive corrupted: an interrupted write, a restore
 * from another device, or a value written with the wrong type by an older
 * build. Reading it then throws, and because settings are read on the very
 * first frame of a cold start, that throw used to kill the app before any
 * screen appeared. Every read here is guarded and falls back to its default;
 * a file that cannot be parsed at all is set aside once, so the next launch
 * starts clean instead of crashing forever.
 */
class SafePrefs private constructor(
    private val delegate: SharedPreferences?
) : SharedPreferences {

    override fun getAll(): MutableMap<String, *> =
        runCatching { delegate?.all?.toMutableMap() }.getOrNull()
            ?: mutableMapOf<String, Any>()

    override fun getString(key: String?, defValue: String?): String? =
        runCatching { delegate?.getString(key, defValue) }.getOrNull() ?: defValue

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String> =
        runCatching { delegate?.getStringSet(key, defValues)?.toMutableSet() }
            .getOrNull() ?: (defValues?.toMutableSet() ?: mutableSetOf())

    override fun getInt(key: String?, defValue: Int): Int =
        runCatching { delegate?.getInt(key, defValue) }.getOrNull() ?: defValue

    override fun getLong(key: String?, defValue: Long): Long =
        runCatching { delegate?.getLong(key, defValue) }.getOrNull() ?: defValue

    override fun getFloat(key: String?, defValue: Float): Float =
        runCatching { delegate?.getFloat(key, defValue) }.getOrNull() ?: defValue

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        runCatching { delegate?.getBoolean(key, defValue) }.getOrNull() ?: defValue

    override fun contains(key: String?): Boolean =
        runCatching { delegate?.contains(key) ?: false }.getOrDefault(false)

    override fun edit(): SharedPreferences.Editor =
        SafeEditor(runCatching { delegate?.edit() }.getOrNull())

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        runCatching {
            if (listener != null) delegate?.registerOnSharedPreferenceChangeListener(listener)
        }
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        runCatching {
            if (listener != null) delegate?.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    /** An editor that never throws, so a bad write cannot close the app. */
    private class SafeEditor(
        private val delegate: SharedPreferences.Editor?
    ) : SharedPreferences.Editor {

        override fun putString(key: String?, value: String?): SharedPreferences.Editor =
            chain { delegate?.putString(key, value) }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?
        ): SharedPreferences.Editor =
            chain { delegate?.putStringSet(key, values) }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
            chain { delegate?.putInt(key, value) }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
            chain { delegate?.putLong(key, value) }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
            chain { delegate?.putFloat(key, value) }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
            chain { delegate?.putBoolean(key, value) }

        override fun remove(key: String?): SharedPreferences.Editor =
            chain { delegate?.remove(key) }

        override fun clear(): SharedPreferences.Editor =
            chain { delegate?.clear() }

        override fun commit(): Boolean =
            runCatching { delegate?.commit() ?: false }.getOrDefault(false)

        override fun apply() {
            runCatching { delegate?.apply() }
        }

        /** Runs [block] for its side effect and returns this editor. */
        private inline fun chain(block: () -> Unit): SharedPreferences.Editor {
            runCatching(block)
            return this
        }
    }

    companion object {
        /** Opens [name], or an in-memory fallback if the file is unusable. */
        fun wrap(context: Context, name: String): SharedPreferences {
            val app = context.applicationContext ?: context
            return try {
                val real = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                // Read once here: a corrupt file fails now, not mid-screen.
                real.all.size
                SafePrefs(real)
            } catch (t: Throwable) {
                AppLog.add("prefs", "cannot open $name: ${t.javaClass.simpleName}")
                if (isCorrupt(t)) setAside(app, name)
                val retry = runCatching { app.getSharedPreferences(name, Context.MODE_PRIVATE) }
                    .getOrNull()
                SafePrefs(retry)
            }
        }

        /** Renames an unparseable file instead of deleting the user's data. */
        private fun setAside(context: Context, name: String) {
            runCatching {
                val dir = File(context.applicationContext.filesDir.parentFile, "shared_prefs")
                val file = File(dir, "$name.xml")
                if (file.exists()) {
                    file.renameTo(File(dir, "$name.corrupt.xml"))
                    AppLog.add("prefs", "moved corrupt $name.xml aside")
                }
            }
        }

        private fun isCorrupt(t: Throwable): Boolean {
            var c: Throwable? = t
            while (c != null) {
                val n = c.javaClass.name
                val m = c.message.orEmpty()
                if (n.contains("XmlPullParserException") || n.contains("SAXException") ||
                    m.contains("xml", true) || m.contains("parse", true)
                ) return true
                c = c.cause
            }
            return false
        }
    }
}
