package com.blueocean.ai.search

import java.net.URI
import java.util.Locale

data class ExtractedPage(
    val url: String,
    val title: String,
    val domain: String,
    val cleanText: String,
    val snippet: String,
    val imageUrl: String? = null
)

/**
 * Lightweight on-device HTML readability & hero-image extractor stripping scripts, styles,
 * nav/footer chrome, and collapsing whitespace without requiring a headless browser.
 */
object HtmlContentExtractor {
    private val SCRIPT_STYLE_REGEX = Regex("<(script|style|noscript|svg|nav|footer)[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE)
    private val TITLE_REGEX = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
    private val META_TAG_REGEX = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val ATTR_REGEX = Regex("([a-zA-Z0-9_:-]+)\\s*=\\s*[\"']([^\"']*)[\"']")
    private val TAG_REGEX = Regex("<[^>]+>")
    private val WS_REGEX = Regex("\\s+")
    private val HEX_ENTITY_REGEX = Regex("&#x([0-9a-fA-F]+);")
    private val DEC_ENTITY_REGEX = Regex("&#(\\d+);")

    private val BAD_IMAGE_HINTS = listOf(
        ".svg", ".ico", ".gif", "favicon", "sprite", "1x1", "pixel", "spacer", "blank.gif",
        "doubleclick", "logo", "avatar", "badge", "default-share", "placeholder", "icon-",
        "gravatar", "beacon", "tracking", "/ads/", "ads.", "banner", "button", "emoji", "thumb_sm"
    )

    fun extractDomain(url: String): String {
        val cleaned = url.replaceFirst(Regex("^https?://", RegexOption.IGNORE_CASE), "")
            .replaceFirst(Regex("^www\\.", RegexOption.IGNORE_CASE), "")
        return cleaned.substringBefore("/").substringBefore("?").lowercase(Locale.US)
    }

    fun decodeEntities(text: String): String {
        var out = text
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&#34;", "\"")
            .replace("&#x2F;", "/", ignoreCase = true)
            .replace("&rsquo;", "'")
            .replace("&lsquo;", "'")
            .replace("&ldquo;", "\"")
            .replace("&rdquo;", "\"")
            .replace("&mdash;", " - ")
            .replace("&ndash;", "-")
            .replace("&hellip;", "...")
            .replace("&nbsp;", " ")
        out = HEX_ENTITY_REGEX.replace(out) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && code in 32..65535) code.toChar().toString() else m.value
        }
        out = DEC_ENTITY_REGEX.replace(out) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 32..65535) code.toChar().toString() else m.value
        }
        // Decode &amp; last so "&amp;lt;" doesn't double-decode into "<"
        return out.replace("&#x26;", "&", ignoreCase = true).replace("&amp;", "&")
    }

    /** Extracts a high-resolution OpenGraph / Twitter Card hero image URL if present. */
    fun extractMetaImage(rawHtml: String, pageUrl: String): String? {
        val headChunk = rawHtml.take(64_000).replace(Regex("<!--[\\s\\S]*?-->"), "")
        var ogImage: String? = null
        var ogWidth: Int? = null
        var ogHeight: Int? = null
        var fallbackTwitter: String? = null

        for (m in META_TAG_REGEX.findAll(headChunk)) {
            val tag = m.value
            val attrs = mutableMapOf<String, String>()
            for (a in ATTR_REGEX.findAll(tag)) {
                attrs[a.groupValues[1].lowercase(Locale.US)] = decodeEntities(a.groupValues[2]).trim()
            }
            val key = (attrs["property"] ?: attrs["name"] ?: attrs["itemprop"] ?: "").lowercase(Locale.US)
            val content = attrs["content"].orEmpty().trim()
            if (content.isBlank()) continue

            when (key) {
                "og:image", "og:image:secure_url" -> {
                    if (ogImage == null) {
                        ogImage = resolveImageUrl(content, pageUrl)
                    }
                }
                "og:image:width" -> if (ogWidth == null) ogWidth = content.toIntOrNull()
                "og:image:height" -> if (ogHeight == null) ogHeight = content.toIntOrNull()
                "twitter:image", "twitter:image:src", "image" -> {
                    if (fallbackTwitter == null) {
                        fallbackTwitter = resolveImageUrl(content, pageUrl)
                    }
                }
            }
        }

        if (ogImage != null) {
            val wOk = ogWidth == null || ogWidth >= 200
            val hOk = ogHeight == null || ogHeight >= 120
            if (wOk && hOk) return ogImage
        }
        return fallbackTwitter
    }

    fun resolveImageUrl(candidate: String, baseUrl: String): String? {
        val trimmed = decodeEntities(candidate).trim()
        if (trimmed.isBlank() || trimmed.startsWith("data:", ignoreCase = true)) return null
        val normalized = when {
            trimmed.startsWith("https://", ignoreCase = true) ->
                "https://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) ->
                "https://" + trimmed.substring(7)
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> runCatching {
                val host = URI(baseUrl).host?.takeIf { it.isNotBlank() } ?: return null
                "https://$host$trimmed"
            }.getOrNull() ?: return null
            else -> return null
        }
        val lower = normalized.lowercase(Locale.US)
        if (BAD_IMAGE_HINTS.any { lower.contains(it) }) return null
        return normalized
    }

    fun extract(url: String, rawHtml: String, maxChars: Int = 6000): ExtractedPage {
        val title = TITLE_REGEX.find(rawHtml)?.groupValues?.getOrNull(1)
            ?.let { decodeEntities(TAG_REGEX.replace(it, " ")).trim() }
            ?.ifBlank { extractDomain(url) }
            ?: extractDomain(url)

        val heroImage = extractMetaImage(rawHtml, url)
        val stripped = SCRIPT_STYLE_REGEX.replace(rawHtml, " ")
        val plain = WS_REGEX.replace(decodeEntities(TAG_REGEX.replace(stripped, " ")), " ").trim()
        val capped = plain.take(maxChars)
        val snippet = capped.take(280)
        return ExtractedPage(
            url = url,
            title = title.take(120),
            domain = extractDomain(url),
            cleanText = capped,
            snippet = snippet,
            imageUrl = heroImage
        )
    }
}
