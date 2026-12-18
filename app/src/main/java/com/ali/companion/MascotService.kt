package com.ali.companion

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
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
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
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
import kotlin.math.abs
import kotlin.math.roundToInt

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
        const val ACTION_WALK = "com.ali.companion.WALK"
        const val ACTION_WAVE = "com.ali.companion.WAVE"
        private const val CHANNEL = "mascot"
        private const val NOTIF_ID = 1
        private val WATCHED_KEYS = setOf("mode", "outfit", "sizeDp", "opacity", "lowPower", "enabled", "motion", "hideLandscape")
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var pack: CharacterPack
    private lateinit var ai: AiClient

    private val h = Handler(Looper.getMainLooper())
    private val rnd = Random()

    private var lastTapAt = 0L
    private var tapStreak = 0
    private var hiddenByRotation = false
    private var mascot: MascotView? = null
    private var mascotLp: WindowManager.LayoutParams? = null
    private var bubble: View? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var chat: View? = null

    private var emotion = Emotion.NEUTRAL
    private var lastAutoOutfit = ""
    private var screenOn = true
    private var snapAnim: ValueAnimator? = null
    private var clipAnim: ValueAnimator? = null
    private var voiceBox: Voice? = null
    private var recognizer: SpeechRecognizer? = null
    private var clipToken = 0
    private var poseIdx = -1

    private val hideRunnable = Runnable {
        hideBubble()
        emotion = restingEmotion()
        poseIdx = -1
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
            if (screenOn && !prefs.lowPower && chat == null && clipAnim == null && rnd.nextInt(3) == 0) mascot?.hop()
            h.postDelayed(this, 12_000L + rnd.nextInt(20_000))
        }
    }

    private val blinkRunnable = object : Runnable {
        override fun run() {
            blink()
            h.postDelayed(this, 3200L + rnd.nextInt(3800))
        }
    }

    private val motionRunnable = object : Runnable {
        override fun run() {
            if (screenOn && prefs.motion && !prefs.lowPower && chat == null && bubble == null) startWalk()
            h.postDelayed(this, 40_000L + rnd.nextInt(70_000))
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
                Intent.ACTION_USER_PRESENT -> if (prefs.chatter) {
                    sayPair(Lines.welcomeBack(), "greet")
                    h.postDelayed({ startWave() }, 600)
                }
                Intent.ACTION_BATTERY_LOW -> sayPair(Lines.batteryLow())
                Intent.ACTION_POWER_CONNECTED -> sayPair(Lines.charging())
                Intent.ACTION_HEADSET_PLUG -> if (prefs.chatter && i.hasExtra("state") && !isInitialStickyBroadcast) {
                    sayPair(Lines.headphones(i.getIntExtra("state", 0) == 1))
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientation(newConfig.orientation)
    }

    /** In landscape (videos, games) she hides so she never covers anything. */
    private fun applyOrientation(orientation: Int) {
        val hide = prefs.hideLandscape && orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (hide == hiddenByRotation) return
        hiddenByRotation = hide
        if (hide) {
            cancelClip()
            voiceBox?.stop()
            hideBubble()
            mascot?.visibility = View.GONE
        } else {
            mascot?.visibility = View.VISIBLE
            h.postDelayed({ snapToEdge() }, 200)
        }
    }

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
            addAction(Intent.ACTION_HEADSET_PLUG)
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
            ai.syncMemory()
            h.removeCallbacks(idleRunnable)
            h.removeCallbacks(ambientRunnable)
            h.removeCallbacks(outfitRunnable)
            h.removeCallbacks(motionRunnable)
            h.postDelayed(motionRunnable, 30_000L)
            h.removeCallbacks(blinkRunnable)
            h.postDelayed(blinkRunnable, 2500L)
            h.postDelayed(idleRunnable, 60_000L)
            h.postDelayed(ambientRunnable, 15_000L)
            h.postDelayed(outfitRunnable, 5 * 60_000L)
            sayPair(Lines.start(), "greet")
            h.postDelayed({ startWave() }, 700)
        }
        when (intent?.action) {
            ACTION_WALK -> h.postDelayed({ startWalk() }, 300)
            ACTION_WAVE -> h.postDelayed({ startWave() }, 300)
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
        voiceBox?.shutdown()
        voiceBox = null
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
        voiceBox?.stop()
        stopListening()
        cancelClip()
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

    private fun loadCurrent(hpx: Int): Bitmap? {
        if (prefs.mode == "bust") return pack.bust(emotion, hpx)
        val id = currentOutfitId()
        if (poseIdx >= 0) {
            val p = pack.clipFrame(id, "tsundere", poseIdx, hpx)
            if (p != null) return p
        }
        return pack.outfit(id, hpx)
    }

    /** Full-body pose (one of the 8 tsundere frames) that fits the emotion, or -1 for the plain standing picture. */
    private fun pickPose(e: Emotion): Int {
        if (!prefs.motion || prefs.mode != "full") return -1
        val options = when (e) {
            Emotion.TEASING -> intArrayOf(0)
            Emotion.ANGRY -> intArrayOf(1, 6)
            Emotion.ANNOYED -> intArrayOf(2, 5)
            Emotion.SURPRISED, Emotion.CONFUSED -> intArrayOf(3)
            Emotion.SHY, Emotion.EMBARRASSED -> intArrayOf(4)
            Emotion.HAPPY, Emotion.GENTLE_SMILE, Emotion.LAUGHING -> intArrayOf(7)
            else -> return -1
        }
        val i = options[rnd.nextInt(options.size)]
        return if (i < pack.clipCount(currentOutfitId(), "tsundere")) i else -1
    }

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
            applyOrientation(resources.configuration.orientation)
        } catch (e: Exception) {
            stopSelf()
        }
    }

    private fun removeMascot() {
        mascot?.let { try { wm.removeView(it) } catch (e: Exception) { /* not attached */ } }
        mascot = null
        mascotLp = null
    }

    /** Resizes the window around the character: keeps a screen edge if it sits on one, else keeps the centre. */
    private fun resizeWindow(newW: Int) {
        val m = mascot ?: return
        val lp = mascotLp ?: return
        if (newW == lp.width) return
        val (sw, _) = screen()
        val maxX = (sw - newW).coerceAtLeast(0)
        val nx = when {
            lp.x <= 2 -> 0
            lp.x + lp.width >= sw - 2 -> maxX
            else -> lp.x + (lp.width - newW) / 2
        }
        lp.x = nx.coerceIn(0, maxX)
        lp.width = newW
        try { wm.updateViewLayout(m, lp) } catch (e: Exception) { /* detached */ }
        positionBubble()
    }

    /** Swaps the picture; resizes the window when the new picture has a different width. */
    /** A quick blink: swaps in the closed-eyes picture for a moment. Only while she stands still. */
    private fun blink() {
        val m = mascot ?: return
        if (prefs.mode != "full" || poseIdx >= 0 || clipAnim != null || !screenOn || hiddenByRotation) return
        val b = pack.outfitBlink(currentOutfitId(), charHeightPx()) ?: return
        m.setImage(b, false)
        h.postDelayed({ if (clipAnim == null) applyImage(false) }, 140)
        if (rnd.nextInt(100) < 15) h.postDelayed({ blink() }, 330)
    }

    private fun applyImage(animate: Boolean) {
        val m = mascot ?: return
        if (clipAnim != null) return   // an animation owns the picture until it ends
        val b = loadCurrent(charHeightPx()) ?: return
        resizeWindow(b.width + dp(20))
        m.setImage(b, animate)
    }

    private fun onPrefsChanged() {
        cancelClip()
        if (!prefs.motion) poseIdx = -1
        if (!prefs.enabled) {
            stopSelf()
            return
        }
        val m = mascot ?: return
        applyOrientation(resources.configuration.orientation)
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
            cancelClip()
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
            val now = SystemClock.uptimeMillis()
            if (now - lastTapAt > 6000) tapStreak = 0
            lastTapAt = now
            tapStreak++
            if (tapStreak <= 3) prefs.addAffection(1)
            val level = prefs.closeness()
            val head = (mascot?.tapFrac ?: 0.5f) < 0.3f
            val pair = when {
                tapStreak >= 6 -> Lines.tapSpam()
                head -> Lines.tapHead(level)
                else -> Lines.tapBody(level)
            }
            sayPair(pair, "tap")
            if (tapStreak < 6 && rnd.nextInt(4) == 0) h.postDelayed({ startWave() }, 250)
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

    private fun voice(): Voice {
        voiceBox?.let { return it }
        val v = Voice(this, prefs)
        v.onSpeaking = { speaking -> mascot?.talking = speaking }
        voiceBox = v
        return v
    }

    /** [clip]: situation name for the user's own voice clips (greet, tap...); the emotion name is the fallback. */
    private fun sayPair(p: Pair<Emotion, String>, clip: String? = null) = say(p.first, p.second, clip = clip, clipChance = 70)

    private fun say(
        e: Emotion, text: String, persist: Boolean = false,
        clip: String? = null, clipChance: Int = 100
    ) {
        val m = mascot ?: return
        if (hiddenByRotation) return
        voiceBox?.stop()
        cancelClip()
        emotion = e
        poseIdx = pickPose(e)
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

        if (!persist) {
            if (prefs.voiceDir.isNotBlank() && rnd.nextInt(100) < clipChance) {
                voice().playFor(clipKeys(e, clip))
            }
        }
    }

    /** Which clip names fit this moment: greetings only use greet clips; a tap uses the emotion of the line, then tap/neutral. */
    private fun clipKeys(e: Emotion, clip: String?): List<String> {
        if (clip == "greet") return listOf("greet")
        val byEmotion = when (e) {
            Emotion.ANGRY -> listOf("angry")
            Emotion.ANNOYED -> listOf("annoyed", "angry")
            Emotion.TEASING, Emotion.LAUGHING -> listOf("teasing")
            Emotion.CURIOUS, Emotion.CONFUSED, Emotion.THINKING, Emotion.SURPRISED -> listOf("curious")
            Emotion.NEUTRAL -> listOf("neutral")
            else -> emptyList()
        }
        return if (clip == "tap") byEmotion + listOf("tap", "neutral") else byEmotion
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

    // ---------------------------------------------------------------- body motion (walk / wave)

    private fun motionOk(clip: String): Boolean =
        prefs.motion && prefs.mode == "full" && !hiddenByRotation && screenOn && chat == null && clipAnim == null &&
            pack.clipCount(currentOutfitId(), clip) > 1

    /** Walks a short way along the screen (frames face right; mirrored when going left). */
    private fun startWalk() {
        if (!motionOk("walk")) return
        val outfit = currentOutfitId()
        val hpx = charHeightPx()
        val token = ++clipToken
        Thread {
            val frames = pack.clipFrames(outfit, "walk", hpx)
            h.post {
                if (token != clipToken || clipAnim != null || frames.isEmpty()) return@post
                val lp = mascotLp ?: return@post
                val (sw, _) = screen()
                val maxX = (sw - (frames[0].width + dp(20))).coerceAtLeast(0)
                val goRight = when {
                    lp.x < maxX * 3 / 10 -> true
                    lp.x > maxX * 7 / 10 -> false
                    else -> rnd.nextBoolean()
                }
                val n = frames.size
                val loop = pack.clipLoops(outfit, "walk")
                val period = if (loop) n else 2 * (n - 1)
                val cycleSec = 0.9f                              // one full step cycle
                val fps = (period / cycleSec).coerceIn(4f, 12f)
                val speed = hpx * 0.5f / cycleSec                // px per second
                val seconds = 1.5f + rnd.nextFloat() * 2.5f
                val dist = (speed * seconds).roundToInt()
                playClip(frames, fps, (seconds * 1000).toLong(), if (goRight) dist else -dist, loop)
            }
        }.start()
    }

    private fun startWave() {
        if (!motionOk("wave")) return
        val outfit = currentOutfitId()
        val hpx = charHeightPx()
        val token = ++clipToken
        Thread {
            val frames = pack.clipFrames(outfit, "wave", hpx)
            h.post {
                if (token != clipToken || clipAnim != null || frames.isEmpty()) return@post
                val period = 2 * (frames.size - 1)
                playClip(frames, 8f, (2000L * period / 8L).coerceAtLeast(1500L), 0, false)
            }
        }.start()
    }

    /** Plays [frames] (wrapping around if [loop], else back and forth). [move] > 0 walks right, < 0 walks left, 0 stays put. */
    private fun playClip(frames: List<Bitmap>, fps: Float, durationMs: Long, move: Int, loop: Boolean) {
        val m = mascot ?: return
        val lp = mascotLp ?: return
        if (frames.isEmpty()) return
        snapAnim?.cancel()
        resizeWindow(frames[0].width + dp(20))
        val (sw, _) = screen()
        val startX = lp.x
        val targetX = if (move == 0) startX else (startX + move).coerceIn(0, (sw - lp.width).coerceAtLeast(0))
        m.flip = targetX < startX
        m.swayAmount = 0.004f
        m.bobPx = if (move != 0) dp(2).toFloat() else 0f
        m.setImage(frames[0], false)

        val n = frames.size
        val period = if (loop) n else if (n > 1) 2 * (n - 1) else 1
        var shown = 0
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = durationMs
        a.interpolator = LinearInterpolator()
        a.addUpdateListener { va ->
            val step = ((va.currentPlayTime * fps / 1000f).toInt()) % period
            val idx = if (loop || step < n) step else period - step
            if (idx != shown) {
                shown = idx
                m.setImage(frames[idx], false)
            }
            if (targetX != startX) {
                lp.x = startX + ((targetX - startX) * va.animatedFraction).toInt()
                try { wm.updateViewLayout(m, lp) } catch (e: Exception) { /* detached */ }
                positionBubble()
            }
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (clipAnim === a) endClip()
            }
        })
        clipAnim = a
        a.start()
    }

    /** Back to the standing picture (called when an animation ends or is interrupted). */
    private fun endClip() {
        clipAnim = null
        val m = mascot ?: return
        m.flip = false
        m.bobPx = 0f
        m.swayAmount = if (prefs.mode == "bust") 0.02f else 0.014f
        applyImage(false)
        mascotLp?.let {
            prefs.posX = it.x
            prefs.posY = it.y
        }
    }

    private fun cancelClip() {
        clipToken++
        val a = clipAnim ?: return
        clipAnim = null
        a.cancel()
        endClip()
    }

    // ---------------------------------------------------------------- chat

    private fun openChat() {
        if (chat != null) return
        cancelClip()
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
        val mic = TextView(this).apply {
            text = "🎤"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        root.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(mic)
        root.addView(send)

        val submit = {
            val t = input.text.toString().trim()
            closeChat()
            if (t.isNotEmpty()) ask(t)
        }
        send.setOnClickListener { submit() }
        mic.setOnClickListener {
            if (recognizer != null) stopListening(mic) else startListening(input, mic, submit)
        }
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

    /** Voice input with the phone's speech recognizer (Arabic). Needs the microphone permission from the settings screen. */
    private fun startListening(input: EditText, mic: TextView, submit: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            input.hint = "فعّل صلاحية الميكروفون من إعدادات التطبيق أول"
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            input.hint = "جوالك ما فيه خدمة تعرّف على الصوت (بدون خدمات جوجل). اكتب بالكيبورد"
            return
        }
        voiceBox?.stop()
        val sr = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                mic.text = "⏺"
                input.hint = "أسمعك..."
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!t.isNullOrBlank()) input.setText(t)
            }

            override fun onResults(results: Bundle?) {
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                stopListening(mic)
                if (!t.isNullOrBlank()) {
                    input.setText(t)
                    submit()
                } else {
                    input.hint = "ما سمعتك، جرّب مرة ثانية"
                }
            }

            override fun onError(error: Int) {
                stopListening(mic)
                input.hint = "ما سمعتك، جرّب مرة ثانية"
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-IQ")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        try {
            sr.startListening(i)
        } catch (e: Exception) {
            stopListening(mic)
        }
    }

    private fun stopListening(mic: TextView? = null) {
        val sr = recognizer ?: return
        recognizer = null
        try { sr.cancel() } catch (e: Exception) { /* not running */ }
        try { sr.destroy() } catch (e: Exception) { /* already destroyed */ }
        mic?.text = "🎤"
    }

    private fun closeChat() {
        stopListening()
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
                prefs.addAffection(3)
                prefs.markChatToday()
                say(r.emotion, r.text, clipChance = 35)
                r.remember?.let { ai.remember(it) }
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
