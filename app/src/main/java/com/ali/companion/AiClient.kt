package com.ali.companion

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Minimal client for any OpenAI-compatible /chat/completions endpoint
 * (Gemini, Cloudflare Workers AI, Groq, OpenRouter, ...). No libraries needed.
 */
class AiClient(private val prefs: Prefs) {
    data class Reply(val text: String, val emotion: Emotion, val remember: String? = null)

    class AiException(message: String) : IOException(message)

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun chat(
        history: List<Pair<String, String>>,
        userText: String,
        context: String,
        callback: (Result<Reply>) -> Unit
    ) {
        io.execute {
            val result = runCatching { request(history, userText, context) }
            main.post { callback(result) }
        }
    }

    // ------------------------------------------------------------ long-term memory (private proxy /memory)

    private fun memoryUrl(): String = prefs.baseUrl.trim().trimEnd('/') + "/memory"

    private fun call(method: String, url: String, body: String?): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("Authorization", "Bearer ${prefs.apiKey.trim()}")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return Pair(code, stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "")
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads the saved facts into the local cache. Errors are ignored: the cache is just used as it is. */
    private fun syncMemoryNow() {
        try {
            val (code, text) = call("GET", memoryUrl(), null)
            if (code !in 200..299) return
            val arr = JSONObject(text).getJSONArray("facts")
            val list = ArrayList<String>()
            for (i in 0 until arr.length()) list.add(arr.getJSONObject(i).getString("text"))
            prefs.setMemory(list)
            prefs.memSyncedAt = System.currentTimeMillis()
        } catch (e: Exception) {
            // offline or no /memory on this server
        }
    }

    fun syncMemory() {
        if (!prefs.cloudMemory) return
        io.execute { syncMemoryNow() }
    }

    fun remember(text: String) {
        if (!prefs.cloudMemory || text.isBlank()) return
        prefs.addMemoryLocal(text.trim())
        io.execute {
            try {
                call("POST", memoryUrl(), JSONObject().put("text", text.trim()).toString())
            } catch (e: Exception) {
                // saved locally; it will be used from the cache
            }
        }
    }

    fun forgetAll(callback: (Boolean) -> Unit) {
        io.execute {
            val ok = try {
                call("DELETE", memoryUrl(), null).first in 200..299
            } catch (e: Exception) {
                false
            }
            if (ok) prefs.setMemory(emptyList())
            main.post { callback(ok) }
        }
    }

    private fun request(history: List<Pair<String, String>>, userText: String, context: String): Reply {
        val base = prefs.baseUrl.trim().trimEnd('/')
        if (base.isEmpty() || prefs.apiKey.isBlank() || prefs.model.isBlank()) {
            throw AiException("أدخل الرابط والمفتاح واسم النموذج من إعدادات التطبيق")
        }
        if (prefs.cloudMemory && System.currentTimeMillis() - prefs.memSyncedAt > 10 * 60_000L) syncMemoryNow()

        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt(context)))
        history.takeLast(12).forEach { (role, content) ->
            messages.put(JSONObject().put("role", role).put("content", content))
        }
        messages.put(JSONObject().put("role", "user").put("content", userText))

        val body = JSONObject()
            .put("model", prefs.model.trim())
            .put("messages", messages)
            .put("temperature", 0.8)
            .put("max_tokens", 800)

        val conn = URL("$base/chat/completions").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer ${prefs.apiKey.trim()}")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw AiException(explain(code, text))

            val content = JSONObject(text)
                .getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "")
            return parse(content)
        } finally {
            conn.disconnect()
        }
    }

    private fun explain(code: Int, body: String): String {
        val hint = when (code) {
            400 -> "الطلب مرفوض (غالباً اسم النموذج غير صحيح)"
            401, 403 -> "المفتاح غير صحيح أو ما عنده صلاحية"
            404 -> "الرابط أو اسم النموذج غير صحيح"
            429 -> "خلصت الحصة المجانية أو الطلبات كثيرة. انتظر شوي أو بدّل المزوّد"
            in 500..599 -> "الخدمة مشغولة حالياً، جرّب بعد قليل"
            else -> "خطأ غير معروف"
        }
        return "$hint (HTTP $code) ${body.take(160)}"
    }

    private fun systemPrompt(context: String): String {
        val p = prefs.persona
            .replace("{name}", prefs.name)
            .replace("{emotions}", Emotion.keysCsv)
        val sb = StringBuilder(p)
        if (context.isNotBlank()) sb.append("\n\nمعلومات الآن: ").append(context)
        sb.append("\n\nمستوى القرب بينكما: ").append(
            when (prefs.closeness()) {
                0 -> "ما زلتما تتعارفان، كوني مهذبة وخجولة شوي."
                1 -> "أصدقاء، كوني ودودة وتمزحين معه."
                else -> "مقرّبان، كوني دافئة وعفوية وتدلّعين بحدود اللطافة."
            }
        )
        if (prefs.firstChatToday()) {
            sb.append("\nهذا أول كلام بينكما اليوم: رحّبي به. وإذا عندك معلومة محفوظة عن شي كان مقبل عليه (امتحان، موعد، سفر) اسأليه عنه بشكل طبيعي وبدون تكرار.")
        }
        val facts = prefs.memory()
        if (prefs.cloudMemory && facts.isNotEmpty()) {
            sb.append("\n\nما تعرفينه عن المستخدم من قبل (استخدميه بشكل طبيعي، ولا تكرري كل شيء في كل رد):\n")
            facts.take(40).forEach { sb.append("- ").append(it).append('\n') }
        }
        val extra = ArrayList<String>()
        if (prefs.cloudMemory) {
            extra.add(
                "إذا ذكر المستخدم الآن معلومة ثابتة عن نفسه تستحق الحفظ (اسمه، ما يحبه أو يكرهه، عمله، دراسته، عاداته) " +
                    "أضيفي حقل \"remember\" بجملة عربية قصيرة تصف المعلومة. وإلا لا تضيفي هذا الحقل."
            )
        }
        if (extra.isNotEmpty()) sb.append("\n\nتعليمات إضافية لصيغة الرد:\n").append(extra.joinToString("\n"))
        return sb.toString()
    }

    private fun parse(raw: String): Reply {
        var s = raw.replace(Regex("(?s)<think>.*?</think>"), "").trim()
        s = s.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val a = s.indexOf('{')
        val b = s.lastIndexOf('}')
        if (a >= 0 && b > a) {
            try {
                val o = JSONObject(s.substring(a, b + 1))
                val t = o.optString("text", "").trim()
                if (t.isNotEmpty()) {
                    val mem = o.optString("remember", "").trim().take(200).ifEmpty { null }
                    return Reply(t, Emotion.from(o.optString("emotion", "neutral")), mem)
                }
            } catch (e: Exception) {
                // model ignored the JSON format: fall through and use the plain text
            }
        }
        val plain = if (s.isEmpty()) "..." else s
        return Reply(plain, guess(plain))
    }

    private fun guess(t: String): Emotion = when {
        t.contains("هههه") -> Emotion.LAUGHING
        t.contains("؟") || t.contains("?") -> Emotion.CURIOUS
        t.contains("آسف") || t.contains("للأسف") -> Emotion.SAD
        else -> Emotion.GENTLE_SMILE
    }
}
