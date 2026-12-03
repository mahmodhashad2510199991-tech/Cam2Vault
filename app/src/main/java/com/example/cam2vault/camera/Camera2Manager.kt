package com.example.cam2vault.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.CamcorderProfile
import android.media.Image
import android.media.ImageReader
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
    private var meterReader: ImageReader? = null
    private var lastMeterAt = 0L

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
            val parts = ArrayList<String>()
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
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)

        // Auto aperture ("brightness 3"): needs manual sensor control + a small stream to measure the brightness
        val auto = if (config.brightness >= 3) createAutoExposure(characteristics, config) else null
        val sessionSurfaces = ArrayList<Surface>(surfaces)
        var meter: ImageReader? = null
        if (auto != null) {
            meter = createMeterReader(characteristics)
            if (meter != null) {
                meterReader = meter
                sessionSurfaces.add(meter.surface)
            }
        }
        val meterLocal: ImageReader? = meter
        val autoCtl = if (meterLocal != null) auto else null

        device.createCaptureSession(sessionSurfaces, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                try {
                    if (autoCtl != null && meterLocal != null) {
                        startManualLoop(device, session, characteristics, config, sessionSurfaces, meterLocal, autoCtl)
                        Log.i(TAG, "Auto-aperture session ready")
                    } else {
                        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        for (s in surfaces) builder.addTarget(s)

                        builder.set(
                            CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                        )

                        val aeRanges = characteristics
                            .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                            ?: emptyArray()
                        val chosenRange = (if (config.brightness >= 2) {
                            // lets the camera lower the frame rate in the dark so every frame gets more light
                            aeRanges.filter { it.upper == config.fps }.minByOrNull { it.lower }
                        } else null)
                            ?: aeRanges.firstOrNull { it.lower == config.fps && it.upper == config.fps }
                            ?: aeRanges.filter { it.upper == config.fps }.maxByOrNull { it.lower }
                            ?: Range(config.fps, config.fps)
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosenRange)
                        applyBrightness(builder, characteristics, config.brightness)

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
                    }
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

    private fun createAutoExposure(ch: CameraCharacteristics, config: VideoConfig): AutoExposure? {
        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
        if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) return null
        val isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        val expRange = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        val apertures = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: floatArrayOf()
        val frameSec = 1.0 / config.fps
        val tMax = minOf(frameSec * 0.95, expRange.upper / 1e9)
        val tMin = maxOf(expRange.lower / 1e9, 1.0 / 20000.0)
        if (tMax <= tMin) return null
        return AutoExposure(apertures, isoRange.lower, minOf(isoRange.upper, MAX_AUTO_ISO), tMin, tMax)
    }

    /** Small YUV stream used only to measure how bright the picture is. Null if the phone has none. */
    private fun createMeterReader(ch: CameraCharacteristics): ImageReader? {
        return try {
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return null
            val size = sizes
                .filter { it.width >= 160 && it.height >= 120 }
                .minByOrNull { kotlin.math.abs(it.width * it.height - 320 * 240) }
                ?: return null
            ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        } catch (e: Exception) {
            Log.e(TAG, "createMeterReader failed: ${e.message}")
            null
        }
    }

    /** Manual exposure loop: measure -> pick aperture / shutter / ISO -> send a new repeating request. */
    private fun startManualLoop(
        device: CameraDevice,
        session: CameraCaptureSession,
        ch: CameraCharacteristics,
        config: VideoConfig,
        targets: List<Surface>,
        reader: ImageReader,
        ctl: AutoExposure
    ) {
        val frameNs = (1_000_000_000.0 / config.fps).toLong()
        val hasAperture = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.isNotEmpty() == true

        fun applyParams(p: AutoExposure.Params) {
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            for (s in targets) b.addTarget(s)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, p.exposureNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, p.iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(frameNs, p.exposureNs))
            if (hasAperture) b.set(CaptureRequest.LENS_APERTURE, p.aperture)
            session.setRepeatingRequest(b.build(), captureCallback, backgroundHandler)
        }

        applyParams(ctl.current)
        lastMeterAt = 0L
        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.elapsedRealtime()
                if (now - lastMeterAt >= METER_INTERVAL_MS) {
                    lastMeterAt = now
                    val next = ctl.update(meanLuma(image), now)
                    if (next != null) applyParams(next)
                }
            } catch (e: Exception) {
                Log.e(TAG, "auto exposure step failed: ${e.message}")
            } finally {
                image.close()
            }
        }, backgroundHandler)
    }

    /** Average brightness of the centre of the picture (0..255). */
    private fun meanLuma(image: Image): Double {
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        var sum = 0L
        var count = 0
        var y = h / 5
        while (y < h * 4 / 5) {
            var x = w / 5
            while (x < w * 4 / 5) {
                val index = y * rowStride + x * pixelStride
                if (index < buf.limit()) {
                    sum += (buf.get(index).toInt() and 0xFF)
                    count++
                }
                x += 4
            }
            y += 4
        }
        return if (count > 0) sum.toDouble() / count else AutoExposure.TARGET_LUMA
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
                        try {
                            applyBrightness(
                                builder,
                                cameraManager.getCameraCharacteristics(cameraId),
                                config.brightness
                            )
                        } catch (e: Exception) {
                            Log.e(TAG, "applyBrightness failed: ${e.message}")
                        }
                        builder.set(
                            CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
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

    /**
     * Night brightness. At high fps every frame can only be exposed for 1/fps seconds, so the picture is dark.
     * A positive exposure compensation makes the auto-exposure raise the sensor gain (brighter, a bit noisier).
     */
    private fun applyBrightness(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        level: Int
    ) {
        if (level <= 0) return
        // Variable-aperture phones (e.g. Mate 50 Pro, f/1.4 - f/4.0): ask for the widest opening.
        // Camera2 only guarantees this with manual exposure, so some phones ignore it; the live readout shows the truth.
        val apertures = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        if (apertures != null && apertures.size > 1) {
            val widest = apertures.minOrNull()
            if (widest != null) builder.set(CaptureRequest.LENS_APERTURE, widest)
        }
        val range = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val step = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        if (range != null && step != null && step.toDouble() > 0.0) {
            val wanted = if (level >= 2) {
                range.upper
            } else {
                (2.0 / step.toDouble()).roundToInt().coerceIn(range.lower, range.upper)
            }
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, wanted)
            Log.d(TAG, "AE compensation index=$wanted (range=$range step=$step)")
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
        closeMeterReader()
    }

    private fun closeMeterReader() {
        try {
            meterReader?.setOnImageAvailableListener(null, null)
            meterReader?.close()
        } catch (_: Exception) {
        }
        meterReader = null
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
        closeMeterReader()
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
        private const val METER_INTERVAL_MS = 200L
        private const val MAX_AUTO_ISO = 6400
    }
}
