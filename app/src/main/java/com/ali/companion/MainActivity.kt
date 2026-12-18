package com.ali.companion

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Settings screen. Everything is built in code, so the project needs no layout files or libraries. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var pack: CharacterPack
    private lateinit var status: TextView
    private lateinit var power: Switch
    private var building = true

    private val cBg = Color.parseColor("#12141C")
    private val cCard = Color.parseColor("#1C2030")
    private val cAccent = Color.parseColor("#7FB4FF")
    private val cSub = Color.parseColor("#A8B0C8")

    private class Preset(val label: String, val url: String, val model: String, val hint: String)

    private val presets = listOf(
        Preset(
            "Google Gemini (مجاني)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-flash-latest",
            "المفتاح من aistudio.google.com/apikey. الطبقة المجانية قد تستخدم مدخلاتك لتحسين منتجات Google."
        ),
        Preset(
            "Cloudflare Workers AI (مجاني)",
            "https://api.cloudflare.com/client/v4/accounts/ACCOUNT_ID/ai/v1",
            "@cf/meta/llama-4-scout-17b-16e-instruct",
            "بدّل ACCOUNT_ID برقم حسابك، والمفتاح هو API Token بصلاحية Workers AI."
        ),
        Preset(
            "Groq (مجاني)",
            "https://api.groq.com/openai/v1",
            "llama-3.3-70b-versatile",
            "المفتاح من console.groq.com/keys. حدود الطبقة المجانية تتغير، راجع صفحة Limits."
        ),
        Preset(
            "OpenRouter (نماذج :free)",
            "https://openrouter.ai/api/v1",
            "openrouter/free",
            "الحد المجاني قليل (50 طلب باليوم)، يصلح كاحتياط."
        ),
        Preset("مخصّص (أي خدمة متوافقة مع OpenAI)", "", "", "أدخل الرابط الأساسي (ينتهي عادة بـ /v1) والمفتاح واسم النموذج.")
    )

    // ------------------------------------------------------------ small UI helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(t: String, size: Float = 14f, color: Int = Color.WHITE, bold: Boolean = false, top: Int = 8): TextView =
        TextView(this).apply {
            text = t
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(top), 0, 0)
        }

    private fun section(parent: LinearLayout, title: String): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(cCard)
                cornerRadius = dp(18).toFloat()
            }
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(dp(14), dp(8), dp(14), dp(6))
        parent.addView(box, lp)
        box.addView(label(title, 16f, cAccent, bold = true, top = 0))
        return box
    }

    private fun switchRow(parent: LinearLayout, title: String, checked: Boolean, onChange: (Boolean) -> Unit): Switch {
        val sw = Switch(this).apply {
            text = title
            setTextColor(Color.WHITE)
            isChecked = checked
            setPadding(0, dp(10), 0, dp(4))
            setOnCheckedChangeListener { _, v -> if (!building) onChange(v) }
        }
        parent.addView(sw)
        return sw
    }

    private fun seekRow(
        parent: LinearLayout, title: String, lo: Int, hi: Int, value: Int, unit: String, onChange: (Int) -> Unit
    ) {
        val t = label("$title: $value$unit", 14f, Color.WHITE, top = 12)
        val sb = SeekBar(this).apply {
            max = hi - lo
            progress = value - lo
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    t.text = "$title: ${p + lo}$unit"
                    if (fromUser) onChange(p + lo)
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        parent.addView(t)
        parent.addView(sb)
    }

    private fun spinner(parent: LinearLayout, items: List<String>, selected: Int, onPick: (Int) -> Unit): Spinner {
        val sp = Spinner(this)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        sp.setSelection(selected)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (!building) onPick(pos)
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        parent.addView(sp)
        return sp
    }

    private fun field(parent: LinearLayout, hint: String, value: String, secret: Boolean = false, multi: Boolean = false, onChange: (String) -> Unit): EditText {
        val e = EditText(this).apply {
            this.hint = hint
            setText(value)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#66FFFFFF"))
            textSize = 14f
            inputType = when {
                secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                multi -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            if (multi) {
                minLines = 3
                gravity = Gravity.TOP or Gravity.START
            } else {
                setSingleLine()
            }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { if (!building) onChange(s?.toString() ?: "") }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        parent.addView(e)
        return e
    }

    private fun button(t: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = t
            isAllCaps = false
            setOnClickListener { onClick() }
        }

    // ------------------------------------------------------------ screen

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        pack = CharacterPack(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(0, dp(24), 0, dp(32))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(cBg)
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)

        buildHeader(root)
        buildPower(root)
        buildAppearance(root)
        buildAi(root)
        buildVoice(root)
        buildBehavior(root)

        building = false
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun buildHeader(root: LinearLayout) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(8))
        }
        val face = pack.bust(Emotion.HAPPY, dp(96))
        if (face != null) {
            row.addView(ImageView(this).apply { setImageBitmap(face) })
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
        }
        col.addView(label("Companion", 24f, Color.WHITE, bold = true, top = 0))
        col.addView(label("رفيقتك على الشاشة", 14f, cSub, top = 2))
        row.addView(col)
        root.addView(row)
    }

    private fun buildPower(root: LinearLayout) {
        val box = section(root, "التشغيل")
        status = label("", 13f, cSub, top = 6)
        box.addView(status)
        box.addView(button("السماح بالظهور فوق التطبيقات") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        power = switchRow(box, "تشغيل الشخصية", prefs.enabled) { on -> setRunning(on) }
    }

    private fun setRunning(on: Boolean) {
        if (on) {
            if (!Settings.canDrawOverlays(this)) {
                building = true
                power.isChecked = false
                building = false
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                return
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            prefs.enabled = true
            startForegroundService(Intent(this, MascotService::class.java))
        } else {
            prefs.enabled = false
            stopService(Intent(this, MascotService::class.java))
        }
    }

    private fun refreshStatus() {
        val ok = Settings.canDrawOverlays(this)
        status.text = if (ok) "✅ صلاحية الظهور فوق التطبيقات مفعّلة" else "⚠️ لازم تسمح بالظهور فوق التطبيقات حتى تظهر الشخصية"
    }

    private fun buildAppearance(root: LinearLayout) {
        val box = section(root, "الشكل")

        box.addView(label("طريقة العرض", 13f, cSub))
        spinner(box, listOf("جسم كامل (مع الأزياء)", "وجه فقط (16 تعبير)"), if (prefs.mode == "bust") 1 else 0) {
            prefs.mode = if (it == 1) "bust" else "full"
        }

        box.addView(label("الزي (في وضع الجسم الكامل)", 13f, cSub, top = 12))
        val ids = listOf("auto") + pack.outfits.map { it.id }
        val names = listOf("تلقائي (حسب الوقت والفصل)") + pack.outfits.map { it.label }
        spinner(box, names, ids.indexOf(prefs.outfit).coerceAtLeast(0)) { prefs.outfit = ids[it] }

        seekRow(box, "الحجم", 120, 360, prefs.sizeDp, " dp") { prefs.sizeDp = it }
        seekRow(box, "الشفافية", 40, 100, prefs.opacity, "%") { prefs.opacity = it }
    }

    private fun buildAi(root: LinearLayout) {
        val box = section(root, "الذكاء الاصطناعي (للمحادثة: اضغط مطولاً على الشخصية)")

        val hint = label("", 12f, cSub, top = 6)
        val url = EditText(this)
        val model = EditText(this)

        box.addView(label("المزوّد", 13f, cSub))
        spinner(box, presets.map { it.label }, prefs.preset.coerceIn(0, presets.size - 1)) { i ->
            prefs.preset = i
            val p = presets[i]
            hint.text = p.hint
            if (p.url.isNotEmpty()) {
                url.setText(p.url)
                model.setText(p.model)
            }
        }
        box.addView(hint)
        hint.text = presets[prefs.preset.coerceIn(0, presets.size - 1)].hint

        box.addView(label("الرابط الأساسي", 13f, cSub, top = 10))
        box.addView(url.apply {
            setText(prefs.baseUrl)
            setTextColor(Color.WHITE)
            textSize = 13f
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            addTextChangedListener(watcher { if (!building) prefs.baseUrl = it })
        })

        box.addView(label("مفتاح API (يبقى على جوالك فقط)", 13f, cSub, top = 10))
        field(box, "الصق المفتاح هنا", prefs.apiKey, secret = true) { prefs.apiKey = it }

        box.addView(label("اسم النموذج", 13f, cSub, top = 10))
        box.addView(model.apply {
            setText(prefs.model)
            setTextColor(Color.WHITE)
            textSize = 13f
            setSingleLine()
            addTextChangedListener(watcher { if (!building) prefs.model = it })
        })

        box.addView(label("اسم الشخصية", 13f, cSub, top = 10))
        field(box, "الاسم", prefs.name) { prefs.name = it }

        box.addView(label("الشخصية والأسلوب (تعليمات للنموذج)", 13f, cSub, top = 10))
        val persona = field(box, "", prefs.persona, multi = true) { prefs.persona = it }
        box.addView(button("استرجاع الوصف الافتراضي") { persona.setText(Prefs.DEFAULT_PERSONA) })

        val result = label("", 13f, Color.WHITE, top = 10)
        box.addView(button("اختبار الاتصال") {
            result.text = "جاري الاتصال..."
            AiClient(prefs).chat(emptyList(), "قولي مرحبا بجملة وحدة قصيرة.", "") { r ->
                r.onSuccess { result.text = "✅ (${it.emotion.ar}) ${it.text}" }
                    .onFailure { result.text = "❌ ${it.message ?: "فشل الاتصال"}" }
            }
        })
        box.addView(result)
        box.addView(button("مسح ذاكرة المحادثة") {
            prefs.clearHistory()
            result.text = "تم مسح الذاكرة."
        })
    }

    private fun watcher(onText: (String) -> Unit) = object : TextWatcher {
        override fun afterTextChanged(s: Editable?) { onText(s?.toString() ?: "") }
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
    }

    private var voiceTest: Voice? = null
    private lateinit var folderInfo: TextView

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    private fun folderText(): String {
        if (prefs.voiceDir.isBlank()) return "لم يُختر مجلد بعد"
        val keys = Voice(this, prefs).packKeys()
        return if (keys.isEmpty()) "المجلد مختار لكن ما لقيت فيه ملفات صوت بأسماء مناسبة"
        else "✅ المقاطع المتاحة: " + keys.joinToString("، ")
    }

    private fun buildVoice(root: LinearLayout) {
        val box = section(root, "الذاكرة والصوت")

        box.addView(label("الذاكرة طويلة المدى تُحفظ في حسابك على Cloudflare عبر وسيطك الخاص (المسار /memory)، وتبقى حتى لو غيّرت الجوال.", 12f, cSub, top = 2))
        switchRow(box, "ذاكرة سحابية: تتذكر أشياء عنك", prefs.cloudMemory) {
            prefs.cloudMemory = it
            if (it) AiClient(prefs).syncMemory()
        }
        box.addView(button("مسح ما تعرفه عني") {
            AiClient(prefs).forgetAll { ok -> toast(if (ok) "تم مسح الذاكرة" else "ما قدرت أمسحها (تأكد من الرابط والمفتاح)") }
        })

        box.addView(label("الصوت", 14f, cAccent, bold = true, top = 18))
        box.addView(label("مقاطع صوت من ملفاتك الخاصة (مجلد في جوالك، أسماء الملفات مثل angry_1.ogg أو tap_2.mp3)", 12f, cSub, top = 14))
        folderInfo = label(folderText(), 12f, Color.WHITE, top = 4)
        box.addView(folderInfo)
        box.addView(button("اختيار مجلد المقاطع") {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
            startActivityForResult(i, REQ_VOICE_DIR)
        })
        box.addView(button("تشغيل مقطع للتجربة") {
            voiceTest?.shutdown()
            val v = Voice(this, prefs)
            voiceTest = v
            if (!v.playFor(listOf("tap", "greet", "angry", "teasing", "annoyed", "curious", "neutral", "bye"))) toast("ما في مقاطع. اختر المجلد أول")
        })

        box.addView(label("للمحادثة بصوتك (زر 🎤 بنافذة الكتابة)", 14f, cAccent, bold = true, top = 18))
        val micOk = SpeechRecognizer.isRecognitionAvailable(this)
        box.addView(
            label(
                if (micOk) "خدمة التعرف على الصوت: متوفرة في جوالك."
                else "خدمة التعرف على الصوت: غير متوفرة في جوالك (الأجهزة بدون خدمات جوجل، مثل هواوي، ما فيها). استخدم الكتابة.",
                12f, if (micOk) cSub else Color.parseColor("#FFB3B3"), top = 4
            )
        )
        box.addView(button("السماح بالميكروفون") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        })
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VOICE_DIR && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                // permission may already be persistent
            }
            prefs.voiceDir = uri.toString()
            folderInfo.text = folderText()
        }
    }

    override fun onDestroy() {
        voiceTest?.shutdown()
        voiceTest = null
        super.onDestroy()
    }

    private fun buildBehavior(root: LinearLayout) {
        val box = section(root, "السلوك")
        switchRow(box, "تتكلم من نفسها بين فترة وفترة", prefs.chatter) { prefs.chatter = it }
        switchRow(box, "حركة الجسم: تمشي وتلوّح وتغيّر وضعيتها حسب مزاجها", prefs.motion) { prefs.motion = it }
        switchRow(box, "وضع توفير الطاقة (حركة أخف)", prefs.lowPower) { prefs.lowPower = it }
        switchRow(box, "تختفي بالوضع الأفقي (فيديو وألعاب)", prefs.hideLandscape) { prefs.hideLandscape = it }
        box.addView(label("مستوى القرب بينكما: ${Lines.closenessName(prefs.closeness())}. يزيد بالتفاعل (لمس ومحادثة) ويغيّر أسلوبها معك.", 12f, cSub, top = 6))
        box.addView(button("جرّبي المشي الآن") {
            if (prefs.enabled) startForegroundService(Intent(this, MascotService::class.java).setAction(MascotService.ACTION_WALK))
        })
        box.addView(button("جرّبي التلويح الآن") {
            if (prefs.enabled) startForegroundService(Intent(this, MascotService::class.java).setAction(MascotService.ACTION_WAVE))
        })
        switchRow(box, "تشتغل تلقائياً بعد إعادة تشغيل الجوال", prefs.autostart) { prefs.autostart = it }
        val huawei = Build.MANUFACTURER.equals("huawei", true) || Build.MANUFACTURER.equals("honor", true)
        box.addView(
            label(
                if (huawei) "جوالك هواوي: النظام يقتل التطبيقات بالخلفية بقوة. اتبع الخطوات التالية حتى تبقى الشخصية:"
                else "بعض الأجهزة (فيفو، شاومي، هواوي) توقف التطبيقات بالخلفية. استثنِ التطبيق من توفير البطارية حتى تبقى الشخصية.",
                12f, cSub, top = 10
            )
        )
        if (huawei) {
            box.addView(
                label(
                    "1) اضغط الزر أدناه، ثم ابحث عن التطبيق وفعّل «التشغيل التلقائي» و«التشغيل الثانوي» و«التشغيل بالخلفية».\n" +
                        "2) من نافذة التطبيقات الأخيرة اسحب بطاقة التطبيق لأسفل حتى يظهر قفل 🔒، وهذا يمنع إغلاقه.\n" +
                        "3) من الإعدادات ← التطبيقات ← وصول خاص ← العرض فوق التطبيقات الأخرى، تأكد أنه مفعّل.",
                    12f, Color.WHITE, top = 4
                )
            )
            box.addView(button("إعدادات التشغيل التلقائي (هواوي)") { openHuaweiLaunch() })
        }
        box.addView(button("استثناء من توفير البطارية") {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        })
        box.addView(button("تفاصيل التطبيق في النظام") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        box.addView(label("تلميح: اسحب الشخصية لتحريكها وستلتصق بحافة الشاشة. لمسة = تتفاعل، ضغطة مطولة = محادثة.", 12f, cSub, top = 12))
    }

    /** Huawei/Honor hide the auto-launch list in different places by version, so try each known screen. */
    private fun openHuaweiLaunch() {
        val targets = listOf(
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity")
        )
        for (c in targets) {
            try {
                startActivity(Intent().setComponent(c))
                return
            } catch (e: Exception) {
                // this screen does not exist on this version
            }
        }
        toast("ما قدرت أفتحها مباشرة. افتح الإعدادات ← البطارية ← تشغيل التطبيقات، واختر التطبيق ← إدارة يدوية.")
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            // nothing more to try
        }
    }

    companion object {
        private const val REQ_VOICE_DIR = 41
        private const val REQ_MIC = 42
    }
}
