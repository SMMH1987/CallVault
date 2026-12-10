/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.edit
import com.baba.callvault.utils.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * The phone's library of tinyasr speech models: the built-in lombalo Persian model (inside the APK)
 * plus any .tzf file the user adds from the phone's storage to try. Each language has one model; the
 * call language decides which one makes the text. The language list of a model comes from the model file itself (tinyasr_lang), so
 * the user picks a language the model really has instead of typing a code.
 *
 * Stored as one JSON array in private preferences; added files live in files/tinyasr/user/.
 */
object TinyAsrModels {

    const val BUILT_IN = "lombalo"
    private const val TAG = "CV:TinyAsr"
    private const val PREFS = "tinyasr_models"
    private const val K_LIST = "list"

    data class Model(
        val id: String,
        val name: String,
        /** Absolute path of the .tzf; empty for the built-in one (copied out of the APK on use). */
        val path: String,
        val lang: String,
        val langs: List<String>,
        val sizeBytes: Long,
        /** Last bench on this phone: seconds of work per second of call, engine RAM rise in MB. */
        val rtf: Double? = null,
        val engineMb: Double? = null,
    ) {
        val builtIn get() = id == BUILT_IN
        fun json(): JSONObject = JSONObject().put("id", id).put("name", name).put("path", path).put("lang", lang)
            .put("langs", JSONArray(langs)).put("size", sizeBytes).put("rtf", rtf ?: JSONObject.NULL)
            .put("engine_mb", engineMb ?: JSONObject.NULL)

        companion object {
            fun of(o: JSONObject) = Model(
                o.getString("id"), o.getString("name"), o.optString("path"), o.optString("lang", "fa"),
                o.optJSONArray("langs")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: listOf("fa"),
                o.optLong("size"),
                o.optDouble("rtf").takeUnless { it.isNaN() }, o.optDouble("engine_mb").takeUnless { it.isNaN() },
            )
        }
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun builtIn(c: Context): Model {
        val size = runCatching { c.assets.openFd("tinyasr/en-fa.tzf").use { it.length } }.getOrDefault(0L)
        return Model(BUILT_IN, "lombalo فارسی", "", "fa", listOf("fa", "en"), size)
    }

    /** Built-in first, then added models, each with its last bench numbers. */
    fun all(c: Context): List<Model> {
        val saved = runCatching {
            val a = JSONArray(prefs(c).getString(K_LIST, "[]"))
            (0 until a.length()).map { Model.of(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())
        val b = saved.firstOrNull { it.builtIn } ?: builtIn(c)
        return listOf(b) + saved.filterNot { it.builtIn }
    }

    private fun save(c: Context, list: List<Model>) =
        prefs(c).edit { putString(K_LIST, JSONArray(list.map { it.json() }).toString()) }

    /** Language of calls: a code from [languages], or [AUTO]. Default Persian. */
    const val AUTO = "auto"
    private const val K_MAP = "map"
    private const val K_CALL_LANG = "call_lang"

    /** Every language some model on the phone declares, Persian first. */
    fun languages(c: Context): List<String> =
        all(c).flatMap { it.langs }.distinct().sortedBy { if (it == "fa") 0 else 1 }

    fun callLang(c: Context): String = prefs(c).getString(K_CALL_LANG, "fa") ?: "fa"
    fun setCallLang(c: Context, lang: String) = prefs(c).edit { putString(K_CALL_LANG, lang) }

    /** The model chosen for [lang]: the user's choice, else the first model that has the language. */
    fun modelFor(c: Context, lang: String): Model? {
        val models = all(c)
        val chosen = runCatching { JSONObject(prefs(c).getString(K_MAP, "{}")).optString(lang) }.getOrNull()
        return models.firstOrNull { it.id == chosen && lang in it.langs } ?: models.firstOrNull { lang in it.langs }
    }

    fun setModelFor(c: Context, lang: String, id: String) {
        val o = runCatching { JSONObject(prefs(c).getString(K_MAP, "{}")) }.getOrDefault(JSONObject())
        prefs(c).edit { putString(K_MAP, o.put(lang, id).toString()) }
    }

    /**
     * What to run for a call: the model and the language codes to pass to tinyasr. For a fixed call
     * language: that language's model, that language only. For [AUTO]: the Persian model (or the first),
     * with all of its languages, so tinyasr itself picks the surest language on each pass (tinyasr.h:
     * "with several every full-context pass runs in each of them and the surest wins").
     */
    fun forCall(c: Context): Pair<Model, String> {
        val lang = callLang(c)
        if (lang != AUTO) modelFor(c, lang)?.let { return it to lang }
        val m = modelFor(c, "fa") ?: all(c).first()
        return m to m.langs.joinToString(",")
    }

    fun recordBench(c: Context, id: String, rtf: Double?, engineMb: Double?) =
        save(c, all(c).map { if (it.id == id) it.copy(rtf = rtf ?: it.rtf, engineMb = engineMb ?: it.engineMb) else it })

    /** Removes an added model and its file. The built-in one stays. */
    fun remove(c: Context, id: String) {
        if (id == BUILT_IN) return
        all(c).firstOrNull { it.id == id }?.let { File(it.path).delete() }
        save(c, all(c).filterNot { it.id == id })
    }

    /**
     * Copies a .tzf chosen with the file picker into the app, checks that tinyasr can load it, reads its
     * languages, and adds it (not yet active). Fails with a plain message on a file that is not a model.
     * Runs the native load, so call it off the main thread.
     */
    suspend fun import(c: Context, uri: Uri): Result<Model> = runCatching {
        val display = c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "model.tzf"
        require(display.endsWith(".tzf", ignoreCase = true)) { "فقط فایل .tzf پذیرفته می‌شود" }
        val dir = File(c.filesDir, "tinyasr/user").apply { mkdirs() }
        val id = UUID.randomUUID().toString().take(8)
        val file = File(dir, "$id.tzf")
        c.contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it, 1 shl 20) } }
        val langs = TinyAsrEngine.languagesOf(c, file)
        if (langs == null) {
            file.delete()
            error("این فایل مدل قابل خواندن نیست (شاید نسخهٔ دیگری از موتور است)")
        }
        val list = langs.ifEmpty { listOf("fa") }
        val m = Model(id, display.removeSuffix(".tzf").removeSuffix(".TZF"), file.absolutePath,
            if ("fa" in list) "fa" else list.first(), list, file.length())
        save(c, all(c) + m)
        AppLogger.i(TAG, "Added model ${m.name} (${m.sizeBytes} bytes, langs=$list)")
        m
    }
}
