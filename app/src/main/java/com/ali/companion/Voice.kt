package com.ali.companion

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import java.util.Locale
import java.util.Random

/**
 * Two ways to give the mascot a voice, both without any library:
 *  - [playFor]: short clips from a folder the user chose (their own audio files, never bundled in the app).
 *    A file is used for a situation when its name starts with the situation key, e.g. angry_1.ogg, tap_2.mp3.
 */
class Voice(private val context: Context, private val prefs: Prefs) {
    var onSpeaking: ((Boolean) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val rnd = Random()

    private var player: MediaPlayer? = null
    private var index: Map<String, List<Uri>> = emptyMap()
    private var indexedDir = ""

    // ------------------------------------------------------------ the user's own clips

    private var lastPlayed: Uri? = null

    /**
     * Plays a random clip from the pool of all clips whose key is in [keys]. Never repeats the clip that
     * just played: if that is the only candidate, nothing is played. Returns false when nothing was played.
     */
    fun playFor(keys: List<String>): Boolean {
        if (prefs.voiceDir.isBlank()) return false
        reindex()
        val pool = ArrayList<Uri>()
        for (k in keys.distinct()) index[k.lowercase(Locale.ROOT)]?.let { pool.addAll(it) }
        pool.remove(lastPlayed)
        if (pool.isEmpty()) return false
        val pick = pool[rnd.nextInt(pool.size)]
        lastPlayed = pick
        play(pick)
        return true
    }

    /** Names of the situations that have at least one clip (for the settings screen). */
    fun packKeys(): List<String> {
        reindex()
        return index.keys.sorted()
    }

    private fun reindex() {
        val dir = prefs.voiceDir
        if (dir == indexedDir) return
        indexedDir = dir
        val map = HashMap<String, MutableList<Uri>>()
        try {
            val tree = Uri.parse(dir)
            val docId = DocumentsContract.getTreeDocumentId(tree)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            context.contentResolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    val lower = name.lowercase(Locale.ROOT)
                    val isAudio = mime.startsWith("audio") || AUDIO_EXT.any { lower.endsWith(it) }
                    if (!isAudio) continue
                    val key = lower.substringBeforeLast('.').replace(Regex("[_\\- ]?\\d+$"), "")
                    if (key.isEmpty()) continue
                    map.getOrPut(key) { ArrayList() }.add(DocumentsContract.buildDocumentUriUsingTree(tree, id))
                }
            }
        } catch (e: Exception) {
            // folder gone or permission lost: no clips
        }
        index = map
    }

    private fun play(uri: Uri) {
        stopAudio()
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(context.applicationContext, uri)
            mp.setOnPreparedListener {
                it.start()
                onSpeaking?.invoke(true)
            }
            mp.setOnCompletionListener {
                stopAudio()
                onSpeaking?.invoke(false)
            }
            mp.setOnErrorListener { _, _, _ ->
                stopAudio()
                onSpeaking?.invoke(false)
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (e: Exception) {
            stopAudio()
        }
    }

    private fun stopAudio() {
        val p = player ?: return
        player = null
        try {
            p.stop()
        } catch (e: Exception) {
            // not started yet
        }
        try {
            p.release()
        } catch (e: Exception) {
            // already released
        }
    }

    // ------------------------------------------------------------ lifecycle

    fun stop() {
        stopAudio()
        onSpeaking?.invoke(false)
    }

    fun shutdown() {
        stop()
    }

    companion object {
        private val AUDIO_EXT = listOf(".ogg", ".mp3", ".wav", ".m4a", ".aac", ".opus", ".flac")
    }
}
