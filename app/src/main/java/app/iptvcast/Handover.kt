package app.iptvcast

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.File
import java.io.FileNotFoundException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Android sees a renamed app as another app that starts empty. This gives what the app remembers to the renamed one,
 * and only to an app that is signed with the same key, because the login is in it.
 */
class HandoverProvider : ContentProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = context!!
        if (context.packageManager.checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH) throw SecurityException("Not for this app")
        if (mode != "r") throw FileNotFoundException("Only for reading")
        val file = File.createTempFile("handover", null, context.cacheDir)
        try {
            file.writeText(Handover.write(context))
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            file.delete() // The reader keeps it open.
        }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = null
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}

object Handover {
    /** The name that the first versions had for Android. */
    const val FIRST_NAME = "app.iptvcast"
    /** Everything but the downloads, because their files stay with the old app. */
    private val STORES = listOf("login", "history", "marks", "positions", "credits", "facts", "results")

    /** Takes over what the app under its first name remembers, while this one has no login yet. Has to run before the rest reads it. */
    fun takeOver(context: Context) {
        if (context.packageName == FIRST_NAME || context.getSharedPreferences("login", Context.MODE_PRIVATE).all.isNotEmpty()) return
        try {
            val text = context.contentResolver.openInputStream("content://$FIRST_NAME.handover/all".toUri())?.use { it.bufferedReader().readText() } ?: return
            read(context, text)
        } catch (e: Exception) { // The old app may be gone or too old, and this must never keep the app from starting.
            Log.i("Handover", "Nothing to take over: $e")
        }
    }

    internal fun write(context: Context): String = JSONObject().apply {
        for (store in STORES) put(store, JSONArray(context.getSharedPreferences(store, Context.MODE_PRIVATE).all.map { (key, value) -> entry(key, value) }))
    }.toString()

    private fun entry(key: String, value: Any?): JSONArray = when (value) {
        is Set<*> -> JSONArray(listOf(key, "set", JSONArray(value)))
        is Boolean -> JSONArray(listOf(key, "boolean", value))
        is Int -> JSONArray(listOf(key, "int", value))
        is Long -> JSONArray(listOf(key, "long", value))
        is Float -> JSONArray(listOf(key, "float", value.toDouble()))
        else -> JSONArray(listOf(key, "string", value.toString()))
    }

    internal fun read(context: Context, text: String) {
        val all = JSONObject(text)
        // The login goes last, because its presence means that everything arrived.
        for (store in STORES.reversed()) {
            val entries = all.optJSONArray(store) ?: continue
            context.getSharedPreferences(store, Context.MODE_PRIVATE).edit(commit = true) {
                for (index in 0 until entries.length()) put(entries.getJSONArray(index))
            }
        }
    }

    private fun SharedPreferences.Editor.put(entry: JSONArray) {
        val key = entry.getString(0)
        when (entry.getString(1)) {
            "set" -> putStringSet(key, entry.getJSONArray(2).let { list -> (0 until list.length()).map(list::getString).toSet() })
            "boolean" -> putBoolean(key, entry.getBoolean(2))
            "int" -> putInt(key, entry.getInt(2))
            "long" -> putLong(key, entry.getLong(2))
            "float" -> putFloat(key, entry.getDouble(2).toFloat())
            else -> putString(key, entry.getString(2))
        }
    }
}
