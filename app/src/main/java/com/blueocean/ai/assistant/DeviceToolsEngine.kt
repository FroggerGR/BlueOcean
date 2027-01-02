package com.blueocean.ai.assistant

import android.Manifest
import android.app.ActivityManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

data class DeviceToolResult(
    val summary: String,
    val missingPermission: String? = null
)

data class ResolvedContact(
    val displayName: String,
    val phoneNumber: String? = null,
    val email: String? = null
)

/**
 * Apple-Intelligence-style 100% on-device Android phone tools:
 * - device_info: live local time, date, timezone, battery, network, RAM (zero extra permissions)
 * - search_photos / inspect_photo: MediaStore + ExifInterface + on-device ML Kit OCR & Image Labeling
 * - calendar_events: CalendarContract.Instances (expands recurring events)
 * - contacts_lookup: ContactsContract Phone + Email grouped by LOOKUP_KEY
 * - device_action: AlarmClock alarms/timers & PackageManager launcher app opening
 */
object DeviceToolsEngine {
    private val visionClientLock = Any()
    @Volatile private var cachedTextRecognizer: com.google.mlkit.vision.text.TextRecognizer? = null
    @Volatile private var cachedImageLabeler: com.google.mlkit.vision.label.ImageLabeler? = null

    // Real hardware torch state + CameraX handoff hook when Live Call Camera owns the rear camera
    @Volatile private var lastKnownTorchState: Boolean? = null
    @Volatile private var torchCallbackRegistered: Boolean = false
    @Volatile private var liveCameraTorchController: ((Boolean) -> Boolean)? = null

    fun setLiveCameraTorchController(controller: ((Boolean) -> Boolean)?) {
        liveCameraTorchController = controller
    }

