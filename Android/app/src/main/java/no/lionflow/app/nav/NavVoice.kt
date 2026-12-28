package no.lionflow.app.nav

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

/**
 * The voice that gives the directions, with the phone's own speech. It uses the navigation sound channel, so
 * Android Auto plays it over the car's speakers and turns the music down while it speaks.
 */
internal class NavVoice(ctx: Context, /** The language asked for. */ val wanted: String, /** Spoken when the phone has no voice for [wanted]. */ private val other: String, private val log: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = ctx.applicationContext.getSystemService(AudioManager::class.java)
    private val how = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(how).setOnAudioFocusChangeListener { }.build()
    private var tts: TextToSpeech? = null
    private var ready = false
    private var closed = false
    private var waiting: String? = null
    private var number = 0

    /** The language it speaks: the one asked for, else [other], else English. */
    var lang: String = wanted
        private set

    init {
        tts = try {
            TextToSpeech(ctx.applicationContext) { status -> main.post { started(status) } }
        } catch (e: Exception) { log("voice: ${e.message}"); null }
    }

    private fun started(status: Int) {
        val t = tts ?: return
        if (closed) return
        if (status != TextToSpeech.SUCCESS) { log("voice: the phone has no speech engine ($status)"); return }
        try {
            lang = listOf(wanted, other).firstOrNull { t.setLanguage(NavWords.of(it).locale) >= TextToSpeech.LANG_AVAILABLE }
                ?: "en".also { t.setLanguage(NavWords.of(it).locale) }
            if (lang != wanted) log("voice: no voice for $wanted on this phone, $lang is used")
            t.setAudioAttributes(how)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { main.post { quiet(id) } }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { main.post { quiet(id) } }
                override fun onStop(id: String?, interrupted: Boolean) { main.post { quiet(id) } }
            })
            ready = true
            waiting?.let { waiting = null; say(it) }
        } catch (e: Exception) { log("voice: ${e.message}") }
    }

    /** Says [text] now, in place of anything still being said (which is about something already passed). */
    fun say(text: String) {
        if (closed || text.isBlank()) return
        val t = tts ?: return
        if (!ready) { waiting = text; return }
        try {
            audio?.requestAudioFocus(focus)
            number++
            t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nav$number")
        } catch (e: Exception) { log("voice: ${e.message}") }
    }

    /** The music gets its volume back once the last thing asked for has been said. */
    private fun quiet(id: String?) { if (id == "nav$number") try { audio?.abandonAudioFocusRequest(focus) } catch (_: Exception) { } }

    fun hush() { waiting = null; try { tts?.stop() } catch (_: Exception) { }; quiet("nav$number") }

    fun close() {
        if (closed) return
        closed = true
        hush()
        try { tts?.shutdown() } catch (_: Exception) { }
        tts = null
    }
}
