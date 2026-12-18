package com.example.cam2vault.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.CamcorderProfile
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.example.cam2vault.data.RecordingModes
import com.example.cam2vault.data.VideoConfig
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import java.util.Locale
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Camera2 helper.
 *
 * - [queryModes] returns the two supported modes: 4K 60fps and 1080p 120fps.
 * - The recording service owns an instance of this class for the whole recording, so recording does
 *   not depend on the Activity staying alive.
 */
class Camera2Manager(private val context: Context) {

    private val cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    /** Called on the main thread if the camera is taken away while recording (another app, error...). */
    @Volatile
    var onCameraLost: (() -> Unit)? = null

    /** Live "what the lens is really doing" text (aperture, shutter, ISO), about once a second, on the main thread. */
    @Volatile
    var onCaptureInfo: ((String) -> Unit)? = null

    private var lastInfoAt = 0L
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastInfoAt < 1000) return
            lastInfoAt = now
            val aperture = result.get(CaptureResult.LENS_APERTURE)
            val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val frameNs = result.get(CaptureResult.SENSOR_FRAME_DURATION)
            val parts = ArrayList<String>()
            if (frameNs != null && frameNs > 0) parts.add((1_000_000_000.0 / frameNs).roundToInt().toString() + "fps")
            if (aperture != null) parts.add("f/" + String.format(Locale.US, "%.1f", aperture))
            if (exposureNs != null && exposureNs > 0) {
                parts.add("1/" + (1_000_000_000.0 / exposureNs).roundToInt())
            }
            if (iso != null) parts.add("ISO $iso")
            if (parts.isNotEmpty()) {
                val text = parts.joinToString(" • ")
                mainHandler.post { onCaptureInfo?.invoke(text) }
            }
        }
    }

    init {
        startBackgroundThread()
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("Camera2BackgroundThread").apply {
            start()
            backgroundHandler = Handler(looper)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Modes
    // ---------------------------------------------------------------------------------------------

    fun queryModes(cameraId: String): RecordingModes {
        val ch = try {
            cameraManager.getCameraCharacteristics(cameraId)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read characteristics", e)
            null
        }
        val map = ch?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        return RecordingModes(
            uhd60 = build4k60(cameraId, map),
            slowMo = if (map != null && ch != null) buildSlowMo(map, ch) else null
        )
    }

    private fun build4k60(cameraId: String, map: StreamConfigurationMap?): VideoConfig {
        val size = Size(3840, 2160)
        var verified = false
        if (map != null) {
            val sizes = map.getOutputSizes(MediaRecorder::class.java) ?: emptyArray()
            val sizeOk = sizes.any { it.width == size.width && it.height == size.height }
            val minDurationNs = try {
                map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
            } catch (e: Exception) {
                0L
            }
            val sizeMaxFps = if (minDurationNs > 0) (1_000_000_000.0 / minDurationNs).toInt() else 0
            verified = sizeOk && (sizeMaxFps >= 59 || profileFrameRate(cameraId, size) >= 59)
            Log.d(TAG, "4K sizeOk=$sizeOk sizeMaxFps=$sizeMaxFps verified=$verified")
        }
        val hevc = chooseHevc(size.width, size.height, 60)
        return VideoConfig(
            id = "4k60",
            resolution = size,
            fps = 60,
            bitrate = bitrateFor(size.width, size.height, 60, hevc),
            label = if (verified) "4K • 60fps" else "4K • 60fps (تجريبي)",
            useHevc = hevc,
            isHighSpeed = false,
            withAudio = true
        )
    }

    /**
     * 120fps mode (1080p). Prefers the constrained high-speed API when the phone offers a 120fps range,
     * otherwise a normal Camera2 session with a constant 120fps AE range. Null if neither exists.
     */
    private fun buildSlowMo(map: StreamConfigurationMap, ch: CameraCharacteristics): VideoConfig? {
        val target = 120
        val sizes = try {
            map.highSpeedVideoSizes
        } catch (e: Exception) {
            null
        }
        if (sizes != null) {
            val candidates = ArrayList<Pair<Size, Range<Int>>>()
            for (s in sizes) {
                val ranges = try {
                    map.getHighSpeedVideoFpsRangesFor(s)
                } catch (e: Exception) {
                    null
                } ?: continue
                val best = ranges.filter { it.upper == target }.maxByOrNull { it.lower } ?: continue
                candidates.add(s to best)
            }
            val chosen = candidates.firstOrNull { it.first.width == 1920 && it.first.height == 1080 }
                ?: candidates.maxByOrNull { it.first.width * it.first.height }
            if (chosen != null) {
                val size = chosen.first
                val range = chosen.second
                val hevc = chooseHevc(size.width, size.height, target)
                Log.d(TAG, "120fps high-speed: ${size.width}x${size.height} range=$range hevc=$hevc")
                return VideoConfig(
                    id = "slowmo",
                    resolution = size,
                    fps = target,
                    fpsMin = range.lower,
                    bitrate = bitrateFor(size.width, size.height, target, hevc),
                    label = "${size.height}p • ${target}fps",
                    useHevc = hevc,
                    isHighSpeed = true,
                    // No audio in high-speed sessions (a mic attached makes many phones fail).
                    withAudio = false
                )
            }
        }
        return normal120(map, ch)
    }

    /** 1080p @ 120fps through a normal Camera2 session (needs a 120fps AE range and recorder support). */
    private fun normal120(map: StreamConfigurationMap, ch: CameraCharacteristics): VideoConfig? {
        return try {
            val target = 120
            val size = Size(1920, 1080)
            val sizes = map.getOutputSizes(MediaRecorder::class.java) ?: return null
            if (sizes.none { it.width == size.width && it.height == size.height }) return null
            val minDurationNs = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
            val sizeMaxFps = if (minDurationNs > 0) (1_000_000_000.0 / minDurationNs).toInt() else 0
            val aeOk = (ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray())
                .any { it.upper == target }
            if (sizeMaxFps < target || !aeOk) return null
            val hevc = chooseHevc(size.width, size.height, target)
            VideoConfig(
                id = "slowmo",
                resolution = size,
                fps = target,
                bitrate = bitrateFor(size.width, size.height, target, hevc),
                label = "${size.height}p • ${target}fps",
                useHevc = hevc,
                isHighSpeed = false,
                withAudio = true
            )
        } catch (e: Exception) {
            Log.e(TAG, "normal120 failed", e)
            null
        }
    }

    /** Fallback used when the high-speed 120fps session fails: the same mode through a normal session. */
    fun normalSessionSlowMoFallback(cameraId: String, base: VideoConfig): VideoConfig? {
        return try {
            val ch = cameraManager.getCameraCharacteristics(cameraId)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            normal120(map, ch)
        } catch (e: Exception) {
            Log.e(TAG, "normalSessionSlowMoFallback failed", e)
            null
        }
    }

    /** Finds a back camera that exposes high-speed recording to apps (the default camera is checked first). */
    fun findSlowMo(defaultId: String): Pair<String, VideoConfig>? {
        val ids = ArrayList<String>()
        ids.add(defaultId)
        for (id in cameraManager.cameraIdList) if (id != defaultId) ids.add(id)
        for (id in ids) {
            try {
                val ch = cameraManager.getCameraCharacteristics(id)
                if (ch.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                val cfg = buildSlowMo(map, ch)
                if (cfg != null) return Pair(id, cfg)
            } catch (e: Exception) {
                Log.e(TAG, "findSlowMo($id) failed: ${e.message}")
            }
        }
        return null
    }

    /** Plain-text report of what the phone exposes to apps (used to debug slow-mo on a specific phone). */
    fun diagnostics(defaultId: String): String {
        val sb = StringBuilder()
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("Default back camera: $defaultId")
        sb.appendLine(
            "HEVC enc: 1080p240=${encoderSupports("video/hevc", 1920, 1080, 240)} " +
                    "1080p120=${encoderSupports("video/hevc", 1920, 1080, 120)} " +
                    "4K60=${encoderSupports("video/hevc", 3840, 2160, 60)}"
        )
        sb.appendLine(
            "AVC enc: 1080p240=${encoderSupports("video/avc", 1920, 1080, 240)} " +
                    "1080p120=${encoderSupports("video/avc", 1920, 1080, 120)} " +
                    "4K60=${encoderSupports("video/avc", 3840, 2160, 60)}"
        )
        for (id in cameraManager.cameraIdList) {
            try {
                val ch = cameraManager.getCameraCharacteristics(id)
                val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    else -> "external"
                }
                val level = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.joinToString(",") ?: ""
                sb.appendLine("--- camera $id ($facing) hwLevel=$level caps=[$caps]  (9 = HIGH_SPEED_VIDEO)")
                val apertures = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString(",") ?: "-"
                val iso = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val exposure = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val evRange = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                val evStep = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
                sb.appendLine("apertures=[$apertures] ISO=$iso exposure(ns)=$exposure EV=$evRange step=$evStep")
                val sceneModes = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)?.joinToString(",") ?: "-"
                val aeRegions = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE)
                sb.appendLine("sceneModes=[$sceneModes] (18 = HDR) maxAeRegions=$aeRegions")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    sb.appendLine("physical ids: ${ch.physicalCameraIds.joinToString(",")}")
                }
                val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                if (map == null) {
                    sb.appendLine("no stream map")
                    continue
                }
                val hs = try {
                    map.highSpeedVideoSizes
                } catch (e: Exception) {
                    null
                }
                if (hs == null || hs.isEmpty()) {
                    sb.appendLine("high-speed sizes: none")
                } else {
                    for (size in hs) {
                        val ranges = try {
                            map.getHighSpeedVideoFpsRangesFor(size).joinToString(" ")
                        } catch (e: Exception) {
                            "?"
                        }
                        sb.appendLine("HS ${size.width}x${size.height}: $ranges")
                    }
                }
                val ae = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString(" ") ?: ""
                sb.appendLine("AE ranges: $ae")
                for (size in listOf(Size(3840, 2160), Size(1920, 1080))) {
                    val d = try {
                        map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
                    } catch (e: Exception) {
                        0L
                    }
                    val fps = if (d > 0) (1_000_000_000.0 / d).toInt() else 0
                    sb.appendLine("recorder ${size.width}x${size.height}: maxFps=$fps")
                }
            } catch (e: Exception) {
                sb.appendLine("camera $id error: ${e.message}")
            }
        }
        return sb.toString()
    }

    private fun profileFrameRate(cameraId: String, size: Size): Int {
        return try {
            val id = cameraId.toInt()
            val quality = when {
                size.width >= 3840 -> CamcorderProfile.QUALITY_2160P
                size.width >= 1920 -> CamcorderProfile.QUALITY_1080P
                else -> CamcorderProfile.QUALITY_720P
            }
            if (CamcorderProfile.hasProfile(id, quality)) {
                CamcorderProfile.get(id, quality)?.videoFrameRate ?: 0
            } else 0
        } catch (e: Exception) {
            0
        }
    }

    private fun encoderSupports(mime: String, width: Int, height: Int, fps: Int): Boolean {
        return try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder &&
                        info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                        try {
                            info.getCapabilitiesForType(mime).videoCapabilities
                                .areSizeAndRateSupported(width, height, fps.toDouble())
                        } catch (e: Exception) {
                            false
                        }
            }
        } catch (e: Exception) {
            false
        }
    }

    /** HEVC when the encoder can do it, otherwise H.264, otherwise HEVC anyway (let the recorder decide). */
    private fun chooseHevc(width: Int, height: Int, fps: Int): Boolean {
        if (encoderSupports("video/hevc", width, height, fps)) return true
        if (encoderSupports("video/avc", width, height, fps)) return false
        return true
    }

    private fun bitrateFor(width: Int, height: Int, fps: Int, hevc: Boolean): Int {
        val bitsPerPixel = if (hevc) 0.08 else 0.12
        val raw = (width.toDouble() * height * fps * bitsPerPixel).toLong()
        return raw.coerceIn(8_000_000L, 80_000_000L).toInt()
    }

    // ---------------------------------------------------------------------------------------------
    // Camera + session
    // ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    suspend fun openCamera(cameraId: String): CameraDevice = suspendCancellableCoroutine { cont ->
        val handler = backgroundHandler
        if (handler == null) {
            cont.resumeWithException(IllegalStateException("الكاميرا اتقفلت"))
            return@suspendCancellableCoroutine
        }
        // openCamera() is a blocking binder call on some phones: keep it off the main thread.
        handler.post {
            try {
                cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        if (cont.isActive) cont.resume(camera) else camera.close()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        cameraDevice = null
                        if (cont.isActive) {
                            cont.resumeWithException(RuntimeException("الكاميرا اتفصلت"))
                        } else {
                            mainHandler.post { onCameraLost?.invoke() }
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        cameraDevice = null
                        if (cont.isActive) {
                            cont.resumeWithException(RuntimeException("فشل فتح الكاميرا (كود $error)"))
                        } else {
                            mainHandler.post { onCameraLost?.invoke() }
                        }
                    }
                }, handler)
            } catch (e: Exception) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }
    }

    /**
     * Starts the capture session. Normal session for 4K60, constrained high-speed session for slow-mo.
     * [onReady] / [onError] are always delivered on the main thread.
     */
    fun startRecordingCaptureSession(
        cameraId: String,
        config: VideoConfig,
        recorderSurface: Surface,
        previewSurface: Surface?,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        val device = cameraDevice
        val handler = backgroundHandler
        if (device == null || handler == null) {
            mainHandler.post { onError("الكاميرا مش مفتوحة") }
            return
        }

        // Configuring streams is a blocking binder call (can take seconds, or hang, on some phones
        // in high-speed mode): never do it on the main thread.
        handler.post {
            try {
                try {
                    captureSession?.close()
                } catch (_: Exception) {
                }
                captureSession = null

                val surfaces = ArrayList<Surface>()
                surfaces.add(recorderSurface)
                if (previewSurface != null && previewSurface.isValid) surfaces.add(previewSurface)

                if (config.isHighSpeed) {
                    startHighSpeedSession(device, cameraId, config, surfaces, onReady, onError)
                } else {
                    startNormalSession(device, cameraId, config, surfaces, onReady, onError)
                }
            } catch (e: Exception) {
                Log.e(TAG, "createCaptureSession failed", e)
                mainHandler.post { onError(e.message ?: "فشل إنشاء جلسة الكاميرا") }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun startNormalSession(
        device: CameraDevice,
        cameraId: String,
        config: VideoConfig,
        surfaces: List<Surface>,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                try {
                    val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                    val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    for (s in surfaces) builder.addTarget(s)

                    // Everything automatic: auto focus, auto exposure, auto white balance
                    builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    builder.set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    )

                    // The camera may lower the frame rate a little in the dark (like the stock camera app)
                    // so every frame gets more light. In good light it stays at the full fps.
                    val aeRanges = characteristics
                        .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        ?: emptyArray()
                    val candidates = aeRanges.filter { it.upper == config.fps }
                    val chosenRange = candidates.filter { it.lower >= 24 }.minByOrNull { it.lower }
                        ?: candidates.maxByOrNull { it.lower }
                        ?: Range(config.fps, config.fps)
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosenRange)

                    // Meter mostly on the middle of the picture, so a bright sky at the edge does not darken everything
                    val maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                    val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    if (maxAeRegions > 0 && active != null) {
                        val w = active.width() * 6 / 10
                        val h = active.height() * 6 / 10
                        val x = active.left + (active.width() - w) / 2
                        val y = active.top + (active.height() - h) / 2
                        builder.set(
                            CaptureRequest.CONTROL_AE_REGIONS,
                            arrayOf(MeteringRectangle(x, y, w, h, MeteringRectangle.METERING_WEIGHT_MAX))
                        )
                    }

                    // HDR scene mode (bright sky + dark buildings in the same picture) when the camera offers it
                    if (config.hdr) {
                        val scenes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                        if (scenes?.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR) == true) {
                            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                            builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_HDR)
                        }
                    }

                    val stabilization = characteristics
                        .get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    if (stabilization?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                        builder.set(
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                        )
                    }

                    session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                    Log.i(TAG, "Normal session ready, fps range=$chosenRange")
                    mainHandler.post { onReady() }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start repeating request", e)
                    mainHandler.post { onError(e.message ?: "فشل بدء الكاميرا") }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "Normal session configure failed")
                mainHandler.post { onError("الجهاز مش بيدعم الإعداد ده (${config.label})") }
            }
        }, backgroundHandler)
    }

    @Suppress("DEPRECATION")
    private fun startHighSpeedSession(
        device: CameraDevice,
        cameraId: String,
        config: VideoConfig,
        surfaces: List<Surface>,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        device.createConstrainedHighSpeedCaptureSession(
            surfaces,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        val highSpeed = session as CameraConstrainedHighSpeedCaptureSession
                        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        for (s in surfaces) builder.addTarget(s)
                        builder.set(
                            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                            Range(config.fpsMin, config.fps)
                        )
                        val requests = highSpeed.createHighSpeedRequestList(builder.build())
                        highSpeed.setRepeatingBurst(requests, captureCallback, backgroundHandler)
                        Log.i(TAG, "High-speed session ready: ${config.fpsMin}-${config.fps}fps")
                        mainHandler.post { onReady() }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to start high-speed burst", e)
                        mainHandler.post { onError(e.message ?: "فشل بدء السلو موشن") }
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "High-speed session configure failed")
                    mainHandler.post { onError("الجهاز مش بيدعم السلو موشن (${config.label})") }
                }
            },
            backgroundHandler
        )
    }

    fun supportsHdrScene(cameraId: String): Boolean {
        return try {
            cameraManager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                ?.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR) == true
        } catch (e: Exception) {
            false
        }
    }

    fun stopCaptureSession() {
        try {
            captureSession?.stopRepeating()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping repeating request", e)
        }
        try {
            captureSession?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing capture session", e)
        }
        captureSession = null
    }

    fun getSensorOrientation(cameraId: String): Int {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        return characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    }

    fun getBackCameraId(): String {
        for (id in cameraManager.cameraIdList) {
            val characteristics = cameraManager.getCameraCharacteristics(id)
            val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return cameraManager.cameraIdList.firstOrNull() ?: "0"
    }

    fun close() {
        onCameraLost = null
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        try {
            backgroundThread?.quitSafely()
        } catch (_: Exception) {
        }
        backgroundThread = null
        backgroundHandler = null
    }

    companion object {
        const val TAG = "Camera2Manager"
    }
}
