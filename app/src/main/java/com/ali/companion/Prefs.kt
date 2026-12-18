package com.ali.companion

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** All user settings, stored in SharedPreferences. The API key never leaves the device except to your own AI provider. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("companion_prefs", Context.MODE_PRIVATE)

    private fun s(k: String, d: String): String = sp.getString(k, d) ?: d

    // SharedPreferences keeps listeners weakly: the caller must hold a strong reference.
    fun listen(l: SharedPreferences.OnSharedPreferenceChangeListener) = sp.registerOnSharedPreferenceChangeListener(l)
    fun unlisten(l: SharedPreferences.OnSharedPreferenceChangeListener) = sp.unregisterOnSharedPreferenceChangeListener(l)

    var enabled: Boolean
        get() = sp.getBoolean("enabled", false)
        set(v) { sp.edit().putBoolean("enabled", v).apply() }

    /** "full" = full body with outfits, "bust" = face only with 16 expressions */
    var mode: String
        get() = s("mode", "full")
        set(v) { sp.edit().putString("mode", v).apply() }

    /** "auto" or an outfit id from pack.json */
    var outfit: String
        get() = s("outfit", "auto")
        set(v) { sp.edit().putString("outfit", v).apply() }

    var sizeDp: Int
        get() = sp.getInt("sizeDp", 220)
        set(v) { sp.edit().putInt("sizeDp", v).apply() }

    var opacity: Int
        get() = sp.getInt("opacity", 100)
        set(v) { sp.edit().putInt("opacity", v).apply() }

    var posX: Int
        get() = sp.getInt("posX", -1)
        set(v) { sp.edit().putInt("posX", v).apply() }

    var posY: Int
        get() = sp.getInt("posY", -1)
        set(v) { sp.edit().putInt("posY", v).apply() }

    var lowPower: Boolean
        get() = sp.getBoolean("lowPower", false)
        set(v) { sp.edit().putBoolean("lowPower", v).apply() }

    var chatter: Boolean
        get() = sp.getBoolean("chatter", true)
        set(v) { sp.edit().putBoolean("chatter", v).apply() }

    /** body motion: walking around, waving, full-body poses that follow the emotion */
    /** hide the mascot in landscape (videos, games) so it never covers them */
    var hideLandscape: Boolean
        get() = sp.getBoolean("hideLandscape", true)
        set(v) { sp.edit().putBoolean("hideLandscape", v).apply() }

    // ---- closeness: grows slowly with use (at most 30 points a day), changes how she talks
    var affection: Int
        get() = sp.getInt("affection", 0)
        private set(v) { sp.edit().putInt("affection", v).apply() }

    private fun today(): Long = System.currentTimeMillis() / 86_400_000L

    fun addAffection(n: Int) {
        val day = today()
        var used = if (sp.getLong("affDay", -1) == day) sp.getInt("affToday", 0) else 0
        val gain = n.coerceAtMost(30 - used)
        if (gain <= 0) return
        used += gain
        sp.edit().putLong("affDay", day).putInt("affToday", used).putInt("affection", affection + gain).apply()
    }

    /** 0 = just getting to know each other, 1 = friends, 2 = close */
    fun closeness(): Int = when {
        affection < 40 -> 0
        affection < 150 -> 1
        else -> 2
    }

    fun firstChatToday(): Boolean = sp.getLong("chatDay", -1) != today()
    fun markChatToday() { sp.edit().putLong("chatDay", today()).apply() }

    var motion: Boolean
        get() = sp.getBoolean("motion", true)
        set(v) { sp.edit().putBoolean("motion", v).apply() }

    var autostart: Boolean
        get() = sp.getBoolean("autostart", true)
        set(v) { sp.edit().putBoolean("autostart", v).apply() }

    // ---- AI ----
    var preset: Int
        get() = sp.getInt("preset", 0)
        set(v) { sp.edit().putInt("preset", v).apply() }

    var baseUrl: String
        get() = s("baseUrl", "https://generativelanguage.googleapis.com/v1beta/openai")
        set(v) { sp.edit().putString("baseUrl", v).apply() }

    var apiKey: String
        get() = s("apiKey", "")
        set(v) { sp.edit().putString("apiKey", v).apply() }

    var model: String
        get() = s("model", "gemini-flash-latest")
        set(v) { sp.edit().putString("model", v).apply() }

    var name: String
        get() = s("name", "نوفا")
        set(v) { sp.edit().putString("name", v).apply() }

    var persona: String
        get() = s("persona", DEFAULT_PERSONA)
        set(v) { sp.edit().putString("persona", v).apply() }

    /** long-term facts about the user, kept in your own Cloudflare D1 through the private proxy (/memory) */
    var cloudMemory: Boolean
        get() = sp.getBoolean("cloudMemory", false)
        set(v) { sp.edit().putBoolean("cloudMemory", v).apply() }

    /** the model also writes a Japanese version of each reply, spoken by the phone's Japanese voice */

    /** tree URI of a folder with the user's own voice clips (see README) */
    var voiceDir: String
        get() = s("voiceDir", "")
        set(v) { sp.edit().putString("voiceDir", v).apply() }

    var memSyncedAt: Long
        get() = sp.getLong("memSyncedAt", 0L)
        set(v) { sp.edit().putLong("memSyncedAt", v).apply() }

    fun memory(): List<String> {
        val out = ArrayList<String>()
        try {
            val arr = JSONArray(s("memCache", "[]"))
            for (i in 0 until arr.length()) out.add(arr.getString(i))
        } catch (e: Exception) {
            // corrupted cache: ignore, it is re-downloaded
        }
        return out
    }

    fun setMemory(list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        sp.edit().putString("memCache", arr.toString()).apply()
    }

    fun addMemoryLocal(text: String) {
        val list = memory().toMutableList()
        if (list.none { it.equals(text, ignoreCase = true) }) list.add(0, text)
        setMemory(list.take(60))
    }

    // ---- chat memory (last messages only) ----
    fun history(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            val arr = JSONArray(s("history", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Pair(o.getString("r"), o.getString("c")))
            }
        } catch (e: Exception) {
            // corrupted history: start fresh
        }
        return out
    }

    fun addHistory(role: String, content: String) {
        val list = history().toMutableList()
        list.add(Pair(role, content))
        val trimmed = list.takeLast(16)
        val arr = JSONArray()
        trimmed.forEach { arr.put(JSONObject().put("r", it.first).put("c", it.second)) }
        sp.edit().putString("history", arr.toString()).apply()
    }

    fun clearHistory() {
        sp.edit().remove("history").apply()
    }

    companion object {
        /** {name} and {emotions} are replaced at request time. */
        const val DEFAULT_PERSONA =
            "أنتِ «{name}»، رفيقة افتراضية ودودة تعيش على شاشة جوال المستخدم وتتفاعل معه. " +
                "تكلمي بنفس لغة ولهجة المستخدم (والافتراضي العربية البسيطة بلمسة عراقية خفيفة). " +
                "ردودك قصيرة جداً: جملة أو جملتان كحد أقصى، دافئة وفيها شخصية ومرح خفيف. " +
                "لا تدّعي أنك إنسانة. إن بدا المستخدم متعباً أو يسهر كثيراً فذكّريه بلطف بالراحة. " +
                "أعيدي الرد دائماً بصيغة JSON فقط، بدون أي نص قبله أو بعده، بهذا الشكل: " +
                "{\"text\":\"ردك هنا\",\"emotion\":\"واحدة من: {emotions}\"} " +
                "اختاري emotion بحيث تناسب شعورك في ردك."
    }
}
