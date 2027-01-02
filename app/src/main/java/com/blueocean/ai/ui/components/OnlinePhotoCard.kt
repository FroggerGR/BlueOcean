package com.blueocean.ai.ui.components

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.ui.motion.GyroParallax
import com.blueocean.ai.ui.motion.spatialTiltCard
import com.blueocean.ai.ui.theme.BlueOceanColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private sealed class PhotoLoadState {
    data object Loading : PhotoLoadState()
    data class Loaded(val bitmap: ImageBitmap) : PhotoLoadState()
    data object Failed : PhotoLoadState()
}

/**
 * Shared, strict on-device web image loader with MIME + magic-byte + dimension/aspect-ratio
 * filtering and bounded disk cache. Rejects broken links, SVGs, tracking pixels, and tiny icons
 * so callers can cleanly omit failed photos instead of rendering placeholder text boxes.
 */
internal object WebPhotoLoader {
    private val memoryCache = LruCache<String, ImageBitmap>(32)
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 15; SM-S928U) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
    private const val WIKI_UA = "BlueOcean-Android/2.3.0 (local research client)"
    private const val MAX_DISK_CACHE_FILES = 60

    /** Pure validation helper (also unit-testable on JVM). */
    internal fun isValidImageDimensions(width: Int, height: Int): Boolean {
        if (width < 200 || height < 120) return false
        val aspect = width.toFloat() / height.toFloat()
        return aspect in 0.35f..4.0f
    }

    /** Pure magic-byte check for JPEG, PNG, or WebP (rejects HTML/SVG/GIF/tracking stubs). */
    internal fun hasSupportedRasterMagicBytes(header: ByteArray, length: Int): Boolean {
        if (length < 12) return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        // WebP: RIFF....WEBP
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            header[8].toInt() == 'W'.code && header[9].toInt() == 'E'.code &&
            header[10].toInt() == 'B'.code && header[11].toInt() == 'P'.code
        ) return true
        return false
    }

    internal fun isAllowedContentType(contentType: String): Boolean {
        val ct = contentType.trim().lowercase()
        if (ct.contains("svg") || ct.contains("xml") || ct.contains("html") || ct.contains("gif") || ct.startsWith("text/")) {
            return false
        }
        return ct.isBlank() ||
            ct.startsWith("image/jpeg") ||
            ct.startsWith("image/jpg") ||
            ct.startsWith("image/png") ||
            ct.startsWith("image/webp") ||
            ct.startsWith("image/avif") ||
            ct.contains("octet-stream")
    }

    suspend fun loadBitmap(
        context: Context,
        url: String,
        sourceDomain: String = "",
        maxWidthPx: Int = 1080
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null

        val cacheDir = File(context.cacheDir, "web_photos").apply { mkdirs() }
        val diskFile = File(cacheDir, "${sha256Hex(url)}.img")

        if (!diskFile.exists() || diskFile.length() == 0L) {
            val ok = downloadToFile(url, sourceDomain, diskFile)
            if (!ok) {
                diskFile.delete()
                return@withContext null
            }
            pruneDiskCacheIfNeeded(cacheDir)
        }

        val decoded = decodeSampledBitmap(diskFile, maxWidthPx) ?: run {
            diskFile.delete()
            return@withContext null
        }
        decoded
    }

    suspend fun load(
        context: Context,
        url: String,
        sourceDomain: String = "",
        maxWidthPx: Int = 1080
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null
        val cacheKey = "$url@$maxWidthPx"
        synchronized(memoryCache) { memoryCache.get(cacheKey) }?.let { return@withContext it }

        val decoded = loadBitmap(context, url, sourceDomain, maxWidthPx) ?: return@withContext null
        val imageBitmap = decoded.asImageBitmap()
        synchronized(memoryCache) { memoryCache.put(cacheKey, imageBitmap) }
        imageBitmap
    }

    private fun downloadToFile(url: String, sourceDomain: String, dest: File): Boolean = runCatching {
        val ua = if (url.contains("wikimedia.org", ignoreCase = true) || url.contains("wikipedia.org", ignoreCase = true)) {
            WIKI_UA
        } else {
            BROWSER_UA
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Accept", "image/webp,image/jpeg,image/png,*/*;q=0.5")
        if (sourceDomain.contains('.') && !sourceDomain.contains(' ')) {
            reqBuilder.header("Referer", "https://$sourceDomain/")
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code != 200) {
                android.util.Log.w("WebPhotoLoader", "HTTP ${resp.code} for $url")
                return false
            }
            val contentType = resp.header("Content-Type").orEmpty()
            if (!isAllowedContentType(contentType)) {
                android.util.Log.w("WebPhotoLoader", "Rejected Content-Type '$contentType' for $url")
                return false
            }
            val body = resp.body ?: return false
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            val headerBytes = ByteArray(16)
            var headerFilled = 0
            body.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        if (headerFilled < headerBytes.size) {
                            val toCopy = minOf(read, headerBytes.size - headerFilled)
                            System.arraycopy(buf, 0, headerBytes, headerFilled, toCopy)
                            headerFilled += toCopy
                        }
                        total += read
                        if (total > 6L * 1024L * 1024L) {
                            tmp.delete()
                            return false
                        }
                        out.write(buf, 0, read)
                    }
                }
            }
            if (tmp.length() < 1024L) {
                tmp.delete()
                return false
            }
            val needsMagicCheck = contentType.isBlank() || contentType.lowercase().contains("octet-stream")
            if (needsMagicCheck && !hasSupportedRasterMagicBytes(headerBytes, headerFilled)) {
                tmp.delete()
                return false
            }
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        }
    }.onFailure { err ->
        android.util.Log.w("WebPhotoLoader", "Download failed for $url: ${err.message}")
    }.getOrDefault(false)

    private fun decodeSampledBitmap(file: File, maxWidthPx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (!isValidImageDimensions(bounds.outWidth, bounds.outHeight)) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidthPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeFile(file.absolutePath, opts)
    }.onFailure { err ->
        android.util.Log.w("WebPhotoLoader", "Decode failed for ${file.name}: ${err.message}")
    }.getOrNull()

    private fun pruneDiskCacheIfNeeded(cacheDir: File) = runCatching {
        val files = cacheDir.listFiles()?.filter { it.isFile && it.name.endsWith(".img") } ?: return@runCatching
        if (files.size <= MAX_DISK_CACHE_FILES) return@runCatching
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_DISK_CACHE_FILES)
            .forEach { it.delete() }
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }
}

/**
 * Displays 1 live photo full-width or a smooth horizontal gallery of live web photos.
 * Any photo that fails to load, is blocked, or fails dimension checks is completely removed
 * from the gallery so zero broken placeholders or error text boxes ever appear.
 */
@Composable
fun OnlinePhotoGallery(
    photos: List<WebPhoto>,
    gyroState: androidx.compose.runtime.State<GyroParallax>,
    onTapPhoto: (WebPhoto) -> Unit,
    modifier: Modifier = Modifier
) {
    if (photos.isEmpty()) return
    var failedUrls by remember(photos) { mutableStateOf(setOf<String>()) }
    val visible = remember(photos, failedUrls) {
        photos.filter { it.imageUrl !in failedUrls }.take(3)
    }
    if (visible.isEmpty()) return

    if (visible.size == 1) {
        val photo = visible.first()
        OnlinePhotoCard(
            photo = photo,
            gyroState = gyroState,
            onTapPhoto = onTapPhoto,
            onLoadFailed = { failedUrls = failedUrls + photo.imageUrl },
            modifier = modifier
        )
    } else {
        LazyRow(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(end = 4.dp)
        ) {
            items(visible, key = { it.imageUrl }) { photo ->
                OnlinePhotoCard(
                    photo = photo,
                    gyroState = gyroState,
                    onTapPhoto = onTapPhoto,
                    onLoadFailed = { failedUrls = failedUrls + photo.imageUrl },
                    modifier = Modifier.width(248.dp)
                )
            }
        }
    }
}

/**
 * Inline obsidian-glass photo card displaying a real-time web image fetched alongside the response.
 * Shows a subtle pelagic shimmer while loading and completely removes itself if the image fails
 * to load or cannot be used on the web (never renders a broken-image text placeholder).
 */
@Composable
fun OnlinePhotoCard(
    photo: WebPhoto,
    gyroState: androidx.compose.runtime.State<GyroParallax>,
    onTapPhoto: (WebPhoto) -> Unit,
    modifier: Modifier = Modifier,
    onLoadFailed: () -> Unit = {}
) {
    val context = LocalContext.current
    var loadState by remember(photo.imageUrl) { mutableStateOf<PhotoLoadState>(PhotoLoadState.Loading) }

    LaunchedEffect(photo.imageUrl) {
        loadState = PhotoLoadState.Loading
        val bmp = WebPhotoLoader.load(context, photo.imageUrl, photo.sourceDomain)
        loadState = if (bmp != null) PhotoLoadState.Loaded(bmp) else PhotoLoadState.Failed
    }

    val shape = RoundedCornerShape(16.dp)
    when (val s = loadState) {
        is PhotoLoadState.Loading -> {
            val shimmer = rememberInfiniteTransition(label = "photoShimmer")
            val pulse by shimmer.animateFloat(
                initialValue = 0.22f,
                targetValue = 0.55f,
                animationSpec = infiniteRepeatable(
                    animation = tween(900, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "photoShimmerAlpha"
            )
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(shape)
                    .background(Color(0xCC0A1830))
                    .border(1.dp, BlueOceanColors.CeruleanGlow.copy(alpha = pulse), shape)
            )
        }
        is PhotoLoadState.Failed -> {
            LaunchedEffect(photo.imageUrl) { onLoadFailed() }
            return
        }
        is PhotoLoadState.Loaded -> {
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .spatialTiltCard(gyroState = gyroState, depthMultiplier = 0.8f, onClick = { onTapPhoto(photo) })
                    .clip(shape)
                    .background(Color(0xCC0A1830))
                    .border(
                        width = 1.dp,
                        brush = Brush.verticalGradient(
                            listOf(BlueOceanColors.SpecularCyanRim, Color(0x2238BDF8))
                        ),
                        shape = shape
                    )
            ) {
                Image(
                    bitmap = s.bitmap,
                    contentDescription = photo.caption,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color(0xCC030914))
                            )
                        )
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Column {
                        if (photo.caption.isNotBlank()) {
                            Text(
                                text = photo.caption,
                                color = BlueOceanColors.TextPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (photo.sourceDomain.isNotBlank()) {
                            Text(
                                text = photo.sourceDomain,
                                color = BlueOceanColors.StarlightCyan.copy(alpha = 0.88f),
                                fontSize = 10.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Floating 3D glass photo lightbox when tapping an inline web photo.
 * Includes high-res loading state, Open Source action, and auto-dismiss on load failure.
 */
@Composable
fun OnlinePhotoLightbox(
    photo: WebPhoto,
    gyroState: androidx.compose.runtime.State<GyroParallax>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var loadState by remember(photo.imageUrl) { mutableStateOf<PhotoLoadState>(PhotoLoadState.Loading) }

    LaunchedEffect(photo.imageUrl) {
        loadState = PhotoLoadState.Loading
        val bmp = WebPhotoLoader.load(context, photo.imageUrl, photo.sourceDomain, maxWidthPx = 1440)
        loadState = if (bmp != null) PhotoLoadState.Loaded(bmp) else PhotoLoadState.Failed
    }

    if (loadState is PhotoLoadState.Failed) {
        LaunchedEffect(photo.imageUrl) { onDismiss() }
        return
    }

    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp)
            .spatialTiltCard(gyroState = gyroState, depthMultiplier = 1.2f, onClick = onDismiss)
            .clip(shape)
            .background(Color(0xEE081427))
            .border(1.dp, BlueOceanColors.SpecularCyanRim, shape)
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = photo.sourceDomain.ifBlank { "Image" },
                color = BlueOceanColors.StarlightCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val openUrl = photo.sourceUrl.ifBlank { photo.imageUrl }
                if (openUrl.startsWith("https://")) {
                    Text(
                        text = "Open Source",
                        color = BlueOceanColors.CeruleanGlow,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(openUrl))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    )
                }
                Text(
                    text = "Close",
                    color = BlueOceanColors.TextMuted,
                    fontSize = 11.5.sp,
                    modifier = Modifier.clickable { onDismiss() }
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        when (val s = loadState) {
            is PhotoLoadState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 10f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF040A14)),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        color = BlueOceanColors.CeruleanGlow,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
            is PhotoLoadState.Loaded -> {
                Image(
                    bitmap = s.bitmap,
                    contentDescription = photo.caption,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 10f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF040A14))
                )
            }
            is PhotoLoadState.Failed -> Unit
        }
        if (photo.caption.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = photo.caption,
                color = BlueOceanColors.TextPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
