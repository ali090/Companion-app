package com.ali.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Loads the character from assets/character/.
 *  - busts/<emotion key>.webp  : 16 face expressions (same framing, so they cross-fade cleanly)
 *  - outfits/outfit_NN_name.webp : full-body images listed in pack.json
 * To use a different character, replace the files and edit pack.json. No code changes needed.
 */
class CharacterPack(private val context: Context) {
    data class Outfit(val id: String, val label: String, val file: String, val blink: String? = null)

    /** One animation of one outfit: frame files plus the canvas/figure height ratio. */
    private class Clip(val frames: List<String>, val ratio: Float, val loop: Boolean)

    val outfits = ArrayList<Outfit>()
    private val clips = HashMap<String, Clip>()

    private val cache = object : LruCache<String, Bitmap>(40 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    init {
        try {
            val text = context.assets.open("character/pack.json").bufferedReader().use { it.readText() }
            val arr = JSONObject(text).getJSONArray("outfits")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                outfits.add(Outfit(o.getString("id"), o.optString("label", o.getString("id")), o.getString("file"), o.optString("blink", "").ifEmpty { null }))
            }
        } catch (e: Exception) {
            // keep going with an empty outfit list; bust mode still works
        }
        // optional animation frames (assets/character/clips.json, made by tools/build_clips.py)
        try {
            val text = context.assets.open("character/clips.json").bufferedReader().use { it.readText() }
            val root = JSONObject(text)
            for (outfit in root.keys()) {
                val per = root.getJSONObject(outfit)
                for (clip in per.keys()) {
                    val c = per.getJSONObject(clip)
                    val arr = c.getJSONArray("frames")
                    val list = ArrayList<String>()
                    for (i in 0 until arr.length()) list.add(arr.getString(i))
                    val ratio = c.getInt("h").toFloat() / c.getInt("figure_h").toFloat()
                    if (list.isNotEmpty()) clips["$outfit/$clip"] = Clip(list, ratio, c.optString("mode", "pingpong") == "loop")
                }
            }
        } catch (e: Exception) {
            // no clips: the mascot simply stays a still picture
        }
    }

    /** true: play frames 0..n-1 and wrap around; false: play forward then backward. */
    fun clipLoops(outfit: String, clip: String): Boolean = clips["$outfit/$clip"]?.loop ?: false

    fun clipCount(outfit: String, clip: String): Int = clips["$outfit/$clip"]?.frames?.size ?: 0

    /** Frame [index] of an animation, scaled so the figure itself is [figureHeight] px tall. */
    fun clipFrame(outfit: String, clip: String, index: Int, figureHeight: Int): Bitmap? {
        val c = clips["$outfit/$clip"] ?: return null
        if (index < 0 || index >= c.frames.size) return null
        return load("character/${c.frames[index]}", (figureHeight * c.ratio).roundToInt())
    }

    fun clipFrames(outfit: String, clip: String, figureHeight: Int): List<Bitmap> {
        val out = ArrayList<Bitmap>()
        for (i in 0 until clipCount(outfit, clip)) {
            val b = clipFrame(outfit, clip, i, figureHeight) ?: return emptyList()
            out.add(b)
        }
        return out
    }

    fun outfit(id: String, targetHeight: Int): Bitmap? {
        val o = outfits.firstOrNull { it.id == id } ?: outfits.firstOrNull() ?: return null
        return load("character/${o.file}", targetHeight)
    }

    /** The standing picture with closed eyes (same size as [outfit]); null when the pack has none. */
    fun outfitBlink(id: String, targetHeight: Int): Bitmap? {
        val o = outfits.firstOrNull { it.id == id } ?: outfits.firstOrNull() ?: return null
        val f = o.blink ?: return null
        return load("character/$f", targetHeight)
    }

    fun bust(e: Emotion, targetHeight: Int): Bitmap? = load("character/busts/${e.key}.webp", targetHeight)

    fun label(id: String): String = outfits.firstOrNull { it.id == id }?.label ?: id

    private fun load(path: String, targetHeight: Int): Bitmap? {
        val key = "$path@$targetHeight"
        val hit = cache.get(key)
        if (hit != null) return hit

        val src: Bitmap = try {
            context.assets.open(path).use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            null
        } ?: return null

        val w = (src.width.toFloat() * targetHeight / src.height).roundToInt().coerceAtLeast(1)
        val scaled = if (src.height == targetHeight) src else Bitmap.createScaledBitmap(src, w, targetHeight, true)
        if (scaled !== src) src.recycle()
        cache.put(key, scaled)
        return scaled
    }
}
