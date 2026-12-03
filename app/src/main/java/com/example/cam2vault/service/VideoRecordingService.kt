package com.example.cam2vault.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.cam2vault.camera.Camera2Manager
import com.example.cam2vault.data.VideoConfig
import com.example.cam2vault.ui.MainActivity
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service (camera + microphone).
 *
 * The service owns the camera, the MediaRecorder and the preview for the whole recording, so the
 * recording keeps going even if the Activity is closed or destroyed.
 */
class VideoRecordingService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaRecorder: MediaRecorder? = null
    private var currentFileDescriptor: ParcelFileDescriptor? = null
    private var currentVideoUri: Uri? = null

    private var recordingStartTime = 0L
    private var timerJob: Job? = null
    private var startJob: Job? = null
    private var teardownJob: Job? = null
    // Never cancelled in onDestroy: camera/recorder teardown must finish even if the service dies.
    private val teardownScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var mediaSession: MediaSession? = null
    private var floatingPreview: FloatingPreview? = null
    private var activeCamera: Camera2Manager? = null

    private val _recordingState = MutableStateFlow(RecordingState())

    // "Armed" = volume-button control is ON: the service stays alive as a foreground service and
    // every volume press starts / stops a recording, even with the screen off.
    private val _armed = MutableStateFlow(false)
    val armed: StateFlow<Boolean> = _armed.asStateFlow()
    private val _captureInfo = MutableStateFlow<String?>(null)
    /** Live aperture / shutter / ISO text while recording. */
    val captureInfo: StateFlow<String?> = _captureInfo.asStateFlow()
    private val _startError = MutableStateFlow<String?>(null)
    val startError: StateFlow<String?> = _startError.asStateFlow()
    private var armedConfig: VideoConfig? = null
    private var armedCameraId: String = "0"
    private var armedOrientation: Int = 0
    private var armedShowPreview: Boolean = true
    private var lastVolumeAt = 0L
    val recordingState = _recordingState.asStateFlow()

    data class RecordingState(
        val isRecording: Boolean = false,
        val isStarting: Boolean = false,
        val elapsedMs: Long = 0L,
        val activeConfig: VideoConfig? = null,
        val savedUri: Uri? = null,
        val currentFileName: String? = null
    )

    inner class LocalBinder : Binder() {
        fun getService(): VideoRecordingService = this@VideoRecordingService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        current = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_RECORDING -> stopRecording()
            ACTION_DISARM -> disarm()
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------------------------------------
    // Volume-button control (armed mode)
    // ---------------------------------------------------------------------------------------------

    /** Turns the volume-button control ON. Must be called while the app is visible (camera access from background). */
    fun arm(config: VideoConfig, cameraId: String, orientationMode: Int, showPreview: Boolean) {
        armedConfig = config
        armedCameraId = cameraId
        armedOrientation = orientationMode
        armedShowPreview = showPreview
        _startError.value = null
        if (_armed.value) return
        _armed.value = true
        ContextCompat.startForegroundService(this, Intent(this, VideoRecordingService::class.java))
        startServiceForeground(buildIdleNotification())
        activateMediaSession()
    }

    /** Turns the volume-button control OFF (and stops any recording in progress). */
    fun disarm() {
        if (!_armed.value) return
        _armed.value = false
        val st = _recordingState.value
        if (st.isRecording || st.isStarting) {
            stopRecording() // teardown ends with stopForeground + stopSelf because we are no longer armed
        } else {
            releaseMediaSession()
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            stopSelf()
        }
    }

    /** One volume press: start when idle, stop when recording. Always gives a haptic buzz. */
    fun handleVolumeKey() {
        if (!_armed.value) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastVolumeAt < 900) return
        lastVolumeAt = now

        val st = _recordingState.value
        when {
            st.isRecording || st.isStarting -> {
                vibrate(VIB_STOP)
                stopRecording()
            }
            startJob?.isActive == true || teardownJob?.isActive == true -> {
                // still busy finishing the previous recording: ignore this press
            }
            else -> {
                val cfg = armedConfig ?: return
                vibrate(VIB_START)
                startRecording(cfg, armedCameraId, armedOrientation, armedShowPreview) { ok, msg ->
                    if (!ok) {
                        vibrate(VIB_ERROR)
                        _startError.value = msg
                        notifyIdle()
                    }
                }
            }
        }
    }

    private fun notifyIdle() {
        if (!_armed.value) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildIdleNotification())
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrate(kind: Int) {
        try {
            val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            val effect = when (kind) {
                VIB_START -> VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE)
                VIB_STOP -> VibrationEffect.createWaveform(longArrayOf(0, 80, 90, 80), -1)
                else -> VibrationEffect.createOneShot(500, VibrationEffect.DEFAULT_AMPLITUDE)
            }
            // ALARM usage so the buzz is not suppressed while the microphone is recording
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            vibrator.vibrate(effect, attrs)
        } catch (e: Exception) {
            Log.e(TAG, "vibrate failed: ${e.message}")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Start
    // ---------------------------------------------------------------------------------------------

    /**
     * Starts recording asynchronously. [onResult] is called on the main thread:
     * (true, null) when frames are flowing, (false, reason) when it failed.
     */
    fun startRecording(
        config: VideoConfig,
        cameraId: String,
        orientationMode: Int,
        showPreview: Boolean,
        onResult: (Boolean, String?) -> Unit
    ) {
        val state = _recordingState.value
        if (state.isRecording || state.isStarting || startJob?.isActive == true || teardownJob?.isActive == true) {
            onResult(false, "استنى ثانية لحد ما اللي فات يخلص")
            return
        }
        _startError.value = null
        _recordingState.value = RecordingState(isStarting = true, activeConfig = config)

        startJob = serviceScope.launch {
            val errors = ArrayList<String>()
            val attempts = buildAttempts(config, cameraId, showPreview)
            for ((index, attempt) in attempts.withIndex()) {
                if (index > 0) {
                    teardownJob?.join() // wait until the previous attempt released the camera
                    delay(300)
                }
                _recordingState.value = RecordingState(isStarting = true, activeConfig = attempt.first)
                try {
                    doStart(attempt.first, cameraId, orientationMode, attempt.second)
                    onResult(true, null)
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Start attempt ${index + 1}/${attempts.size} failed: ${e.message}", e)
                    errors.add("${index + 1}) ${e.message ?: e.javaClass.simpleName}")
                    abortStart()
                }
            }
            onResult(false, errors.joinToString("\n").ifEmpty { "فشل بدء التسجيل" })
        }
    }

    /**
     * The 120fps mode can go through the high-speed API, which is fragile across phones, so it is tried in order:
     * 1) high-speed session (HEVC), 2) high-speed session (H.264, no preview),
     * 3) the same mode through a normal session. 4K60 is tried once.
     */
    private fun buildAttempts(
        config: VideoConfig,
        cameraId: String,
        showPreview: Boolean
    ): List<Pair<VideoConfig, Boolean>> {
        if (!config.isHighSpeed) {
            val single = ArrayList<Pair<VideoConfig, Boolean>>()
            single.add(config to showPreview)
            // auto aperture is experimental: if the session cannot be created, fall back to the normal AE boost
            if (config.brightness >= 3) single.add(config.copy(brightness = 2) to showPreview)
            return single
        }
        val list = ArrayList<Pair<VideoConfig, Boolean>>()
        list.add(config to showPreview)
        val h264 = if (config.useHevc) {
            config.copy(useHevc = false, bitrate = (config.bitrate * 3L / 2).coerceAtMost(80_000_000L).toInt())
        } else {
            config
        }
        list.add(h264 to false)
        try {
            val probe = Camera2Manager(applicationContext)
            try {
                probe.normalSessionSlowMoFallback(cameraId, config)?.let { list.add(it.copy(brightness = config.brightness) to showPreview) }
            } finally {
                probe.close()
            }
        } catch (e: Exception) {
            Log.e(TAG, "fallback probe failed: ${e.message}")
        }
        return list
    }

    /** Hide / show the floating preview while recording (the recording is not affected). */
    fun setPreviewHidden(hidden: Boolean) {
        floatingPreview?.setHidden(hidden)
    }

    private suspend fun doStart(config: VideoConfig, cameraId: String, orientationMode: Int, withPreview: Boolean) {
        val cam = Camera2Manager(applicationContext)
        activeCamera = cam

        // 1. MediaStore output
        val (uri, pfd) = createMediaStoreVideoFile(config)
        currentVideoUri = uri
        currentFileDescriptor = pfd

        // 2. Keep CPU awake + foreground service (camera|microphone)
        acquireWakeLock()
        if (!_armed.value) {
            ContextCompat.startForegroundService(this, Intent(this, VideoRecordingService::class.java))
        }
        startServiceForeground(buildRecordingNotification(config, 0L))

        // 3. MediaRecorder
        val hint = orientationHint(cam.getSensorOrientation(cameraId), orientationMode)
        val recorder = blockingCall(6000L, "تجهيز المسجّل") { buildRecorder(config, hint, pfd) }
        mediaRecorder = recorder

        // 4. Camera (owned by this service)
        withTimeoutOrNull(5000L) { cam.openCamera(cameraId) }
            ?: throw RuntimeException("الكاميرا اتأخرت في الفتح")
        cam.onCameraLost = { stopRecording() }
        cam.onCaptureInfo = { info -> _captureInfo.value = info }

        // 5. Optional floating preview
        var previewSurface: Surface? = null
        // No preview window when the screen is off (it would never get a surface and only delay the start)
        val screenOn = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        if (withPreview && screenOn && Settings.canDrawOverlays(this)) {
            val preview = FloatingPreview(this)
            floatingPreview = preview
            val bufferW = if (config.isHighSpeed) config.resolution.width else 1280
            val bufferH = if (config.isHighSpeed) config.resolution.height else 720
            previewSurface = withTimeoutOrNull(2500L) {
                suspendCancellableCoroutine<Surface?> { c ->
                    preview.show(bufferW, bufferH, orientationMode == 0) { s ->
                        if (c.isActive) c.resume(s)
                    }
                }
            }
        }

        // 6. Capture session (normal for 4K60, constrained high-speed for slow-mo)
        val recorderSurface = recorder.surface
        val ready = withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Unit> { c ->
                cam.startRecordingCaptureSession(
                    cameraId = cameraId,
                    config = config,
                    recorderSurface = recorderSurface,
                    previewSurface = previewSurface,
                    onReady = { if (c.isActive) c.resume(Unit) },
                    onError = { msg -> if (c.isActive) c.resumeWithException(RuntimeException(msg)) }
                )
            }
        }
        if (ready == null) throw RuntimeException("الكاميرا مردّتش على إعداد ${config.label}")

        // Auto aperture: let the exposure settle before the encoder starts, so the first seconds are not flashing
        if (config.brightness >= 3 && !config.isHighSpeed) delay(1500)

        // 7. Frames are flowing: start the encoder
        blockingCall(6000L, "بدء التسجيل") { recorder.start() }
        recordingStartTime = SystemClock.elapsedRealtime()

        _recordingState.value = RecordingState(
            isRecording = true,
            elapsedMs = 0L,
            activeConfig = config,
            savedUri = uri,
            currentFileName = uri.lastPathSegment
        )

        if (!_armed.value) activateMediaSession()
        startTimer(config)
        Log.i(TAG, "Recording started: ${config.label} ${config.codecName}")
    }

    /**
     * Runs a call that may block (MediaRecorder / camera binder) on a background thread and gives up
     * after [timeoutMs], so a misbehaving driver can never freeze the app.
     */
    private suspend fun <T : Any> blockingCall(timeoutMs: Long, what: String, block: () -> T): T {
        val deferred = teardownScope.async(Dispatchers.IO) { block() }
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (result == null) {
            deferred.cancel()
            throw RuntimeException("$what اتأخر أكتر من ${timeoutMs / 1000} ثواني")
        }
        return result
    }

    private fun buildRecorder(config: VideoConfig, orientationHint: Int, pfd: ParcelFileDescriptor): MediaRecorder {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            recorder.apply {
                if (config.withAudio) setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

                setVideoEncoder(
                    if (config.useHevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264
                )
                if (config.withAudio) setAudioEncoder(MediaRecorder.AudioEncoder.AAC)

                setVideoSize(config.resolution.width, config.resolution.height)
                setVideoFrameRate(config.fps)
                setVideoEncodingBitRate(config.bitrate)

                if (config.withAudio) {
                    setAudioEncodingBitRate(192000)
                    setAudioSamplingRate(48000)
                }

                setOrientationHint(orientationHint)
                setOutputFile(pfd.fileDescriptor)
                prepare()
            }
        } catch (e: Exception) {
            try {
                recorder.release()
            } catch (_: Exception) {
            }
            throw e
        }
        return recorder
    }

    private fun orientationHint(sensorOrientation: Int, orientationMode: Int): Int =
        when (orientationMode) {
            1 -> (sensorOrientation + 270) % 360
            2 -> (sensorOrientation + 90) % 360
            else -> sensorOrientation
        }

    // ---------------------------------------------------------------------------------------------
    // Stop / cleanup
    // ---------------------------------------------------------------------------------------------

    /** Start failed or was cancelled: release everything and delete the half-written file. */
    private fun abortStart() {
        detachAndTeardown(wasRecording = false)
    }

    /**
     * Stops recording. The UI returns to idle immediately; the blocking part (stopping the encoder,
     * closing the camera) runs in the background with a timeout and then finalizes the MediaStore entry
     * (a recording that is too short to be valid is deleted instead of kept broken).
     */
    fun stopRecording() {
        val state = _recordingState.value
        if (!state.isRecording) {
            if (state.isStarting) {
                startJob?.cancel()
                abortStart()
            }
            return
        }
        detachAndTeardown(wasRecording = true)
    }

    private fun detachAndTeardown(wasRecording: Boolean) {
        timerJob?.cancel()
        _captureInfo.value = null

        val cam = activeCamera
        activeCamera = null
        cam?.onCameraLost = null
        cam?.onCaptureInfo = null
        val recorder = mediaRecorder
        mediaRecorder = null
        val pfd = currentFileDescriptor
        val uri = currentVideoUri
        currentVideoUri = null
        val startedAt = recordingStartTime

        cleanupRecording()
        _recordingState.value = RecordingState()

        teardownJob = teardownScope.launch {
            val work = async(Dispatchers.IO) {
                var clean = true
                try {
                    cam?.stopCaptureSession()
                } catch (e: Exception) {
                    Log.e(TAG, "stopCaptureSession failed: ${e.message}")
                }
                try {
                    recorder?.stop()
                } catch (e: Exception) {
                    clean = false
                    Log.e(TAG, "MediaRecorder.stop failed (recording too short?): ${e.message}")
                }
                try {
                    recorder?.reset()
                    recorder?.release()
                } catch (e: Exception) {
                    Log.e(TAG, "Error releasing MediaRecorder: ${e.message}")
                }
                try {
                    cam?.close()
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing camera: ${e.message}")
                }
                try {
                    pfd?.close()
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing file descriptor: ${e.message}")
                }
                clean
            }
            val clean = withTimeoutOrNull(8000L) { work.await() }
            if (clean == null) Log.e(TAG, "Teardown timed out, the driver did not answer")

            var savedUri: Uri? = null
            if (uri != null) {
                if (wasRecording && clean == true) {
                    try {
                        finalizeMediaStoreVideo(uri, SystemClock.elapsedRealtime() - startedAt)
                        savedUri = uri
                    } catch (e: Exception) {
                        Log.e(TAG, "Finalize failed: ${e.message}")
                    }
                } else {
                    try {
                        contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                }
            }

            _recordingState.value = RecordingState(savedUri = savedUri)
            if (_armed.value) {
                // Back to "ready": keep the foreground service and the volume-button control alive
                notifyIdle()
            } else {
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                stopSelf()
            }
        }
    }

    private fun startServiceForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            startForeground(NOTIFICATION_ID, notification, types)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startTimer(config: VideoConfig) {
        timerJob = serviceScope.launch {
            while (isActive) {
                delay(1000)
                val elapsed = SystemClock.elapsedRealtime() - recordingStartTime
                _recordingState.value = _recordingState.value.copy(elapsedMs = elapsed)

                val manager = getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, buildRecordingNotification(config, elapsed))
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // MediaStore
    // ---------------------------------------------------------------------------------------------

    private fun createMediaStoreVideoFile(config: VideoConfig): Pair<Uri, ParcelFileDescriptor> {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = if (config.isHighSpeed) "SLOMO" else "VID"
        val fileName = "${prefix}_${timeStamp}_${config.resolution.width}x${config.resolution.height}" +
                "_${config.fps}fps_${config.codecName.replace(".", "")}.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Cam2Vault")
            put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("مقدرتش أعمل ملف الفيديو")

        val pfd = contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("مقدرتش أفتح ملف الفيديو للكتابة")

        return Pair(uri, pfd)
    }

    private fun finalizeMediaStoreVideo(uri: Uri, durationMs: Long) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
            put(MediaStore.Video.Media.DURATION, durationMs)
        }
        contentResolver.update(uri, values, null, null)
        Log.i(TAG, "MediaStore video finalized at $uri (Duration: ${durationMs}ms)")
    }

    // ---------------------------------------------------------------------------------------------
    // Wake lock / media session / notification
    // ---------------------------------------------------------------------------------------------

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Cam2Vault:BackgroundVideoRecordingWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(24 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    /** Routes the hardware volume buttons to this app while recording, even with the screen off. */
    private fun activateMediaSession() {
        try {
            releaseMediaSession()
            val session = MediaSession(this, "Cam2VaultVolumeControl")
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY_PAUSE)
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                    .build()
            )
            session.setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) {
                    if (direction != 0) serviceScope.launch { handleVolumeKey() }
                }
            })
            session.isActive = true
            mediaSession = session
        } catch (e: Exception) {
            Log.e(TAG, "MediaSession setup failed: ${e.message}", e)
        }
    }

    private fun releaseMediaSession() {
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Exception) {
        }
        mediaSession = null
    }

    private fun cleanupRecording() {
        currentFileDescriptor = null
        floatingPreview?.hide()
        floatingPreview = null
        if (!_armed.value) releaseMediaSession()
        releaseWakeLock()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Camera2 Background Recording",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows live recording status with screen off"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildRecordingNotification(config: VideoConfig, elapsedMs: Long): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, VideoRecordingService::class.java).apply {
            action = ACTION_STOP_RECORDING
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val seconds = (elapsedMs / 1000) % 60
        val minutes = (elapsedMs / (1000 * 60)) % 60
        val hours = (elapsedMs / (1000 * 60 * 60))
        val timeFormatted = String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("بيسجّل • $timeFormatted")
            .setContentText("${config.label} • ${config.codecName}")
            .setSmallIcon(android.R.drawable.presence_video_busy)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "إيقاف التسجيل", stopPendingIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private fun buildIdleNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disarmIntent = Intent(this, VideoRecordingService::class.java).apply {
            action = ACTION_DISARM
        }
        val disarmPendingIntent = PendingIntent.getService(
            this, 2, disarmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val label = armedConfig?.label ?: ""
        val error = _startError.value?.lines()?.lastOrNull()
        val text = if (error != null) "فشل آخر مرة: $error" else "$label • دوس زرار الصوت للبدء / الإيقاف"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("جاهز للتسجيل")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف التحكم", disarmPendingIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (current === this) current = null
        _armed.value = false
        stopRecording()
        releaseMediaSession()
        serviceScope.cancel()
    }

    companion object {
        /** The running service instance (used by the accessibility service to deliver volume keys). */
        @Volatile
        var current: VideoRecordingService? = null

        const val TAG = "VideoRecordingService"
        const val CHANNEL_ID = "cam2vault_recording_channel"
        const val NOTIFICATION_ID = 4001
        const val ACTION_STOP_RECORDING = "com.example.cam2vault.action.STOP"
        const val ACTION_DISARM = "com.example.cam2vault.action.DISARM"
        private const val VIB_START = 0
        private const val VIB_STOP = 1
        private const val VIB_ERROR = 2
    }
}
