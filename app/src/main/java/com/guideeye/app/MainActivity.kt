package com.guideeye.app

import android.app.Activity
import android.media.AudioManager
import com.guideeye.app.audio.RadarScanController
import com.guideeye.app.audio.TofProjection
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.guideeye.app.accessibility.ButtonTouchFeedback
import com.guideeye.app.speech.KoreanSpeechGuide
import com.guideeye.app.vision.ExternalVisionController
import com.guideeye.app.vision.YoloXDetector
import com.guideeye.app.fusion.ApproachingObjectDanger
import com.guideeye.app.fusion.ObjectDirection
import com.guideeye.app.fusion.IndependentTofRiskEngine
import com.guideeye.app.fusion.TofApproachTracker
import android.os.SystemClock
import com.guideeye.app.fusion.TofOrientationSettings
import com.guideeye.app.fusion.ProjectedCellAssociator
import com.guideeye.app.fusion.ProjectedObjectDistance
import com.guideeye.app.fusion.ProjectedRangeTracker
import com.guideeye.app.usb.TofGridFrame
import com.guideeye.app.vision.TwoStageObjectTracker

/** User entry screen: no scrolling, Mock values, or USB debugging controls. */
class MainActivity : Activity() {
    private lateinit var speech: KoreanSpeechGuide
    private lateinit var spatialAudio: RadarScanController
    private var foreground = false
    private var ready = false
    private var voiceUnavailable = false
    private var introAnnounced = false
    private var paused = false
    private lateinit var vision: ExternalVisionController
    private var usbState = R.string.usb_idle
    private var cameraStatus = R.string.external_disconnected
    private val riskEngine = com.guideeye.app.fusion.ProjectedRiskEngine()
    private var lastSpokenRisk: com.guideeye.app.fusion.ProjectedRiskEngine.Level? = null
    private var lastSpokenAt = -1L
    private var pendingLowerRisk: com.guideeye.app.fusion.ProjectedRiskEngine.Level? = null
    private var pendingLowerSince = -1L
    private var latestTofLevel: com.guideeye.app.fusion.ProjectedRiskEngine.Level? = null
    private var latestTofAt = -1L
    private var latestTofDirection: ObjectDirection.Direction? = null
    private var latestCameraLevel: com.guideeye.app.fusion.ProjectedRiskEngine.Level? = null
    private var latestCameraAt = -1L
    private var latestCameraDirection: ObjectDirection.Direction? = null
    private val approachTracker = TofApproachTracker()
    private val tofRiskEngine = IndependentTofRiskEngine()

    private var orientation = TofOrientationSettings()
    private var fusionGrid: TofGridFrame? = null
    private val fusionTracker = ProjectedRangeTracker()
    private var fusionAt = -1L

    private fun resetFusion() {
        fusionGrid = null
        if (::spatialAudio.isInitialized) spatialAudio.setHumanCells(emptyList())
        fusionTracker.reset()
        riskEngine.reset()
        latestCameraLevel = null
        latestCameraAt = -1L
        latestCameraDirection = null
        fusionAt = -1L
    }

    private fun updateFusion(tracks: List<TwoStageObjectTracker.TrackedDetection>, received: Long) {
        if (!foreground || paused) return
        val now = SystemClock.elapsedRealtime()
        if (received !in 0..now || now-received > 750 || received <= fusionAt) return
        try {
            val candidates = tracks.filter { ApproachingObjectDanger.isCandidate(it.detection.classId) }
            val cells = ProjectedCellAssociator.associate(
                candidates, fusionGrid, received, now, orientation.orientations, orientation.swap)
            spatialAudio.setHumanCells(ProjectedCellAssociator.associate(
                tracks, fusionGrid, received, now, orientation.orientations, orientation.swap))
            val measurements = ProjectedObjectDistance.estimate(cells)
            val estimates = fusionTracker.update(measurements, candidates.map { it.trackId }.toSet(), received, now)
            fusionAt = received
            val risks = riskEngine.evaluate(tracks, estimates, received, now)
            val lead = risks.maxByOrNull { it.level.ordinal }
            latestCameraLevel = lead?.level
            latestCameraDirection = lead?.direction
            latestCameraAt = now
            announceRisk(now)
        } catch (e: Exception) {
            resetFusion()
            android.util.Log.e("ThirdEyeFusion", "Object range tracking failed", e)
        }
    }

