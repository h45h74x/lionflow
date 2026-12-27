package no.lionflow.app.car

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.car.app.CarContext
import androidx.car.app.media.CarAudioRecord
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * Speech from the car's own microphone, recognised in the language of the country the car is in
 * (Norwegian in Norway, Swedish in Sweden, …: see [Spoken]). Needs Android 13 and a car that lets apps record.
 *
 * Android Auto's own microphone in the search field listens in the phone's language, which an app can't change.
 */
internal object CarVoice {
    fun possible(ctx: CarContext): Boolean = Build.VERSION.SDK_INT >= 33 &&
        try { ctx.carAppApiLevel >= 5 && SpeechRecognizer.isRecognitionAvailable(ctx) } catch (_: Exception) { false }

    fun allowed(ctx: CarContext): Boolean = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Asks for the microphone, on the phone. */
    fun ask(ctx: CarContext, then: (Boolean) -> Unit) = try {
        ctx.requestPermissions(listOf(Manifest.permission.RECORD_AUDIO)) { granted, _ -> then(Manifest.permission.RECORD_AUDIO in granted) }
    } catch (_: Exception) { then(false) }

    /**
     * Listens once. [heard] gets what was said, the best guess first, or nothing when it wasn't understood. What this
     * returns stops the listening, without an answer.
     */
    fun listen(ctx: CarContext, lang: String, log: (String) -> Unit, heard: (List<String>) -> Unit): () -> Unit {
        val ear = Ear(ctx, lang, log, heard)
        ear.start()
        return { ear.close() }
    }

    /** One time of listening. Everything but the two sound threads runs on the main thread. */
    private class Ear(private val ctx: CarContext, private val lang: String, private val log: (String) -> Unit, private val heard: (List<String>) -> Unit) {
        private val main = Handler(Looper.getMainLooper())
        private val audio = ctx.getSystemService(AudioManager::class.java)
        /** Music and spoken directions are quiet while the driver talks. */
        private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
        private var rec: CarAudioRecord? = null
        private var recognizer: SpeechRecognizer? = null
        private var reading: ParcelFileDescriptor? = null

        /** All the sound so far, so another speech service can be given the same words when the first one can't help. */
        private val lock = Object()
        private val sound = ByteArrayOutputStream()
        private var loudest = 0
        @Volatile private var recording = false
        @Volatile private var closed = false

        private val services = ArrayDeque<ComponentName?>()
        @Volatile private var turn = 0
        private var partly: List<String> = emptyList()

        @android.annotation.SuppressLint("MissingPermission")
        fun start() {
            // The phone's chosen speech service first, then any other it has.
            services.addLast(null)
            services.addAll(try {
                ctx.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0).map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }.take(2)
            } catch (_: Exception) { emptyList() })
            try {
                audio?.requestAudioFocus(focus)
                rec = CarAudioRecord.create(ctx).also { it.startRecording() }
            } catch (e: Exception) { log("voice search: no sound from the car (${e.javaClass.simpleName}: ${e.message})"); done(emptyList()); return }
            recording = true
            Thread({ record() }, "LionFlowEar").start()
            main.postDelayed({ hush() }, TALK_MS)
            main.postDelayed({ if (!closed) { log("voice search $lang: no answer in time"); done(partly) } }, TALK_MS + ANSWER_MS)
            next()
        }

        private fun record() {
            val buf = ByteArray(CarAudioRecord.AUDIO_CONTENT_BUFFER_SIZE)
            try {
                while (recording) {
                    val n = rec?.read(buf, 0, buf.size) ?: -1
                    if (n < 0) break
                    synchronized(lock) {
                        sound.write(buf, 0, n)
                        var i = 0
                        while (i + 1 < n) { loudest = maxOf(loudest, abs((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF))); i += 2 }
                        lock.notifyAll()
                    }
                }
            } catch (_: Exception) { }
            recording = false
            synchronized(lock) { lock.notifyAll() }
        }

        /** The driver has finished talking: the speech service gets the rest of the sound and then the end of it. */
        private fun hush() {
            if (!recording) return
            recording = false
            try { rec?.stopRecording() } catch (_: Exception) { }
            synchronized(lock) { lock.notifyAll() }
        }

        /** Gives the sound, from the start, to the next speech service. */
        private fun next() {
            if (closed) return
            drop()
            if (services.isEmpty()) { done(partly); return }
            val service = services.removeFirst()
            val mine = ++turn
            try {
                val pipe = ParcelFileDescriptor.createPipe()
                reading = pipe[0]
                Thread({ feed(pipe[1], mine) }, "LionFlowEarFeed").start()
                val sr = if (service == null) SpeechRecognizer.createSpeechRecognizer(ctx) else SpeechRecognizer.createSpeechRecognizer(ctx, service)
                recognizer = sr
                sr.setRecognitionListener(Answers(mine, service))
                sr.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000))
            } catch (e: Exception) {
                log("voice search $lang: ${service?.packageName ?: "the phone's speech service"} didn't start (${e.javaClass.simpleName}: ${e.message})")
                main.post { if (mine == turn) next() }
            }
        }

        private fun feed(to: ParcelFileDescriptor, mine: Int) {
            var at = 0
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(to).use { out ->
                    while (!closed && mine == turn) {
                        val more = synchronized(lock) {
                            if (sound.size() == at && recording) lock.wait(500)
                            if (sound.size() > at) sound.toByteArray().copyOfRange(at, sound.size()) else null
                        }
                        if (more != null) { out.write(more); at += more.size } else if (!recording) break
                    }
                }
            } catch (_: Exception) { }
        }

        private inner class Answers(private val mine: Int, private val service: ComponentName?) : RecognitionListener {
            private fun words(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().filter { it.isNotBlank() }

            override fun onResults(results: Bundle?) {
                if (closed || mine != turn) return
                val w = words(results).ifEmpty { partly }
                log("voice search $lang: ${if (w.isEmpty()) "nothing understood" else "heard, ${w.size} guesses"} (${service?.packageName ?: "the phone's speech service"})")
                done(w)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (closed || mine != turn) return
                words(partialResults).takeIf { it.isNotEmpty() }?.let { partly = it }
            }

            override fun onError(error: Int) {
                if (closed || mine != turn) return
                val loud = synchronized(lock) { loudest }
                log("voice search $lang: error $error, sound level $loud (${service?.packageName ?: "the phone's speech service"})")
                val silent = error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH
                // Nobody spoke, or some of it was understood: no other service would do better.
                if (partly.isNotEmpty() || (silent && loud < LOUD)) done(partly) else next()
            }

            override fun onEndOfSpeech() { if (!closed && mine == turn) hush() }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        }

        private fun drop() {
            try { recognizer?.destroy() } catch (_: Exception) { }
            recognizer = null
            try { reading?.close() } catch (_: Exception) { }
            reading = null
        }

        private fun done(words: List<String>) {
            if (closed) return
            close()
            // Never answers before listen() has returned.
            main.post { heard(words) }
        }

        fun close() {
            if (closed) return
            hush()
            closed = true; turn++
            main.removeCallbacksAndMessages(null)
            synchronized(lock) { lock.notifyAll() }
            drop()
            try { audio?.abandonAudioFocusRequest(focus) } catch (_: Exception) { }
        }
    }

    /** How long there is to talk, and to wait for the answer after that. */
    private const val TALK_MS = 9000L
    private const val ANSWER_MS = 6000L
    /** Sound under this (of 32,768) is the car, not somebody talking. */
    private const val LOUD = 1500
}
