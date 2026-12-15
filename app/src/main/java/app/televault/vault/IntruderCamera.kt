package app.televault.vault

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Front-camera still capture for the intruder selfie (phase 5),
 * Camera2 API, no preview shown to the user.
 *
 * A dummy SurfaceTexture (never displayed) runs a short preview
 * stream first so auto-exposure / auto-focus can settle — capturing
 * cold with no preview surface gives dark, blurry frames on many
 * phones — then one small JPEG is taken through an ImageReader.
 *
 * Honest limitation: Android shows its camera-in-use indicator (the
 * green dot) while this runs. The capture is discreet, not invisible;
 * the Settings UI and README say so.
 *
 * Failure is always silent: any error, missing front camera, missing
 * permission or timeout delivers null and never blocks or breaks the
 * PIN flow. The back camera is never used as a fallback.
 */
object IntruderCamera {

    private const val TIMEOUT_MS = 6_000L
    private const val SETTLE_MS = 700L
    private val capturing = AtomicBoolean(false)

    /**
     * Takes one front-camera JPEG asynchronously. [onResult] is
     * called exactly once (on the camera thread) with the JPEG bytes
     * or null. Plaintext exists only in memory; the caller encrypts
     * it straight into the intruder store.
     */
    fun captureFrontJpeg(context: Context, onResult: (ByteArray?) -> Unit) {
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            onResult(null)
            return
        }
        if (!capturing.compareAndSet(false, true)) {
            onResult(null) // one capture at a time
            return
        }
        Capture(context.applicationContext, deviceRotationDegrees(context),
            onResult).start()
    }

    private fun deviceRotationDegrees(context: Context): Int {
        val rotation = try {
            val activity = context as? Activity
            when {
                activity == null -> Surface.ROTATION_0
                // Activity.display exists from API 30; minSdk is 26.
                Build.VERSION.SDK_INT >= 30 ->
                    activity.display?.rotation ?: Surface.ROTATION_0
                else -> @Suppress("DEPRECATION")
                    activity.windowManager.defaultDisplay.rotation
            }
        } catch (e: Exception) {
            Surface.ROTATION_0
        }
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private class Capture(
        private val context: Context,
        private val deviceRotation: Int,
        private val onResult: (ByteArray?) -> Unit
    ) {
        private val done = AtomicBoolean(false)
        private var thread: HandlerThread? = null
        private var handler: Handler? = null
        private var camera: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var reader: ImageReader? = null
        private var texture: SurfaceTexture? = null
        private var previewSurface: Surface? = null
        private var sensorOrientation = 270

        fun start() {
            try {
                val t = HandlerThread("televault-intruder-camera")
                t.start()
                thread = t
                val h = Handler(t.looper)
                handler = h
                h.postDelayed({ finish(null) }, TIMEOUT_MS)
                h.post { open() }
            } catch (e: Exception) {
                finish(null)
            }
        }

        private fun open() {
            try {
                val manager = context.getSystemService(Context.CAMERA_SERVICE)
                    as CameraManager
                var frontId: String? = null
                for (id in manager.cameraIdList) {
                    val chars = manager.getCameraCharacteristics(id)
                    if (chars.get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_FRONT) {
                        frontId = id
                        sensorOrientation = chars.get(
                            CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                        val map = chars.get(CameraCharacteristics
                            .SCALER_STREAM_CONFIGURATION_MAP)
                        val sizes = map?.getOutputSizes(ImageFormat.JPEG)
                        setupReader(pickSize(sizes))
                        break
                    }
                }
                val id = frontId
                if (id == null) {
                    finish(null) // no front camera: never use the back one
                    return
                }
                @Suppress("MissingPermission") // checked in captureFrontJpeg
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        createSession(device)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        finish(null)
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        finish(null)
                    }
                }, handler)
            } catch (e: Exception) {
                finish(null)
            }
        }

        /** Small JPEG: the first size at least 640 wide, capped. */
        private fun pickSize(sizes: Array<Size>?): Size {
            if (sizes.isNullOrEmpty()) return Size(640, 480)
            val sorted = sizes
                .filter { it.width <= 1280 && it.height <= 1280 }
                .sortedBy { it.width.toLong() * it.height }
            if (sorted.isEmpty()) return sizes.minByOrNull {
                it.width.toLong() * it.height } ?: Size(640, 480)
            return sorted.firstOrNull { it.width >= 640 } ?: sorted.last()
        }

        private fun setupReader(size: Size) {
            val r = ImageReader.newInstance(
                size.width, size.height, ImageFormat.JPEG, 2)
            reader = r
            r.setOnImageAvailableListener({ reader ->
                val bytes = try {
                    val image = reader.acquireLatestImage()
                    try {
                        if (image == null) null else {
                            val buffer = image.planes[0].buffer
                            val data = ByteArray(buffer.remaining())
                            buffer.get(data)
                            data
                        }
                    } finally {
                        image?.close()
                    }
                } catch (e: Exception) {
                    null
                }
                finish(bytes?.takeIf {
                    it.isNotEmpty() && it.size <= 2_000_000
                })
            }, handler)
            // Dummy preview surface: lets AE/AF settle, shows nothing.
            val st = SurfaceTexture(0)
            st.setDefaultBufferSize(640, 480)
            texture = st
            previewSurface = Surface(st)
        }

        private fun createSession(device: CameraDevice) {
            try {
                val surfaces = listOfNotNull(previewSurface, reader?.surface)
                @Suppress("DEPRECATION") // createCaptureSession(List, ...) on
                // all supported APIs; the SessionConfiguration variant is
                // API 28+ only and minSdk is 26.
                device.createCaptureSession(surfaces,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            startPreviewThenCapture(device, s)
                        }

                        override fun onConfigureFailed(
                            s: CameraCaptureSession) {
                            finish(null)
                        }
                    }, handler)
            } catch (e: Exception) {
                finish(null)
            }
        }

        private fun startPreviewThenCapture(
            device: CameraDevice, s: CameraCaptureSession) {
            try {
                val preview = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_PREVIEW).apply {
                    previewSurface?.let { addTarget(it) }
                    set(CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_MODE,
                        CaptureRequest.CONTROL_AE_MODE_ON)
                }
                s.setRepeatingRequest(preview.build(), null, handler)
                handler?.postDelayed({ captureStill(device, s) }, SETTLE_MS)
            } catch (e: Exception) {
                finish(null)
            }
        }

        private fun captureStill(device: CameraDevice,
                                 s: CameraCaptureSession) {
            if (done.get()) return
            try {
                val still = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    reader?.surface?.let { addTarget(it) }
                    set(CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_MODE,
                        CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.JPEG_QUALITY, 70.toByte())
                    // Front camera: rotate sensor frame upright.
                    set(CaptureRequest.JPEG_ORIENTATION,
                        (sensorOrientation + deviceRotation) % 360)
                }
                s.capture(still.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure) {
                            finish(null)
                        }
                    }, handler)
            } catch (e: Exception) {
                finish(null)
            }
        }

        private fun finish(bytes: ByteArray?) {
            if (!done.compareAndSet(false, true)) return
            try {
                handler?.removeCallbacksAndMessages(null)
                try { session?.close() } catch (e: Exception) {}
                try { camera?.close() } catch (e: Exception) {}
                try { reader?.close() } catch (e: Exception) {}
                try { previewSurface?.release() } catch (e: Exception) {}
                try { texture?.release() } catch (e: Exception) {}
                try { thread?.quitSafely() } catch (e: Exception) {}
            } finally {
                capturing.set(false)
                try {
                    onResult(bytes)
                } catch (e: Exception) {
                    // Caller handles its own errors; never crash here.
                }
            }
        }
    }
}
