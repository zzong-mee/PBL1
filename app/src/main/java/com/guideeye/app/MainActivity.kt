package com.guideeye.app

import android.app.Activity
import android.media.AudioManager
import com.guideeye.app.audio.PriorityPerson
import com.guideeye.app.audio.RadarScanController
import com.guideeye.app.audio.RiskLatencyLog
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
import com.guideeye.app.fusion.IndependentTofRiskEngine
import com.guideeye.app.fusion.TofApproachTracker
import android.os.SystemClock
import kotlin.math.roundToInt
import com.guideeye.app.fusion.UnifiedWarningGate
import com.guideeye.app.fusion.ObjectDirection
import com.guideeye.app.fusion.TofOrientationSettings
import com.guideeye.app.fusion.ProjectedCellAssociator
import com.guideeye.app.fusion.ProjectedObjectDistance
import com.guideeye.app.fusion.ProjectedRangeTracker
import com.guideeye.app.fusion.VisualExpansionTtcEstimator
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
    private val warningGate = UnifiedWarningGate()
    private val approachTracker = TofApproachTracker()
    private val tofRiskEngine = IndependentTofRiskEngine()
    private var spatialInputUntil = -1L
    private var measureRiskLatency = false

    private var orientation = TofOrientationSettings()
    private var fusionGrid: TofGridFrame? = null
    private val fusionTracker = ProjectedRangeTracker()
    private val visualExpansion = VisualExpansionTtcEstimator()
    private val lastTofMatchAt = mutableMapOf<Long, Long>()
    private var fusionAt = -1L
    private var priorityPerson: PriorityPerson? = null

    private fun resetFusion() {
        fusionGrid = null
        fusionTracker.reset()
        visualExpansion.reset()
        lastTofMatchAt.clear()
        fusionAt = -1L
        priorityPerson = null
    }

    private fun updateFusion(tracks: List<TwoStageObjectTracker.TrackedDetection>, received: Long) {
        if (!foreground || paused) return
        val now = SystemClock.elapsedRealtime()
        if (received !in 0..now || now-received > 750 || received <= fusionAt) return
        try {
            val candidates = tracks.filter { ApproachingObjectDanger.isCandidate(it.detection.classId) }
            val cells = ProjectedCellAssociator.associate(
                candidates, fusionGrid, received, now, orientation.orientations, orientation.swap)
            val measurements = ProjectedObjectDistance.estimate(cells)
            val estimates = fusionTracker.update(measurements, candidates.map { it.trackId }.toSet(), received, now)
            fusionAt = received
            val previousPerson = priorityPerson
            priorityPerson = measurements.asSequence()
                .filter { it.classId == PERSON_CLASS_ID }
                .minByOrNull { it.distanceMm }
                ?.let { measurement ->
                    val zones = measurement.supportingZones.toSet()
                    ObjectDirection.fromTof(measurement.sensor, zones, measurement.distanceMm, orientation)
                        ?.let { direction ->
                            PriorityPerson(measurement.trackId, if (measurement.sensor == 0) "A" else "B",
                                zones, measurement.distanceMm.roundToInt(), -direction.azimuthDegrees,
                                direction.elevationDegrees, measurement.observedAtMs + 750)
                        }
                } ?: previousPerson?.takeIf { person ->
                    person.validUntil >= now &&
                        candidates.any { it.trackId == person.trackId && it.detection.classId == PERSON_CLASS_ID }
                }
            refreshSpatialAudio(now)
            dispatchWarning(cameraDanger(estimates) + visualCaution(candidates, cells, received, now),
                now, received, "CAMERA")
        } catch (e: Exception) {
            val latestGrid = fusionGrid
            resetFusion()
            fusionGrid = latestGrid
            refreshSpatialAudio(now)
            android.util.Log.e("ThirdEyeFusion", "Object range tracking failed", e)
        }
    }

    private fun visualCaution(tracks: List<TwoStageObjectTracker.TrackedDetection>,
                              cells: List<ProjectedCellAssociator.CellMatch>, received: Long, now: Long):
        List<UnifiedWarningGate.Candidate> {
        val frame = fusionGrid
        val synchronized = frame != null && frame.receivedAt in 0..now &&
            listOf(frame.left, frame.right).any { grid ->
                val measuredAt = frame.receivedAt - grid.ageAtReceiptMs
                grid.ageAtReceiptMs in 0..750 && measuredAt in 0..now &&
                    now - measuredAt <= 750 && kotlin.math.abs(received - measuredAt) <= 250
            }
        if (!synchronized) {
            visualExpansion.reset()
            return emptyList()
        }
        val byId = tracks.associateBy { it.trackId }
        lastTofMatchAt.keys.retainAll(byId.keys)
        for (cell in cells) lastTofMatchAt[cell.trackId] = received
        val unmeasured = tracks.filter { track ->
            lastTofMatchAt[track.trackId]?.let { received - it > 750 } ?: true
        }
        return visualExpansion.update(unmeasured, received).mapNotNull { estimate ->
            val box = byId.getValue(estimate.trackId).detection
            val direction = ObjectDirection.fromCamera(
                (box.left + box.right) / 2.0, (box.top + box.bottom) / 2.0) ?: return@mapNotNull null
            UnifiedWarningGate.Candidate(false, estimate.observedAtMs, "",
                trackId = estimate.trackId, classId = estimate.classId, direction = direction)
        }
    }

    private fun refreshSpatialAudio(now: Long) {
        val frame = fusionGrid
        val targets = frame?.let { TofProjection.measuredTargets(it, orientation, now - it.receivedAt) }.orEmpty()
        spatialInputUntil = targets.maxOfOrNull { it.validUntil } ?: -1L
        if (frame == null) spatialAudio.invalidate()
        else spatialAudio.offer(targets, frame.receivedAt, priorityPerson.takeIf { targets.isNotEmpty() })
    }

    internal companion object {
        const val EXTRA_MEASURE_RISK_LATENCY = "com.guideeye.app.MEASURE_RISK_LATENCY"
        const val PERSON_CLASS_ID = 0
    }

    private fun cameraDanger(estimates: List<ProjectedRangeTracker.Estimate>) =
        estimates.filter(ApproachingObjectDanger::isDanger)
            .sortedBy { it.ttcSeconds }
            .mapNotNull { estimate ->
                val measurement = estimate.measurement
                val zones = measurement.supportingZones.toSet()
                val direction = ObjectDirection.fromTof(
                    measurement.sensor, zones, measurement.distanceMm, orientation) ?: return@mapNotNull null
                UnifiedWarningGate.Candidate(true, measurement.observedAtMs, "",
                    measurement.trackId, measurement.classId, measurement.sensor, zones, direction)
            }
    private fun tofDanger(frame: TofGridFrame?, now: Long) =
        tofRiskEngine.evaluate(approachTracker.update(frame), now)
            .filter { it.level == IndependentTofRiskEngine.Level.DANGER }
            .mapNotNull { risk ->
                val direction = ObjectDirection.fromTof(
                    risk.sensor, risk.zones, risk.distanceMm.toDouble(), orientation) ?: return@mapNotNull null
                UnifiedWarningGate.Candidate(true, risk.observedAtMs, "",
                    sensor = risk.sensor, zones = risk.zones, direction = direction)
            }

    private fun dispatchWarning(candidates: List<UnifiedWarningGate.Candidate>, now: Long,
                                inputReceivedAt: Long, source: String) {
        if (!spatialAudio.enabled) return
        val eligible = candidates.filter { !it.danger || now <= spatialInputUntil }
        warningGate.offer(eligible, now)?.let { warning ->
            val direction = checkNotNull(warning.direction)
            val decidedAt = SystemClock.elapsedRealtime()
            val onPlayback: ((Long, Long) -> Unit)? = if (measureRiskLatency) { queuedAt, playedAt ->
                RiskLatencyLog.record(applicationContext, warning.danger, source, inputReceivedAt,
                    decidedAt, queuedAt, playedAt)
            } else null
            spatialAudio.warn(-direction.azimuthDegrees, direction.elevationDegrees,
                warning.observed + 750, danger = warning.danger, onPlayback = onPlayback)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        measureRiskLatency = intent.getBooleanExtra(EXTRA_MEASURE_RISK_LATENCY, false)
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
                    refreshSpatialAudio(now)
                    val risks = tofDanger(frame, now)
                    if (frame != null) dispatchWarning(risks, now, frame.receivedAt, "TOF")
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
        findViewById<Button>(R.id.open_developer).apply {
            if (measureRiskLatency) setText(R.string.main_test_finish)
            setOnClickListener {
                if (measureRiskLatency) finish()
                else startActivity(Intent(this@MainActivity, DeveloperActivity::class.java))
            }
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
        warningGate.reset()
        approachTracker.reset()
        spatialInputUntil = -1L
        spatialAudio.invalidate()
    }

    private fun updateExternalStatus(code: Int) {
        usbState = code
        if (code == R.string.external_vision_error || code == R.string.external_camera_error) {
            resetFusion()
            warningGate.resetVision()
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