    private fun obtainTextRecognizer(): com.google.mlkit.vision.text.TextRecognizer = synchronized(visionClientLock) {
        cachedTextRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
            cachedTextRecognizer = it
        }
    }

    private fun obtainImageLabeler(): com.google.mlkit.vision.label.ImageLabeler = synchronized(visionClientLock) {
        cachedImageLabeler ?: ImageLabeling.getClient(
            ImageLabelerOptions.Builder().setConfidenceThreshold(0.55f).build()
        ).also {
            cachedImageLabeler = it
        }
    }

    /** Releases cached ML Kit clients when voice call / live camera ends so memory & GPU stay clean. */
    fun releaseVisionClients() {
        synchronized(visionClientLock) {
            runCatching { cachedTextRecognizer?.close() }
            runCatching { cachedImageLabeler?.close() }
            cachedTextRecognizer = null
            cachedImageLabeler = null
        }
    }

    fun getDeviceInfo(context: Context): DeviceToolResult {
        val now = ZonedDateTime.now()
        val dateStr = now.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US))
        val timeStr = now.format(DateTimeFormatter.ofPattern("h:mm:ss a z", Locale.US))

        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val netLabel = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            when {
                caps == null -> "Offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Connected"
            }
        }.getOrDefault("Unknown")

        val ramInfo = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val availGb = mi.availMem / (1024.0 * 1024.0 * 1024.0)
            val totalGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
            String.format(Locale.US, "%.1f GB free / %.1f GB total", availGb, totalGb)
        }.getOrDefault("")

        val summary = buildString {
            append("Local Time: $timeStr\n")
            append("Local Date: $dateStr\n")
            append("Timezone: ${now.zone.id}\n")
            if (pct >= 0) append("Battery: $pct% (${if (charging) "Charging" else "On battery"})\n")
            append("Network: $netLabel\n")
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
            if (ramInfo.isNotBlank()) append("\nRAM: $ramInfo")
        }
        return DeviceToolResult(summary)
    }

    private fun hasPhotoAccess(context: Context): Boolean {
        val full = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        val partial = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
        } else false
        return full || partial
    }

    suspend fun searchPhotos(
        context: Context,
        query: String = "",
        limit: Int = 6,
        db: com.blueocean.ai.data.BlueOceanDb? = null
    ): DeviceToolResult = withContext(Dispatchers.IO) {
        if (!hasPhotoAccess(context)) {
            return@withContext DeviceToolResult(
                summary = "Photo library permission is required to search your photos. A permission prompt has been requested.",
                missingPermission = Manifest.permission.READ_MEDIA_IMAGES
            )
        }
        val tokens = query.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }

        // 1. Search offline ML Kit Labels + OCR + EXIF SQLite index first (semantic gallery search)
        if (db != null && tokens.isNotEmpty()) {
            val indexedHits = runCatching { db.searchPhotoIndex(query, limit) }.getOrDefault(emptyList())
            if (indexedHits.isNotEmpty()) {
                val dfIdx = SimpleDateFormat("MMM d, yyyy h:mm a", Locale.US)
                val lines = indexedHits.map { p ->
                    val dateLabel = if (p.dateTaken > 0L) dfIdx.format(Date(p.dateTaken)) else "Unknown date"
                    val labelPart = if (p.labels.isNotBlank()) " | labels=${p.labels.take(100)}" else ""
                    val ocrPart = if (p.ocrText.isNotBlank()) " | ocr=${p.ocrText.replace("\n", " ").take(120)}" else ""
                    "uri=${p.uri} | file=${p.displayName} | album=${p.bucket} | date=$dateLabel$labelPart$ocrPart"
                }
                return@withContext DeviceToolResult(
                    "Found ${lines.size} matching photos from offline visual/OCR index (call inspect_photo with a uri for full details):\n" +
                        lines.joinToString("\n")
                )
            }
        }
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT
        )
        val df = SimpleDateFormat("MMM d, yyyy h:mm a", Locale.US)
        val matches = mutableListOf<String>()
        val recentFallback = mutableListOf<String>()

        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val bucketCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val takenCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val addedCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val wCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val hCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)

                var scanned = 0
                while (c.moveToNext() && scanned < 250 && matches.size < limit) {
                    scanned++
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol).orEmpty()
                    val bucket = c.getString(bucketCol).orEmpty()
                    val taken = c.getLong(takenCol).takeIf { it > 0L } ?: (c.getLong(addedCol) * 1000L)
                    val w = c.getInt(wCol)
                    val h = c.getInt(hCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val dateLabel = if (taken > 0L) df.format(Date(taken)) else "Unknown date"
                    val line = "uri=$uri | file=$name | album=$bucket | date=$dateLabel | ${w}x${h}"
                    if (recentFallback.size < limit) recentFallback += line
                    if (tokens.isEmpty()) {
                        matches += line
                    } else {
                        val hay = "$name $bucket $dateLabel".lowercase(Locale.US)
                        if (tokens.any { hay.contains(it) }) {
                            matches += line
                        }
                    }
                }
            }
        }.onFailure { err ->
            return@withContext DeviceToolResult("Unable to read photos: ${err.message}")
        }

        val finalList = matches.ifEmpty { recentFallback }
        if (finalList.isEmpty()) {
            return@withContext DeviceToolResult("No photos found in device gallery.")
        }
        val header = if (matches.isEmpty() && tokens.isNotEmpty()) {
            "No exact filename/album match for \"$query\"; showing ${finalList.size} most recent photos (call inspect_photo with a uri to read text/objects inside any photo):\n"
        } else {
            "Found ${finalList.size} photos (call inspect_photo with a uri to read text/objects inside a photo):\n"
        }
        DeviceToolResult(header + finalList.joinToString("\n"))
    }

    /**
     * Incrementally indexes unindexed MediaStore photos (ML Kit Image Labeling + Latin OCR + EXIF)
     * into BlueOceanDb.photo_index during overnight charging/idle runs so search_photos works
     * semantically across the entire gallery 100% offline.
     */
    suspend fun indexNewPhotosBatch(
        context: Context,
        db: com.blueocean.ai.data.BlueOceanDb,
        maxPerRun: Int = 120
    ): Int = withContext(Dispatchers.IO) {
        if (!hasPhotoAccess(context)) return@withContext 0
        val alreadyIndexed = db.getIndexedPhotoIds()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED
        )
        var indexedCount = 0
        try {
            runCatching {
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                    val bucketCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                    val takenCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                    val addedCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                    while (kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.isActive != false &&
                        c.moveToNext() &&
                        indexedCount < maxPerRun
                    ) {
                        val id = c.getLong(idCol)
                        if (id in alreadyIndexed) continue
                        val name = c.getString(nameCol).orEmpty()
                        val bucket = c.getString(bucketCol).orEmpty()
                        val taken = c.getLong(takenCol).takeIf { it > 0L } ?: (c.getLong(addedCol) * 1000L)
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        val bitmap = decodeDownscaledBitmap(context, uri, maxDim = 768) ?: continue
                        try {
                            val inputImage = InputImage.fromBitmap(bitmap, 0)
                            val labels = runCatching { runMlKitLabels(inputImage) }.getOrDefault(emptyList())
                            val ocr = runCatching { runMlKitOcr(inputImage) }.getOrDefault("")
                            val exif = runCatching {
                                context.contentResolver.openInputStream(uri)?.use { stream ->
                                    val e = ExifInterface(stream)
                                    listOfNotNull(
                                        e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                                        e.getAttribute(ExifInterface.TAG_MODEL)
                                    ).joinToString(" ")
                                }.orEmpty()
                            }.getOrDefault("")
                            db.upsertPhotoIndex(
                                com.blueocean.ai.data.IndexedPhotoRecord(
                                    mediaId = id,
                                    uri = uri.toString(),
                                    displayName = name,
                                    bucket = bucket,
                                    dateTaken = taken,
                                    exifSummary = exif,
                                    labels = labels.joinToString(", "),
                                    ocrText = ocr.take(800)
                                )
                            )
                            indexedCount++
                        } finally {
                            if (!bitmap.isRecycled) bitmap.recycle()
                        }
                    }
                }
            }
        } finally {
            releaseVisionClients()
        }
        indexedCount
    }

    suspend fun inspectPhoto(
        context: Context,
        uriString: String = "",
        queryFallback: String = ""
    ): DeviceToolResult = withContext(Dispatchers.IO) {
        if (!hasPhotoAccess(context)) {
            return@withContext DeviceToolResult(
                summary = "Photo library permission is required to inspect this photo. A permission prompt has been requested.",
                missingPermission = Manifest.permission.READ_MEDIA_IMAGES
            )
        }
        val targetUri: Uri? = uriString.trim().takeIf { it.startsWith("content://") }?.let { Uri.parse(it) }
            ?: findMostRecentPhotoUri(context, queryFallback)

        if (targetUri == null) {
            return@withContext DeviceToolResult("No photo found to inspect.")
        }

        // 1. Read EXIF metadata (safe setRequireOriginal fallback for GPS)
        val exifSummary = runCatching {
            val exifUri = try {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    MediaStore.setRequireOriginal(targetUri)
                } else {
                    targetUri
                }
            } catch (_: UnsupportedOperationException) {
                targetUri
            }
            context.contentResolver.openInputStream(exifUri)?.use { stream ->
                val exif = ExifInterface(stream)
                val dt = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                val make = exif.getAttribute(ExifInterface.TAG_MAKE).orEmpty()
                val model = exif.getAttribute(ExifInterface.TAG_MODEL).orEmpty()
                val latLong = exif.latLong
                buildString {
                    if (!dt.isNullOrBlank()) append("Captured: $dt\n")
                    if (make.isNotBlank() || model.isNotBlank()) append("Camera: $make $model\n".trim() + "\n")
                    if (latLong != null) {
                        append(String.format(Locale.US, "GPS: %.5f, %.5f\n", latLong[0], latLong[1]))
                    }
                }
            }.orEmpty()
        }.getOrDefault("")

        // 2. Decode downscaled bitmap (<= 1024px) for fast, low-RAM on-device ML Kit OCR + Labeling
        val bitmap = decodeDownscaledBitmap(context, targetUri, maxDim = 1024)
            ?: return@withContext DeviceToolResult("Could not decode image at $targetUri.")

        return@withContext try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val ocrText = runMlKitOcr(inputImage)
            val labels = runMlKitLabels(inputImage)

            val summary = buildString {
                append("Photo URI: $targetUri\n")
                if (exifSummary.isNotBlank()) append(exifSummary)
                if (labels.isNotEmpty()) {
                    append("Detected Objects/Scenes: ${labels.joinToString(", ")}\n")
                }
                if (ocrText.isNotBlank()) {
                    append("Extracted Text (OCR):\n${ocrText.take(1200)}")
                } else {
                    append("Extracted Text (OCR): (no readable text detected)")
                }
            }.trim()
            DeviceToolResult(summary)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /**
     * Directly inspects a user-picked or camera-captured image Uri (Android Photo Picker / FileProvider)
     * without requiring broad READ_MEDIA_IMAGES permission. Runs 100% on-device Exif + ML Kit OCR + Labeling.
     */
    suspend fun inspectPhotoUri(context: Context, targetUri: Uri): DeviceToolResult = withContext(Dispatchers.IO) {
        val exifSummary = runCatching {
            context.contentResolver.openInputStream(targetUri)?.use { stream ->
                val exif = ExifInterface(stream)
                val dt = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                val make = exif.getAttribute(ExifInterface.TAG_MAKE).orEmpty()
                val model = exif.getAttribute(ExifInterface.TAG_MODEL).orEmpty()
                val latLong = exif.latLong
                buildString {
                    if (!dt.isNullOrBlank()) append("Captured: $dt\n")
                    if (make.isNotBlank() || model.isNotBlank()) append("Camera: $make $model".trim() + "\n")
                    if (latLong != null) {
                        append(String.format(Locale.US, "GPS: %.5f, %.5f\n", latLong[0], latLong[1]))
                    }
                }
            }.orEmpty()
        }.getOrDefault("")

        val bitmap = decodeDownscaledBitmap(context, targetUri, maxDim = 1024)
            ?: return@withContext DeviceToolResult("Could not decode attached image.")

        return@withContext try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val ocrText = runMlKitOcr(inputImage)
            val labels = runMlKitLabels(inputImage)

            val summary = buildString {
                if (exifSummary.isNotBlank()) append(exifSummary)
                if (labels.isNotEmpty()) {
                    append("Detected Objects/Scenes: ${labels.joinToString(", ")}\n")
                }
                if (ocrText.isNotBlank()) {
                    append("Extracted Text (OCR):\n${ocrText.take(1500)}")
                } else {
                    append("Extracted Text (OCR): (no readable text detected)")
                }
            }.trim()
            DeviceToolResult(summary)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun findMostRecentPhotoUri(context: Context, query: String): Uri? {
        val tokens = query.lowercase(Locale.US).split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }
        return runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.BUCKET_DISPLAY_NAME),
                null,
                null,
                "${MediaStore.Images.Media.DATE_TAKEN} DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val bucketCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                var firstId: Long? = null
                var scanned = 0
                while (c.moveToNext() && scanned < 100) {
                    scanned++
                    val id = c.getLong(idCol)
                    if (firstId == null) firstId = id
                    if (tokens.isEmpty()) {
                        return@use ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    }
                    val hay = "${c.getString(nameCol).orEmpty()} ${c.getString(bucketCol).orEmpty()}".lowercase(Locale.US)
                    if (tokens.any { hay.contains(it) }) {
                        return@use ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    }
                }
                firstId?.let { ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, it) }
            }
        }.getOrNull()
    }

    private fun decodeDownscaledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }.getOrNull()
    }

    private suspend fun runMlKitOcr(image: InputImage): String = suspendCancellableCoroutine { cont ->
        val recognizer = obtainTextRecognizer()
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                if (cont.isActive) cont.resume(visionText.text.trim())
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume("")
            }
            .addOnCanceledListener {
                if (cont.isActive) cont.resume("")
            }
    }

    private suspend fun runMlKitLabels(
        image: InputImage,
        includeConfidence: Boolean = true
    ): List<String> = suspendCancellableCoroutine { cont ->
        val labeler = obtainImageLabeler()
        labeler.process(image)
            .addOnSuccessListener { labels ->
                val out = labels.sortedByDescending { it.confidence }.take(8).map {
                    if (includeConfidence) "${it.text} (${(it.confidence * 100).toInt()}%)" else it.text
                }
                if (cont.isActive) cont.resume(out)
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(emptyList())
            }
            .addOnCanceledListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    suspend fun readCalendarEvents(
        context: Context,
        daysAhead: Int = 7,
        query: String = ""
    ): DeviceToolResult = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return@withContext DeviceToolResult(
                summary = "Calendar permission is required to read your schedule. A permission prompt has been requested.",
                missingPermission = Manifest.permission.READ_CALENDAR
            )
        }
        val nowMs = System.currentTimeMillis()
        val startMs = nowMs - 12L * 3_600_000L
        val endMs = nowMs + daysAhead.coerceIn(1, 60).toLong() * 86_400_000L
        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uriBuilder, startMs)
        ContentUris.appendId(uriBuilder, endMs)

        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ALL_DAY
        )
        val df = SimpleDateFormat("EEE MMM d, h:mm a", Locale.US)
        val qLower = query.trim().lowercase(Locale.US)
        val events = mutableListOf<String>()

        runCatching {
            context.contentResolver.query(
                uriBuilder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { c ->
                val titleCol = c.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
                val beginCol = c.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
                val locCol = c.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_LOCATION)
                val allDayCol = c.getColumnIndexOrThrow(CalendarContract.Instances.ALL_DAY)
                while (c.moveToNext() && events.size < 15) {
                    val title = c.getString(titleCol).orEmpty().ifBlank { "(Untitled)" }
                    val begin = c.getLong(beginCol)
                    val loc = c.getString(locCol).orEmpty()
                    val allDay = c.getInt(allDayCol) == 1
                    if (qLower.isNotBlank() && !title.lowercase(Locale.US).contains(qLower) && !loc.lowercase(Locale.US).contains(qLower)) {
                        continue
                    }
                    val timeStr = if (allDay) SimpleDateFormat("EEE MMM d (All day)", Locale.US).format(Date(begin)) else df.format(Date(begin))
                    val locPart = if (loc.isNotBlank()) " @ $loc" else ""
                    events += "- $timeStr: $title$locPart"
                }
            }
        }.onFailure { err ->
            return@withContext DeviceToolResult("Unable to read calendar: ${err.message}")
        }

        if (events.isEmpty()) {
            DeviceToolResult("No calendar events found in the next $daysAhead days${if (qLower.isNotBlank()) " matching \"$query\"" else ""}.")
        } else {
            DeviceToolResult("Calendar events:\n" + events.joinToString("\n"))
        }
    }

    suspend fun lookupContacts(
        context: Context,
        query: String
    ): DeviceToolResult = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return@withContext DeviceToolResult(
                summary = "Contacts permission is required to look up contacts. A permission prompt has been requested.",
                missingPermission = Manifest.permission.READ_CONTACTS
            )
        }
        val q = query.trim().lowercase(Locale.US)
        if (q.isBlank()) {
            return@withContext DeviceToolResult("Please provide a name or keyword to search contacts.")
        }
        val byLookup = linkedMapOf<String, MutableList<String>>()
        val names = HashMap<String, String>()

        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                val keyCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)
                val nameCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (c.moveToNext() && byLookup.size < 10) {
                    val name = c.getString(nameCol).orEmpty()
                    val num = c.getString(numCol).orEmpty()
                    if (name.lowercase(Locale.US).contains(q) || num.contains(q)) {
                        val key = c.getString(keyCol).orEmpty().ifBlank { name }
                        names[key] = name
                        val list = byLookup.getOrPut(key) { mutableListOf() }
                        if (num.isNotBlank() && "Phone: $num" !in list) list += "Phone: $num"
                    }
                }
            }

            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Email.LOOKUP_KEY,
                    ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Email.ADDRESS
                ),
                null,
                null,
                null
            )?.use { c ->
                val keyCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.LOOKUP_KEY)
                val nameCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME)
                val mailCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.ADDRESS)
                while (c.moveToNext() && byLookup.size < 12) {
                    val name = c.getString(nameCol).orEmpty()
                    val mail = c.getString(mailCol).orEmpty()
                    if (name.lowercase(Locale.US).contains(q) || mail.lowercase(Locale.US).contains(q)) {
                        val key = c.getString(keyCol).orEmpty().ifBlank { name }
                        names.putIfAbsent(key, name)
                        val list = byLookup.getOrPut(key) { mutableListOf() }
                        if (mail.isNotBlank() && "Email: $mail" !in list) list += "Email: $mail"
                    }
                }
            }
        }.onFailure { err ->
            return@withContext DeviceToolResult("Unable to read contacts: ${err.message}")
        }

        if (byLookup.isEmpty()) {
            DeviceToolResult("No contacts found matching \"$query\".")
        } else {
            val formatted = byLookup.entries.joinToString("\n") { (key, details) ->
                "- ${names[key].orEmpty()}: ${details.joinToString(", ")}"
            }
            DeviceToolResult("Matching contacts:\n$formatted")
        }
    }

    fun performDeviceAction(
        context: Context,
        action: String,
        target: String = "",
        hour: Int? = null,
        minute: Int? = null,
        seconds: Int? = null,
        label: String = ""
    ): DeviceToolResult {
        val act = action.trim().lowercase(Locale.US)
        return when (act) {
            "set_alarm" -> {
                if (hour == null || hour !in 0..23) {
                    return DeviceToolResult("Error: set_alarm requires hour (0-23) and minute (0-59).")
                }
                val min = (minute ?: 0).coerceIn(0, 59)
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, min)
                    if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
                if (ok) DeviceToolResult(String.format(Locale.US, "Alarm set for %02d:%02d%s.", hour, min, if (label.isNotBlank()) " ($label)" else ""))
                else DeviceToolResult("No clock app available to set alarm.")
            }

            "set_timer" -> {
                val secs = (seconds ?: 0).coerceIn(1, 86400)
                if (seconds == null || seconds <= 0) {
                    return DeviceToolResult("Error: set_timer requires seconds (> 0).")
                }
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, secs)
                    if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
                if (ok) DeviceToolResult("Timer started for $secs seconds${if (label.isNotBlank()) " ($label)" else ""}.")
                else DeviceToolResult("No clock app available to start timer.")
            }

            "open_app", "launch_app" -> {
                val appQuery = target.ifBlank { label }.trim().lowercase(Locale.US)
                if (appQuery.isBlank()) return DeviceToolResult("Error: target app name is required.")
                val pm = context.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val apps = runCatching { pm.queryIntentActivities(launcherIntent, 0) }.getOrDefault(emptyList())
                val matched = apps
                    .mapNotNull { ri ->
                        val appName = ri.loadLabel(pm).toString().lowercase(Locale.US)
                        val pkgName = ri.activityInfo.packageName.lowercase(Locale.US)
                        val score = when {
                            appName == appQuery -> 100
                            appName.startsWith(appQuery) -> 80
                            appName.contains(appQuery) -> 50
                            pkgName.contains(appQuery) -> 30
                            else -> 0
                        }
                        if (score > 0) ri to score else null
                    }
                    .maxByOrNull { it.second }
                    ?.first
                if (matched == null) {
                    DeviceToolResult("Could not find installed app matching \"$target\".")
                } else {
                    val pkg = matched.activityInfo.packageName
                    val launch = pm.getLaunchIntentForPackage(pkg)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val ok = launch != null && runCatching { context.startActivity(launch); true }.getOrDefault(false)
                    if (ok) DeviceToolResult("Opened ${matched.loadLabel(pm)}.")
                    else DeviceToolResult("Failed to launch ${matched.loadLabel(pm)}.")
                }
            }

            else -> DeviceToolResult("Unsupported device_action '$action'. Supported: set_alarm, set_timer, open_app.")
        }
    }

    /** Creates a calendar event using CalendarContract (requires WRITE_CALENDAR or falls back to system insert intent). */
    fun createCalendarEvent(
        context: Context,
        title: String,
        startEpochMs: Long,
        endEpochMs: Long,
        location: String = "",
        description: String = ""
    ): DeviceToolResult {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return DeviceToolResult("Calendar event title is required.")
        val safeEnd = if (endEpochMs > startEpochMs) endEpochMs else startEpochMs + 3_600_000L

        val hasWrite = androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.WRITE_CALENDAR
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasWrite) {
            val insertIntent = Intent(Intent.ACTION_INSERT).apply {
                data = android.provider.CalendarContract.Events.CONTENT_URI
                putExtra(android.provider.CalendarContract.Events.TITLE, cleanTitle)
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, startEpochMs)
                putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, safeEnd)
                if (location.isNotBlank()) putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, location.trim())
                if (description.isNotBlank()) putExtra(android.provider.CalendarContract.Events.DESCRIPTION, description.trim())
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val opened = runCatching { context.startActivity(insertIntent); true }.getOrDefault(false)
            return DeviceToolResult(
                summary = if (opened) {
                    "Opened Calendar to add '$cleanTitle'. Grant Calendar permission for direct background saves."
                } else {
                    "Calendar write permission is needed to add '$cleanTitle'."
                },
                missingPermission = android.Manifest.permission.WRITE_CALENDAR
            )
        }

        val calId = runCatching {
            var foundId = -1L
            context.contentResolver.query(
                android.provider.CalendarContract.Calendars.CONTENT_URI,
                arrayOf(android.provider.CalendarContract.Calendars._ID),
                "${android.provider.CalendarContract.Calendars.VISIBLE} = 1 AND ${android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
                arrayOf(android.provider.CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
                null
            )?.use { c ->
                if (c.moveToFirst()) foundId = c.getLong(0)
            }
            foundId
        }.getOrDefault(-1L)

        if (calId <= 0L) {
            return DeviceToolResult("No writable local calendar account found on this device.")
        }

        val values = android.content.ContentValues().apply {
            put(android.provider.CalendarContract.Events.DTSTART, startEpochMs)
            put(android.provider.CalendarContract.Events.DTEND, safeEnd)
            put(android.provider.CalendarContract.Events.TITLE, cleanTitle)
            put(android.provider.CalendarContract.Events.CALENDAR_ID, calId)
            put(android.provider.CalendarContract.Events.EVENT_TIMEZONE, java.util.TimeZone.getDefault().id)
            if (location.isNotBlank()) put(android.provider.CalendarContract.Events.EVENT_LOCATION, location.trim())
            if (description.isNotBlank()) put(android.provider.CalendarContract.Events.DESCRIPTION, description.trim())
        }
        val uri = runCatching {
            context.contentResolver.insert(android.provider.CalendarContract.Events.CONTENT_URI, values)
        }.getOrNull()
        return if (uri != null) {
            DeviceToolResult("Added calendar event '$cleanTitle' successfully.")
        } else {
            DeviceToolResult("Could not insert calendar event '$cleanTitle'.")
        }
    }

    /**
     * Runs fast 100% on-device ML Kit OCR + Image Labeling on a live bitmap (used by Voice Call
     * Live Camera and Circle-to-Search Exact Visual Match).
     */
    suspend fun analyzeBitmapLive(bitmap: Bitmap): String = withContext(Dispatchers.IO) {
        val input = InputImage.fromBitmap(bitmap, 0)
        val ocr = runMlKitOcr(input)
        val labels = runMlKitLabels(input, includeConfidence = false)
        buildString {
            if (labels.isNotEmpty()) append("Seen in frame: ${labels.take(5).joinToString(", ")}")
            if (ocr.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("Visible text: ${ocr.replace("\n", " ").take(400)}")
            }
        }.trim()
    }

    /**
     * Extracts raw OCR text and top visual labels from a bitmap for Circle-to-Search Exact Match.
     */
    suspend fun extractVisualSearchSignals(bitmap: Bitmap): Pair<String, List<String>> = withContext(Dispatchers.IO) {
        val input = InputImage.fromBitmap(bitmap, 0)
        val ocr = runMlKitOcr(input)
        val labels = runMlKitLabels(input, includeConfidence = false).filter { it.isNotBlank() }
        ocr to labels
    }

    /**
     * Resolves a spoken or typed contact name (e.g. "Mom", "John Smith") to a phone number & email
     * via ContactsContract using exact -> startsWith -> contains ranking.
     */
    fun resolveContact(context: Context, query: String): Pair<ResolvedContact?, String?> {
        val q = query.trim()
        if (q.isBlank()) return null to null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null to Manifest.permission.READ_CONTACTS
        }
        val qLower = q.lowercase(Locale.US)
        data class Candidate(val name: String, val phone: String?, val email: String?, val score: Int)
        val candidates = mutableListOf<Candidate>()

        fun rankMatch(displayName: String): Int {
            val low = displayName.lowercase(Locale.US).trim()
            return when {
                low == qLower -> 100
                low.startsWith(qLower) -> 80
                low.split(" ").any { it == qLower } -> 75
                low.contains(qLower) -> 60
                else -> 0
            }
        }

        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )?.use { c ->
                val nameCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (c.moveToNext()) {
                    val name = c.getString(nameCol).orEmpty()
                    val num = c.getString(numCol).orEmpty().trim()
                    val sc = rankMatch(name)
                    if (sc > 0 && num.isNotBlank()) {
                        candidates += Candidate(name, num, null, sc)
                    }
                }
            }
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Email.ADDRESS
                ),
                null, null, null
            )?.use { c ->
                val nameCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME)
                val mailCol = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.ADDRESS)
                while (c.moveToNext()) {
                    val name = c.getString(nameCol).orEmpty()
                    val mail = c.getString(mailCol).orEmpty().trim()
                    val sc = rankMatch(name)
                    if (sc > 0 && mail.isNotBlank()) {
                        val existingIdx = candidates.indexOfFirst { it.name.equals(name, ignoreCase = true) }
                        if (existingIdx >= 0) {
                            val ex = candidates[existingIdx]
                            candidates[existingIdx] = ex.copy(email = ex.email ?: mail)
                        } else {
                            candidates += Candidate(name, null, mail, sc)
                        }
                    }
                }
            }
        }
        val best = candidates.maxByOrNull { it.score } ?: return null to null
        return ResolvedContact(best.name, best.phone, best.email) to null
    }

    private fun looksLikePhoneNumber(raw: String): Boolean {
        val digits = raw.filter { it.isDigit() }
        return digits.length >= 3 && raw.all { it.isDigit() || it in setOf('+', '-', ' ', '(', ')', '.') }
    }

    /**
     * Places a real phone call by contact name (e.g. "Mom") or direct phone number.
     * Uses ACTION_CALL when CALL_PHONE is granted, or opens pre-filled ACTION_DIAL and requests CALL_PHONE.
     */
    fun makePhoneCall(context: Context, target: String): DeviceToolResult {
        val cleanTarget = target.trim()
        if (cleanTarget.isBlank()) {
            return DeviceToolResult("Please specify a contact name or phone number to call.")
        }

        var dialNumber = cleanTarget
        var resolvedLabel = cleanTarget
        if (!looksLikePhoneNumber(cleanTarget)) {
            val (contact, missingPerm) = resolveContact(context, cleanTarget)
            if (missingPerm != null) {
                return DeviceToolResult(
                    summary = "Contacts permission is required to look up '$cleanTarget' before calling. Permission prompt requested.",
                    missingPermission = missingPerm
                )
            }
            if (contact == null || contact.phoneNumber.isNullOrBlank()) {
                return DeviceToolResult("Could not find a phone number for contact \"$cleanTarget\" in your Contacts.")
            }
            dialNumber = contact.phoneNumber
            resolvedLabel = "${contact.displayName} ($dialNumber)"
        }

        val telUri = android.net.Uri.fromParts("tel", dialNumber, null)
        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        return if (hasCallPerm) {
            val callIntent = Intent(Intent.ACTION_CALL, telUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                context.startActivity(callIntent)
                DeviceToolResult("Calling $resolvedLabel now.")
            }.getOrElse { err ->
                DeviceToolResult("Could not place call to $resolvedLabel: ${err.message}")
            }
        } else {
            val dialIntent = Intent(Intent.ACTION_DIAL, telUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(dialIntent) }
            DeviceToolResult(
                summary = "Opened dialer for $resolvedLabel. Grant Phone Call permission to place calls directly next time.",
                missingPermission = Manifest.permission.CALL_PHONE
            )
        }
    }

    /** Opens the default SMS app pre-populated with contact-resolved recipient and message. */
    fun draftSmsIntent(context: Context, recipient: String, body: String): DeviceToolResult {
        var number = recipient.trim()
        var label = number
        if (number.isNotBlank() && !looksLikePhoneNumber(number)) {
            val (contact, missingPerm) = resolveContact(context, number)
            if (missingPerm != null) {
                return DeviceToolResult(
                    summary = "Contacts permission is required to look up '$number' for SMS. Permission prompt requested.",
                    missingPermission = missingPerm
                )
            }
            if (contact != null && !contact.phoneNumber.isNullOrBlank()) {
                number = contact.phoneNumber
                label = "${contact.displayName} ($number)"
            } else {
                return DeviceToolResult("Couldn't find a phone number for '$number' in your contacts.")
            }
        }
        val intent = Intent(
            Intent.ACTION_SENDTO,
            android.net.Uri.fromParts("smsto", number, null)
        ).apply {
            putExtra("sms_body", body.trim())
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            DeviceToolResult("Opened SMS draft${if (label.isNotBlank()) " to $label" else ""}.")
        }.getOrElse {
            DeviceToolResult("Could not open SMS app: ${it.message}")
        }
    }

    /** Opens the default email app pre-populated with contact-resolved recipient, subject, and body. */
    fun draftEmailIntent(context: Context, to: String, subject: String, body: String): DeviceToolResult {
        var emailAddr = to.trim()
        var label = emailAddr
        if (emailAddr.isNotBlank() && !emailAddr.contains("@")) {
            val (contact, missingPerm) = resolveContact(context, emailAddr)
            if (missingPerm != null) {
                return DeviceToolResult(
                    summary = "Contacts permission is required to look up '$emailAddr' for email. Permission prompt requested.",
                    missingPermission = missingPerm
                )
            }
            if (contact != null && !contact.email.isNullOrBlank()) {
                emailAddr = contact.email
                label = "${contact.displayName} ($emailAddr)"
            } else {
                return DeviceToolResult("Couldn't find an email address for '$emailAddr' in your contacts.")
            }
        }
        val intent = Intent(
            Intent.ACTION_SENDTO,
            Uri.parse("mailto:")
        ).apply {
            if (emailAddr.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(emailAddr))
            if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject.trim())
            if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body.trim())
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            DeviceToolResult("Opened email draft${if (label.isNotBlank()) " to $label" else ""}.")
        }.getOrElse {
            DeviceToolResult("Could not open email app: ${it.message}")
        }
    }

    /** Starts turn-by-turn navigation via Google Maps or default geo handler. */
    fun navigateTo(context: Context, destination: String, mode: String = "driving"): DeviceToolResult {
        val dest = destination.trim()
        if (dest.isBlank()) return DeviceToolResult("Destination address or place name is required.")
        val modeCode = when (mode.lowercase(Locale.US).trim()) {
            "walk", "walking", "w" -> "w"
            "bike", "bicycling", "cycling", "b" -> "b"
            "transit", "bus", "train" -> "r"
            else -> "d"
        }
        val navIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("google.navigation:q=${Uri.encode(dest)}&mode=$modeCode")
        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        val ok = runCatching { context.startActivity(navIntent); true }.getOrDefault(false)
        if (ok) return DeviceToolResult("Started navigation to $dest ($mode).")

        val geoIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("geo:0,0?q=${Uri.encode(dest)}")
        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return runCatching {
            context.startActivity(geoIntent)
            DeviceToolResult("Opened Maps for $dest.")
        }.getOrElse {
            DeviceToolResult("No maps app available to navigate to $dest.")
        }
    }

    private fun ensureTorchCallbackRegistered(cm: CameraManager, rearCameraId: String) {
        if (torchCallbackRegistered) return
        runCatching {
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    if (cameraId == rearCameraId) {
                        lastKnownTorchState = enabled
                    }
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
            torchCallbackRegistered = true
        }
    }

    /**
     * Turns the rear camera LED flashlight on or off.
     * - If [enabled] is null, flips the real tracked torch state (never silently defaults to ON).
     * - If Live Call Camera (CameraX) holds the rear camera, routes through CameraX's enableTorch()
     *   so it never fails with CAMERA_IN_USE.
     */
    fun toggleFlashlight(context: Context, enabled: Boolean?): DeviceToolResult {
        val targetOn = enabled ?: !(lastKnownTorchState ?: false)
        // If Live Call Camera owns the rear camera, use its CameraControl directly
        liveCameraTorchController?.let { controller ->
            val ok = runCatching { controller(targetOn) }.getOrDefault(false)
            if (ok) {
                lastKnownTorchState = targetOn
                return DeviceToolResult("Flashlight turned ${if (targetOn) "ON" else "OFF"}.")
            }
        }
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && isBack
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return DeviceToolResult("No flashlight hardware found on this device.")
            ensureTorchCallbackRegistered(cm, cameraId)
            cm.setTorchMode(cameraId, targetOn)
            lastKnownTorchState = targetOn
            DeviceToolResult("Flashlight turned ${if (targetOn) "ON" else "OFF"}.")
        }.getOrElse { err ->
            DeviceToolResult("Could not toggle flashlight: ${err.message}")
        }
    }

    /** Dispatches system media playback key events (play_pause, next, previous, stop). */
    fun controlMedia(context: Context, command: String): DeviceToolResult {
        val cmd = command.trim().lowercase(Locale.US)
        val keyCode = when (cmd) {
            "play", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip", "forward" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "back", "rewind" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return DeviceToolResult("Unsupported media command '$command'. Use: play_pause, next, previous, stop.")
        }
        return runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            DeviceToolResult("Sent media command: $cmd.")
        }.getOrElse { err ->
            DeviceToolResult("Could not control media playback: ${err.message}")
        }
    }

    /** Adjusts Android audio stream volume (media, ring, alarm, call) by percent (0-100) or direction (up/down/mute). */
    fun setVolume(
        context: Context,
        stream: String = "media",
        percent: Int? = null,
        direction: String = ""
    ): DeviceToolResult {
        val streamType = when (stream.trim().lowercase(Locale.US)) {
            "ring", "ringer", "notification" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        return runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
            when {
                percent != null -> {
                    val clamped = percent.coerceIn(0, 100)
                    val targetIdx = kotlin.math.round((clamped / 100.0) * maxVol).toInt().coerceIn(0, maxVol)
                    am.setStreamVolume(streamType, targetIdx, AudioManager.FLAG_SHOW_UI)
                    DeviceToolResult("Set $stream volume to $clamped%.")
                }
                direction.equals("up", ignoreCase = true) || direction.equals("raise", ignoreCase = true) -> {
                    am.adjustStreamVolume(streamType, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    DeviceToolResult("Turned $stream volume up.")
                }
                direction.equals("down", ignoreCase = true) || direction.equals("lower", ignoreCase = true) -> {
                    am.adjustStreamVolume(streamType, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    DeviceToolResult("Turned $stream volume down.")
                }
                direction.equals("mute", ignoreCase = true) -> {
                    am.adjustStreamVolume(streamType, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    DeviceToolResult("Muted $stream volume.")
                }
                direction.equals("unmute", ignoreCase = true) -> {
                    am.adjustStreamVolume(streamType, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                    DeviceToolResult("Unmuted $stream volume.")
                }
                else -> DeviceToolResult("Specify percent (0-100) or direction (up/down/mute/unmute).")
            }
        }.getOrElse { err ->
            DeviceToolResult("Could not adjust volume: ${err.message}")
        }
    }

    /** Opens a specific Android Settings panel (wifi, bluetooth, display, sound, battery, notifications, location, airplane, main). */
    fun openSystemSettings(context: Context, section: String = "main"): DeviceToolResult {
        val sec = section.trim().lowercase(Locale.US)
        val action = when (sec) {
            "wifi", "wi-fi", "internet" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "brightness", "screen" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume", "audio" -> Settings.ACTION_SOUND_SETTINGS
            "battery", "power" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "notification_access", "notification_listener" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
            "notifications", "notification" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS
            } else {
                Settings.ACTION_SETTINGS
            }
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane", "flight" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "apps", "applications" -> Settings.ACTION_APPLICATION_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return runCatching {
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            DeviceToolResult("Opened Android ${sec.ifBlank { "system" }} settings.")
        }.getOrElse { err ->
            DeviceToolResult("Could not open settings: ${err.message}")
        }
    }

    /** Schedules an offline local reminder via WorkManager + Android notification. */
    fun createReminder(context: Context, title: String, delayMinutes: Long): DeviceToolResult {
        val clean = title.trim()
        if (clean.isBlank()) return DeviceToolResult("Reminder text is required.")
        val clampedMins = delayMinutes.coerceIn(1L, 60L * 24L * 30L)
        val db = com.blueocean.ai.data.BlueOceanDb(context.applicationContext)
        return try {
            runCatching {
                val taskId = db.insertTask(clean, "REMINDER", com.blueocean.ai.data.AgentTaskStatus.PENDING, progress = 0f, detail = "Due in $clampedMins min")
                com.blueocean.ai.agent.SwarmBackgroundWorker.enqueueOneTime(
                    context = context.applicationContext,
                    taskId = taskId,
                    objective = clean,
                    delayMs = clampedMins * 60_000L,
                    isReminder = true
                )
                DeviceToolResult("Scheduled local reminder '$clean' in $clampedMins minute(s).")
            }.getOrElse { err ->
                DeviceToolResult("Could not schedule reminder: ${err.message ?: "database error"}")
            }
        } finally {
            runCatching { db.close() }
        }
    }

    /** Reads recent local notifications from the opt-in NotificationContextBridge (100% offline). */
    fun readRecentNotifications(query: String = "", maxItems: Int = 10): DeviceToolResult {
        if (!NotificationContextBridge.isConnected) {
            return DeviceToolResult("Local notification access is not enabled yet. Enable 'BlueOcean Local Context' in Android Notification Access settings.")
        }
        val items = NotificationContextBridge.queryRecent(query, maxItems)
        if (items.isEmpty()) {
            return DeviceToolResult(if (query.isBlank()) "No recent notifications recorded." else "No recent notifications matching '$query'.")
        }
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
        val summary = items.joinToString("\n") { n ->
            "- [${fmt.format(java.util.Date(n.postTimeMs))}] ${n.appLabel} · ${n.title}: ${n.text}"
        }
        return DeviceToolResult("Recent local notifications (${items.size}):\n$summary")
    }

}
