package app.hoyu.shot.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import app.hoyu.shot.camera.analyzer.AutoAeLearner
import app.hoyu.shot.camera.analyzer.HistogramAnalyzer
import app.hoyu.shot.model.*
import app.hoyu.shot.sensors.LocationHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class Camera2Controller(
    private val context: Context,
    private val onHistogramReady: (HistogramData) -> Unit,
    private val onFrameMetadata: (actualIso: Int, actualShutterNanos: Long) -> Unit,
    private val onPhotoSaved: (CapturedPhotoInfo) -> Unit,
    private val onError: (String) -> Unit
) {
    private val TAG = "Camera2Controller"

    val pluginManager = app.hoyu.shot.plugin.PluginManager(context)

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val hardwareInspector = CameraHardwareInspector(context)

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var analysisThread: HandlerThread? = null
    private var analysisHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null

    private var previewSurface: Surface? = null
    private var analysisImageReader: ImageReader? = null
    private var jpegImageReader: ImageReader? = null
    private var rawImageReader: ImageReader? = null
    private var zslImageReader: ImageReader? = null

    private var currentCameraId: String? = null
    private var currentCharacteristics: CameraCharacteristics? = null
    private val histogramAnalyzer = HistogramAnalyzer()
    private val autoAeLearner = AutoAeLearner(context)

    private var isCapturing = false
    private var isAeLocked = false
    private var isAfLocked = false
    private var isCenterFocusLocked = false

    private val locationHelper = LocationHelper(context)
    var isGeotaggingEnabled = false
        set(value) {
            field = value
            syncLocationListening()
        }
    var isSunCompassLocationNeeded = false
        set(value) {
            field = value
            syncLocationListening()
        }

    private fun syncLocationListening() {
        if ((isGeotaggingEnabled || isSunCompassLocationNeeded) && locationHelper.hasLocationPermission()) {
            locationHelper.startListening()
        } else {
            locationHelper.stopListening()
        }
    }
    @Volatile var isExifSoftwareTagEnabled: Boolean = true
    @Volatile private var lastCapturedIso: Int? = null
    @Volatile private var lastCapturedExposureNanos: Long? = null
    var onExposureCompleted: (() -> Unit)? = null
    var onLongExposureStateChanged: ((Boolean) -> Unit)? = null
    var onCaptureError: ((String) -> Unit)? = null
    var onOverlayDataReady: ((ViewfinderOverlayData) -> Unit)? = null
    var onBlurredBackdropReady: ((androidx.compose.ui.graphics.ImageBitmap) -> Unit)? = null
    @Volatile var isHistogramOverlayEnabled: Boolean = false
    @Volatile var isPeakingOverlayEnabled: Boolean = false
    @Volatile var isZebraOverlayEnabled: Boolean = false
    @Volatile var isBlurBackdropNeeded: Boolean = false
    @Volatile var isHqViewportEnabled: Boolean = true
    @Volatile var isZeroShutterLagEnabled: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                val task = Runnable {
                    if (cameraDevice != null && currentCharacteristics != null) {
                        createCaptureSession()
                    }
                }
                val handler = backgroundHandler
                if (handler != null && Looper.myLooper() != handler.looper) {
                    handler.post(task)
                } else {
                    task.run()
                }
            }
        }
    @Volatile var isDynamicZslEnabled: Boolean = true
    /** HZM rolling buffer rate (frames kept per second). Real rate is capped by the preview stream fps. */
    @Volatile var zslBufferFps: Int = 18
        set(value) { field = value.coerceIn(1, 60) }
    @Volatile private var isAfFocusedOrActive: Boolean = false
    @Volatile private var lastAfFocusAcquiredTimeMs: Long = 0L
    @Volatile var colorProfile: ColorProfile = ColorProfile.NATURAL
    @Volatile var isHdrEnabled: Boolean = false

    private data class HdrBurstBuffer(
        val id: Long,
        val exifSnapshot: CaptureExifSnapshot,
        val frames: Array<ByteArray?> = arrayOfNulls(3),
        var receivedCount: Int = 0
    )
    private val hdrLock = Any()
    private val pendingHdrBursts = mutableListOf<HdrBurstBuffer>()
    private val pendingJpegSnapshots = mutableListOf<CaptureExifSnapshot>()
    private var nextHdrBurstId: Long = 1L
    // Zero Shutter Lag (ZSL) Rolling Frame Ring Buffer
    // Buffers recent uncompressed android.media.Image instances with ZERO CPU COPY overhead in preview loop.
    // Frame conversion to NV21/JPEG is deferred ONLY to the instant the shutter button is touched.
    private data class ZslRollingFrame(
        val sensorTimestampNanos: Long,
        val captureTimeNanos: Long,
        val image: android.media.Image,
        val width: Int,
        val height: Int,
        val sensorIso: Int,
        val sensorExposureNanos: Long
    )
    private val zslBufferLock = Any()
    private val zslRollingBuffer = java.util.ArrayDeque<ZslRollingFrame>(4)
    private var lastRollingFrameCaptureTimeNanos: Long = 0L
    private var isZslTargetAttached: Boolean = false

    private fun isZslEligible(): Boolean {
        if (!isZeroShutterLagEnabled || isRawCaptureEnabled || captureFormat != CaptureFormat.JPEG) return false
        if (currentFlashMode != FlashMode.OFF || lastMeasuredShutter >= 200_000_000L) return false
        // Simulated viewfinder frames don't have the real exposure -> never save them as the photo
        if (isPreviewExposureSimulated) return false

        // Dynamic HZM: if enabled, only buffer when camera has detected focus or is actively focusing,
        // or when manual focus is active.
        if (isDynamicZslEnabled && !currentIsManualFocus) {
            val isFocusedRecently = isAfFocusedOrActive || (System.currentTimeMillis() - lastAfFocusAcquiredTimeMs <= 1800L)
            if (!isFocusedRecently) {
                return false
            }
        }
        return true
    }
    // so CameraBackgroundThread stays free for zero-lag shutter & ImageReader callbacks.
    private val postProcessExecutor = Executors.newFixedThreadPool(2)
    private val activePostProcessCount = java.util.concurrent.atomic.AtomicInteger(0)
    var onPendingPostProcessCountChanged: ((Int) -> Unit)? = null

    private fun enqueuePostProcess(task: () -> Unit) {
        val count = activePostProcessCount.incrementAndGet()
        onPendingPostProcessCountChanged?.invoke(count)
        postProcessExecutor.execute {
            try {
                task()
            } finally {
                val remaining = activePostProcessCount.decrementAndGet().coerceAtLeast(0)
                onPendingPostProcessCountChanged?.invoke(remaining)
            }
        }
    }
    private var isAnalysisTargetAttached: Boolean = false
    // Whether the analysis surface is part of the CURRENT session's configured outputs.
    // Adding a target that isn't configured makes setRepeatingRequest throw -> preview stuck on old request.
    @Volatile private var isAnalysisSurfaceConfigured: Boolean = false
    @Volatile private var isSessionRebuildPending: Boolean = false
    @Volatile private var isFallbackSession: Boolean = false
    // Simulated viewfinder exposure (like stock camera apps): preview frames are capped at this shutter
    // and brightness is compensated with ISO; the still capture uses realCaptureIso / realCaptureShutter.
    private val PREVIEW_MAX_SHUTTER_NANOS = 33_333_333L
    @Volatile private var isPreviewExposureSimulated: Boolean = false
    @Volatile private var realCaptureIso: Int = 100
    @Volatile private var realCaptureShutter: Long = 10_000_000L
    @Volatile private var previewIsoApplied: Int = 100
    @Volatile private var previewShutterApplied: Long = 10_000_000L
    private val applySettingsRunnable = Runnable { applyAllSettingsInternal() }
    private var lastBackdropGeneratedMs: Long = 0L
    var captureFormat: CaptureFormat = CaptureFormat.JPEG
        set(value) {
            field = value
            isRawCaptureEnabled = (value == CaptureFormat.RAW || value == CaptureFormat.RAW_JPEG)
        }
    var isRawCaptureEnabled: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                val task = Runnable {
                    val chars = currentCharacteristics
                    if (cameraDevice != null && chars != null) {
                        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        if (map != null) {
                            setupRawImageReader(map, chars)
                            createCaptureSession()
                        }
                    }
                }
                val handler = backgroundHandler
                if (handler != null && Looper.myLooper() != handler.looper) {
                    handler.post(task)
                } else {
                    task.run()
                }
            }
        }
    private var isRawStreamConfigured = false
    private val rawPairingLock = Any()
    private val pendingRawImages = LinkedHashMap<Long, android.media.Image>()
    private val pendingRawResults = LinkedHashMap<Long, Pair<TotalCaptureResult, Int>>()
    private var openRetryCount = 0

    fun hasLocationPermission(): Boolean = locationHelper.hasLocationPermission()

    fun getBestLocation(): android.location.Location? = locationHelper.getBestLocation()

    fun setOnLocationUpdated(callback: ((android.location.Location) -> Unit)?) {
        locationHelper.onLocationChangedCallback = callback
    }

    fun resumeLocation() {
        syncLocationListening()
    }

    fun pauseLocation() {
        locationHelper.stopListening()
    }

    var currentExposureMode = ExposureMode.AUTO
    var currentIso = 100
    var currentShutterNanos = 10_000_000L
    var currentFocusDistance = 0f
    var currentIsManualFocus = false
    var currentEvIndex = 0
    var currentWbPreset = WhiteBalancePreset.AUTO
    var currentKelvin = 5500
    var currentZoomRatio = 1.0f
    var currentFlashMode = FlashMode.OFF
    var currentNoiseReduction = NoiseReductionMode.FAST
    var currentSharpness = SharpnessMode.NORMAL
    var targetResolution: Pair<Int, Int>? = null
    var deviceOrientationDegrees: Int = 0
    private var lastJpegOrientation: Int = 0

    var currentAeMeteringRect: MeteringRectangle? = null
    var currentAfMeteringRect: MeteringRectangle? = null
    @Volatile private var spotAeNormX: Float? = null
    @Volatile private var spotAeNormY: Float? = null
    var isSpotAeActive: Boolean = false
    var jpegQuality: Int = 95
    var isMirrorSelfie: Boolean = false
    var antibandingMode: String = "AUTO"
    var cameraSoundMode: String = "VIBRATE"

    @Volatile var lastMeasuredIso = 100
    @Volatile var lastMeasuredShutter = 10_000_000L

    var minShutterLimitNanos: Long? = null
    var maxIsoLimit: Int? = null
    private var isExposureClamped = false
    private var currentClampedIso = 100
    private var currentClampedShutter = 10_000_000L
    private var currentPriorityIso = 100
    private var currentPriorityShutter = 10_000_000L
    private var prevPriorityMode: ExposureMode? = null
    private var prevLockedShutterForS: Long = 0L
    private var prevLockedIsoForI: Int = 0
    @Volatile private var aeMeteringSettleUntilMs = 0L
    @Volatile private var lastPriorityStepDir = 0
    @Volatile private var priorityStepGain = 1.0
    @Volatile private var lastPriorityAdjustMs = 0L
    private var smoothedLearnedBaseLuma = 118.0
    // Real (ISO, shutter) of recent preview frames keyed by SENSOR_TIMESTAMP (== Image.timestamp).
    private val frameExposureLog = object : LinkedHashMap<Long, Pair<Int, Long>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<Int, Long>>?) = size > 32
    }
    @Volatile private var isHardwareAeConverged = false
    private var lastAutoLearnMs = 0L
    @Volatile private var lastMeteringAdjustMs = 0L
    private var clampReleaseCooldownUntilMs = 0L
    private var forceHardwareAeOnce = false
    private var lastHistogramFrameMs = 0L
    private var lastFallbackProbeMs = 0L
    private var clampedEnteredMs = 0L
    private var lumaCheckCounter = 0

    private val _capabilities = MutableStateFlow<HardwareCapabilities?>(null)
    val capabilities: StateFlow<HardwareCapabilities?> = _capabilities.asStateFlow()

    fun startBackgroundThread() {
        if (backgroundThread == null) {
            backgroundThread = HandlerThread("CameraBackgroundThread").apply {
                start()
                backgroundHandler = Handler(looper)
            }
        }
        if (analysisThread == null) {
            analysisThread = HandlerThread("CameraAnalysisThread").apply {
                start()
                analysisHandler = Handler(looper)
            }
        }
    }

    fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
        } catch (e: InterruptedException) {
            Log.e(TAG, "Error stopping background thread", e)
        }
        analysisThread?.quitSafely()
        try {
            analysisThread?.join()
            analysisThread = null
            analysisHandler = null
        } catch (e: InterruptedException) {
            Log.e(TAG, "Error stopping analysis thread", e)
        }
    }

    private fun needsAnalysisStream(): Boolean {
        val needPriorityMeter = !isAeLocked &&
            (currentExposureMode == ExposureMode.SHUTTER_PRIORITY || currentExposureMode == ExposureMode.ISO_PRIORITY)
        val needClamp = !isAeLocked && isExposureClamped &&
            (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.PROGRAM)
        val needAutoLearn = !isAeLocked && !isExposureClamped && currentEvIndex == 0 &&
            currentFlashMode == FlashMode.OFF &&
            (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.PROGRAM)
        return isHistogramOverlayEnabled ||
            isPeakingOverlayEnabled ||
            isZebraOverlayEnabled ||
            isBlurBackdropNeeded ||
            needPriorityMeter ||
            needClamp ||
            needAutoLearn
    }

    // Streams that must be present persistently (worth a session rebuild). Blur backdrop,
    // limit-clamp, and Auto-AE learning are opportunistic: they use the analysis stream if configured.
    private fun needsPersistentAnalysisStream(): Boolean {
        val needPriorityMeter = !isAeLocked &&
            (currentExposureMode == ExposureMode.SHUTTER_PRIORITY || currentExposureMode == ExposureMode.ISO_PRIORITY)
        return isHistogramOverlayEnabled || isPeakingOverlayEnabled || isZebraOverlayEnabled || needPriorityMeter
    }

    fun refreshAnalysisStream() {
        scheduleApplySettings()
    }

    /** Serializes all preview request mutations on the camera thread and coalesces rapid dial updates. */
    private fun scheduleApplySettings() {
        val handler = backgroundHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.removeCallbacks(applySettingsRunnable)
            handler.post(applySettingsRunnable)
        } else {
            applyAllSettingsInternal()
        }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        cameraId: String,
        previewSurface: Surface,
        targetRatio: AspectRatio,
        onPreviewSizeCalculated: (width: Int, height: Int) -> Unit
    ) {
        this.previewSurface = previewSurface
        this.currentCameraId = cameraId
        startBackgroundThread()

        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            currentCharacteristics = chars

            val caps = hardwareInspector.inspectCamera(cameraId)
            _capabilities.value = caps

            val maxPreviewDim = if (isHqViewportEnabled) 1920 else 960
            val optimalPreviewSize = caps?.findOptimalPreviewSize(targetRatio, maxDimension = maxPreviewDim)
                ?: Pair(1280, 720)
            onPreviewSizeCalculated(optimalPreviewSize.first, optimalPreviewSize.second)

            setupImageReaders(chars, targetRatio)

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    openRetryCount = 0
                    cameraDevice = camera
                    createCaptureSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera $cameraId error code: $error")
                    camera.close()
                    cameraDevice = null

                    // If camera was busy (driver still releasing previous device), retry once after 120ms
                    if ((error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                                error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE) &&
                        openRetryCount < 1
                    ) {
                        openRetryCount++
                        Log.w(TAG, "Retrying openCamera for $cameraId after busy error...")
                        backgroundHandler?.postDelayed({
                            openCamera(cameraId, previewSurface, targetRatio, onPreviewSizeCalculated)
                        }, 120L)
                        return
                    }

                    openRetryCount = 0
                    onError("Camera error code: $error")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open camera: ${e.message}", e)
            onError("Cannot open camera: ${e.localizedMessage}")
        }
    }

    fun switchCamera(
        newCameraId: String,
        newSurface: Surface,
        targetRatio: AspectRatio,
        onPreviewSizeCalculated: (width: Int, height: Int) -> Unit
    ) {
        closeCamera()
        // Allow HAL a short breather on the background handler to release hardware device locks
        backgroundHandler?.postDelayed({
            openCamera(newCameraId, newSurface, targetRatio, onPreviewSizeCalculated)
        }, 80L) ?: run {
            openCamera(newCameraId, newSurface, targetRatio, onPreviewSizeCalculated)
        }
    }

    private fun clearPendingRawBuffers() {
        synchronized(rawPairingLock) {
            pendingRawImages.values.forEach { img ->
                try { img.close() } catch (_: Exception) {}
            }
            pendingRawImages.clear()
            pendingRawResults.clear()
        }
    }

    private fun doesSizeMatchSensorForDng(chars: CameraCharacteristics, width: Int, height: Int): Boolean {
        val preCorr = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val pixelSize = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val matchesPre = preCorr != null && preCorr.width() == width && preCorr.height() == height
        val matchesPixel = pixelSize != null && pixelSize.width == width && pixelSize.height == height
        return matchesPre || matchesPixel
    }

    private fun setupRawImageReader(
        map: android.hardware.camera2.params.StreamConfigurationMap,
        chars: CameraCharacteristics
    ) {
        clearPendingRawBuffers()
        rawImageReader?.close()
        rawImageReader = null
        isRawStreamConfigured = false
        if (isRawCaptureEnabled) {
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            val compatibleSizes = rawSizes?.filter { doesSizeMatchSensorForDng(chars, it.width, it.height) }
            val chosenRaw = compatibleSizes?.maxByOrNull { it.width * it.height }
                ?: rawSizes?.maxByOrNull { it.width * it.height }
            val preCorr = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
            val pixelSize = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            Log.i(
                TAG,
                "setupRawImageReader cam=$currentCameraId chosen=${chosenRaw?.width}x${chosenRaw?.height} " +
                    "all=${rawSizes?.joinToString { "${it.width}x${it.height}" }} " +
                    "preCorr=${preCorr?.width()}x${preCorr?.height()} pixel=${pixelSize?.width}x${pixelSize?.height}"
            )
            if (chosenRaw != null) {
                rawImageReader = ImageReader.newInstance(
                    chosenRaw.width, chosenRaw.height, ImageFormat.RAW_SENSOR, 4
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        while (true) {
                            val rawImage = try {
                                reader.acquireNextImage()
                            } catch (e: Exception) {
                                null
                            } ?: break

                            val ts = rawImage.timestamp
                            var matchedResult: Pair<TotalCaptureResult, Int>? = null
                            synchronized(rawPairingLock) {
                                matchedResult = pendingRawResults.remove(ts)
                                if (matchedResult == null) {
                                    // Result hasn't arrived yet: buffer image by timestamp
                                    while (pendingRawImages.size >= 3) {
                                        val oldestKey = pendingRawImages.keys.firstOrNull() ?: break
                                        try { pendingRawImages.remove(oldestKey)?.close() } catch (_: Exception) {}
                                    }
                                    pendingRawImages[ts] = rawImage
                                }
                            }

                            val pair = matchedResult
                            if (pair != null) {
                                val activeChars = currentCharacteristics
                                try {
                                    if (activeChars != null) {
                                        saveDngImage(rawImage, activeChars, pair.first, pair.second)
                                    }
                                } catch (t: Throwable) {
                                    Log.e(TAG, "Failed saving DNG on image arrival", t)
                                    onCaptureError?.invoke("RAW (DNG) save failed: ${t.message}")
                                } finally {
                                    try { rawImage.close() } catch (_: Exception) {}
                                }
                            }
                        }
                    }, backgroundHandler)
                }
            }
        }
    }

    /**
     * Converts a YUV_420_888 Image into a tightly packed NV21 byte array.
     */
    private fun yuv420888ToNv21(image: android.media.Image): ByteArray? {
        val planes = image.planes
        if (planes.size < 3) return null
        val width = image.width
        val height = image.height
        val nv21 = ByteArray(width * height * 3 / 2)

        val yBuffer = planes[0].buffer
        val uBuffer = planes[1].buffer
        val vBuffer = planes[2].buffer

        val yRowStride = planes[0].rowStride
        val yPixelStride = planes[0].pixelStride
        val uRowStride = planes[1].rowStride
        val uPixelStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixelStride = planes[2].pixelStride

        var pos = 0
        // Copy Y channel
        if (yPixelStride == 1 && yRowStride == width) {
            val remaining = yBuffer.remaining().coerceAtMost(width * height)
            yBuffer.get(nv21, 0, remaining)
            pos = width * height
        } else {
            for (row in 0 until height) {
                val rowStart = row * yRowStride
                for (col in 0 until width) {
                    nv21[pos++] = yBuffer.get(rowStart + col * yPixelStride)
                }
            }
        }

        // Copy UV interleaved (NV21: V followed by U)
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        for (row in 0 until chromaHeight) {
            val uRowStart = row * uRowStride
            val vRowStart = row * vRowStride
            for (col in 0 until chromaWidth) {
                val v = vBuffer.get(vRowStart + col * vPixelStride)
                val u = uBuffer.get(uRowStart + col * uPixelStride)
                nv21[pos++] = v
                nv21[pos++] = u
            }
        }
        return nv21
    }

    private fun setupZslImageReader(
        map: android.hardware.camera2.params.StreamConfigurationMap,
        targetRatio: AspectRatio,
        targetRes: Pair<Int, Int>?
    ) {
        synchronized(zslBufferLock) {
            zslRollingBuffer.forEach {
                try { it.image.close() } catch (_: Exception) {}
            }
            zslRollingBuffer.clear()
        }
        zslImageReader?.close()
        zslImageReader = null

        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
        val targetRatioVal = when (targetRatio) {
            AspectRatio.RATIO_4_3 -> 4.0 / 3.0
            AspectRatio.RATIO_16_9 -> 16.0 / 9.0
            AspectRatio.RATIO_1_1 -> 1.0
            AspectRatio.RATIO_3_2 -> 3.0 / 2.0
        }
        val matchingYuv = yuvSizes.filter {
            Math.abs((it.width.toDouble() / it.height.toDouble()) - targetRatioVal) < 0.05
        }

        // Exact match with user's chosen resolution if selected; otherwise maximum sensor size
        val chosenYuvSize: Size? = if (targetRes != null) {
            val (w, h) = targetRes
            matchingYuv.find { it.width == w && it.height == h }
                ?: matchingYuv.maxByOrNull { it.width * it.height }
        } else {
            matchingYuv.maxByOrNull { it.width * it.height }
                ?: yuvSizes.maxByOrNull { it.width * it.height }
        }

        if (chosenYuvSize != null) {
            Log.i(TAG, "Configuring ZSL rolling buffer at ${chosenYuvSize.width}x${chosenYuvSize.height} (user resolution match)")
            // MaxImages = 4 allows keeping 2-3 uncompressed images in rolling buffer without starvation
            zslImageReader = ImageReader.newInstance(
                chosenYuvSize.width, chosenYuvSize.height, ImageFormat.YUV_420_888, 4
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = try {
                        reader.acquireLatestImage()
                    } catch (e: Exception) {
                        null
                    } ?: return@setOnImageAvailableListener

                    try {
                        if (!isZslEligible()) {
                            image.close()
                            return@setOnImageAvailableListener
                        }
                        val nowNanos = SystemClock.elapsedRealtimeNanos()
                        // Throttle to the user-selected HZM fps: lower = less heat/battery, higher = finer capture timing.
                        // Small slack so e.g. 30fps doesn't drop every other frame due to timestamp jitter.
                        val minIntervalNanos = (1_000_000_000L / zslBufferFps.coerceIn(1, 60)) * 9 / 10
                        if (nowNanos - lastRollingFrameCaptureTimeNanos >= minIntervalNanos) {
                            lastRollingFrameCaptureTimeNanos = nowNanos
                            val rFrame = ZslRollingFrame(
                                sensorTimestampNanos = image.timestamp,
                                captureTimeNanos = nowNanos,
                                image = image,
                                width = image.width,
                                height = image.height,
                                sensorIso = lastMeasuredIso,
                                sensorExposureNanos = lastMeasuredShutter
                            )
                            var discardedFrame: ZslRollingFrame? = null
                            synchronized(zslBufferLock) {
                                while (zslRollingBuffer.size >= 2) {
                                    discardedFrame = zslRollingBuffer.pollFirst()
                                    try { discardedFrame?.image?.close() } catch (_: Exception) {}
                                }
                                zslRollingBuffer.addLast(rFrame)
                            }
                        } else {
                            // Drop intermediate frame immediately: zero CPU copy
                            image.close()
                        }
                    } catch (e: Exception) {
                        try { image.close() } catch (_: Exception) {}
                    }
                }, analysisHandler ?: backgroundHandler)
            }
        }
    }

    private fun setupImageReaders(chars: CameraCharacteristics, targetRatio: AspectRatio) {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return

        // 1. Fast Analysis stream (dedicated thread + zero-copy skip when unused)
        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888)
        val optimalYuv = yuvSizes?.minByOrNull { it.width * it.height } ?: yuvSizes?.firstOrNull()
        if (optimalYuv != null) {
            analysisImageReader = ImageReader.newInstance(
                optimalYuv.width, optimalYuv.height, ImageFormat.YUV_420_888, 2
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage()
                    if (image != null) {
                        try {
                            val needPriorityMeter = !isAeLocked &&
                                (currentExposureMode == ExposureMode.SHUTTER_PRIORITY || currentExposureMode == ExposureMode.ISO_PRIORITY)
                            val needClampCheck = !isAeLocked && isExposureClamped &&
                                (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.PROGRAM)
                            val needMetering = needPriorityMeter || needClampCheck
                            val needAutoLearn = !isAeLocked && !isExposureClamped && currentEvIndex == 0 &&
                                currentFlashMode == FlashMode.OFF && isHardwareAeConverged &&
                                (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.PROGRAM)
                            val needOverlays = isPeakingOverlayEnabled || isZebraOverlayEnabled
                            val needBlur = isBlurBackdropNeeded

                            if (!isHistogramOverlayEnabled && !needMetering && !needAutoLearn && !needOverlays && !needBlur) {
                                return@setOnImageAvailableListener
                            }

                            val cChars = currentCharacteristics
                            val sensorOrient = cChars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                            val isFront = cChars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT

                            val nowMs = System.currentTimeMillis()
                            val meterTick = needMetering &&
                                nowMs >= aeMeteringSettleUntilMs &&
                                (nowMs - lastMeteringAdjustMs >= 110L)
                            val learnTick = needAutoLearn && (nowMs - lastAutoLearnMs >= 550L)
                            val shouldAnalyzeHist = meterTick || learnTick || (isHistogramOverlayEnabled && nowMs - lastHistogramFrameMs >= 80L)
                            if (shouldAnalyzeHist) {
                                val hist = histogramAnalyzer.analyze(
                                    image = image,
                                    computeRgb = isHistogramOverlayEnabled,
                                    spotScreenX = spotAeNormX,
                                    spotScreenY = spotAeNormY,
                                    sensorOrientation = sensorOrient,
                                    isFront = isFront
                                )
                                lastHistogramFrameMs = nowMs
                                if (isHistogramOverlayEnabled) {
                                    onHistogramReady(hist)
                                }
                                val frameTs = image.timestamp
                                if (learnTick) {
                                    lastAutoLearnMs = nowMs
                                    val exp = synchronized(frameExposureLog) { frameExposureLog[frameTs] }
                                        ?: (lastMeasuredIso to lastMeasuredShutter)
                                    autoAeLearner.observe(hist, exp.first, exp.second)
                                }
                                if (meterTick) {
                                    lastMeteringAdjustMs = nowMs
                                    backgroundHandler?.post {
                                        adjustClosedLoopExposure(hist, frameTs)
                                    }
                                }
                            }

                            if (needOverlays) {
                                val overlay = histogramAnalyzer.analyzeOverlays(
                                    image = image,
                                    sensorOrientation = sensorOrient,
                                    isFront = isFront,
                                    computePeaking = isPeakingOverlayEnabled,
                                    computeZebra = isZebraOverlayEnabled
                                )
                                onOverlayDataReady?.invoke(overlay)
                            }

                            if (needBlur && nowMs - lastBackdropGeneratedMs >= 70L) {
                                lastBackdropGeneratedMs = nowMs
                                histogramAnalyzer.generateBlurredBackdrop(
                                    image = image,
                                    sensorOrientation = sensorOrient,
                                    isFront = isFront
                                )?.let { bmp ->
                                    onBlurredBackdropReady?.invoke(bmp)
                                }
                            }
                        } catch (e: Exception) {
                            // ignore drop
                        } finally {
                            image.close()
                        }
                    }
                }, analysisHandler ?: backgroundHandler)
            }
        }

        // 2. Full-Res JPEG stream matching aspect ratio
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()
        val targetRatioVal = when (targetRatio) {
            AspectRatio.RATIO_4_3 -> 4.0 / 3.0
            AspectRatio.RATIO_16_9 -> 16.0 / 9.0
            AspectRatio.RATIO_1_1 -> 1.0
            AspectRatio.RATIO_3_2 -> 3.0 / 2.0
        }
        val matchingJpeg = jpegSizes.filter {
            Math.abs((it.width.toDouble() / it.height.toDouble()) - targetRatioVal) < 0.05
        }

        val chosenJpegSize: Size = if (targetResolution != null) {
            val (w, h) = targetResolution!!
            matchingJpeg.find { it.width == w && it.height == h }
                ?: matchingJpeg.maxByOrNull { it.width * it.height }
                ?: Size(4000, 3000)
        } else {
            matchingJpeg.maxByOrNull { it.width * it.height } ?: Size(4000, 3000)
        }

        jpegImageReader = ImageReader.newInstance(
            chosenJpegSize.width, chosenJpegSize.height, ImageFormat.JPEG, 6
        ).apply {
            setOnImageAvailableListener({ reader ->
                while (true) {
                    val image = try {
                        reader.acquireNextImage()
                    } catch (e: Exception) {
                        null
                    } ?: break

                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    image.close()

                    var hdrCompleteTriple: Triple<ByteArray, ByteArray, ByteArray>? = null
                    var hdrSnapshot: CaptureExifSnapshot? = null
                    var singleSnapshot: CaptureExifSnapshot? = null
                    var consumedByHdr = false
                    synchronized(hdrLock) {
                        val burst = pendingHdrBursts.firstOrNull()
                        if (burst != null && burst.receivedCount < 3) {
                            burst.frames[burst.receivedCount] = bytes
                            burst.receivedCount++
                            consumedByHdr = true
                            if (burst.receivedCount == 3) {
                                pendingHdrBursts.removeAt(0)
                                hdrSnapshot = burst.exifSnapshot
                                hdrCompleteTriple = Triple(
                                    burst.frames[0]!!,
                                    burst.frames[1]!!,
                                    burst.frames[2]!!
                                )
                            }
                        } else if (pendingJpegSnapshots.isNotEmpty()) {
                            singleSnapshot = pendingJpegSnapshots.removeAt(0)
                        }
                    }

                    if (hdrCompleteTriple != null) {
                        val (refBytes, underBytes, overBytes) = hdrCompleteTriple!!
                        val snap = hdrSnapshot
                        enqueuePostProcess {
                            saveJpegBytes(
                                refBytes,
                                hdrUnderBytes = underBytes,
                                hdrOverBytes = overBytes,
                                exifSnapshot = snap
                            )
                        }
                    } else if (!consumedByHdr) {
                        val snap = singleSnapshot
                        enqueuePostProcess {
                            saveJpegBytes(bytes, exifSnapshot = snap)
                        }
                    }
                }
            }, backgroundHandler)
        }

        // 3. RAW_SENSOR stream (strictly allocated only when RAW is active)
        setupRawImageReader(map, chars)

        // 4. ZSL Rolling Stream (high-resolution YUV matching user's selected resolution)
        setupZslImageReader(map, targetRatio, targetResolution)
    }

    private fun createCaptureSession() {
        val device = cameraDevice ?: run { isSessionRebuildPending = false; return }
        val pSurface = previewSurface ?: run { isSessionRebuildPending = false; return }

        try {
            val includeRawInPrimary = isRawCaptureEnabled && rawImageReader != null
            val includeZsl = isZeroShutterLagEnabled && zslImageReader != null

            // Stream Concurrency Guard (vital for Google Tensor / Pixel ISP):
            // Only attach analysis or ZSL surfaces if they are actually active and configured.
            val surfaces = mutableListOf<Surface>().apply {
                add(pSurface)
                jpegImageReader?.surface?.let { add(it) }
                if (includeRawInPrimary) {
                    rawImageReader?.surface?.let { add(it) }
                }
                if (includeZsl) {
                    zslImageReader?.surface?.let { add(it) }
                }
                // Analysis stream is attached only when needed, avoiding 4-5 stream exhaustion on Pixel
                if (needsAnalysisStream() || (!includeRawInPrimary && !includeZsl)) {
                    analysisImageReader?.surface?.let { add(it) }
                }
            }

            val analysisConfigured = analysisImageReader != null && surfaces.contains(analysisImageReader?.surface)
            val attachAnalysis = needsAnalysisStream() && analysisConfigured
            val attachZsl = isZslEligible() && zslImageReader != null && surfaces.contains(zslImageReader?.surface)
            previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                if (attachAnalysis) {
                    analysisImageReader?.surface?.let { addTarget(it) }
                }
                if (attachZsl) {
                    zslImageReader?.surface?.let { addTarget(it) }
                }
            }
            isAnalysisTargetAttached = attachAnalysis
            isZslTargetAttached = attachZsl

            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    isRawStreamConfigured = includeRawInPrimary
                    isAnalysisSurfaceConfigured = analysisConfigured
                    isFallbackSession = false
                    isSessionRebuildPending = false
                    applyAllSettingsInternal()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.w(TAG, "Primary capture session configuration failed, falling back to minimal preview+jpeg session")
                    try {
                        val fallbackSurfaces = listOfNotNull(pSurface, jpegImageReader?.surface)
                        previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(pSurface)
                        }
                        isAnalysisTargetAttached = false
                        isZslTargetAttached = false
                        device.createCaptureSession(fallbackSurfaces, object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(fbSession: CameraCaptureSession) {
                                captureSession = fbSession
                                isRawStreamConfigured = false
                                isAnalysisSurfaceConfigured = false
                                isFallbackSession = true
                                isSessionRebuildPending = false
                                applyAllSettingsInternal()
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                isSessionRebuildPending = false
                                onError("Failed to configure minimal CameraCaptureSession")
                            }
                        }, backgroundHandler)
                    } catch (e: Exception) {
                        onError("Failed to configure CameraCaptureSession fallback: ${e.message}")
                    }
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.e(TAG, "Error creating capture session", e)
            isSessionRebuildPending = false
            onError("CaptureSession creation failed: ${e.message}")
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            super.onCaptureCompleted(session, request, result)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
            val shutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L
            lastMeasuredIso = iso
            lastMeasuredShutter = shutter
            result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { ts ->
                synchronized(frameExposureLog) { frameExposureLog[ts] = iso to shutter }
            }
            val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
            isHardwareAeConverged = aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
            // While the viewfinder is simulated, show the user the exposure the photo will really get
            if (isPreviewExposureSimulated) {
                onFrameMetadata(realCaptureIso, realCaptureShutter)
            } else {
                onFrameMetadata(iso, shutter)
            }

            // Dynamic HZM AF State Tracking
            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
            val isFocusedNow = afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                    afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
            if (isFocusedNow) {
                lastAfFocusAcquiredTimeMs = System.currentTimeMillis()
                isAfFocusedOrActive = true
            } else if (System.currentTimeMillis() - lastAfFocusAcquiredTimeMs > 1800L) {
                isAfFocusedOrActive = false
            }

            // When in Auto or Program mode with limits active and NOT yet clamped:
            // Intervene the moment native AE breaches the user-defined bounds (after any release cooldown)
            val now = System.currentTimeMillis()
            if (!isAeLocked && (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.PROGRAM)) {
                if (!isExposureClamped && now >= clampReleaseCooldownUntilMs) {
                    val isoRange = currentCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                    val minIso = isoRange?.lower ?: 50
                    val maxIso = isoRange?.upper ?: 6400
                    val effectiveMaxIso = maxIsoLimit?.coerceIn(minIso, maxIso) ?: maxIso
                    val shouldClampShutter = minShutterLimitNanos != null &&
                        shutter > (minShutterLimitNanos!! * 1.08).toLong()
                    val shouldClampIso = maxIsoLimit != null &&
                        iso > (effectiveMaxIso + (effectiveMaxIso * 0.08).toInt().coerceAtLeast(8))
                    if (shouldClampShutter || shouldClampIso) {
                        applyAllSettingsInternal()
                    }
                } else if (isExposureClamped &&
                    now - clampedEnteredMs > 1800L &&
                    now - lastHistogramFrameMs > 1800L &&
                    now - lastFallbackProbeMs > 1800L
                ) {
                    // Fallback when YUV analysis stream isn't active: periodically probe hardware AE so clamp cannot stick
                    lastFallbackProbeMs = now
                    isExposureClamped = false
                    forceHardwareAeOnce = true
                    clampReleaseCooldownUntilMs = now + 450L
                    applyAllSettingsInternal()
                }
            }
        }
    }

    /**
     * Computes a harmonious linear-light exposure multiplier from weighted scene luminance,
     * median midtone balance, EV compensation, and highlight clipping protection.
     * Returns null if exposure is already within a stable deadband.
     */
    private fun computeExposureStepRatio(
        hist: HistogramData,
        chars: CameraCharacteristics,
        frameIso: Int = lastMeasuredIso,
        frameShutter: Long = lastMeasuredShutter,
        fastConverge: Boolean = false
    ): Double? {
        val evStepRational = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: android.util.Rational(1, 3)
        val evStepFloat = evStepRational.toFloat().let { if (it > 0f) it.toDouble() else (1.0 / 3.0) }
        val evStops = currentEvIndex * evStepFloat
        // Learned Auto-AE target (blended from 118.0 prior over the first 16 diverse Auto samples)
        // Smooth with EMA so frame-to-frame highlight/shadow changes cannot create a targetLuma feedback loop
        val rawLearnedBase = autoAeLearner.predictBaseTargetLuma(hist, frameIso, frameShutter, 118.0)
        smoothedLearnedBaseLuma = smoothedLearnedBaseLuma * 0.75 + rawLearnedBase * 0.25
        val targetLuma = (smoothedLearnedBaseLuma * Math.pow(2.0, evStops / 2.2)).coerceIn(42.0, 200.0)

        val baseLuma = 0.65 * hist.weightedMeanLuma + 0.35 * hist.medianLuma
        var effectiveLuma = baseLuma

        // Fade out hardcoded highlight/shadow penalties as the learned Auto-AE model takes over
        val heuristicWeight = (1.0 - (autoAeLearner.sampleCount / 16.0).coerceIn(0.0, 1.0))
        if (heuristicWeight > 0.05) {
            if (evStops <= 0.35) {
                if (hist.highlightClipRatio > 0.03 && hist.shadowRatio < 0.35) {
                    val clipPenalty = ((hist.highlightClipRatio - 0.03) * 180.0).coerceIn(0.0, 38.0) * heuristicWeight
                    effectiveLuma = (baseLuma + clipPenalty).coerceAtMost(250.0)
                } else if (hist.highlightClipRatio > 0.14) {
                    val clipPenalty = ((hist.highlightClipRatio - 0.14) * 120.0).coerceIn(0.0, 24.0) * heuristicWeight
                    effectiveLuma = (baseLuma + clipPenalty).coerceAtMost(250.0)
                }
            }
            if (hist.shadowRatio > 0.45 && hist.highlightClipRatio < 0.01 && effectiveLuma < targetLuma) {
                val shadowLift = ((hist.shadowRatio - 0.45) * 28.0).coerceIn(0.0, 14.0) * heuristicWeight
                effectiveLuma = (effectiveLuma - shadowLift).coerceAtLeast(8.0)
            }
        }

        // Asymmetric deadband wide enough to absorb discrete sensor ISO steps without bouncing
        val lumaError = effectiveLuma - targetLuma
        if (lumaError >= -3.5 && lumaError <= 6.5) {
            return null
        }

        // Effective gamma ~1.8 matches smartphone ISP S-curve better than 2.2 and avoids overshoot;
        // log-space (power) damping is symmetric for brightening and darkening.
        val linearRatio = Math.pow(targetLuma / effectiveLuma.coerceAtLeast(6.0), 1.8).coerceIn(0.32, 3.0)
        val damping = when {
            fastConverge -> 0.60
            linearRatio > 1.8 || linearRatio < 0.55 -> 0.72
            else -> 0.58
        }
        return Math.pow(linearRatio, damping)
    }

    private fun lookupFrameExposure(frameTs: Long): Pair<Int, Long>? {
        synchronized(frameExposureLog) {
            frameExposureLog[frameTs]?.let { return it }
            var best: Pair<Int, Long>? = null
            var bestDiff = 15_000_000L // within 15ms
            for ((ts, exp) in frameExposureLog) {
                val diff = Math.abs(ts - frameTs)
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = exp
                }
            }
            return best
        }
    }

    private fun computeDampedPriorityRatio(stepRatio: Double, nowMs: Long): Double {
        val isLargeSceneChange = stepRatio > 1.35 || stepRatio < 0.74
        val stepDir = if (stepRatio > 1.0) 1 else -1
        if (isLargeSceneChange || (nowMs - lastPriorityAdjustMs) > 800L) {
            priorityStepGain = 1.0
            lastPriorityStepDir = stepDir
        } else if (lastPriorityStepDir != 0 && stepDir != lastPriorityStepDir) {
            priorityStepGain = (priorityStepGain * 0.55).coerceAtLeast(0.35)
            lastPriorityStepDir = stepDir
        } else {
            priorityStepGain = (priorityStepGain * 1.2).coerceAtMost(1.0)
            lastPriorityStepDir = stepDir
        }
        return Math.pow(stepRatio, priorityStepGain)
    }

    private fun adjustClosedLoopExposure(hist: HistogramData, frameTs: Long, retried: Boolean = false) {
        if (isAeLocked) return
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentCharacteristics ?: return

        var frameIso = lastMeasuredIso
        var frameShutter = lastMeasuredShutter
        var frameExposure = 0.0
        if (currentExposureMode == ExposureMode.SHUTTER_PRIORITY || currentExposureMode == ExposureMode.ISO_PRIORITY) {
            val frame = lookupFrameExposure(frameTs)
            if (frame == null && !retried) {
                backgroundHandler?.postDelayed({ adjustClosedLoopExposure(hist, frameTs, true) }, 40L)
                return
            }
            // Fall back to lastMeasuredIso/Shutter if HAL timestamp domains don't match, so metering never freezes
            val resolved = frame ?: (lastMeasuredIso to lastMeasuredShutter)
            frameIso = resolved.first.coerceAtLeast(1)
            frameShutter = resolved.second.coerceAtLeast(1L)
            frameExposure = frameIso.toDouble() * frameShutter.toDouble()
        }
        val previewCapped = realCaptureIso.toDouble() * realCaptureShutter.toDouble() >
            previewIsoApplied.toDouble() * previewShutterApplied.toDouble() * 1.03

        when (currentExposureMode) {
            ExposureMode.SHUTTER_PRIORITY -> {
                val shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val minShutter = shutterRange?.lower ?: 100_000L
                val maxShutter = shutterRange?.upper ?: 1_000_000_000L
                val validShutter = currentShutterNanos.coerceIn(minShutter, maxShutter)

                val stepRatio = computeExposureStepRatio(hist, chars, frameIso, frameShutter, fastConverge = true)
                if (stepRatio == null) {
                    lastPriorityStepDir = 0
                    priorityStepGain = 1.0
                    return
                }
                if (previewCapped && stepRatio > 1.0) return
                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val minIso = isoRange?.lower ?: 50
                val maxIso = isoRange?.upper ?: 6400

                val nowMs = System.currentTimeMillis()
                val dampedStepRatio = computeDampedPriorityRatio(stepRatio, nowMs)
                val desiredExposure = frameExposure * dampedStepRatio
                val newIso = Math.round(desiredExposure / validShutter.toDouble()).toInt().coerceIn(minIso, maxIso)
                val isoDeltaThreshold = (currentPriorityIso / 45).coerceAtLeast(1)
                if (Math.abs(newIso - currentPriorityIso) >= isoDeltaThreshold) {
                    currentPriorityIso = newIso
                    lastPriorityAdjustMs = nowMs
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    applySimulatedPreviewExposure(builder, chars, currentPriorityIso, validShutter)
                    val settleMs = maxOf(150L, (previewShutterApplied / 1_000_000L) * 3L).coerceAtMost(350L)
                    aeMeteringSettleUntilMs = nowMs + settleMs
                    try {
                        session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error updating S-mode ISO", e)
                    }
                }
            }
            ExposureMode.ISO_PRIORITY -> {
                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val minIso = isoRange?.lower ?: 50
                val maxIso = isoRange?.upper ?: 6400
                val validIso = currentIso.coerceIn(minIso, maxIso)

                val stepRatio = computeExposureStepRatio(hist, chars, frameIso, frameShutter, fastConverge = true)
                if (stepRatio == null) {
                    lastPriorityStepDir = 0
                    priorityStepGain = 1.0
                    return
                }
                if (previewCapped && stepRatio > 1.0) return
                val shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val minShutter = shutterRange?.lower ?: 100_000L
                val maxShutter = shutterRange?.upper ?: 1_000_000_000L

                val nowMs = System.currentTimeMillis()
                val dampedStepRatio = computeDampedPriorityRatio(stepRatio, nowMs)
                val prevShutter = currentPriorityShutter
                val desiredExposure = frameExposure * dampedStepRatio
                val newShutter = (desiredExposure / validIso.toDouble()).toLong().coerceIn(minShutter, maxShutter)
                val shutterDeltaThreshold = (prevShutter / 45L).coerceAtLeast(5_000L)
                if (Math.abs(newShutter - prevShutter) >= shutterDeltaThreshold) {
                    currentPriorityShutter = newShutter
                    lastPriorityAdjustMs = nowMs
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    applySimulatedPreviewExposure(builder, chars, validIso, currentPriorityShutter)
                    val settleMs = maxOf(150L, (previewShutterApplied / 1_000_000L) * 3L).coerceAtMost(350L)
                    aeMeteringSettleUntilMs = nowMs + settleMs
                    try {
                        session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error updating ISO-mode shutter", e)
                    }
                }
            }
            ExposureMode.AUTO, ExposureMode.PROGRAM -> {
                if (isExposureClamped) {
                    adjustClampedExposure(hist)
                }
            }
            ExposureMode.MANUAL -> {}
        }
    }

    private fun adjustClampedExposure(hist: HistogramData) {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentCharacteristics ?: return

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val minIso = isoRange?.lower ?: 50
        val maxIso = isoRange?.upper ?: 6400
        val effectiveMaxIso = maxIsoLimit?.coerceIn(minIso, maxIso) ?: maxIso

        val shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val minShutter = shutterRange?.lower ?: 100_000L
        val maxShutter = shutterRange?.upper ?: 1_000_000_000L
        val effectiveMaxShutter = minShutterLimitNanos?.coerceIn(minShutter, maxShutter) ?: maxShutter

        // Exposure the preview frames actually received (may be simulated with a capped shutter)
        val currentExposure = previewIsoApplied.coerceAtLeast(minIso).toDouble() *
            previewShutterApplied.coerceAtLeast(minShutter).toDouble()
        val rawStep = computeExposureStepRatio(hist, chars)
        val desiredExposure = currentExposure * (rawStep ?: 1.0)
        val evStepRational = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: android.util.Rational(1, 3)
        val evStops = currentEvIndex * evStepRational.toFloat().let { if (it > 0f) it.toDouble() else (1.0 / 3.0) }
        val targetLuma = (118.0 * Math.pow(2.0, evStops / 2.2)).coerceIn(42.0, 200.0)
        val avgLuma = 0.65 * hist.weightedMeanLuma + 0.35 * hist.medianLuma

        if (minShutterLimitNanos != null) {
            val minPossibleExposure = minIso.toDouble() * effectiveMaxShutter.toDouble()
            // Scene is bright enough to shoot faster than minShutterLimit at minIso -> release back to hardware AE
            if ((currentClampedIso <= minIso + 5 && avgLuma > targetLuma + 10.0) ||
                desiredExposure < minPossibleExposure * 0.96
            ) {
                isExposureClamped = false
                forceHardwareAeOnce = true
                clampReleaseCooldownUntilMs = System.currentTimeMillis() + 700L
                applyAllSettingsInternal()
                return
            }

            if (rawStep != null || currentClampedShutter != effectiveMaxShutter) {
                val newIso = Math.round(desiredExposure / effectiveMaxShutter.toDouble()).toInt().coerceIn(minIso, effectiveMaxIso)
                if (newIso != currentClampedIso || currentClampedShutter != effectiveMaxShutter) {
                    currentClampedShutter = effectiveMaxShutter
                    currentClampedIso = newIso
                    aeMeteringSettleUntilMs = System.currentTimeMillis() + 140L
                    applySimulatedPreviewExposure(builder, chars, currentClampedIso, currentClampedShutter)
                    try {
                        session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error updating clamped exposure", e)
                    }
                }
            }
        } else if (maxIsoLimit != null) {
            // Only ISO ceiling is active: release when bright enough for <= 1/60s well below maxIsoLimit
            val comfortThresholdExposure = effectiveMaxIso.toDouble() * 16_666_667.0 * 0.65
            if ((desiredExposure < comfortThresholdExposure && avgLuma > targetLuma + 10.0) ||
                (currentClampedShutter <= minShutter + (minShutter / 10L) && avgLuma > targetLuma + 10.0)
            ) {
                isExposureClamped = false
                forceHardwareAeOnce = true
                clampReleaseCooldownUntilMs = System.currentTimeMillis() + 700L
                applyAllSettingsInternal()
                return
            }

            if (rawStep != null || currentClampedIso != effectiveMaxIso) {
                val newShutter = (desiredExposure / effectiveMaxIso.toDouble()).toLong().coerceIn(minShutter, maxShutter)
                if (Math.abs(newShutter - currentClampedShutter) > (currentClampedShutter / 25L).coerceAtLeast(10_000L) ||
                    currentClampedIso != effectiveMaxIso
                ) {
                    currentClampedIso = effectiveMaxIso
                    currentClampedShutter = newShutter
                    aeMeteringSettleUntilMs = System.currentTimeMillis() + 140L
                    applySimulatedPreviewExposure(builder, chars, currentClampedIso, currentClampedShutter)
                    try {
                        session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error updating ISO-clamped shutter", e)
                    }
                }
            }
        } else {
            isExposureClamped = false
            forceHardwareAeOnce = true
            applyAllSettingsInternal()
        }
    }

    fun triggerSpotAe(normX: Float?, normY: Float?) {
        val chars = currentCharacteristics ?: return
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return

        try {
            spotAeNormX = normX
            spotAeNormY = normY
            if (normX != null && normY != null) {
                val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    ?: Rect(0, 0, 4000, 3000)
                val sensorX = (normX * activeArray.width()).toInt().coerceIn(0, activeArray.width())
                val sensorY = (normY * activeArray.height()).toInt().coerceIn(0, activeArray.height())
                val halfBox = (activeArray.width() * 0.06f).toInt()
                val meteringBox = Rect(
                    (sensorX - halfBox).coerceAtLeast(0),
                    (sensorY - halfBox).coerceAtLeast(0),
                    (sensorX + halfBox).coerceAtMost(activeArray.width()),
                    (sensorY + halfBox).coerceAtMost(activeArray.height())
                )
                val rect = MeteringRectangle(meteringBox, MeteringRectangle.METERING_WEIGHT_MAX)
                currentAeMeteringRect = rect
                isSpotAeActive = true
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
            } else {
                currentAeMeteringRect = null
                isSpotAeActive = false
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            }

            val isSoftwareMeterMode = isExposureClamped ||
                currentExposureMode == ExposureMode.SHUTTER_PRIORITY ||
                currentExposureMode == ExposureMode.ISO_PRIORITY
            if (isSoftwareMeterMode) {
                aeMeteringSettleUntilMs = 0L
                lastMeteringAdjustMs = 0L
                session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
            } else {
                if (normX != null && normY != null) {
                    builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                } else {
                    builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL)
                }
                session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        super.onCaptureCompleted(session, request, result)
                        builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                        session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                    }
                }, backgroundHandler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Spot AE metering failed", e)
        }
    }

    fun triggerTapToFocus(
        normX: Float,
        normY: Float,
        onFocusResult: (Boolean) -> Unit
    ) {
        val chars = currentCharacteristics ?: return
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return

        try {
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: Rect(0, 0, 4000, 3000)

            // Convert normalized screen coords (0..1) to sensor active array
            val sensorX = (normX * activeArray.width()).toInt().coerceIn(0, activeArray.width())
            val sensorY = (normY * activeArray.height()).toInt().coerceIn(0, activeArray.height())

            val halfBox = (activeArray.width() * 0.08f).toInt()
            val meteringBox = Rect(
                (sensorX - halfBox).coerceAtLeast(0),
                (sensorY - halfBox).coerceAtLeast(0),
                (sensorX + halfBox).coerceAtMost(activeArray.width()),
                (sensorY + halfBox).coerceAtMost(activeArray.height())
            )

            val meteringRect = MeteringRectangle(meteringBox, MeteringRectangle.METERING_WEIGHT_MAX)
            currentAfMeteringRect = meteringRect

            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
            // Only set AE to focus point if Spot AE is not currently active
            if (currentAeMeteringRect == null) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)

            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    super.onCaptureCompleted(session, request, result)
                    val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                    val isSuccess = afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                            afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                    onFocusResult(isSuccess)

                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                }
            }, backgroundHandler)

        } catch (e: Exception) {
            Log.e(TAG, "Tap-to-focus failed", e)
            onFocusResult(false)
        }
    }

    fun resetAutoFocus() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            isAfLocked = false
            isCenterFocusLocked = false
            currentAfMeteringRect = null
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
            // Only reset AE region if Spot AE is not active
            if (currentAeMeteringRect == null) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            }
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    super.onCaptureCompleted(session, request, result)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.e(TAG, "Reset autofocus failed", e)
        }
    }

    fun setAeLock(locked: Boolean) {
        this.isAeLocked = locked
        scheduleApplySettings()
    }

    fun setAfLock(locked: Boolean) {
        this.isAfLocked = locked
        scheduleApplySettings()
    }

    fun setCenterFocusLocked(locked: Boolean, onFocusResult: (Boolean) -> Unit = {}) {
        this.isCenterFocusLocked = locked
        if (locked) {
            this.isAfLocked = false
            scheduleApplySettings()
        } else {
            resetAutoFocus()
        }
    }

    fun updateManualSettings(
        exposureMode: ExposureMode,
        iso: Int,
        shutterNanos: Long,
        focusDistance: Float,
        isManualFocus: Boolean,
        evIndex: Int,
        whiteBalancePreset: WhiteBalancePreset,
        kelvin: Int,
        zoomRatio: Float,
        flashMode: FlashMode,
        noiseReduction: NoiseReductionMode,
        sharpness: SharpnessMode,
        minShutterLimitNanos: Long? = null,
        maxIsoLimit: Int? = null
    ) {
        this.currentExposureMode = exposureMode
        this.currentIso = iso
        this.currentShutterNanos = shutterNanos
        this.currentFocusDistance = focusDistance
        this.currentIsManualFocus = isManualFocus
        this.currentEvIndex = evIndex
        this.currentWbPreset = whiteBalancePreset
        this.currentKelvin = kelvin
        this.currentZoomRatio = zoomRatio
        this.currentFlashMode = flashMode
        this.currentNoiseReduction = noiseReduction
        this.currentSharpness = sharpness
        val prevMinShutter = this.minShutterLimitNanos
        val prevMaxIso = this.maxIsoLimit
        this.minShutterLimitNanos = minShutterLimitNanos
        this.maxIsoLimit = maxIsoLimit
        if (minShutterLimitNanos == null && maxIsoLimit == null) {
            isExposureClamped = false
            forceHardwareAeOnce = true
            clampReleaseCooldownUntilMs = 0L
        } else if (prevMinShutter != minShutterLimitNanos || prevMaxIso != maxIsoLimit) {
            isExposureClamped = false
            clampReleaseCooldownUntilMs = 0L
        }

        scheduleApplySettings()
    }

    private fun applyAllSettingsInternal() {
        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val chars = currentCharacteristics ?: return

        try {
            // 1. Zoom
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (zoomRange != null) {
                    val clamped = currentZoomRatio.coerceIn(zoomRange.lower, zoomRange.upper)
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
                }
            } else {
                val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                if (activeArray != null && currentZoomRatio > 1.0f) {
                    val cropW = (activeArray.width() / currentZoomRatio).toInt()
                    val cropH = (activeArray.height() / currentZoomRatio).toInt()
                    val cropX = (activeArray.width() - cropW) / 2
                    val cropY = (activeArray.height() - cropH) / 2
                    builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(cropX, cropY, cropX + cropW, cropY + cropH))
                }
            }

            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val validEv = if (evRange != null) currentEvIndex.coerceIn(evRange.lower, evRange.upper) else currentEvIndex

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val minIso = isoRange?.lower ?: 50
            val maxIso = isoRange?.upper ?: 6400
            val validIso = currentIso.coerceIn(minIso, maxIso)

            val shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val minShutter = shutterRange?.lower ?: 100_000L
            val maxShutter = shutterRange?.upper ?: 1_000_000_000L
            val validShutter = currentShutterNanos.coerceIn(minShutter, maxShutter)

            val maxDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val validFocus = currentFocusDistance.coerceIn(0f, maxDiopters)

            // 2. Exposure Mode calculation (Fixing dark preview bug & Auto Limits)
            when (currentExposureMode) {
                ExposureMode.AUTO, ExposureMode.PROGRAM -> {
                    val effectiveMaxIso = maxIsoLimit?.coerceIn(minIso, maxIso) ?: maxIso
                    val effectiveMaxShutter = minShutterLimitNanos?.coerceIn(minShutter, maxShutter) ?: maxShutter
                    val hasAnyLimit = minShutterLimitNanos != null || maxIsoLimit != null

                    if (forceHardwareAeOnce || !hasAnyLimit) {
                        forceHardwareAeOnce = false
                        isExposureClamped = false
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, validEv)
                    } else if (isExposureClamped) {
                        // Preserve active clamped exposure state across non-exposure updates (zoom, focus, WB, etc.)
                        currentClampedShutter = if (minShutterLimitNanos != null) {
                            effectiveMaxShutter
                        } else {
                            currentClampedShutter.coerceIn(minShutter, maxShutter)
                        }
                        currentClampedIso = if (minShutterLimitNanos == null && maxIsoLimit != null) {
                            effectiveMaxIso
                        } else {
                            currentClampedIso.coerceIn(minIso, effectiveMaxIso)
                        }
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, currentClampedShutter)
                        builder.set(CaptureRequest.SENSOR_SENSITIVITY, currentClampedIso)
                    } else {
                        val isShutterViolated = System.currentTimeMillis() >= clampReleaseCooldownUntilMs &&
                            minShutterLimitNanos != null &&
                            lastMeasuredShutter > (minShutterLimitNanos!! * 1.08).toLong()
                        val isIsoViolated = System.currentTimeMillis() >= clampReleaseCooldownUntilMs &&
                            maxIsoLimit != null &&
                            lastMeasuredIso > (effectiveMaxIso + (effectiveMaxIso * 0.08).toInt().coerceAtLeast(8))

                        if (isShutterViolated || isIsoViolated) {
                            isExposureClamped = true
                            clampedEnteredMs = System.currentTimeMillis()
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                            val targetExposure = (lastMeasuredIso.toDouble() * lastMeasuredShutter.toDouble())
                                .coerceAtLeast(minIso.toDouble() * minShutter.toDouble())

                            if (isShutterViolated) {
                                currentClampedShutter = effectiveMaxShutter
                                currentClampedIso = (targetExposure / currentClampedShutter.toDouble())
                                    .toInt()
                                    .coerceIn(minIso, effectiveMaxIso)
                            } else {
                                currentClampedIso = effectiveMaxIso
                                currentClampedShutter = (targetExposure / currentClampedIso.toDouble())
                                    .toLong()
                                    .coerceIn(minShutter, effectiveMaxShutter)
                            }
                            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, currentClampedShutter)
                            builder.set(CaptureRequest.SENSOR_SENSITIVITY, currentClampedIso)
                        } else {
                            isExposureClamped = false
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, validEv)
                        }
                    }
                }
                ExposureMode.SHUTTER_PRIORITY -> {
                    isExposureClamped = false
                    forceHardwareAeOnce = false
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, validShutter)

                    if (prevPriorityMode != ExposureMode.SHUTTER_PRIORITY) {
                        val initTargetExp = (lastMeasuredIso.toDouble() * lastMeasuredShutter.toDouble())
                            .coerceAtLeast(minIso.toDouble() * minShutter.toDouble())
                        currentPriorityIso = Math.round(initTargetExp / validShutter.toDouble()).toInt().coerceIn(minIso, maxIso)
                        prevLockedShutterForS = validShutter
                        lastPriorityStepDir = 0
                        priorityStepGain = 1.0
                        aeMeteringSettleUntilMs = System.currentTimeMillis() + 120L
                        lastMeteringAdjustMs = 0L
                    } else if (prevLockedShutterForS != validShutter) {
                        val prevExp = currentPriorityIso.toDouble() * prevLockedShutterForS.coerceAtLeast(1L).toDouble()
                        currentPriorityIso = Math.round(prevExp / validShutter.toDouble()).toInt().coerceIn(minIso, maxIso)
                        prevLockedShutterForS = validShutter
                        lastPriorityStepDir = 0
                        priorityStepGain = 1.0
                        aeMeteringSettleUntilMs = System.currentTimeMillis() + 120L
                        lastMeteringAdjustMs = 0L
                    } else {
                        currentPriorityIso = currentPriorityIso.coerceIn(minIso, maxIso)
                        lastMeteringAdjustMs = 0L
                    }
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, currentPriorityIso)
                }
                ExposureMode.ISO_PRIORITY -> {
                    isExposureClamped = false
                    forceHardwareAeOnce = false
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, validIso)

                    if (prevPriorityMode != ExposureMode.ISO_PRIORITY) {
                        val initTargetExp = (lastMeasuredIso.toDouble() * lastMeasuredShutter.toDouble())
                            .coerceAtLeast(minIso.toDouble() * minShutter.toDouble())
                        currentPriorityShutter = (initTargetExp / validIso.toDouble()).toLong().coerceIn(minShutter, maxShutter)
                        prevLockedIsoForI = validIso
                        lastPriorityStepDir = 0
                        priorityStepGain = 1.0
                        aeMeteringSettleUntilMs = System.currentTimeMillis() + 120L
                        lastMeteringAdjustMs = 0L
                    } else if (prevLockedIsoForI != validIso) {
                        val prevExp = prevLockedIsoForI.coerceAtLeast(1).toDouble() * currentPriorityShutter.toDouble()
                        currentPriorityShutter = (prevExp / validIso.toDouble()).toLong().coerceIn(minShutter, maxShutter)
                        prevLockedIsoForI = validIso
                        lastPriorityStepDir = 0
                        priorityStepGain = 1.0
                        aeMeteringSettleUntilMs = System.currentTimeMillis() + 120L
                        lastMeteringAdjustMs = 0L
                    } else {
                        currentPriorityShutter = currentPriorityShutter.coerceIn(minShutter, maxShutter)
                        lastMeteringAdjustMs = 0L
                    }
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, currentPriorityShutter)
                }
                ExposureMode.MANUAL -> {
                    isExposureClamped = false
                    forceHardwareAeOnce = false
                    // Full manual control
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, validIso)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, validShutter)
                }
            }
            prevPriorityMode = currentExposureMode

            // 2b. Simulated preview exposure: never expose viewfinder frames longer than PREVIEW_MAX_SHUTTER_NANOS,
            // compensate brightness with ISO. Real shutter/ISO are applied only to the still capture.
            if (builder.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF) {
                val realShutter = builder.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: validShutter
                val realIso = builder.get(CaptureRequest.SENSOR_SENSITIVITY) ?: validIso
                applySimulatedPreviewExposure(builder, chars, realIso, realShutter)
            } else {
                isPreviewExposureSimulated = false
            }

            // 3. Locks
            builder.set(CaptureRequest.CONTROL_AE_LOCK, isAeLocked)

            // 4. Focus
            if (currentIsManualFocus && maxDiopters > 0f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, validFocus)
            } else {
                if (isCenterFocusLocked) {
                    val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                        ?: Rect(0, 0, 4000, 3000)
                    val cx = activeArray.width() / 2
                    val cy = activeArray.height() / 2
                    val halfBox = (activeArray.width() * 0.08f).toInt()
                    val centerRect = MeteringRectangle(
                        Rect(
                            (cx - halfBox).coerceAtLeast(0),
                            (cy - halfBox).coerceAtLeast(0),
                            (cx + halfBox).coerceAtMost(activeArray.width()),
                            (cy + halfBox).coerceAtMost(activeArray.height())
                        ),
                        MeteringRectangle.METERING_WEIGHT_MAX
                    )
                    currentAfMeteringRect = centerRect
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(centerRect))
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                } else if (isAfLocked) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                } else {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
            }

            // 5. White Balance
            applyWhiteBalance(builder, currentWbPreset, currentKelvin)

            // 6. Flash / Torch
            val isManualOrClampedExposure = currentExposureMode == ExposureMode.MANUAL ||
                    currentExposureMode == ExposureMode.SHUTTER_PRIORITY ||
                    currentExposureMode == ExposureMode.ISO_PRIORITY ||
                    isExposureClamped

            if (isManualOrClampedExposure) {
                // In manual or limit-clamped modes, CONTROL_AE_MODE must stay OFF to preserve shutter/ISO bounds!
                // Flash is controlled directly via FLASH_MODE instead of overriding AE mode to full auto.
                when (currentFlashMode) {
                    FlashMode.TORCH -> builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                    else -> builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
            } else {
                // In standard Auto mode without limits, hardware AE handles flash metering
                when (currentFlashMode) {
                    FlashMode.OFF -> builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                    FlashMode.AUTO -> builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                    FlashMode.ON -> builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                    FlashMode.TORCH -> builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }
            }

            val zslSupported = chars.availableCaptureRequestKeys
                ?.contains(CaptureRequest.CONTROL_ENABLE_ZSL) == true
            if (zslSupported) {
                val enableZslForPreview =
                    builder.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_ON &&
                    currentFlashMode == FlashMode.OFF &&
                    !isRawCaptureEnabled &&
                    !isHdrEnabled
                builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, enableZslForPreview)
            }

            // 7. Preview Noise Reduction & Sharpness (prioritize zero-latency preview; full quality applies at capture)
            val previewNr = if (isHqViewportEnabled) {
                if (currentNoiseReduction == NoiseReductionMode.OFF) NoiseReductionMode.OFF else NoiseReductionMode.FAST
            } else {
                NoiseReductionMode.OFF
            }
            val previewSharp = if (isHqViewportEnabled) {
                if (currentSharpness == SharpnessMode.OFF) SharpnessMode.OFF else SharpnessMode.NORMAL
            } else {
                SharpnessMode.OFF
            }
            applyNoiseAndEdgeModes(builder, chars, previewNr, previewSharp, isPreview = true)

            // 8. Target FPS Range for fluid viewfinder pacing (relaxed if shutter > 1/30s)
            val activePreviewShutter =
                if (builder.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF) {
                    builder.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: 0L
                } else {
                    0L
                }
            val previewFpsRange = selectPreviewFpsRange(chars, activePreviewShutter)
            previewFpsRange?.let { fpsRange ->
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }
            // With AE OFF the HAL ignores TARGET_FPS_RANGE and uses SENSOR_FRAME_DURATION instead.
            // Leaving it at the template default can stall the viewfinder on some HALs.
            if (builder.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF) {
                applyManualFrameDuration(builder, previewFpsRange)
            }

            // 9. Dynamically attach/detach CPU analysis stream only when Histogram / Peaking / Zebra / Blur / Clamp needs it
            val analysisSurface = analysisImageReader?.surface
            if (analysisSurface != null && !isAnalysisSurfaceConfigured && needsPersistentAnalysisStream() &&
                !isFallbackSession && !isSessionRebuildPending
            ) {
                // Analysis surface isn't part of the session (excluded by the stream concurrency guard):
                // rebuild the session so it gets included instead of submitting an invalid request.
                isSessionRebuildPending = true
                backgroundHandler?.post { createCaptureSession() } ?: run { isSessionRebuildPending = false }
            }
            val shouldAttachAnalysis = analysisSurface != null && isAnalysisSurfaceConfigured && needsAnalysisStream()
            if (shouldAttachAnalysis && !isAnalysisTargetAttached) {
                builder.addTarget(analysisSurface!!)
                isAnalysisTargetAttached = true
            } else if (!shouldAttachAnalysis && isAnalysisTargetAttached && analysisSurface != null) {
                builder.removeTarget(analysisSurface)
                isAnalysisTargetAttached = false
            }

            // 9b. Dynamically attach/detach ZSL Rolling YUV stream
            val zslSurface = zslImageReader?.surface
            val shouldAttachZsl = zslSurface != null && isZslEligible()
            if (shouldAttachZsl && !isZslTargetAttached) {
                builder.addTarget(zslSurface!!)
                isZslTargetAttached = true
            } else if (!shouldAttachZsl && isZslTargetAttached && zslSurface != null) {
                builder.removeTarget(zslSurface)
                isZslTargetAttached = false
            }

            // 10. Spot AE & AF Metering Regions
            if (currentAeMeteringRect != null) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(currentAeMeteringRect))
            }
            if (currentAfMeteringRect != null) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(currentAfMeteringRect))
            }

            // 11. Antibanding Mode
            val abMode = when (antibandingMode) {
                "OFF" -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF
                "50HZ" -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ
                "60HZ" -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_60HZ
                else -> CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
            }
            builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, abMode)

            session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply camera settings", e)
        }
    }

    private fun applySimulatedPreviewExposure(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        realIso: Int,
        realShutter: Long
    ) {
        realCaptureIso = realIso
        realCaptureShutter = realShutter
        var previewIso = realIso
        var previewShutter = realShutter
        if (realShutter > PREVIEW_MAX_SHUTTER_NANOS) {
            val maxIso = maxOf(chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.upper ?: 6400, realIso)
            previewShutter = PREVIEW_MAX_SHUTTER_NANOS
            // Same total exposure (ISO x time); if ISO tops out the preview is just darker than the photo
            previewIso = Math.round(realIso.toDouble() * realShutter.toDouble() / previewShutter.toDouble())
                .coerceIn(realIso.toLong(), maxIso.toLong()).toInt()
        }
        previewIsoApplied = previewIso
        previewShutterApplied = previewShutter
        isPreviewExposureSimulated = previewShutter != realShutter
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, previewIso)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, previewShutter)
        applyManualFrameDuration(builder, builder.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE))
    }

    /** Exposure time the next still capture will really use (for UI shutter animation). */
    fun expectedCaptureExposureNanos(): Long {
        val aeOff = previewRequestBuilder?.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF
        return if (aeOff) realCaptureShutter else lastMeasuredShutter
    }

    private fun applyManualFrameDuration(builder: CaptureRequest.Builder, fpsRange: android.util.Range<Int>?) {
        val exposure = builder.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: return
        val targetFps = (fpsRange?.upper ?: 30).coerceAtLeast(1)
        val minPreviewFrame = 1_000_000_000L / targetFps
        // HAL clamps up to the streams' minimum frame duration on its own.
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure, minPreviewFrame))
    }

    private fun selectPreviewFpsRange(chars: CameraCharacteristics, forcedShutterNanos: Long): android.util.Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        val standardRanges = ranges.filter { it.lower > 0 && it.upper in 15..60 }
        if (standardRanges.isEmpty()) return null

        // When user locks a shutter slower than ~1/30s, use a range whose lower bound permits long exposures
        if (forcedShutterNanos > 33_333_333L) {
            return standardRanges
                .filter { it.upper >= 24 }
                .minWithOrNull(compareBy<android.util.Range<Int>> { it.lower }.thenByDescending { it.upper })
                ?: standardRanges.minByOrNull { it.lower }
        }

        // Prefer 60fps peak with reasonable 15-30fps floor (keeps indoor exposure bright & daylight ultra-smooth)
        val sixtyPeak = standardRanges.filter { it.upper >= 60 && it.lower in 15..30 }
        if (sixtyPeak.isNotEmpty()) {
            return sixtyPeak.maxWithOrNull(compareBy<android.util.Range<Int>> { it.lower }.thenBy { it.upper })
        }

        // Next prefer locked 30fps or highest minimum floor up to 30fps
        return standardRanges.find { it.lower == 30 && it.upper == 30 }
            ?: standardRanges
                .filter { it.upper >= 30 && it.lower <= 30 }
                .maxWithOrNull(compareBy<android.util.Range<Int>> { it.upper }.thenBy { it.lower })
            ?: standardRanges.maxByOrNull { it.upper }
    }

    private fun applyNoiseAndEdgeModes(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        nrMode: NoiseReductionMode,
        sharpMode: SharpnessMode,
        isPreview: Boolean
    ) {
        val availNr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
        val desiredNr = when (nrMode) {
            NoiseReductionMode.OFF -> when {
                availNr.isEmpty() || availNr.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
                availNr.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) -> CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                else -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            }
            NoiseReductionMode.FAST -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            NoiseReductionMode.HIGH_QUALITY -> if (!isPreview && (availNr.isEmpty() || availNr.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY))) {
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            } else {
                CaptureRequest.NOISE_REDUCTION_MODE_FAST
            }
        }
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, desiredNr)

        val availEdge = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
        val desiredEdge = when (sharpMode) {
            SharpnessMode.OFF -> if (availEdge.isEmpty() || availEdge.contains(CaptureRequest.EDGE_MODE_OFF)) {
                CaptureRequest.EDGE_MODE_OFF
            } else {
                CaptureRequest.EDGE_MODE_FAST
            }
            SharpnessMode.NORMAL -> CaptureRequest.EDGE_MODE_FAST
            SharpnessMode.HIGH -> if (!isPreview && (availEdge.isEmpty() || availEdge.contains(CaptureRequest.EDGE_MODE_HIGH_QUALITY))) {
                CaptureRequest.EDGE_MODE_HIGH_QUALITY
            } else {
                CaptureRequest.EDGE_MODE_FAST
            }
        }
        builder.set(CaptureRequest.EDGE_MODE, desiredEdge)
    }

    private fun applyWhiteBalance(builder: CaptureRequest.Builder, preset: WhiteBalancePreset, kelvin: Int) {
        when (preset) {
            WhiteBalancePreset.AUTO -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            WhiteBalancePreset.DAYLIGHT -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)
            WhiteBalancePreset.CLOUDY -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT)
            WhiteBalancePreset.SHADE -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_SHADE)
            WhiteBalancePreset.FLUORESCENT -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT)
            WhiteBalancePreset.INCANDESCENT -> builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT)
            WhiteBalancePreset.CUSTOM_KELVIN -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                val gains = kelvinToRggbVector(kelvin)
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
            }
        }
    }

    private fun kelvinToRggbVector(kelvin: Int): RggbChannelVector {
        val temp = kelvin / 100.0
        val r: Float = if (temp <= 66) 1.0f else (temp - 60).let {
            (1.2929 * Math.pow(it, -0.1332)).toFloat()
        }.coerceIn(0.5f, 2.5f)
        val g: Float = 1.0f
        val b: Float = if (temp >= 66) 1.0f else if (temp <= 19) 0.0f else (temp - 10).let {
            (0.5432 * Math.log(it) - 0.3025).toFloat()
        }.coerceIn(0.5f, 2.5f)
        return RggbChannelVector(r, g, g, b)
    }

    private val photoCounter = java.util.concurrent.atomic.AtomicInteger(0)

    fun takeBurstPicture(captureRaw: Boolean, format: CaptureFormat = this.captureFormat) {
        submitCaptureRequest(captureRaw = captureRaw, format = format, isBurst = true, touchTimestampNanos = null)
    }

    fun takePicture(
        captureRaw: Boolean,
        format: CaptureFormat = this.captureFormat,
        touchTimestampNanos: Long? = null
    ) {
        // Zero Shutter Lag: If eligible and touch timestamp is provided, attempt to capture from rolling ring buffer
        if (!captureRaw && format == CaptureFormat.JPEG && isZslEligible() && touchTimestampNanos != null) {
            val matched = findAndConsumeClosestZslFrame(touchTimestampNanos)
            if (matched != null) {
                // Immediate shutter release signal
                isCapturing = false
                onExposureCompleted?.invoke()

                // Asynchronously compress and process the matched frame
                enqueuePostProcess {
                    processZslRollingFrame(matched)
                }
                return
            }
        }

        // Standard or fallback capture path
        submitCaptureRequest(captureRaw = captureRaw, format = format, isBurst = false, touchTimestampNanos = touchTimestampNanos)
    }

    private fun findAndConsumeClosestZslFrame(touchTimestampNanos: Long): ZslRollingFrame? {
        synchronized(zslBufferLock) {
            if (zslRollingBuffer.isEmpty()) return null
            val best = zslRollingBuffer.minByOrNull {
                Math.abs(it.captureTimeNanos - touchTimestampNanos)
            }
            // Close all other images that were not selected
            zslRollingBuffer.forEach {
                if (it !== best) {
                    try { it.image.close() } catch (_: Exception) {}
                }
            }
            zslRollingBuffer.clear()
            return best
        }
    }

    private fun processZslRollingFrame(frame: ZslRollingFrame) {
        val nv21 = try {
            yuv420888ToNv21(frame.image)
        } finally {
            try { frame.image.close() } catch (_: Exception) {}
        }
        if (nv21 == null) {
            Log.e(TAG, "Failed to convert ZSL frame to NV21")
            return
        }

        val chars = currentCharacteristics
        val yuvImage = YuvImage(
            nv21,
            ImageFormat.NV21,
            frame.width,
            frame.height,
            null
        )
        val outStream = ByteArrayOutputStream()
        yuvImage.compressToJpeg(
            Rect(0, 0, frame.width, frame.height),
            jpegQuality.coerceIn(80, 100),
            outStream
        )
        val jpegBytes = outStream.toByteArray()

        val isFacingFront = chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val jpegOrientation = if (isFacingFront) {
            (sensorOrientation + deviceOrientationDegrees) % 360
        } else {
            (sensorOrientation - deviceOrientationDegrees + 360) % 360
        }
        val snapEvStep = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.5f

        val zslSnapshot = CaptureExifSnapshot(
            captureTimeMs = System.currentTimeMillis(),
            characteristics = chars,
            exposureMode = currentExposureMode,
            iso = frame.sensorIso.coerceAtLeast(1),
            exposureNanos = frame.sensorExposureNanos.coerceAtLeast(1L),
            evIndex = currentEvIndex,
            evStep = snapEvStep,
            whiteBalancePreset = currentWbPreset,
            flashMode = currentFlashMode,
            flashFired = false,
            digitalZoomRatio = currentZoomRatio,
            tapAeActive = currentAeMeteringRect != null,
            location = if (isGeotaggingEnabled) locationHelper.getBestLocation() else null,
            isExifSoftwareTagEnabled = isExifSoftwareTagEnabled,
            deviceJpegOrientation = jpegOrientation
        )

        saveJpegBytes(jpegBytes, exifSnapshot = zslSnapshot)
    }

    private fun submitCaptureRequest(
        captureRaw: Boolean,
        format: CaptureFormat,
        isBurst: Boolean,
        touchTimestampNanos: Long? = null
    ) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val chars = currentCharacteristics ?: return

        if (!isBurst) {
            if (isCapturing) return
            isCapturing = true
        }

        try {
            val wantsRaw = captureRaw || format == CaptureFormat.RAW || format == CaptureFormat.RAW_JPEG
            val willCaptureRaw = wantsRaw && isRawStreamConfigured && rawImageReader != null
            val willCaptureJpeg = (format != CaptureFormat.RAW || !willCaptureRaw) && jpegImageReader != null
            val useHdrBurst = isHdrEnabled && !isBurst && willCaptureJpeg && format != CaptureFormat.RAW
            val zslRequestKeys = chars.availableCaptureRequestKeys
            val useZsl = willCaptureJpeg &&
                !willCaptureRaw &&
                !isBurst &&
                !useHdrBurst &&
                previewRequestBuilder?.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_ON &&
                currentFlashMode == FlashMode.OFF &&
                zslRequestKeys?.contains(CaptureRequest.CONTROL_ENABLE_ZSL) == true

            // CRITICAL LATENCY OPTIMIZATION:
            // Standard STILL_CAPTURE template forces the HAL/ISP into multi-frame re-metering and AE/AWB re-settle (causing 0.2s-0.3s frame lag).
            // Using TEMPLATE_PREVIEW (or ZSL when available) treats the capture request as the immediate next stream frame without sensor stalling.
            val chosenTemplate = when {
                useZsl -> CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG
                !willCaptureRaw && !useHdrBurst && currentFlashMode == FlashMode.OFF -> CameraDevice.TEMPLATE_PREVIEW
                else -> CameraDevice.TEMPLATE_STILL_CAPTURE
            }
            val captureBuilder = device.createCaptureRequest(chosenTemplate)

            if (willCaptureJpeg) {
                captureBuilder.addTarget(jpegImageReader!!.surface)
            }
            if (willCaptureRaw) {
                captureBuilder.addTarget(rawImageReader!!.surface)
            }

            previewRequestBuilder?.let { preview ->
                captureBuilder.set(CaptureRequest.CONTROL_AE_MODE, preview.get(CaptureRequest.CONTROL_AE_MODE))
                captureBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, preview.get(CaptureRequest.SENSOR_SENSITIVITY))
                captureBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, preview.get(CaptureRequest.SENSOR_EXPOSURE_TIME))
                preview.get(CaptureRequest.SENSOR_FRAME_DURATION)?.let {
                    captureBuilder.set(CaptureRequest.SENSOR_FRAME_DURATION, it)
                }
                // Preview may be running a simulated (capped) exposure: the photo uses the real shutter/ISO
                if (isPreviewExposureSimulated &&
                    preview.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF
                ) {
                    captureBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, realCaptureIso)
                    captureBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, realCaptureShutter)
                    captureBuilder.set(CaptureRequest.SENSOR_FRAME_DURATION, realCaptureShutter)
                }
                captureBuilder.set(CaptureRequest.CONTROL_AF_MODE, preview.get(CaptureRequest.CONTROL_AF_MODE))
                captureBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, preview.get(CaptureRequest.LENS_FOCUS_DISTANCE))
                captureBuilder.set(CaptureRequest.CONTROL_AWB_MODE, preview.get(CaptureRequest.CONTROL_AWB_MODE))

                // Copy zoom
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val zoom = preview.get(CaptureRequest.CONTROL_ZOOM_RATIO)
                    if (zoom != null) captureBuilder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                } else {
                    val crop = preview.get(CaptureRequest.SCALER_CROP_REGION)
                    if (crop != null) captureBuilder.set(CaptureRequest.SCALER_CROP_REGION, crop)
                }
            }

            // Match ISP pipeline modes seamlessly with preview to eliminate hardware pipeline re-configuration stalls (0.2s - 0.3s shutter lag)
            // Post-processing (NaturalColorProcessor) handles fine color tuning asynchronously on background threads without sensor latency.
            applyNoiseAndEdgeModes(captureBuilder, chars, currentNoiseReduction, currentSharpness, isPreview = true)

            // Dynamic Plugin hook before capture (ISO / Shutter / Exposure overrides)
            try {
                val curIsoVal = captureBuilder.get(CaptureRequest.SENSOR_SENSITIVITY) ?: currentIso
                val curShutterVal = captureBuilder.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: currentShutterNanos
                val curEvVal = captureBuilder.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION) ?: currentEvIndex
                val pluginResult = pluginManager.applyBeforeCaptureHooks(
                    currentIso = curIsoVal,
                    currentShutterSpeedNanos = curShutterVal,
                    currentEv = curEvVal
                )
                if (pluginResult.iso != null && pluginResult.iso != curIsoVal) {
                    captureBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    captureBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, pluginResult.iso)
                }
                if (pluginResult.shutterSpeedNanos != null && pluginResult.shutterSpeedNanos != curShutterVal) {
                    captureBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    captureBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, pluginResult.shutterSpeedNanos)
                }
                if (pluginResult.exposureCompensation != null && pluginResult.exposureCompensation != curEvVal) {
                    captureBuilder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, pluginResult.exposureCompensation)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Plugin hook error before capture: ${e.message}")
            }

            captureBuilder.set(CaptureRequest.JPEG_QUALITY, jpegQuality.toByte())

            // Correct EXIF orientation for portrait / landscape holding
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val isFacingFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val jpegOrientation = if (isFacingFront) {
                (sensorOrientation + deviceOrientationDegrees) % 360
            } else {
                (sensorOrientation - deviceOrientationDegrees + 360) % 360
            }
            lastJpegOrientation = jpegOrientation
            captureBuilder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)

            // Geotagging GPS: Set hardware GPS location on CaptureRequest
            if (isGeotaggingEnabled) {
                val loc = locationHelper.getBestLocation()
                if (loc != null) {
                    captureBuilder.set(CaptureRequest.JPEG_GPS_LOCATION, loc)
                }
            }

            // Flash synchronization under manual or clamped AE
            val aeMode = captureBuilder.get(CaptureRequest.CONTROL_AE_MODE)
            if (aeMode == CaptureRequest.CONTROL_AE_MODE_OFF) {
                when (currentFlashMode) {
                    FlashMode.ON -> captureBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                    FlashMode.AUTO -> {
                        if (lastMeasuredIso > 400 || isExposureClamped) {
                            captureBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                        } else {
                            captureBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                        }
                    }
                    FlashMode.TORCH -> captureBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                    FlashMode.OFF -> captureBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
            }

            val effectiveExposureNanos = if (aeMode == CaptureRequest.CONTROL_AE_MODE_OFF) {
                captureBuilder.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: currentShutterNanos
            } else {
                lastMeasuredShutter
            }
            val isLongExposure = !isBurst && effectiveExposureNanos >= 350_000_000L
            if (isLongExposure) {
                onLongExposureStateChanged?.invoke(true)
            }

            lastCapturedIso = null
            lastCapturedExposureNanos = null

            if (useZsl && aeMode == CaptureRequest.CONTROL_AE_MODE_ON) {
                captureBuilder.set(CaptureRequest.CONTROL_ENABLE_ZSL, true)
            } else if (aeMode == CaptureRequest.CONTROL_AE_MODE_ON && currentFlashMode == FlashMode.OFF) {
                // Lock AE/AWB during capture to prevent HAL from running extra 3A convergence iterations
                captureBuilder.set(CaptureRequest.CONTROL_AE_LOCK, true)
                captureBuilder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            }

            val snapIso = if (aeMode == CaptureRequest.CONTROL_AE_MODE_OFF) {
                (captureBuilder.get(CaptureRequest.SENSOR_SENSITIVITY) ?: currentIso).coerceAtLeast(1)
            } else {
                lastMeasuredIso.coerceAtLeast(1)
            }
            val snapFlashFired = currentFlashMode == FlashMode.ON ||
                currentFlashMode == FlashMode.TORCH ||
                (currentFlashMode == FlashMode.AUTO && (lastMeasuredIso > 400 || isExposureClamped))
            val snapEvStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.5f
            val shotSnapshot = CaptureExifSnapshot(
                captureTimeMs = System.currentTimeMillis(),
                characteristics = chars,
                exposureMode = currentExposureMode,
                iso = snapIso,
                exposureNanos = effectiveExposureNanos.coerceAtLeast(1L),
                evIndex = currentEvIndex,
                evStep = snapEvStep,
                whiteBalancePreset = currentWbPreset,
                flashMode = currentFlashMode,
                flashFired = snapFlashFired,
                digitalZoomRatio = currentZoomRatio,
                tapAeActive = currentAeMeteringRect != null,
                location = if (isGeotaggingEnabled) locationHelper.getBestLocation() else null,
                isExifSoftwareTagEnabled = isExifSoftwareTagEnabled,
                deviceJpegOrientation = jpegOrientation
            )
            var currentHdrBurstId = -1L
            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    timestamp: Long,
                    frameNumber: Long
                ) {
                    super.onCaptureStarted(session, request, timestamp, frameNumber)
                    if (!isLongExposure && !useHdrBurst) {
                        // Release capture lock immediately as short exposure begins: zero shutter lag for rapid shooting
                        isCapturing = false
                        onExposureCompleted?.invoke()
                    }
                }

                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    super.onCaptureCompleted(session, request, result)
                    result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) lastCapturedIso = it }
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0L) lastCapturedExposureNanos = it }
                    if (!useHdrBurst || request.tag == "HDR_REF") {
                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) shotSnapshot.iso = it }
                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0L) shotSnapshot.exposureNanos = it }
                        result.get(CaptureResult.FLASH_STATE)?.let { fState ->
                            if (fState == CaptureResult.FLASH_STATE_FIRED) {
                                shotSnapshot.flashFired = true
                            }
                        }
                    }

                    if (willCaptureRaw && (!useHdrBurst || request.tag == "HDR_REF")) {
                        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                        if (ts != null) {
                            var matchedImage: android.media.Image? = null
                            synchronized(rawPairingLock) {
                                matchedImage = pendingRawImages.remove(ts)
                                if (matchedImage == null) {
                                    while (pendingRawResults.size >= 6) {
                                        val oldestKey = pendingRawResults.keys.firstOrNull() ?: break
                                        pendingRawResults.remove(oldestKey)
                                    }
                                    pendingRawResults[ts] = Pair(result, jpegOrientation)
                                }
                            }
                            val img = matchedImage
                            if (img != null) {
                                try {
                                    saveDngImage(img, chars, result, jpegOrientation)
                                } catch (t: Throwable) {
                                    Log.e(TAG, "Failed saving matched DNG", t)
                                    onCaptureError?.invoke("RAW (DNG) save failed: ${t.message}")
                                } finally {
                                    try { img.close() } catch (_: Exception) {}
                                }
                            }
                        }
                    }

                    if (!useHdrBurst || request.tag == "HDR_OVER") {
                        isCapturing = false
                        if (isLongExposure) {
                            onLongExposureStateChanged?.invoke(false)
                        }
                        onExposureCompleted?.invoke()
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    super.onCaptureFailed(session, request, failure)
                    if (useHdrBurst && currentHdrBurstId >= 0L) {
                        var refFallback: ByteArray? = null
                        var snapFallback: CaptureExifSnapshot? = null
                        synchronized(hdrLock) {
                            val idx = pendingHdrBursts.indexOfFirst { it.id == currentHdrBurstId }
                            if (idx >= 0) {
                                val burst = pendingHdrBursts.removeAt(idx)
                                refFallback = burst.frames[0]
                                snapFallback = burst.exifSnapshot
                            }
                        }
                        refFallback?.let { fb ->
                            val snap = snapFallback
                            enqueuePostProcess { saveJpegBytes(fb, exifSnapshot = snap) }
                        }
                    }
                    isCapturing = false
                    if (isLongExposure) {
                        onLongExposureStateChanged?.invoke(false)
                    }
                    onExposureCompleted?.invoke()
                    onError("Capture failed: reason ${failure.reason}")
                }
            }

            if (useHdrBurst) {
                val burstId = synchronized(hdrLock) {
                    val id = nextHdrBurstId++
                    pendingHdrBursts.add(HdrBurstBuffer(id = id, exifSnapshot = shotSnapshot))
                    id
                }
                currentHdrBurstId = burstId
                val burstRequests = buildHdrBurstRequests(
                    device = device,
                    chars = chars,
                    baseBuilder = captureBuilder,
                    willCaptureRaw = willCaptureRaw
                )
                backgroundHandler?.postDelayed({
                    var timedOutRef: ByteArray? = null
                    var timedOutSnap: CaptureExifSnapshot? = null
                    synchronized(hdrLock) {
                        val idx = pendingHdrBursts.indexOfFirst { it.id == burstId }
                        if (idx >= 0) {
                            val b = pendingHdrBursts.removeAt(idx)
                            timedOutRef = b.frames[0]
                            timedOutSnap = b.exifSnapshot
                        }
                    }
                    if (timedOutRef != null) {
                        val snap = timedOutSnap
                        enqueuePostProcess { saveJpegBytes(timedOutRef!!, exifSnapshot = snap) }
                        isCapturing = false
                        onExposureCompleted?.invoke()
                    }
                }, 4500L)
                session.captureBurst(burstRequests, captureCallback, backgroundHandler)
            } else {
                if (willCaptureJpeg) {
                    synchronized(hdrLock) {
                        while (pendingJpegSnapshots.size >= 12) {
                            pendingJpegSnapshots.removeAt(0)
                        }
                        pendingJpegSnapshots.add(shotSnapshot)
                    }
                }
                session.capture(captureBuilder.build(), captureCallback, backgroundHandler)
            }
        } catch (e: Exception) {
            isCapturing = false
            onLongExposureStateChanged?.invoke(false)
            onExposureCompleted?.invoke()
            Log.e(TAG, "Failed to capture picture", e)
            onError("Capture error: ${e.message}")
        }
    }

    private fun degreesToExifOrientation(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun exifOrientationToDegrees(exifOrientation: Int): Float = when (exifOrientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }

    private fun buildHdrBurstRequests(
        device: CameraDevice,
        chars: CameraCharacteristics,
        baseBuilder: CaptureRequest.Builder,
        willCaptureRaw: Boolean
    ): List<CaptureRequest> {
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val shutterRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.5f

        val aeMode = baseBuilder.get(CaptureRequest.CONTROL_AE_MODE) ?: CaptureRequest.CONTROL_AE_MODE_ON
        val canLockManualExposure = isoRange != null && shutterRange != null &&
            (aeMode == CaptureRequest.CONTROL_AE_MODE_OFF || (lastMeasuredIso > 0 && lastMeasuredShutter > 0L))

        val baseIso = if (aeMode == CaptureRequest.CONTROL_AE_MODE_OFF) {
            baseBuilder.get(CaptureRequest.SENSOR_SENSITIVITY) ?: lastMeasuredIso.coerceAtLeast(100)
        } else {
            lastMeasuredIso.coerceAtLeast(100)
        }
        val baseNanos = if (aeMode == CaptureRequest.CONTROL_AE_MODE_OFF) {
            baseBuilder.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: lastMeasuredShutter.coerceAtLeast(1_000_000L)
        } else {
            lastMeasuredShutter.coerceAtLeast(1_000_000L)
        }

        val frameTags = listOf("HDR_REF", "HDR_UNDER", "HDR_OVER")
        return frameTags.mapIndexed { idx, tag ->
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            jpegImageReader?.surface?.let { b.addTarget(it) }
            if (idx == 0 && willCaptureRaw) {
                rawImageReader?.surface?.let { b.addTarget(it) }
            }

            // Copy common photographic settings from baseBuilder
            b.set(CaptureRequest.CONTROL_AF_MODE, baseBuilder.get(CaptureRequest.CONTROL_AF_MODE))
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, baseBuilder.get(CaptureRequest.LENS_FOCUS_DISTANCE))
            b.set(CaptureRequest.CONTROL_AWB_MODE, baseBuilder.get(CaptureRequest.CONTROL_AWB_MODE))
            baseBuilder.get(CaptureRequest.COLOR_CORRECTION_MODE)?.let { b.set(CaptureRequest.COLOR_CORRECTION_MODE, it) }
            baseBuilder.get(CaptureRequest.COLOR_CORRECTION_GAINS)?.let { b.set(CaptureRequest.COLOR_CORRECTION_GAINS, it) }
            baseBuilder.get(CaptureRequest.TONEMAP_MODE)?.let { b.set(CaptureRequest.TONEMAP_MODE, it) }
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, baseBuilder.get(CaptureRequest.NOISE_REDUCTION_MODE))
            b.set(CaptureRequest.EDGE_MODE, baseBuilder.get(CaptureRequest.EDGE_MODE))
            b.set(CaptureRequest.JPEG_QUALITY, baseBuilder.get(CaptureRequest.JPEG_QUALITY))
            b.set(CaptureRequest.JPEG_ORIENTATION, baseBuilder.get(CaptureRequest.JPEG_ORIENTATION))
            baseBuilder.get(CaptureRequest.JPEG_GPS_LOCATION)?.let { b.set(CaptureRequest.JPEG_GPS_LOCATION, it) }
            baseBuilder.get(CaptureRequest.FLASH_MODE)?.let { b.set(CaptureRequest.FLASH_MODE, it) }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                baseBuilder.get(CaptureRequest.CONTROL_ZOOM_RATIO)?.let { b.set(CaptureRequest.CONTROL_ZOOM_RATIO, it) }
            } else {
                baseBuilder.get(CaptureRequest.SCALER_CROP_REGION)?.let { b.set(CaptureRequest.SCALER_CROP_REGION, it) }
            }

            if (canLockManualExposure && isoRange != null && shutterRange != null) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                val (targetIso, targetNanos) = when (idx) {
                    0 -> baseIso.coerceIn(isoRange.lower, isoRange.upper) to
                        baseNanos.coerceIn(shutterRange.lower, shutterRange.upper)
                    1 -> {
                        // -2 EV: prioritize 4x faster shutter to freeze motion & highlights
                        val underNanos = (baseNanos / 4L).coerceIn(shutterRange.lower, shutterRange.upper)
                        val ratioAchieved = baseNanos.toDouble() / underNanos.coerceAtLeast(1L).toDouble()
                        val extraDiv = (4.0 / ratioAchieved).coerceAtLeast(1.0)
                        val underIso = (baseIso / extraDiv).toInt().coerceIn(isoRange.lower, isoRange.upper)
                        underIso to underNanos
                    }
                    else -> {
                        // +2 EV: cap handheld shutter at 250ms, make up remaining EV with ISO
                        val maxHandheldShutter = minOf(shutterRange.upper, 250_000_000L).coerceAtLeast(shutterRange.lower)
                        val overNanos = (baseNanos * 4L).coerceIn(shutterRange.lower, maxHandheldShutter)
                        val ratioAchieved = overNanos.toDouble() / baseNanos.coerceAtLeast(1L).toDouble()
                        val extraGain = (4.0 / ratioAchieved).coerceAtLeast(1.0)
                        val overIso = (baseIso * extraGain).toInt().coerceIn(isoRange.lower, isoRange.upper)
                        overIso to overNanos
                    }
                }
                b.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetNanos)
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
                if (evRange != null) {
                    val baseEv = baseBuilder.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
                    val deltaSteps = (2.0f / evStep.coerceAtLeast(0.1f)).toInt().coerceAtLeast(1)
                    val targetEv = when (idx) {
                        0 -> baseEv
                        1 -> (baseEv - deltaSteps).coerceIn(evRange.lower, evRange.upper)
                        else -> (baseEv + deltaSteps).coerceIn(evRange.lower, evRange.upper)
                    }
                    b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, targetEv)
                }
            }

            b.setTag(tag)
            b.build()
        }
    }

    private fun saveJpegBytes(
        bytes: ByteArray,
        hdrUnderBytes: ByteArray? = null,
        hdrOverBytes: ByteArray? = null,
        exifSnapshot: CaptureExifSnapshot? = null
    ) {
        val snapshot = exifSnapshot ?: CaptureExifSnapshot(
            captureTimeMs = System.currentTimeMillis(),
            characteristics = currentCharacteristics,
            exposureMode = currentExposureMode,
            iso = if (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.SHUTTER_PRIORITY) {
                (lastCapturedIso ?: lastMeasuredIso).coerceAtLeast(1)
            } else {
                currentIso.coerceAtLeast(1)
            },
            exposureNanos = if (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.ISO_PRIORITY) {
                (lastCapturedExposureNanos ?: lastMeasuredShutter).coerceAtLeast(1L)
            } else {
                currentShutterNanos.coerceAtLeast(1L)
            },
            evIndex = currentEvIndex,
            evStep = currentCharacteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.5f,
            whiteBalancePreset = currentWbPreset,
            flashMode = currentFlashMode,
            flashFired = currentFlashMode == FlashMode.ON || currentFlashMode == FlashMode.TORCH,
            digitalZoomRatio = currentZoomRatio,
            tapAeActive = currentAeMeteringRect != null,
            location = if (isGeotaggingEnabled) locationHelper.getBestLocation() else null,
            isExifSoftwareTagEnabled = isExifSoftwareTagEnabled,
            deviceJpegOrientation = lastJpegOrientation
        )

        val captureDate = Date(snapshot.captureTimeMs)
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(captureDate)
        val count = photoCounter.incrementAndGet() % 10000
        val fileName = "IMG_${timeStamp}_${String.format(Locale.US, "%04d", count)}.jpg"
        val loc = snapshot.location

        // Extract ALL HAL EXIF tags BEFORE any Bitmap re-encoding strips APP1!
        val halExifTags = JpegExifHelper.extractHalExif(bytes)

        val chars = snapshot.characteristics
        val isFrontCam = chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val shouldMirror = isFrontCam && isMirrorSelfie
        val hasActivePlugin = pluginManager.hasActivePhotoProcessPlugin()
        val shouldApplyColor = colorProfile != ColorProfile.OFF || hasActivePlugin
        val shouldApplyHdr = hdrUnderBytes != null && hdrOverBytes != null
        var wasReencodedUpright = false
        var preservedExifOrientation = ExifInterface.ORIENTATION_UNDEFINED
        val finalBytes = if (shouldMirror || shouldApplyColor || shouldApplyHdr) {
            try {
                val rawExifOrientation = try {
                    ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_UNDEFINED
                    )
                } catch (e: Exception) {
                    ExifInterface.ORIENTATION_UNDEFINED
                }
                preservedExifOrientation = rawExifOrientation
                val decodeOpts = BitmapFactory.Options().apply {
                    inMutable = true
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val origBitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                if (origBitmap != null) {
                    if (shouldApplyHdr) {
                        HdrProcessor.mergeHdrInPlace(origBitmap, hdrUnderBytes!!, hdrOverBytes!!)
                    }
                    if (shouldApplyColor) {
                        var pGainR = 1.0f
                        var pGainG = 1.0f
                        var pGainB = 1.0f
                        var pSatMult = 1.0f

                        if (hasActivePlugin) {
                            try {
                                // Extract scene colorimetry metrics from sampling
                                val bmW = origBitmap.width
                                val bmH = origBitmap.height
                                val sY = kotlin.math.max(1, bmH / 128)
                                val sX = kotlin.math.max(1, bmW / 128)
                                val rowBuf = IntArray(bmW)
                                var sCount = 0
                                var sumR = 0.0
                                var sumG = 0.0
                                var sumB = 0.0
                                var sumSat = 0.0
                                var cR = 0
                                var cG = 0
                                var cB = 0

                                var curY = 0
                                while (curY < bmH) {
                                    origBitmap.getPixels(rowBuf, 0, bmW, 0, curY, bmW, 1)
                                    var curX = 0
                                    while (curX < bmW) {
                                        val pxl = rowBuf[curX]
                                        val r = (pxl ushr 16) and 0xFF
                                        val g = (pxl ushr 8) and 0xFF
                                        val b = pxl and 0xFF
                                        sumR += r
                                        sumG += g
                                        sumB += b
                                        if (r >= 254) cR++
                                        if (g >= 254) cG++
                                        if (b >= 254) cB++
                                        val maxC = kotlin.math.max(r, kotlin.math.max(g, b))
                                        val minC = kotlin.math.min(r, kotlin.math.min(g, b))
                                        val delta = maxC - minC
                                        sumSat += if (maxC > 0) delta.toDouble() / maxC.toDouble() else 0.0
                                        sCount++
                                        curX += sX
                                    }
                                    curY += sY
                                }

                                if (sCount > 0) {
                                    val avgR = (sumR / sCount).toFloat()
                                    val avgG = (sumG / sCount).toFloat()
                                    val avgB = (sumB / sCount).toFloat()
                                    val avgSatPct = ((sumSat / sCount) * 100.0).toFloat()
                                    val maxClipPct = (kotlin.math.max(cR, kotlin.math.max(cG, cB)).toDouble() / sCount * 100.0).toFloat()

                                    val pluginOutputs = pluginManager.applyProcessPhotoHooks(
                                        avgR = avgR,
                                        avgG = avgG,
                                        avgB = avgB,
                                        avgSatPercent = avgSatPct,
                                        maxClipPercent = maxClipPct
                                    )

                                    if (pluginOutputs.containsKey("gainR")) {
                                        pGainR = (pluginOutputs["gainR"] as? Number)?.toFloat() ?: 1.0f
                                    }
                                    if (pluginOutputs.containsKey("gainG")) {
                                        pGainG = (pluginOutputs["gainG"] as? Number)?.toFloat() ?: 1.0f
                                    }
                                    if (pluginOutputs.containsKey("gainB")) {
                                        pGainB = (pluginOutputs["gainB"] as? Number)?.toFloat() ?: 1.0f
                                    }
                                    if (pluginOutputs.containsKey("satMultiplier")) {
                                        pSatMult = (pluginOutputs["satMultiplier"] as? Number)?.toFloat() ?: 1.0f
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Error executing plugin onProcessPhoto hook: ${e.message}")
                            }
                        }

                        val targetProfile = if (hasActivePlugin && colorProfile == ColorProfile.OFF) ColorProfile.NATURAL else colorProfile
                        NaturalColorProcessor.processBitmapInPlace(
                            bitmap = origBitmap,
                            profile = targetProfile,
                            gainR = pGainR,
                            gainG = pGainG,
                            gainB = pGainB,
                            satMultiplier = pSatMult
                        )
                    }
                    val outBitmap = if (shouldMirror) {
                        val rotDeg = when {
                            rawExifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                                rawExifOrientation == ExifInterface.ORIENTATION_ROTATE_180 ||
                                rawExifOrientation == ExifInterface.ORIENTATION_ROTATE_270 -> exifOrientationToDegrees(rawExifOrientation)
                            (rawExifOrientation == ExifInterface.ORIENTATION_UNDEFINED || rawExifOrientation == ExifInterface.ORIENTATION_NORMAL) &&
                                (snapshot.deviceJpegOrientation == 90 || snapshot.deviceJpegOrientation == 270) &&
                                origBitmap.width > origBitmap.height -> snapshot.deviceJpegOrientation.toFloat()
                            else -> 0f
                        }
                        val matrix = Matrix().apply {
                            if (rotDeg != 0f) postRotate(rotDeg)
                            postScale(-1f, 1f)
                        }
                        wasReencodedUpright = true
                        Bitmap.createBitmap(origBitmap, 0, 0, origBitmap.width, origBitmap.height, matrix, true)
                    } else {
                        origBitmap
                    }
                    val baos = ByteArrayOutputStream()
                    outBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
                    if (outBitmap != origBitmap) outBitmap.recycle()
                    origBitmap.recycle()
                    baos.toByteArray()
                } else bytes
            } catch (e: Exception) {
                Log.e(TAG, "JPEG color/mirror post-processing failed", e)
                bytes
            }
        } else {
            bytes
        }

        // 1. Write bytes to temporary file on disk so ExifInterface can safely write GPS & EXIF tags
        val tempFile = java.io.File(context.cacheDir, "temp_$fileName")
        var imgWidth = 4000
        var imgHeight = 3000
        var finalExifOrientation = ExifInterface.ORIENTATION_NORMAL

        val apertures = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        val apertureFloat = apertures?.firstOrNull()?.takeIf { it > 0f } ?: 1.8f
        val ap = String.format(Locale.US, "f/%.1f", apertureFloat)
        val focalArr = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focalFloat = focalArr?.firstOrNull()?.takeIf { it > 0f } ?: 5.0f
        val focalStr = String.format(Locale.US, "%.1fmm", focalFloat)
        val effectiveIso = snapshot.iso.coerceAtLeast(1)
        val effectiveExposureNanos = snapshot.exposureNanos.coerceAtLeast(1L)

        try {
            tempFile.outputStream().use { fos ->
                fos.write(finalBytes)
            }

            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tempFile.absolutePath, boundsOpts)
            if (boundsOpts.outWidth > 0 && boundsOpts.outHeight > 0) {
                imgWidth = boundsOpts.outWidth
                imgHeight = boundsOpts.outHeight
            }

            val exif = ExifInterface(tempFile.absolutePath)
            val fileExifOrientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_UNDEFINED
            )
            val halOrientation = if (fileExifOrientation != ExifInterface.ORIENTATION_UNDEFINED) {
                fileExifOrientation
            } else {
                preservedExifOrientation
            }
            finalExifOrientation = when {
                wasReencodedUpright -> ExifInterface.ORIENTATION_NORMAL
                halOrientation == ExifInterface.ORIENTATION_UNDEFINED -> degreesToExifOrientation(snapshot.deviceJpegOrientation)
                halOrientation == ExifInterface.ORIENTATION_NORMAL &&
                    (snapshot.deviceJpegOrientation == 90 || snapshot.deviceJpegOrientation == 270) &&
                    imgWidth > imgHeight -> degreesToExifOrientation(snapshot.deviceJpegOrientation)
                else -> halOrientation
            }

            JpegExifHelper.writeCompleteExif(
                exif = exif,
                halTags = halExifTags,
                snapshot = snapshot,
                imgWidth = imgWidth,
                imgHeight = imgHeight,
                finalOrientation = finalExifOrientation
            )
            exif.saveAttributes()

            if (imgWidth <= 0 || imgHeight <= 0) {
                imgWidth = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 4000)
                imgHeight = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 3000)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write EXIF to temp file", e)
        }

        // 2. Stream byte-complete JPEG (with valid EXIF GPS & metadata) directly into MediaStore
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.DATE_TAKEN, snapshot.captureTimeMs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/HoyuShot")
            } else if (loc != null) {
                put(MediaStore.Images.Media.LATITUDE, loc.latitude)
                put(MediaStore.Images.Media.LONGITUDE, loc.longitude)
            }
        }

        val uri = try {
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed inserting JPEG MediaStore row", t)
            tempFile.delete()
            null
        }
        uri?.let { destUri ->
            var writtenBytes = 0L
            try {
                context.contentResolver.openOutputStream(destUri)?.use { outputStream ->
                    tempFile.inputStream().use { inputStream ->
                        writtenBytes = inputStream.copyTo(outputStream)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to copy to MediaStore", e)
            } finally {
                tempFile.delete()
            }

            val shutterStr = HardwareCapabilities.formatShutterSpeed(effectiveExposureNanos)
            val isExifRotated = finalExifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                finalExifOrientation == ExifInterface.ORIENTATION_ROTATE_270
            val info = CapturedPhotoInfo(
                uriString = destUri.toString(),
                isRaw = false,
                width = if (isExifRotated) imgHeight else imgWidth,
                height = if (isExifRotated) imgWidth else imgHeight,
                iso = effectiveIso,
                shutterSpeed = shutterStr,
                focalLength = focalStr,
                timestamp = System.currentTimeMillis(),
                fileName = fileName,
                fileSizeBytes = writtenBytes,
                aperture = ap
            )
            onPhotoSaved(info)
        }
    }

    private fun resolveCharacteristicsForDng(
        baseCharacteristics: CameraCharacteristics,
        captureResult: TotalCaptureResult,
        imageWidth: Int,
        imageHeight: Int
    ): CameraCharacteristics {
        if (doesSizeMatchSensorForDng(baseCharacteristics, imageWidth, imageHeight)) {
            return baseCharacteristics
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val activePhysId = captureResult.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            if (!activePhysId.isNullOrBlank()) {
                try {
                    val physChars = cameraManager.getCameraCharacteristics(activePhysId)
                    if (doesSizeMatchSensorForDng(physChars, imageWidth, imageHeight)) {
                        Log.i(TAG, "Resolved DNG characteristics via activePhysicalId=$activePhysId (${imageWidth}x$imageHeight)")
                        return physChars
                    }
                } catch (_: Exception) {}
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                for (physId in baseCharacteristics.physicalCameraIds) {
                    try {
                        val physChars = cameraManager.getCameraCharacteristics(physId)
                        if (doesSizeMatchSensorForDng(physChars, imageWidth, imageHeight)) {
                            Log.i(TAG, "Resolved DNG characteristics via physicalCameraIds=$physId (${imageWidth}x$imageHeight)")
                            return physChars
                        }
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }
        return baseCharacteristics
    }

    private fun saveDngImage(
        image: android.media.Image,
        characteristics: CameraCharacteristics,
        captureResult: TotalCaptureResult,
        orientationDegrees: Int = lastJpegOrientation
    ) {
        val dngChars = resolveCharacteristicsForDng(characteristics, captureResult, image.width, image.height)
        val preCorr = dngChars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val pixelSize = dngChars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        Log.i(
            TAG,
            "saveDngImage cam=$currentCameraId img=${image.width}x${image.height} fmt=${image.format} " +
                "preCorr=${preCorr?.width()}x${preCorr?.height()} pixel=${pixelSize?.width}x${pixelSize?.height}"
        )

        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val count = photoCounter.incrementAndGet() % 10000
        val fileName = "RAW_${timeStamp}_${String.format(Locale.US, "%04d", count)}.dng"
        val loc = if (isGeotaggingEnabled) locationHelper.getBestLocation() else null

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/HoyuShot")
            } else if (loc != null) {
                put(MediaStore.Images.Media.LATITUDE, loc.latitude)
                put(MediaStore.Images.Media.LONGITUDE, loc.longitude)
            }
        }

        val uri = try {
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed inserting DNG MediaStore row", t)
            onCaptureError?.invoke("Failed to create DNG file in MediaStore: ${t.message}")
            null
        }
        uri?.let { destUri ->
            var writtenBytes = 0L
            var saveError: Throwable? = null
            var dngCreator: DngCreator? = null
            try {
                context.contentResolver.openOutputStream(destUri)?.use { rawStream ->
                    val countingStream = object : java.io.FilterOutputStream(rawStream) {
                        override fun write(b: Int) {
                            out.write(b)
                            writtenBytes++
                        }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            out.write(b, off, len)
                            writtenBytes += len
                        }
                    }
                    val buffered = BufferedOutputStream(countingStream, 65536)
                    dngCreator = DngCreator(dngChars, captureResult)
                    dngCreator?.setOrientation(degreesToExifOrientation(orientationDegrees))
                    if (loc != null) {
                        try {
                            dngCreator?.setLocation(loc)
                        } catch (e: Exception) {
                            Log.w(TAG, "Skipping DNG GPS location tag", e)
                        }
                    }
                    dngCreator?.writeImage(buffered, image)
                    buffered.flush()
                    countingStream.flush()
                }
            } catch (t: Throwable) {
                saveError = t
                Log.e(
                    TAG,
                    "Failed to write DNG image (cam=$currentCameraId img=${image.width}x${image.height} " +
                        "preCorr=${preCorr?.width()}x${preCorr?.height()} pixel=${pixelSize?.width}x${pixelSize?.height})",
                    t
                )
            } finally {
                try { dngCreator?.close() } catch (_: Throwable) {}
            }

            if (saveError != null || writtenBytes <= 0L) {
                try { context.contentResolver.delete(destUri, null, null) } catch (_: Exception) {}
                val diag = "RAW (DNG) failed [${image.width}x${image.height} vs ${preCorr?.width()}x${preCorr?.height()}]: ${saveError?.message ?: "0 bytes"}"
                onCaptureError?.invoke(diag)
                return
            }

            val apertures = dngChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            val ap = if (apertures != null && apertures.isNotEmpty()) "f/${apertures[0]}" else "f/1.8"
            val focalArr = dngChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val focalStr = if (focalArr != null && focalArr.isNotEmpty()) {
                String.format(Locale.US, "%.1fmm", focalArr[0])
            } else {
                "5.0mm"
            }

            val shutterStr = HardwareCapabilities.formatShutterSpeed(
                if (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.ISO_PRIORITY) lastMeasuredShutter else currentShutterNanos
            )
            val exifOrientation = degreesToExifOrientation(orientationDegrees)
            val isPortrait = exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                exifOrientation == ExifInterface.ORIENTATION_ROTATE_270
            val info = CapturedPhotoInfo(
                uriString = destUri.toString(),
                isRaw = true,
                width = if (isPortrait) image.height else image.width,
                height = if (isPortrait) image.width else image.height,
                iso = if (currentExposureMode == ExposureMode.AUTO || currentExposureMode == ExposureMode.SHUTTER_PRIORITY) lastMeasuredIso else currentIso,
                shutterSpeed = shutterStr,
                focalLength = focalStr,
                timestamp = System.currentTimeMillis(),
                fileName = fileName,
                fileSizeBytes = writtenBytes,
                aperture = ap
            )
            onPhotoSaved(info)
        }
    }

    fun closeCamera() {
        synchronized(zslBufferLock) {
            zslRollingBuffer.forEach {
                try { it.image.close() } catch (_: Exception) {}
            }
            zslRollingBuffer.clear()
        }
        clearPendingRawBuffers()
        isRawStreamConfigured = false
        isAnalysisTargetAttached = false
        isZslTargetAttached = false
        isCapturing = false
        isExposureClamped = false
        forceHardwareAeOnce = false
        prevPriorityMode = null
        prevLockedShutterForS = 0L
        prevLockedIsoForI = 0
        lastPriorityStepDir = 0
        priorityStepGain = 1.0
        lastPriorityAdjustMs = 0L
        smoothedLearnedBaseLuma = 118.0
        synchronized(frameExposureLog) { frameExposureLog.clear() }
        isHardwareAeConverged = false
        autoAeLearner.persist()
        aeMeteringSettleUntilMs = 0L
        lastMeteringAdjustMs = 0L
        spotAeNormX = null
        spotAeNormY = null
        clampReleaseCooldownUntilMs = 0L
        lastHistogramFrameMs = 0L
        lastFallbackProbeMs = 0L
        clampedEnteredMs = 0L
        lumaCheckCounter = 0
        onLongExposureStateChanged?.invoke(false)
        onExposureCompleted?.invoke()
        try {
            try {
                captureSession?.stopRepeating()
                captureSession?.abortCaptures()
            } catch (e: Exception) {
                // Ignore if session already closed or invalid
            }
            captureSession?.close()
            captureSession = null

            cameraDevice?.close()
            cameraDevice = null

            analysisImageReader?.close()
            analysisImageReader = null

            jpegImageReader?.close()
            jpegImageReader = null

            zslImageReader?.close()
            zslImageReader = null

            rawImageReader?.close()
            rawImageReader = null

            previewRequestBuilder = null
            currentCharacteristics = null
        } catch (e: Exception) {
            Log.e(TAG, "Error closing camera", e)
        }
    }
}
