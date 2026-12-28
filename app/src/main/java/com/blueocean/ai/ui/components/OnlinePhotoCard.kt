package com.blueocean.ai.ui.components

import android.content.Context
import android.graphics.BitmapFactory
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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

private object WebPhotoLoader {
    private val memoryCache = LruCache<String, ImageBitmap>(24)
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 15; SM-S928U) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
    private const val WIKI_UA = "BlueOcean-Android/1.6.0 (local research client)"

    suspend fun load(
        context: Context,
        url: String,
        sourceDomain: String = "",
        maxWidthPx: Int = 1080
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null
        memoryCache.get(url)?.let { return@withContext it }

        val cacheDir = File(context.cacheDir, "web_photos").apply { mkdirs() }
        val diskFile = File(cacheDir, "${sha256Hex(url)}.img")

        if (!diskFile.exists() || diskFile.length() == 0L) {
            val ok = downloadToFile(url, sourceDomain, diskFile)
            if (!ok) {
                diskFile.delete()
                return@withContext null
            }
        }

        val decoded = decodeSampledBitmap(diskFile, maxWidthPx) ?: run {
            diskFile.delete()
            return@withContext null
        }
        val imageBitmap = decoded.asImageBitmap()
        memoryCache.put(url, imageBitmap)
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
            .header("Accept", "image/webp,image/jpeg,image/png,image/*;q=0.8")
        if (sourceDomain.contains('.') && !sourceDomain.contains(' ')) {
            reqBuilder.header("Referer", "https://$sourceDomain/")
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code != 200) {
                android.util.Log.w("WebPhotoLoader", "HTTP ${resp.code} for $url")
                return false
            }
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            val allowedType = contentType.isBlank() ||
                contentType.startsWith("image/") ||
                contentType.contains("octet-stream")
            if (!allowedType) {
                android.util.Log.w("WebPhotoLoader", "Rejected Content-Type '$contentType' for $url")
                return false
            }
            val body = resp.body ?: return false
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            body.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > 6L * 1024L * 1024L) {
                            tmp.delete()
                            return false
                        }
                        out.write(buf, 0, read)
                    }
                }
            }
            if (tmp.length() < 512L) {
                tmp.delete()
                return false
            }
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        }
    }.onFailure { err ->
        android.util.Log.w("WebPhotoLoader", "Download failed for $url: ${err.message}")
    }.getOrDefault(false)

    private fun decodeSampledBitmap(file: File, maxWidthPx: Int): android.graphics.Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidthPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeFile(file.absolutePath, opts)
    }.onFailure { err ->
        android.util.Log.w("WebPhotoLoader", "Decode failed for ${file.name}: ${err.message}")
    }.getOrNull()

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }
}

/**
 * Displays 1 live photo full-width or a smooth horizontal gallery of 2–3 live event photos.
 */
@Composable
fun OnlinePhotoGallery(
    photos: List<WebPhoto>,
    gyro: GyroParallax,
    onTapPhoto: (WebPhoto) -> Unit,
    modifier: Modifier = Modifier
) {
    if (photos.isEmpty()) return
    if (photos.size == 1) {
        OnlinePhotoCard(
            photo = photos.first(),
            gyro = gyro,
            onTapPhoto = onTapPhoto,
            modifier = modifier
        )
    } else {
        LazyRow(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(end = 4.dp)
        ) {
            items(photos, key = { it.imageUrl }) { photo ->
                OnlinePhotoCard(
                    photo = photo,
                    gyro = gyro,
                    onTapPhoto = onTapPhoto,
                    modifier = Modifier.width(248.dp)
                )
            }
        }
    }
}

/**
 * Inline obsidian-glass photo card displaying a real-time web image fetched alongside the response.
 * Shows a sleek pelagic loading shimmer while fetching and a clean domain badge on network block
 * so the UI never looks frozen or invisible.
 */
@Composable
fun OnlinePhotoCard(
    photo: WebPhoto,
    gyro: GyroParallax,
    onTapPhoto: (WebPhoto) -> Unit,
    modifier: Modifier = Modifier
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
                    .padding(12.dp),
                contentAlignment = Alignment.BottomStart
            ) {
                Text(
                    text = "Loading photo · ${photo.sourceDomain}…",
                    color = BlueOceanColors.StarlightCyan.copy(alpha = 0.85f),
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        is PhotoLoadState.Failed -> {
            // Compact non-blocking fallback badge instead of silent disappearance
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x990A1830))
                    .border(1.dp, BlueOceanColors.SpecularCyanRim.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Photo blocked or unavailable · ${photo.sourceDomain}",
                    color = BlueOceanColors.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        is PhotoLoadState.Loaded -> {
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .spatialTiltCard(gyro = gyro, depthMultiplier = 0.8f, onClick = { onTapPhoto(photo) })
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
                        Text(
                            text = photo.caption,
                            color = BlueOceanColors.TextPrimary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Photo · ${photo.sourceDomain}",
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

/**
 * Floating 3D glass photo lightbox when tapping an inline web photo.
 */
@Composable
fun OnlinePhotoLightbox(
    photo: WebPhoto,
    gyro: GyroParallax,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var bitmap by remember(photo.imageUrl) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(photo.imageUrl) {
        bitmap = WebPhotoLoader.load(context, photo.imageUrl, photo.sourceDomain, maxWidthPx = 1440)
    }

    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp)
            .spatialTiltCard(gyro = gyro, depthMultiplier = 1.2f, onClick = onDismiss)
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
                text = photo.sourceDomain,
                color = BlueOceanColors.StarlightCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Tap to close",
                color = BlueOceanColors.TextMuted,
                fontSize = 11.sp,
                modifier = Modifier.clickable { onDismiss() }
            )
        }
        Spacer(Modifier.height(10.dp))
        bitmap?.let { img ->
            Image(
                bitmap = img,
                contentDescription = photo.caption,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF040A14))
            )
            Spacer(Modifier.height(10.dp))
        }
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
