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
    data class Outfit(val id: String, val label: String, val file: String)

    val outfits = ArrayList<Outfit>()

    private val cache = object : LruCache<String, Bitmap>(40 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    init {
        try {
            val text = context.assets.open("character/pack.json").bufferedReader().use { it.readText() }
            val arr = JSONObject(text).getJSONArray("outfits")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                outfits.add(Outfit(o.getString("id"), o.optString("label", o.getString("id")), o.getString("file")))
            }
        } catch (e: Exception) {
            // keep going with an empty outfit list; bust mode still works
        }
    }

    fun outfit(id: String, targetHeight: Int): Bitmap? {
        val o = outfits.firstOrNull { it.id == id } ?: outfits.firstOrNull() ?: return null
        return load("character/${o.file}", targetHeight)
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
