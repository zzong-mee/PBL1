package com.guideeye.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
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
import com.guideeye.app.vision.Detection
import com.guideeye.app.vision.DetectionPreview
import com.guideeye.app.vision.PhoneCameraController
import com.guideeye.app.vision.PreviewMotionLabels
import com.guideeye.app.usb.TofMatrixPreview
import com.guideeye.app.vision.YoloXDetector
import com.guideeye.app.fusion.ApproachingObjectDanger
import com.guideeye.app.fusion.TtcRiskPolicy
import com.guideeye.app.fusion.IndependentTofRiskEngine
import com.guideeye.app.fusion.TofApproachTracker
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import kotlin.math.roundToInt
import com.guideeye.app.fusion.UnifiedWarningGate
import com.guideeye.app.fusion.ObjectDirection
import com.guideeye.app.fusion.TofOrientationSettings
import com.guideeye.app.fusion.ProjectedCellAssociator
import com.guideeye.app.fusion.ProjectedObjectDistance
import com.guideeye.app.fusion.VisualExpansionTtcEstimator
import com.guideeye.app.usb.TofGrid
import com.guideeye.app.usb.TofGridFrame
import com.guideeye.app.usb.TofFrameHistory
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
    private var previewOpen = false
    private var usePhoneCamera = false
    private var phoneCamera: PhoneCameraController? = null
    private val previewMotion = PreviewMotionLabels()
    private var previewTracks = emptyList<TwoStageObjectTracker.TrackedDetection>()
    private var previewLabels = emptyMap<Long, PreviewMotionLabels.Label>()
    private val expireCameraPreview = Runnable { clearCameraPreview() }
    private val latencySamples = mutableListOf<RiskLatencyLog.Sample>()
    private val latencyHandler = Handler(Looper.getMainLooper())
    private val latencyTick = object : Runnable {
        override fun run() {
            flushLatency()
            latencyHandler.postDelayed(this, 1000)
        }
    }

    private fun flushLatency(partial: Boolean = false) {
        if (partial && latencySamples.isEmpty()) return
        RiskLatencyLog.recordInterval(applicationContext, latencySamples.toList(), paused, partial)
        latencySamples.clear()
    }

    private var orientation = TofOrientationSettings()
    private var fusionGrid: TofGridFrame? = null
    private val tofFrames = TofFrameHistory()
    private var measuredBoxCount = 0
    private var tofPacketStatus = R.string.main_tof_status_waiting
    private var tofPacketError: String? = null
    private val visualExpansion = VisualExpansionTtcEstimator()
    private var fusionAt = -1L
    private var priorityPerson: PriorityPerson? = null

    private fun resetFusion() {
        measuredBoxCount = 0
        visualExpansion.reset()
        resetPreviewMotion()
        fusionAt = -1L
        priorityPerson = null
    }

    private fun updateFusion(tracks: List<TwoStageObjectTracker.TrackedDetection>, received: Long) {
        if (!foreground || paused) return
        val now = SystemClock.elapsedRealtime()
        if (received !in 0..now || now-received > 750 || received <= fusionAt) return
        try {
            val candidates = tracks.filter { ApproachingObjectDanger.isCandidate(it.detection.classId) }
            val synchronizedGrid = tofFrames.nearest(received, now)
            val cells = ProjectedCellAssociator.associate(
                tracks, synchronizedGrid, received, now,
                orientation.orientations, orientation.swap)
            val measurements = ProjectedObjectDistance.estimate(cells)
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
                                direction.elevationDegrees, measurement.observedAtMs + 750, received)
                        }
                } ?: previousPerson?.takeIf { person ->
                    person.validUntil >= now &&
                        candidates.any { it.trackId == person.trackId && it.detection.classId == PERSON_CLASS_ID }
                }
            refreshSpatialAudio(now)
            dispatchWarning(visualWarnings(candidates, measurements, received),
                now, received, if (usePhoneCamera) "PHONE_CAMERA" else "CAMERA")
            if (previewOpen) {
                measuredBoxCount = measurements.size
                previewTracks = tracks
                previewLabels = previewMotion.update(tracks, measurements, received, now)
            }
        } catch (e: Exception) {
            resetFusion()
            refreshSpatialAudio(now)
            android.util.Log.e("ThirdEyeFusion", "Object range tracking failed", e)
        }
    }

    private fun visualWarnings(tracks: List<TwoStageObjectTracker.TrackedDetection>,
                               measurements: List<ProjectedObjectDistance.Measurement>,
                               received: Long): List<UnifiedWarningGate.Candidate> {
        val byId = tracks.associateBy { it.trackId }
        val byRange = measurements.associateBy { it.trackId }
        return visualExpansion.update(tracks, received).mapNotNull { estimate ->
            val danger = TtcRiskPolicy.warningDanger(estimate.ttcSeconds) ?: return@mapNotNull null
            val box = byId.getValue(estimate.trackId).detection
            val range = byRange[estimate.trackId]
            val zones = range?.supportingZones?.toSet().orEmpty()
            val direction = range?.let {
                ObjectDirection.fromTof(it.sensor, zones, it.distanceMm, orientation)
            } ?: ObjectDirection.fromCamera(
                (box.left + box.right) / 2.0, (box.top + box.bottom) / 2.0) ?: return@mapNotNull null
            UnifiedWarningGate.Candidate(danger, estimate.observedAtMs, "",
                trackId = estimate.trackId, classId = estimate.classId, sensor = range?.sensor,
                zones = zones, direction = direction, ttcSeconds = estimate.ttcSeconds)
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
        private const val PHONE_CAMERA_PERMISSION = 102
    }

    private fun tofWarnings(frame: TofGridFrame?, now: Long) =
        tofRiskEngine.evaluate(approachTracker.update(frame), now)
            .sortedBy { it.ttcSeconds }
            .mapNotNull { risk ->
                val danger = TtcRiskPolicy.warningDanger(risk.ttcSeconds) ?: return@mapNotNull null
                val direction = ObjectDirection.fromTof(
                    risk.sensor, risk.zones, risk.distanceMm.toDouble(), orientation) ?: return@mapNotNull null
                UnifiedWarningGate.Candidate(danger, risk.observedAtMs, "",
                    sensor = risk.sensor, zones = risk.zones, direction = direction, ttcSeconds = risk.ttcSeconds)
            }

    private fun dispatchWarning(candidates: List<UnifiedWarningGate.Candidate>, now: Long,
                                inputReceivedAt: Long, source: String) {
        if (!spatialAudio.enabled) return
        val eligible = if (source == "TOF" && now > spatialInputUntil) emptyList() else candidates
        warningGate.offer(eligible, now)?.let { warning ->
            val direction = checkNotNull(warning.direction)
            val decidedAt = SystemClock.elapsedRealtime()
            val onPlayback: ((Long, Long) -> Unit)? = if (measureRiskLatency) { queuedAt, playedAt ->
                val event = if (warning.danger) "DANGER" else "CAUTION"
                latencySamples.add(RiskLatencyLog.Sample(event, source, inputReceivedAt, decidedAt, queuedAt, playedAt,
                    ttcSeconds = warning.ttcSeconds))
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
        if (measureRiskLatency) spatialAudio.onDistancePlayback = { latencySamples.add(it) }
        spatialAudio.setMaximumRange(4000)
        spatialAudio.setLimit(3)
        introAnnounced = savedInstanceState?.getBoolean("introAnnounced", false) ?: false
        paused = savedInstanceState?.getBoolean("paused", false) ?: false
        previewOpen = savedInstanceState?.getBoolean("previewOpen", false) ?: measureRiskLatency
        usePhoneCamera = measureRiskLatency && savedInstanceState?.getBoolean("phoneCamera", false) == true
        updatePreviewVisibility()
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
        findViewById<View>(R.id.main_preview_panel).addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            sizeSensorPreview(view)
        }
        vision = ExternalVisionController(this, ::updateExternalStatus,
            result = { bitmap, detections, _ ->
                if (usePhoneCamera) bitmap.recycle() else showPreviewFrame(bitmap, detections)
            },
            onGrid = { frame ->
                if (foreground && !paused) {
                    fusionGrid = frame
                    if (frame == null) {
                        tofFrames.clear()
                        resetFusion()
                    } else tofFrames.add(frame)
                    val now = SystemClock.elapsedRealtime()
                    refreshSpatialAudio(now)
                    val risks = tofWarnings(frame, now)
                    if (frame != null) dispatchWarning(risks, now, frame.receivedAt, "TOF")
                    if (previewOpen) updateTofPreview(frame)
                }
            }, onTracks = { tracks, received ->
                if (!usePhoneCamera) updateFusion(tracks, received)
            }, onGridStatus = { code, error ->
                tofPacketStatus = code
                tofPacketError = error
            })
        vision.setUsbVideoEnabled(!usePhoneCamera)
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
                usePhoneCamera -> phoneCamera?.central()?.let {
                    getString(R.string.central_object_result, YoloXDetector.labels[it.classId])
                } ?: getString(R.string.central_object_uncertain)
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
                phoneCamera?.stop()
                vision.stop()
            } else {
                spatialAudio.start()
                vision.start()
                vision.connect()
                if (usePhoneCamera) startPhoneCamera()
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
        findViewById<Button>(R.id.main_preview_toggle).setOnClickListener {
            previewOpen = !previewOpen
            updatePreviewVisibility()
            updatePauseUi()
        }
        findViewById<Button>(R.id.main_test_camera_toggle).setOnClickListener {
            if (measureRiskLatency && foreground) {
                if (usePhoneCamera) selectCamera(false) else requestPhoneCamera()
            }
        }
        listOf(R.id.listen_status, R.id.listen_help, R.id.listen_howto, R.id.main_preview_toggle,
            R.id.open_developer, R.id.main_test_camera_toggle).forEach {
            ButtonTouchFeedback.install(findViewById(it)) { name -> speech.announceButton(name) }
        }
    }

    private fun requestPhoneCamera() {
        when {
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED -> selectCamera(true)
            shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) ->
                AlertDialog.Builder(this).setMessage(R.string.main_test_camera_permission_rationale)
                    .setPositiveButton(R.string.main_test_camera_permission_continue) { _, _ ->
                        requestPermissions(arrayOf(Manifest.permission.CAMERA), PHONE_CAMERA_PERMISSION)
                    }.setNegativeButton(android.R.string.cancel, null).show()
            else -> requestPermissions(arrayOf(Manifest.permission.CAMERA), PHONE_CAMERA_PERMISSION)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PHONE_CAMERA_PERMISSION || !measureRiskLatency || !foreground || grantResults.isEmpty()) return
        if (grantResults.first() == PackageManager.PERMISSION_GRANTED) {
            selectCamera(true)
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            AlertDialog.Builder(this).setMessage(R.string.main_test_camera_permission_rationale)
                .setPositiveButton(R.string.main_test_camera_settings) { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }.setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun selectCamera(phone: Boolean) {
        usePhoneCamera = phone
        vision.setUsbVideoEnabled(!phone)
        resetFusion()
        warningGate.resetVision()
        spatialAudio.invalidate()
        if (!paused) refreshSpatialAudio(SystemClock.elapsedRealtime())
        cameraStatus = if (phone) R.string.phone_waiting else R.string.external_waiting
        updatePreviewVisibility()
        clearCameraPreview()
        updatePauseUi()
        if (!phone) phoneCamera?.stop()
        else if (!paused) {
            if (!vision.isConnected && usbState != R.string.usb_permission && usbState != R.string.usb_opening) {
                vision.connect()
            }
            startPhoneCamera()
        }
    }

    private fun startPhoneCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            updatePhoneCameraStatus(R.string.phone_permission)
            return
        }
        val camera = phoneCamera ?: PhoneCameraController(this, ::updatePhoneCameraStatus,
            result = { bitmap, detections, _ ->
                if (usePhoneCamera) showPreviewFrame(bitmap, detections) else bitmap.recycle()
            }, onTracks = { tracks, received ->
                if (usePhoneCamera) updateFusion(tracks, received)
            }, useFusionAspect = true).also { phoneCamera = it }
        camera.start()
        camera.connect()
    }

    private fun updatePhoneCameraStatus(code: Int) {
        if (!usePhoneCamera || !foreground || paused) return
        cameraStatus = code
        findViewById<TextView>(R.id.home_operation_status).setText(code)
        if (code != R.string.phone_ready) clearCameraPreview()
        updateAccessibilityState()
    }

    private fun showPreviewFrame(bitmap: Bitmap, detections: List<Detection>) {
        if (!previewOpen || !foreground || paused) {
            bitmap.recycle()
            return
        }
        val preview = findViewById<DetectionPreview>(R.id.main_camera_preview)
        updateCameraOverlay(preview, fusionGrid)
        updateTofPreviewStatus(fusionGrid)
        preview.show(bitmap, detections, previewTracks, previewLabels)
        findViewById<View>(R.id.main_camera_placeholder).visibility = View.GONE
        preview.removeCallbacks(expireCameraPreview)
        preview.postDelayed(expireCameraPreview, 2000)
    }

    private fun sizeSensorPreview(panel: View) {
        val width = panel.width - panel.paddingLeft - panel.paddingRight
        val scroll = findViewById<View>(R.id.root)
        val viewport = scroll.height - scroll.paddingTop - scroll.paddingBottom
        if (width <= 0 || viewport <= 0) return
        fun resize(id: Int, height: Int) {
            val child = findViewById<View>(id)
            if (child.layoutParams.height != height) {
                child.layoutParams = child.layoutParams.apply { this.height = height }
            }
        }
        resize(R.id.main_camera_frame, minOf(width * 3 / 4, viewport))
        val matrixHeight = width / 2 + (28 * resources.displayMetrics.density).toInt()
        resize(R.id.main_tof_matrices, minOf(matrixHeight, viewport))
    }

    private fun updatePreviewVisibility() {
        findViewById<View>(R.id.main_preview_panel).visibility = if (previewOpen) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.main_test_camera_toggle).apply {
            visibility = if (measureRiskLatency) View.VISIBLE else View.GONE
            setText(if (usePhoneCamera) R.string.main_test_use_usb_camera else R.string.main_test_use_phone_camera)
        }
        val toggle = findViewById<Button>(R.id.main_preview_toggle)
        toggle.setText(if (previewOpen) R.string.main_preview_hide else R.string.main_preview_show)
        if (previewOpen && !paused) updateTofPreview(fusionGrid) else clearPreview()
    }

    private fun updateTofPreview(frame: TofGridFrame?) {
        val sensorOrientations = orientation.orientations
        updateCameraOverlay(findViewById(R.id.main_camera_preview), frame)
        updateTofPreviewStatus(frame)
        findViewById<TofMatrixPreview>(R.id.main_tof_a)
            .show(frame?.left, frame?.receivedAt ?: 0L, sensorOrientations[0])
        findViewById<TofMatrixPreview>(R.id.main_tof_b)
            .show(frame?.right, frame?.receivedAt ?: 0L, sensorOrientations[1])
    }

    private fun updateCameraOverlay(preview: DetectionPreview, frame: TofGridFrame?) {
        val (a, b) = orientation.orientations
        preview.setTofOverlay(frame, a, b, orientation.swap)
    }

    private fun updateTofPreviewStatus(frame: TofGridFrame?) {
        val elapsed = frame?.let { SystemClock.elapsedRealtime() - it.receivedAt } ?: -1L
        fun validCount(grid: TofGrid): Int =
            if (grid.ageAtReceiptMs in 0..1000 && elapsed in 0..(1000 - grid.ageAtReceiptMs))
                grid.mm.count { it != null }
            else 0
        val a = frame?.let { validCount(it.left) } ?: 0
        val b = frame?.let { validCount(it.right) } ?: 0
        findViewById<TextView>(R.id.main_tof_preview_status).text = when {
            paused -> getString(R.string.operation_paused)
            a + b > 0 -> getString(R.string.main_tof_status_live, a, b, measuredBoxCount)
            usbState == R.string.usb_receiving || usbState == R.string.external_vision_ready ->
                tofPacketError?.let { getString(R.string.main_tof_status_firmware_error, it) }
                    ?: getString(tofPacketStatus)
            else -> getString(usbState)
        }
    }

    private fun clearCameraPreview() {
        val preview = findViewById<DetectionPreview>(R.id.main_camera_preview)
        preview.removeCallbacks(expireCameraPreview)
        preview.clear()
        findViewById<TextView>(R.id.main_camera_placeholder).apply {
            setText(if (usePhoneCamera) R.string.main_test_phone_waiting else R.string.main_preview_waiting)
            visibility = View.VISIBLE
        }
    }

    private fun resetPreviewMotion() {
        previewMotion.reset()
        previewTracks = emptyList()
        previewLabels = emptyMap()
    }

    private fun clearPreview() {
        resetPreviewMotion()
        clearCameraPreview()
        updateTofPreview(null)
    }

    private fun updatePauseUi() {
        findViewById<Button>(R.id.listen_help).setText(if (paused) R.string.resume_operation else R.string.pause_operation)
        findViewById<TextView>(R.id.home_operation_status).setText(if (paused) R.string.operation_paused else cameraStatus)
        val compact = previewOpen || resources.configuration.fontScale > 1.3f ||
            resources.configuration.screenHeightDp < 480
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
        tofPacketStatus = R.string.main_tof_status_waiting
        tofPacketError = null
        fusionGrid = null
        tofFrames.clear()
        resetFusion()
        warningGate.reset()
        approachTracker.reset()
        spatialInputUntil = -1L
        spatialAudio.invalidate()
        if (previewOpen) clearPreview()
    }

    private fun updateExternalStatus(code: Int) {
        usbState = code
        if (code == R.string.usb_attached && foreground && !paused && ::vision.isInitialized) {
            vision.connect()
            return
        }
        if (usePhoneCamera) {
            if (code != R.string.usb_receiving && code != R.string.external_camera_error) resetObstacleState()
            return
        }
        if (code == R.string.external_vision_error || code == R.string.external_camera_error) {
            resetFusion()
            warningGate.resetVision()
            if (previewOpen) clearCameraPreview()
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
        outState.putBoolean("previewOpen", previewOpen)
        outState.putBoolean("phoneCamera", usePhoneCamera)
        super.onSaveInstanceState(outState)
    }
    override fun onStart() {
        super.onStart()
        orientation = TofOrientationSettings.load(this)
        resetFusion()
        foreground = true
        if (measureRiskLatency) latencyHandler.postDelayed(latencyTick, 1000)
        if (!paused) {
            spatialAudio.start()
            vision.start()
            vision.connect()
            if (usePhoneCamera) startPhoneCamera()
        }
        announceIntro()
    }
    override fun onStop() {
        foreground = false
        spatialAudio.stop()
        if (measureRiskLatency) {
            latencyHandler.removeCallbacks(latencyTick)
            flushLatency(partial = true)
        }
        resetObstacleState()
        phoneCamera?.stop()
        vision.stop()
        speech.stop()
        super.onStop()
    }
    override fun onDestroy() { spatialAudio.close(); phoneCamera?.close(); vision.close(); speech.close(); super.onDestroy() }
}
