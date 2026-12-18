package app.televault.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import app.televault.core.Diagnostics
import app.televault.core.FaceLogic
import app.televault.core.MediaKind
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/** One face found in one photo/video frame, ready to store. */
data class DetectedFace(
    /** L2-normalised 128-d embedding (mirror-averaged). */
    val embedding: FloatArray,
    /** Normalised 0..1 bbox in the upright image. */
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** Cover quality: bbox area fraction of the image. */
    val quality: Float,
) {
    override fun equals(other: Any?): Boolean =
        other is DetectedFace && embedding.contentEquals(other.embedding) &&
            left == other.left && top == other.top &&
            right == other.right && bottom == other.bottom

    override fun hashCode(): Int = embedding.contentHashCode()
}

/**
 * On-device face detection + embedding.
 *
 * Detection: ML Kit Face Detection, bundled model
 * (com.google.mlkit:face-detection) — inference runs on the phone and
 * photos are never uploaded for it. Honest limit, also shown in the
 * app: ML Kit itself sends usage metrics to Google; that is why the
 * UI never claims "nothing leaves the phone".
 *
 * Embedding: Qualcomm AI Hub MobileFaceNet TFLite (Apache-2.0),
 * fetched at build time into assets by the downloadFaceModel Gradle
 * task (pinned URL + SHA-256). Input is two 112x112 NCHW float images
 * in 0..1 (the face and its mirror); output is [2,128], averaged and
 * L2-normalised here.
 *
 * Vault media is never passed to this class: the scan only reads
 * MediaStore, and Vault files live in app-private/encrypted storage.
 */
class FaceEngine(context: Context) : AutoCloseable {

    private val appContext = context.applicationContext