    private fun updateRiskSpeech(level: com.guideeye.app.fusion.ProjectedRiskEngine.Level?,
                                 direction: ObjectDirection.Direction?, now: Long) {
        if (!foreground || paused || level == null || !::speech.isInitialized) return
        // Downgrades must persist to avoid alternating levels on noisy frames.
        if (lastSpokenRisk != null && level.ordinal < lastSpokenRisk!!.ordinal) {
            if (pendingLowerRisk != level) {
                pendingLowerRisk = level
                pendingLowerSince = now
                return
            }
            if (now - pendingLowerSince < 1200L) return
        } else {
            pendingLowerRisk = null
            pendingLowerSince = -1L
        }
        val changed = lastSpokenRisk != level
        val overdue = lastSpokenAt < 0 || now - lastSpokenAt >= 5000L
        // SAFE is a silent state; rearm the next CAUTION or DANGER announcement.
        if (level == com.guideeye.app.fusion.ProjectedRiskEngine.Level.SAFE) {
            lastSpokenRisk = level
            lastSpokenAt = -1L
            return
        }
        if (changed || overdue) {
            if (speech.speakRiskLevel(level, direction?.azimuthDegrees)) {
                lastSpokenRisk = level
                lastSpokenAt = now
            }
        }
    }

    private fun announceRisk(now: Long) {
        val cam = latestCameraLevel?.takeIf { latestCameraAt >= 0 && now - latestCameraAt <= 750 }
        val tof = latestTofLevel?.takeIf { latestTofAt >= 0 && now - latestTofAt <= 750 }
        val useTof = tof != null && (cam == null || tof.ordinal >= cam.ordinal)
        val level = if (useTof) tof else cam
        val direction = if (useTof) latestTofDirection else latestCameraDirection
        updateRiskSpeech(level, direction, now)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        volumeControlStream = AudioManager.STREAM_MUSIC
        spatialAudio = RadarScanController(this, selective = true, nearestSurface = true) { code, _, _ ->
            if (code == R.string.radar_ready && foreground && !paused) spatialAudio.start()
        }
        spatialAudio.setMaximumRange(4000)
        spatialAudio.setLimit(3)
        introAnnounced = savedInstanceState?.getBoolean("introAnnounced", false) ?: false
        paused = savedInstanceState?.getBoolean("paused", false) ?: false
        updatePauseUi()
        ViewCompat.setAccessibilityHeading(findViewById(R.id.home_title), true)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        findViewById<View>(R.id.root).requestApplyInsets()
        vision = ExternalVisionController(this, ::updateExternalStatus,
            onGrid = { frame ->
                if (foreground && !paused) {
                    if (frame == null) resetFusion() else fusionGrid = frame
                    val now = SystemClock.elapsedRealtime()
                    val targets = frame?.let { TofProjection.measuredTargets(it, orientation, now - it.receivedAt) }.orEmpty()
                    if (frame == null || targets.isEmpty()) spatialAudio.invalidate()
                    else spatialAudio.offer(targets, frame.receivedAt)
                    val risks = tofRiskEngine.evaluate(approachTracker.update(frame), now)
                    val leadTof = risks.sortedWith(IndependentTofRiskEngine.warningPriority).firstOrNull()
                    latestTofDirection = leadTof?.let {
                        ObjectDirection.fromTof(it.sensor, it.zones, it.distanceMm.toDouble(), orientation)
                    }
                    latestTofLevel = when {
                        risks.any { it.level == IndependentTofRiskEngine.Level.DANGER } ->
                            com.guideeye.app.fusion.ProjectedRiskEngine.Level.DANGER
                        risks.isNotEmpty() -> com.guideeye.app.fusion.ProjectedRiskEngine.Level.CAUTION
                        else -> null
                    }
                    latestTofAt = now
                    announceRisk(now)
                }
            }, onTracks = ::updateFusion)
        speech = KoreanSpeechGuide(this) { status, available ->
            ready = available
            voiceUnavailable = !available
            findViewById<TextView>(R.id.home_voice_status).setText(when {
                status == R.string.tts_error -> R.string.home_voice_error
                available -> R.string.home_voice_ready
                else -> R.string.home_voice_unavailable
            })
            findViewById<Button>(R.id.listen_status).isEnabled = available
            updateAccessibilityState()
            announceIntro()
        }
        speech.onRiskVoiceActive = { active -> spatialAudio.setWarningMuted(active) }
        findViewById<Button>(R.id.listen_status).setOnClickListener {
            val message = when {
                paused -> getString(R.string.central_object_paused)
                usbState == R.string.external_camera_error -> getString(R.string.external_camera_error)
                !vision.isConnected -> {
                    if (usbState != R.string.usb_permission && usbState != R.string.usb_opening) vision.connect()
                    getString(R.string.external_connect_message)
                }
                !vision.hasFreshFrame() -> getString(R.string.external_wait_message)
                else -> vision.central()?.let { getString(R.string.central_object_result, YoloXDetector.labels[it.classId]) }
                    ?: getString(R.string.central_object_uncertain)
            }
            speech.speakManual(message)
        }
        findViewById<Button>(R.id.listen_help).setOnClickListener {
            paused = !paused
            // Stop speech already playing/queued; explicit button feedback remains available when paused.
            speech.stop()
            resetObstacleState()
            if (paused) {
                spatialAudio.stop()
                vision.stop()
            } else {
                spatialAudio.start()
                vision.start()
                vision.connect()
            }
            updatePauseUi()
            speech.speak(getString(if (paused) R.string.operation_paused_message else R.string.operation_resumed_message))
        }
        findViewById<Button>(R.id.listen_howto).setOnClickListener {
            speech.speak(getString(R.string.home_howto_message))
        }
        findViewById<Button>(R.id.open_developer).setOnClickListener {
            startActivity(Intent(this, DeveloperActivity::class.java))
        }
        listOf(R.id.listen_status, R.id.listen_help, R.id.listen_howto, R.id.open_developer).forEach {
            ButtonTouchFeedback.install(findViewById(it)) { name -> speech.announceButton(name) }
        }
    }

