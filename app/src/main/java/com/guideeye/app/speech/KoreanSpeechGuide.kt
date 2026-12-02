package com.guideeye.app.speech

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.guideeye.app.R
import com.guideeye.app.fusion.ObjectDirection
import java.util.Locale

class KoreanSpeechGuide(context: Context, private val onStatus: (Int, Boolean) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var closed = false
    private val warningTone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }.getOrNull()
    private val stereo = StereoWarningAudio()
    @Volatile private var hrtf: HrtfRenderer? = null
    private val audioWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var warningId: String? = null
    private var warningDanger = false
    private var sequence = 0L
    private var pendingManual: Pair<Long, String>? = null
    var onRiskVoiceActive: ((Boolean) -> Unit)? = null
    private var riskVoiceId: String? = null
    private var riskVoiceLevel = 0
    private var previousVoiceLanguage: Locale? = null

    /** Speech-only automatic risk cue. DANGER may interrupt CAUTION or SAFE. */
    fun speakRiskLevel(level: com.guideeye.app.fusion.ProjectedRiskEngine.Level,
                       azimuthDegrees: Double? = null): Boolean {
        if (closed || !ready) return false
        val priority = when (level) {
            com.guideeye.app.fusion.ProjectedRiskEngine.Level.DANGER -> 3
            com.guideeye.app.fusion.ProjectedRiskEngine.Level.CAUTION -> 2
            com.guideeye.app.fusion.ProjectedRiskEngine.Level.SAFE -> 1
        }
        if (riskVoiceId != null && priority <= riskVoiceLevel) return false
        val text = when (level) {
            com.guideeye.app.fusion.ProjectedRiskEngine.Level.DANGER -> "Danger"
            com.guideeye.app.fusion.ProjectedRiskEngine.Level.CAUTION -> "Caution"
            com.guideeye.app.fusion.ProjectedRiskEngine.Level.SAFE -> "Safe"
        }
        val tts = engine ?: return false
        val english = tts.isLanguageAvailable(Locale.US)
        if (english < TextToSpeech.LANG_AVAILABLE) {
            android.util.Log.w("ThirdEyeAudio", "English speech unavailable")
            return false
        }
        // Restore Korean after the risk cue has completed; manual guidance stays Korean.
        tts.stop()
        warningId = null
        warningDanger = false
        stereo.stop()
        warningTone?.stopTone()
        val id = "risk-level-${++sequence}"
        riskVoiceId = id
        onRiskVoiceActive?.invoke(true)
        riskVoiceLevel = priority
        previousVoiceLanguage = Locale.KOREAN
        tts.language = Locale.US
        tts.setSpeechRate(1.25f)
        val params = android.os.Bundle()
        // Simple left/right balance for short spoken cues. Not a measured HRTF filter.
        val angle = azimuthDegrees?.takeIf { it.isFinite() } ?: 0.0
        val pan = kotlin.math.sin(Math.toRadians(angle)).coerceIn(-1.0, 1.0).toFloat()
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_PAN, pan)
        val accepted = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) == TextToSpeech.SUCCESS
        if (!accepted) finishRiskVoice(id)
        return accepted
    }

    private fun finishRiskVoice(id: String?) {
        handler.post {
            if (!closed && id != null && riskVoiceId == id) {
                riskVoiceId = null
                onRiskVoiceActive?.invoke(false)
                riskVoiceLevel = 0
                val target = previousVoiceLanguage ?: Locale.KOREAN
                previousVoiceLanguage = null
                engine?.language = target
                engine?.setSpeechRate(1.0f)
                val pending = pendingManual
                pendingManual = null
                if (pending != null && android.os.SystemClock.elapsedRealtime() - pending.first in 0..2000)
                    speak(pending.second)
            }
        }
    }

    fun canSpeakWarning(danger: Boolean): Boolean =
        !closed && (warningId == null || (danger && !warningDanger))

    private fun finishWarning(id: String?) {
        handler.post {
            if (!closed && id != null && id == warningId) {
                stereo.stop()
                warningId = null
                warningDanger = false
                val pending = pendingManual
                pendingManual = null
                if (pending != null && android.os.SystemClock.elapsedRealtime()-pending.first in 0..2000)
                    speak(pending.second)
            }
        }
    }

    init {
        val appContext = context.applicationContext
        audioWorker.execute { hrtf = HrirAssetLoader.load(appContext) }
        engine = TextToSpeech(context.applicationContext) { result ->
            // Post so the engine field is assigned even if initialization completes immediately.
            handler.post {
                if (!closed) {
                    val support = if (result == TextToSpeech.SUCCESS)
                        engine?.setLanguage(Locale.KOREAN) else null
                    ready = support != null && support >= TextToSpeech.LANG_AVAILABLE
                    onStatus(if (ready) R.string.tts_ready else R.string.tts_unavailable, ready)
                }
            }
        }
        engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { if (id != "button-label") report(R.string.tts_speaking) }
            override fun onDone(id: String?) { finishRiskVoice(id); finishWarning(id); if (id != "button-label") report(R.string.tts_done) }
            override fun onStop(id: String?, interrupted: Boolean) { finishRiskVoice(id); finishWarning(id) }
            @Deprecated("Required by Android API")
            override fun onError(id: String?) { finishRiskVoice(id); finishWarning(id); report(R.string.tts_error) }
            override fun onError(id: String?, code: Int) { finishRiskVoice(id); finishWarning(id); report(R.string.tts_error) }
        })
    }

    private fun report(message: Int) {
        handler.post { if (!closed) onStatus(message, ready) }
    }

    fun speak(message: String): Boolean {
        if (!ready || closed || warningId != null || riskVoiceId != null) return false
        val accepted = engine?.speak(message, TextToSpeech.QUEUE_ADD, null, "guideeye-test") == TextToSpeech.SUCCESS
        if (!accepted) report(R.string.tts_error)
        return accepted
    }

    fun speakManual(message: String): Boolean {
        if (!ready || closed) return false
        if (warningId != null || riskVoiceId != null) {
            pendingManual = android.os.SystemClock.elapsedRealtime() to message
            return true
        }
        return speak(message)
    }

    /** Warnings preempt ordinary speech; only danger may interrupt caution. */
    fun speakWarning(message: String, danger: Boolean = true,
                     direction: ObjectDirection.Direction? = null): Boolean {
        if (!canSpeakWarning(danger)) return false
        val id = "obstacle-warning-${++sequence}"
        warningId = id
        warningDanger = danger
        val durationMs = StereoWarningAudio.durationMs(danger)
        engine?.stop()
        stereo.stop()
        warningTone?.stopTone()
        val renderer = hrtf
        // Render away from the UI thread; discard superseded or stopped warnings.
        audioWorker.execute {
            val binaural = if (renderer != null && direction != null)
                runCatching { renderer.render(danger, direction.azimuthDegrees, direction.elevationDegrees) }.getOrNull()
            else null
            val pcm = binaural ?: StereoWarningAudio.render(danger, direction?.azimuthDegrees)
            handler.post {
                if (!closed && warningId == id) {
                    val spatial = binaural != null && stereo.playPcm(pcm)
                    val panned = !spatial && stereo.play(danger, direction?.azimuthDegrees)
                    if (spatial || panned) {
                        val frames = if (spatial) pcm.size / 2 else StereoWarningAudio.SAMPLE_RATE * durationMs / 1000
                        android.util.Log.d("ThirdEyeAudio", "mode=${if (spatial) "HRTF" else "PAN"}, direction=$direction")
                        handler.postDelayed({ finishWarning(id) },
                            (frames * 1000L + StereoWarningAudio.SAMPLE_RATE - 1) / StereoWarningAudio.SAMPLE_RATE + 100)
                    } else {
                        val played = runCatching {
                            warningTone?.startTone(ToneGenerator.TONE_DTMF_9, durationMs) == true
                        }.getOrDefault(false)
                        if (played) handler.postDelayed({ finishWarning(id) }, durationMs.toLong())
                        else if (engine?.speak(message, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
                            finishWarning(id)
                            report(R.string.tts_error)
                        }
                    }
                }
            }
        }
        return true
    }

    /** Each new contact replaces any previous label; it never executes the button action. */
    fun announceButton(name: String) {
        if (ready && !closed && warningId == null && riskVoiceId == null) {
            if (engine?.speak(name, TextToSpeech.QUEUE_FLUSH, null, "button-label") != TextToSpeech.SUCCESS) {
                report(R.string.tts_error)
            }
        }
    }

    fun stop() { warningId = null; warningDanger = false; riskVoiceId = null; onRiskVoiceActive?.invoke(false); riskVoiceLevel = 0; pendingManual = null; stereo.stop(); warningTone?.stopTone(); engine?.stop(); engine?.language = Locale.KOREAN; engine?.setSpeechRate(1.0f) }
    fun close() {
        closed = true
        ready = false
        handler.removeCallbacksAndMessages(null)
        engine?.stop()
        audioWorker.shutdownNow()
        stereo.close()
        warningTone?.release()
        engine?.shutdown()
        engine = null
    }
}