    private val detector: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            // Ignore tiny background faces; they embed badly and
            // create junk groups.
            .setMinFaceSize(0.04f)
            .build(),
    )

    private val interpreter: Interpreter by lazy {
        val bytes = appContext.assets.open(MODEL_ASSET).use { it.readBytes() }
        val buffer = ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.nativeOrder())
        buffer.put(bytes)
        buffer.rewind()
        interpreterCreated = true
        Interpreter(
            buffer,
            Interpreter.Options().setNumThreads(4),
        )
    }

    /** Faces in one MediaStore photo, or sampled frames of a video. */
    suspend fun detect(uri: Uri, kind: MediaKind): List<DetectedFace> =
        withContext(Dispatchers.Default) {
            when (kind) {
                MediaKind.Video -> detectVideo(uri)
                else -> {
                    val bitmap = decodeUpright(uri, MAX_SCAN_PX)
                        ?: return@withContext emptyList()
                    try {
                        detectInBitmap(bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        }

    private suspend fun detectVideo(uri: Uri): List<DetectedFace> {
        val retriever = MediaMetadataRetriever()
        val faces = ArrayList<DetectedFace>()
        try {
            retriever.setDataSource(appContext, uri)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION,
            )?.toLongOrNull() ?: 0L
            if (durationMs <= 0L) return emptyList()
            // Up to 6 frames spread through the video; a person who
            // appears briefly still gets grouped, without scanning
            // every second of a long video (battery/heat).
            val frameCount = min(6, max(1, (durationMs / 10_000L).toInt()))
            for (i in 0 until frameCount) {
                val fraction = (i + 1).toFloat() / (frameCount + 1)
                val atUs = (durationMs * 1000L * fraction).toLong()
                val frame = runCatching {
                    retriever.getFrameAtTime(
                        atUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    )
                }.getOrNull() ?: continue
                val scaled = scaleDown(frame, MAX_SCAN_PX)
                if (scaled !== frame) frame.recycle()
                try {
                    for (face in detectInBitmap(scaled)) {
                        // Same person in several frames = one face row
                        // for this video, not six.
                        if (!FaceLogic.isDuplicateInMedia(
                                face.embedding,
                                faces.map { it.embedding },
                            )
                        ) {
                            faces += face
                        }
                    }
                } finally {
                    scaled.recycle()
                }
            }
        } catch (e: Exception) {
            Diagnostics.log("people", "video frame scan failed: ${e.message}")
        } finally {
            runCatching { retriever.release() }
        }
        return faces
    }

    private suspend fun detectInBitmap(bitmap: Bitmap): List<DetectedFace> {
        val faces = try {
            suspendCancellableCoroutine<List<Face>> { cont ->
                detector.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                    .addOnFailureListener { error ->
                        if (cont.isActive) cont.resumeWithException(error)
                    }
            }
        } catch (e: Exception) {
            Diagnostics.log("people", "face detection failed: ${e.message}")
            return emptyList()
        }
        val out = ArrayList<DetectedFace>()
        for (face in faces) {
            val box = face.boundingBox
            if (box.width() < FaceLogic.MIN_FACE_PX ||
                box.height() < FaceLogic.MIN_FACE_PX
            ) {
                continue
            }
            val crop = cropFace(bitmap, box) ?: continue
            try {
                val embedding = embed(crop) ?: continue
                out += DetectedFace(
                    embedding = embedding,
                    left = (box.left.toFloat() / bitmap.width).coerceIn(0f, 1f),
                    top = (box.top.toFloat() / bitmap.height).coerceIn(0f, 1f),
                    right = (box.right.toFloat() / bitmap.width).coerceIn(0f, 1f),
                    bottom = (box.bottom.toFloat() / bitmap.height).coerceIn(0f, 1f),
                    quality = (box.width().toFloat() * box.height()) /
                        (bitmap.width.toFloat() * bitmap.height),
                )
            } finally {
                crop.recycle()
            }
        }
        return out
    }

    /** Square crop around the face with margin, resized to 112x112. */
    private fun cropFace(bitmap: Bitmap, box: Rect): Bitmap? {
        val marginX = (box.width() * 0.25f).toInt()
        val marginY = (box.height() * 0.25f).toInt()
        var left = box.left - marginX
        var top = box.top - marginY
        var right = box.right + marginX
        var bottom = box.bottom + marginY
        // Make it square around the centre so the resize does not
        // stretch the face.
        val side = max(right - left, bottom - top)
        val cx = (left + right) / 2
        val cy = (top + bottom) / 2
        left = cx - side / 2
        top = cy - side / 2
        right = left + side
        bottom = top + side
        left = left.coerceIn(0, bitmap.width - 1)
        top = top.coerceIn(0, bitmap.height - 1)
        right = right.coerceIn(left + 1, bitmap.width)
        bottom = bottom.coerceIn(top + 1, bitmap.height)
        if (right - left < 16 || bottom - top < 16) return null
        val cropped = Bitmap.createBitmap(
            bitmap, left, top, right - left, bottom - top,
        )
        val scaled = Bitmap.createScaledBitmap(cropped, INPUT_PX, INPUT_PX, true)
        if (scaled !== cropped) cropped.recycle()
        return scaled
    }

    /**
     * MobileFaceNet embedding of a 112x112 face crop: the model takes
     * the face and its mirror as two inputs and returns [2,128]; the
     * rows are averaged (standard ArcFace test-time augmentation) and
     * L2-normalised.
     */
    private fun embed(face112: Bitmap): FloatArray? {
        val mirror = Bitmap.createBitmap(
            face112, 0, 0, face112.width, face112.height,
            Matrix().apply { preScale(-1f, 1f) }, true,
        )
        try {
            val inputs = arrayOf<Any>(toNchwBuffer(face112), toNchwBuffer(mirror))
            val output = ByteBuffer
                .allocateDirect(2 * FaceLogic.EMBEDDING_SIZE * 4)
                .order(ByteOrder.nativeOrder())
            val outputs = mapOf(0 to output)
            synchronized(interpreterLock) {
                interpreter.runForMultipleInputsOutputs(inputs, outputs)
            }
            output.rewind()
            val averaged = FloatArray(FaceLogic.EMBEDDING_SIZE) { i ->
                (output.getFloat(i * 4) +
                    output.getFloat((FaceLogic.EMBEDDING_SIZE + i) * 4)) / 2f
            }
            if (averaged.any { it.isNaN() || it.isInfinite() }) return null
            return FaceLogic.normalize(averaged)
        } catch (e: Exception) {
            Diagnostics.log("people", "embedding failed: ${e.message}")
            return null
        } finally {
            if (mirror !== face112) mirror.recycle()
        }
    }

    /** Bitmap -> direct FloatBuffer, NCHW RGB planes, values 0..1. */
    private fun toNchwBuffer(bitmap: Bitmap): ByteBuffer {
        val pixels = IntArray(INPUT_PX * INPUT_PX)
        bitmap.getPixels(pixels, 0, INPUT_PX, 0, 0, INPUT_PX, INPUT_PX)
        val buffer = ByteBuffer
            .allocateDirect(3 * INPUT_PX * INPUT_PX * 4)
            .order(ByteOrder.nativeOrder())
        // Channel planes first (NCHW), as the model metadata specifies.
        for (channel in 0..2) {
            val shift = 16 - channel * 8
            for (pixel in pixels) {
                buffer.putFloat(((pixel shr shift) and 0xFF) / 255f)
            }
        }
        buffer.rewind()
        return buffer
    }

    /**
     * Decodes a photo sampled to at most [maxPx] on the long side and
     * rotated upright per EXIF, so bbox coordinates match what the
     * user sees. Returns null for unreadable/corrupt files.
     */
    private fun decodeUpright(uri: Uri, maxPx: Int): Bitmap? {
        val resolver = appContext.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching {
            resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
        }.getOrNull() ?: return null
        val rotation = exifRotationDegrees(uri)
        val scaled = scaleDown(decoded, maxPx)
        if (scaled !== decoded) decoded.recycle()
        if (rotation == 0) return scaled
        val rotated = Bitmap.createBitmap(
            scaled, 0, 0, scaled.width, scaled.height,
            Matrix().apply { postRotate(rotation.toFloat()) }, true,
        )
        if (rotated !== scaled) scaled.recycle()
        return rotated
    }

    private fun exifRotationDegrees(uri: Uri): Int = runCatching {
        appContext.contentResolver.openInputStream(uri)?.use { stream ->
            when (
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } ?: 0
    }.getOrDefault(0)

    private fun scaleDown(bitmap: Bitmap, maxPx: Int): Bitmap {
        val longSide = max(bitmap.width, bitmap.height)
        if (longSide <= maxPx) return bitmap
        val scale = maxPx.toFloat() / longSide
        return Bitmap.createScaledBitmap(
            bitmap,
            max(1, (bitmap.width * scale).toInt()),
            max(1, (bitmap.height * scale).toInt()),
            true,
        )
    }

    override fun close() {
        runCatching { detector.close() }
        // Interpreter is lazy; only close if it was created.
        if (interpreterCreated) {
            runCatching { synchronized(interpreterLock) { interpreter.close() } }
        }
    }

    @Volatile
    private var interpreterCreated = false

    private val interpreterLock = Any()

    companion object {
        const val MODEL_ASSET = "mobile_facenet.tflite"
        const val INPUT_PX = 112
        const val MAX_SCAN_PX = 1280
    }
}