    private fun updatePauseUi() {
        findViewById<Button>(R.id.listen_help).setText(if (paused) R.string.resume_operation else R.string.pause_operation)
        findViewById<TextView>(R.id.home_operation_status).setText(if (paused) R.string.operation_paused else cameraStatus)
        val compact = resources.configuration.fontScale > 1.3f || resources.configuration.screenHeightDp < 480
        findViewById<Button>(R.id.listen_status).setCompoundDrawablesWithIntrinsicBounds(
            0, if (compact) 0 else R.drawable.ic_center_object, 0, 0)
        findViewById<Button>(R.id.listen_help).setCompoundDrawablesWithIntrinsicBounds(
            0, if (compact) 0 else if (paused) R.drawable.ic_resume else R.drawable.ic_pause, 0, 0)
        updateAccessibilityState()
    }

    private fun updateAccessibilityState() {
        val centralState = when {
            voiceUnavailable -> R.string.voice_unavailable_state
            !ready -> R.string.voice_preparing_state
            paused -> R.string.central_object_paused_state
            else -> cameraStatus
        }
        ViewCompat.setStateDescription(findViewById(R.id.listen_status), getString(centralState))
        val toggle = findViewById<Button>(R.id.listen_help)
        toggle.contentDescription = getString(if (paused) R.string.resume_description else R.string.pause_description)
        ViewCompat.setStateDescription(toggle,
            getString(if (paused) R.string.pause_state_paused else R.string.pause_state_active))
    }

    private fun resetObstacleState() {
        resetFusion()
        lastSpokenRisk = null
        lastSpokenAt = -1L
        pendingLowerRisk = null
        pendingLowerSince = -1L
        latestTofLevel = null
        latestTofAt = -1L
        latestTofDirection = null
        approachTracker.reset()
        spatialAudio.invalidate()
    }

    private fun updateExternalStatus(code: Int) {
        usbState = code
        if (code == R.string.external_vision_error || code == R.string.external_camera_error) {
            resetFusion()
        }
        if (code != R.string.usb_receiving && code != R.string.external_vision_ready &&
            code != R.string.external_vision_error && code != R.string.external_camera_error) {
            resetObstacleState()
        }
        cameraStatus = when (code) {
            R.string.usb_waiting, R.string.usb_receiving ->
                if (::vision.isInitialized && vision.hasFreshFrame()) R.string.external_vision_ready else R.string.external_waiting
            else -> code
        }
        if (!paused) findViewById<TextView>(R.id.home_operation_status).setText(cameraStatus)
        updateAccessibilityState()
    }

    private fun announceIntro() {
        val exploration = getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
        if (foreground && ready && !introAnnounced) {
            introAnnounced = true
            if (!exploration) {
                val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                val pauseLabel = getString(if (paused) R.string.resume_operation else R.string.pause_operation)
                val intro = getString(if (landscape) R.string.home_intro_landscape else R.string.home_intro, pauseLabel)
                val message = (if (paused) getString(R.string.operation_paused_message) + " " + intro else intro) +
                    " " + getString(R.string.home_touch_help)
                speech.announceButton(message)
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("paused", paused)
        outState.putBoolean("introAnnounced", introAnnounced)
        super.onSaveInstanceState(outState)
    }
    override fun onStart() { super.onStart(); orientation = TofOrientationSettings.load(this); resetFusion(); foreground = true; if (!paused) { spatialAudio.start(); vision.start(); vision.connect() }; announceIntro() }
    override fun onStop() { foreground = false; spatialAudio.stop(); resetObstacleState(); vision.stop(); speech.stop(); super.onStop() }
    override fun onDestroy() { spatialAudio.close(); vision.close(); speech.close(); super.onDestroy() }
}
