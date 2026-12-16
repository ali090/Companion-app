package com.ali.companion

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.Random

/**
 * Foreground service that owns the floating mascot:
 *  - mascot window (draggable, snaps to the screen edge)
 *  - speech bubble window (touch-through)
 *  - quick chat panel (long press)
 *  - behavior: time-based outfit, idle chatter, reactions to battery / unlock
 */
class MascotService : Service() {

    companion object {
        const val ACTION_STOP = "com.ali.companion.STOP"
        private const val CHANNEL = "mascot"
        private const val NOTIF_ID = 1
        private val WATCHED_KEYS = setOf("mode", "outfit", "sizeDp", "opacity", "lowPower", "enabled")
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var pack: CharacterPack
    private lateinit var ai: AiClient

    private val h = Handler(Looper.getMainLooper())
    private val rnd = Random()

    private var mascot: MascotView? = null
    private var mascotLp: WindowManager.LayoutParams? = null
    private var bubble: View? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var chat: View? = null

    private var emotion = Emotion.NEUTRAL
    private var lastAutoOutfit = ""
    private var screenOn = true
    private var snapAnim: ValueAnimator? = null

    private val hideRunnable = Runnable {
        hideBubble()
        emotion = restingEmotion()
        applyImage(true)
        mascot?.setTilt(0f)
    }

    private val idleRunnable = object : Runnable {
        override fun run() {
            if (screenOn && prefs.chatter && chat == null && bubble == null) {
                val (e, t) = Lines.idle(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
                say(e, t)
            }
            h.postDelayed(this, 90_000L + rnd.nextInt(150_000))
        }
    }

    private val ambientRunnable = object : Runnable {
        override fun run() {
            if (screenOn && !prefs.lowPower && chat == null && rnd.nextInt(3) == 0) mascot?.hop()
            h.postDelayed(this, 12_000L + rnd.nextInt(20_000))
        }
    }

    private val outfitRunnable = object : Runnable {
        override fun run() {
            checkAutoOutfit()
            h.postDelayed(this, 5 * 60_000L)
        }
    }

    private val applyPrefsRunnable = Runnable { onPrefsChanged() }

    // must be a field: SharedPreferences holds listeners weakly
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != null && key in WATCHED_KEYS) {
            h.removeCallbacks(applyPrefsRunnable)
            h.postDelayed(applyPrefsRunnable, 250)
        }
    }

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> pause()
                Intent.ACTION_SCREEN_ON -> resume()
                Intent.ACTION_USER_PRESENT -> if (prefs.chatter) sayPair(Lines.welcomeBack())
                Intent.ACTION_BATTERY_LOW -> sayPair(Lines.batteryLow())
                Intent.ACTION_POWER_CONNECTED -> sayPair(Lines.charging())
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)
        pack = CharacterPack(this)
        ai = AiClient(prefs)
        prefs.listen(prefListener)

        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_POWER_CONNECTED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(rx, f)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            prefs.enabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (mascot == null) {
            createMascot()
            h.removeCallbacks(idleRunnable)
            h.removeCallbacks(ambientRunnable)
            h.removeCallbacks(outfitRunnable)
            h.postDelayed(idleRunnable, 60_000L)
            h.postDelayed(ambientRunnable, 15_000L)
            h.postDelayed(outfitRunnable, 5 * 60_000L)
            sayPair(Lines.start())
        }
        return START_STICKY
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        snapAnim?.cancel()
        try { unregisterReceiver(rx) } catch (e: Exception) { /* already gone */ }
        prefs.unlisten(prefListener)
        closeChat()
        hideBubble()
        removeMascot()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Companion", NotificationManager.IMPORTANCE_MIN)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MascotService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mascot)
            .setContentTitle("${prefs.name} شغّالة")
            .setContentText("اضغط لفتح الإعدادات")
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_mascot), "إيقاف", stop
                ).build()
            )
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun pause() {
        screenOn = false
        mascot?.running = false
        h.removeCallbacks(hideRunnable)
    }

    private fun resume() {
        screenOn = true
        mascot?.running = true
    }

    // ---------------------------------------------------------------- helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun screen(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            Pair(b.width(), b.height())
        } else {
            val m = resources.displayMetrics
            Pair(m.widthPixels, m.heightPixels)
        }
    }

    private fun charHeightPx(): Int =
        if (prefs.mode == "bust") dp(prefs.sizeDp) * 7 / 10 else dp(prefs.sizeDp)

    private fun autoOutfit(): String {
        val c = Calendar.getInstance()
        val hr = c.get(Calendar.HOUR_OF_DAY)
        val mo = c.get(Calendar.MONTH)
        return when {
            hr >= 23 || hr < 6 -> "sleepwear"
            hr in 19..22 || hr in 6..8 -> "home"
            mo == Calendar.DECEMBER || mo == Calendar.JANUARY || mo == Calendar.FEBRUARY -> "winter"
            mo in Calendar.JUNE..Calendar.AUGUST -> "summer"
            else -> "casual"
        }
    }

    private fun currentOutfitId(): String {
        val o = prefs.outfit
        return if (o == "auto") autoOutfit() else o
    }

    private fun restingEmotion(): Emotion {
        val hr = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (hr >= 23 || hr < 5) Emotion.SLEEPY else Emotion.NEUTRAL
    }

    private fun loadCurrent(hpx: Int) =
        if (prefs.mode == "bust") pack.bust(emotion, hpx) else pack.outfit(currentOutfitId(), hpx)

    // ---------------------------------------------------------------- mascot window

    private fun createMascot() {
        val hpx = charHeightPx()
        emotion = restingEmotion()
        val b = loadCurrent(hpx)
        val w = (b?.width ?: dp(100)) + dp(20)

        val view = MascotView(this)
        view.opacity = prefs.opacity / 100f
        view.lowPower = prefs.lowPower
        view.swayAmount = if (prefs.mode == "bust") 0.02f else 0.014f
        view.setImage(b, false)
        view.listener = mascotListener

        val lp = WindowManager.LayoutParams(
            w, hpx + view.headroom,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        val (sw, sh) = screen()
        lp.x = if (prefs.posX < 0) sw - w else prefs.posX.coerceIn(0, (sw - w).coerceAtLeast(0))
        lp.y = if (prefs.posY < 0) sh - lp.height - dp(140) else prefs.posY.coerceIn(0, (sh - lp.height).coerceAtLeast(0))

        try {
            wm.addView(view, lp)
            mascot = view
            mascotLp = lp
        } catch (e: Exception) {
            stopSelf()
        }
    }

    private fun removeMascot() {
        mascot?.let { try { wm.removeView(it) } catch (e: Exception) { /* not attached */ } }
        mascot = null
        mascotLp = null
    }

    /** Swaps the picture; resizes the window when the new picture has a different width. */
    private fun applyImage(animate: Boolean) {
        val m = mascot ?: return
        val lp = mascotLp ?: return
        val b = loadCurrent(charHeightPx()) ?: return
        val newW = b.width + dp(20)
        if (newW != lp.width) {
            val (sw, _) = screen()
            val onRight = lp.x + lp.width / 2 > sw / 2
            if (onRight) lp.x += lp.width - newW
            lp.width = newW
            lp.x = lp.x.coerceIn(0, (sw - newW).coerceAtLeast(0))
            try { wm.updateViewLayout(m, lp) } catch (e: Exception) { /* detached */ }
            positionBubble()
        }
        m.setImage(b, animate)
    }

    private fun onPrefsChanged() {
        if (!prefs.enabled) {
            stopSelf()
            return
        }
        val m = mascot ?: return
        m.opacity = prefs.opacity / 100f
        m.lowPower = prefs.lowPower
        // size/mode changes need a fresh window
        val lp = mascotLp
        val hpx = charHeightPx()
        if (lp != null && lp.height != hpx + m.headroom) {
            removeMascot()
            hideBubble()
            createMascot()
        } else {
            m.swayAmount = if (prefs.mode == "bust") 0.02f else 0.014f
            applyImage(true)
        }
    }

    private fun checkAutoOutfit() {
        if (prefs.mode != "full" || prefs.outfit != "auto") return
        val now = autoOutfit()
        if (lastAutoOutfit.isEmpty()) {
            lastAutoOutfit = now
            return
        }
        if (now != lastAutoOutfit) {
            lastAutoOutfit = now
            applyImage(true)
            if (prefs.chatter) sayPair(Lines.outfitAuto(pack.label(now)))
        }
    }

    // ---------------------------------------------------------------- touch

    private var startX = 0
    private var startY = 0

    private val mascotListener = object : MascotView.Listener {
        override fun onDown() {
            val lp = mascotLp ?: return
            snapAnim?.cancel()
            startX = lp.x
            startY = lp.y
        }

        override fun onDragTo(dx: Float, dy: Float) {
            val lp = mascotLp ?: return
            val m = mascot ?: return
            val (sw, sh) = screen()
            lp.x = (startX + dx.toInt()).coerceIn(0, (sw - lp.width).coerceAtLeast(0))
            lp.y = (startY + dy.toInt()).coerceIn(0, (sh - lp.height).coerceAtLeast(0))
            try { wm.updateViewLayout(m, lp) } catch (e: Exception) { /* detached */ }
            positionBubble()
        }

        override fun onRelease() {
            snapToEdge()
        }

        override fun onTap() {
            if (chat != null) {
                closeChat()
                return
            }
            sayPair(Lines.tap())
        }

        override fun onLongPress() {
            mascot?.squash()
            if (prefs.apiKey.isBlank()) {
                say(Emotion.CURIOUS, "أضف مفتاح الذكاء الاصطناعي من إعدادات التطبيق وبعدها نسولف.")
            } else {
                openChat()
            }
        }
    }

    private fun snapToEdge() {
        val lp = mascotLp ?: return
        val m = mascot ?: return
        val (sw, _) = screen()
        val target = if (lp.x + lp.width / 2 < sw / 2) 0 else (sw - lp.width).coerceAtLeast(0)
        snapAnim?.cancel()
        val a = ValueAnimator.ofInt(lp.x, target)
        a.duration = 240
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            lp.x = it.animatedValue as Int
            try { wm.updateViewLayout(m, lp) } catch (e: Exception) { /* detached */ }
            positionBubble()
        }
        a.start()
        snapAnim = a
        prefs.posX = target
        prefs.posY = lp.y
        m.hop()
    }

    // ---------------------------------------------------------------- speaking

    private fun sayPair(p: Pair<Emotion, String>) = say(p.first, p.second)

    private fun say(e: Emotion, text: String, persist: Boolean = false) {
        val m = mascot ?: return
        emotion = e
        applyImage(true)
        m.fx(e.fx)
        when (e) {
            Emotion.HAPPY, Emotion.LAUGHING, Emotion.SURPRISED, Emotion.TEASING -> m.hop()
            Emotion.ANGRY, Emotion.ANNOYED, Emotion.EMBARRASSED, Emotion.SHY -> m.wiggle()
            else -> m.squash()
        }
        m.setTilt(
            when (e) {
                Emotion.THINKING, Emotion.CURIOUS, Emotion.CONFUSED -> 4f
                Emotion.SAD, Emotion.CRYING, Emotion.SLEEPY -> -3f
                else -> 0f
            }
        )
        showBubble(text, e)
        h.removeCallbacks(hideRunnable)
        if (!persist) h.postDelayed(hideRunnable, (3000L + text.length * 70L).coerceAtMost(12000L))
    }

    private fun showBubble(text: String, e: Emotion) {
        hideBubble()
        val (sw, sh) = screen()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(10), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F4F7FF"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(2), Color.parseColor("#7FB4FF"))
            }
        }
        val face = pack.bust(e, dp(56))
        if (face != null) {
            val av = ImageView(this).apply {
                setImageBitmap(face)
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setOval(0, 0, v.width, v.height)
                    }
                }
                background = GradientDrawable().apply { setColor(Color.parseColor("#DCE6FF")) }
            }
            box.addView(av, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(10) })
        }
        val tv = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#1B2340"))
            maxWidth = minOf(dp(230), sw - dp(120))
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }
        box.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        box.measure(
            View.MeasureSpec.makeMeasureSpec(sw, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(sh, View.MeasureSpec.AT_MOST)
        )
        val bw = box.measuredWidth
        val bh = box.measuredHeight
        val lp = WindowManager.LayoutParams(
            bw, bh,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        bubbleLp = lp
        placeBubble(lp)
        try {
            wm.addView(box, lp)
            bubble = box
        } catch (e: Exception) {
            bubble = null
            bubbleLp = null
        }
    }

    private fun placeBubble(lp: WindowManager.LayoutParams) {
        val m = mascotLp ?: return
        val (sw, _) = screen()
        lp.x = (m.x + m.width / 2 - lp.width / 2).coerceIn(dp(8), (sw - lp.width - dp(8)).coerceAtLeast(dp(8)))
        val above = m.y + dp(14) - lp.height
        lp.y = if (above >= dp(24)) above else m.y + m.height + dp(4)
    }

    private fun positionBubble() {
        val b = bubble ?: return
        val lp = bubbleLp ?: return
        placeBubble(lp)
        try { wm.updateViewLayout(b, lp) } catch (e: Exception) { /* detached */ }
    }

    private fun hideBubble() {
        bubble?.let { try { wm.removeView(it) } catch (e: Exception) { /* not attached */ } }
        bubble = null
        bubbleLp = null
    }

    // ---------------------------------------------------------------- chat

    private fun openChat() {
        if (chat != null) return
        hideBubble()
        h.removeCallbacks(hideRunnable)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1C2030"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(2), Color.parseColor("#7FB4FF"))
            }
        }
        val input = EditText(this).apply {
            hint = "اكتب لـ ${prefs.name}..."
            setHintTextColor(Color.parseColor("#99FFFFFF"))
            setTextColor(Color.WHITE)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = null
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }
        val send = TextView(this).apply {
            text = "إرسال"
            setTextColor(Color.parseColor("#7FB4FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        root.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(send)

        val submit = {
            val t = input.text.toString().trim()
            closeChat()
            if (t.isNotEmpty()) ask(t)
        }
        send.setOnClickListener { submit() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submit()
                true
            } else false
        }
        input.setOnKeyListener { _, keyCode, ev ->
            if (keyCode == KeyEvent.KEYCODE_BACK && ev.action == KeyEvent.ACTION_UP) {
                closeChat()
                true
            } else false
        }
        root.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE) {
                closeChat()
                true
            } else false
        }

        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.BOTTOM
        lp.x = 0
        lp.y = dp(12)
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        try {
            wm.addView(root, lp)
            chat = root
            input.requestFocus()
            mascot?.setTilt(4f)
        } catch (e: Exception) {
            chat = null
        }
    }

    private fun closeChat() {
        chat?.let { try { wm.removeView(it) } catch (e: Exception) { /* not attached */ } }
        chat = null
        mascot?.setTilt(0f)
    }

    private fun ask(text: String) {
        say(Emotion.THINKING, "...", persist = true)
        ai.chat(prefs.history(), text, contextLine()) { result ->
            result.onSuccess { r ->
                prefs.addHistory("user", text)
                prefs.addHistory("assistant", r.text)
                say(r.emotion, r.text)
            }.onFailure { err ->
                val msg = (err.message ?: "تعذر الاتصال").take(140)
                say(Emotion.SAD, msg)
            }
        }
    }

    private fun contextLine(): String {
        val time = SimpleDateFormat("EEEE HH:mm", Locale("ar")).format(Date())
        var line = "الوقت الآن: $time"
        try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val lvl = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (lvl in 1..100) line += "، بطارية الجوال $lvl%"
        } catch (e: Exception) {
            // battery info unavailable: skip it
        }
        if (prefs.mode == "full") line += "، ملابسك الحالية: ${pack.label(currentOutfitId())}"
        return line
    }
}
