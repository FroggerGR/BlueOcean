package com.blueocean.ai

import com.blueocean.ai.engine.AgentTurnPipeline
import com.blueocean.ai.engine.InlineWidgetEngine
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.search.HtmlContentExtractor
import com.blueocean.ai.ui.components.MarkdownBlock
import com.blueocean.ai.ui.components.MarkdownBlockParser
import com.blueocean.ai.ui.components.WebPhotoLoader
import com.blueocean.ai.voice.KokoroTextNormalizer
import com.blueocean.ai.voice.VoiceSpeechSegmenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V230PremierPolishTestSuite {

    @Test
    fun webPhotoLoaderRejectsTrackingPixelsSvgsAndInvalidMagicBytes() {
        assertFalse(WebPhotoLoader.isValidImageDimensions(1, 1))
        assertFalse(WebPhotoLoader.isValidImageDimensions(64, 64))
        assertFalse(WebPhotoLoader.isValidImageDimensions(1200, 150)) // extreme banner
        assertTrue(WebPhotoLoader.isValidImageDimensions(1280, 720))
        assertTrue(WebPhotoLoader.isValidImageDimensions(800, 1000))

        assertFalse(WebPhotoLoader.isAllowedContentType("image/svg+xml"))
        assertFalse(WebPhotoLoader.isAllowedContentType("text/html; charset=utf-8"))
        assertFalse(WebPhotoLoader.isAllowedContentType("image/gif"))
        assertTrue(WebPhotoLoader.isAllowedContentType("image/jpeg"))
        assertTrue(WebPhotoLoader.isAllowedContentType("image/webp"))

        val fakeHtml = "<html><body>403</body></html>".toByteArray()
        assertFalse(WebPhotoLoader.hasSupportedRasterMagicBytes(fakeHtml, fakeHtml.size))

        val jpegHeader = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0, 0, 0, 0, 0, 0, 0, 0
        )
        assertTrue(WebPhotoLoader.hasSupportedRasterMagicBytes(jpegHeader, jpegHeader.size))
    }

    @Test
    fun htmlContentExtractorRejectsSmallOgImagesAndBadHints() {
        val tinyOgHtml = """
            <html><head>
              <meta property="og:image" content="https://example.com/photo.jpg" />
              <meta property="og:image:width" content="64" />
              <meta property="og:image:height" content="64" />
            </head><body>Hi</body></html>
        """.trimIndent()
        assertNull(HtmlContentExtractor.extractMetaImage(tinyOgHtml, "https://example.com"))

        assertNull(HtmlContentExtractor.resolveImageUrl("https://cdn.example.com/avatar/user.gif", "https://example.com"))
        assertNull(HtmlContentExtractor.resolveImageUrl("https://www.gravatar.com/abc.jpg", "https://example.com"))
    }

    @Test
    fun markdownBlockParserHandlesHeadingsCodeTablesImagesAndStreamingTags() {
        val md = """
            ## Summary
            Here is **bold** and `inline()` with [1, 2].
            
            ![Ocean Wave](https://images.example.com/wave.jpg)
            
            ```kotlin
            fun greet() = "hi"
            ```
            
            | Model | Speed |
            | --- | --- |
            | Gemma-4-E2B | Fast |
            
            <blueocean_widget type="metrics" title="Partial
        """.trimIndent()

        val blocks = MarkdownBlockParser.parse(md)
        assertTrue(blocks.any { it is MarkdownBlock.Heading && it.text == "Summary" })
        assertTrue(blocks.any { it is MarkdownBlock.InlineImage && it.url == "https://images.example.com/wave.jpg" })
        assertTrue(blocks.any { it is MarkdownBlock.CodeBlock && it.language == "kotlin" && it.code.contains("fun greet()") })
        assertTrue(blocks.any { it is MarkdownBlock.Table && it.headers == listOf("Model", "Speed") && it.rows.size == 1 })
        assertFalse(MarkdownBlockParser.sanitizeForDisplay(md).contains("<blueocean_widget"))
    }

    @Test
    fun inlineWidgetEngineStripsUnclosedStreamingTag() {
        val (clean, widgets) = InlineWidgetEngine.extractAndStrip("Hello world.\n<blueocean_widget type=\"metrics\" title=\"Stats\">{\"metrics\":[")
        assertEquals("Hello world.", clean)
        assertTrue(widgets.isEmpty())
    }

    @Test
    fun voiceSpeechSegmenterDoesNotSkipWordsWhenShortPhraseRepeats() {
        val seg = VoiceSpeechSegmenter()
        val first = seg.drainReady("Yes. The water temperature is 72°F today. ")
        assertEquals(2, first.size)
        val second = seg.drainReady("Yes. The water temperature is 72°F today. We can dive near the reef. Yes. Bring your fins. ")
        val spoken = second.joinToString(" ") { it.text }
        assertTrue("Intervening sentence must not be skipped: $spoken", spoken.contains("dive near the reef"))
        assertTrue("Final sentence must be present: $spoken", spoken.contains("Bring your fins"))
    }

    @Test
    fun kokoroTextNormalizerNormalizesSymbolsAndLinks() {
        val norm = KokoroTextNormalizer.normalizeForTts("Tickets are \$25 at [BlueOcean](https://example.com), 72°F & sunny at AT&T Park.")
        assertTrue(norm.contains("25 dollars"))
        assertTrue(norm.contains("72 degrees Fahrenheit"))
        assertTrue(norm.contains("AT and T"))
        assertFalse(norm.contains("https://"))
    }

    @Test
    fun fastPathPhoneControlRoutesCoreCommandsDeterministically() {
        val callMom = ToolCallEngine.tryFastPathDeviceCommand("Call Mom")
        assertNotNull(callMom)
        assertEquals("make_phone_call", callMom!!.name)
        assertEquals("Mom", callMom.args.getString("target"))

        val sms = ToolCallEngine.tryFastPathDeviceCommand("Text Sarah I'll be there in 10")
        assertNotNull(sms)
        assertEquals("draft_sms", sms!!.name)
        assertEquals("Sarah", sms.args.getString("to"))

        val timer = ToolCallEngine.tryFastPathDeviceCommand("Set a 5 minute timer")
        assertNotNull(timer)
        assertEquals("device_action", timer!!.name)
        assertEquals(300, timer.args.getInt("seconds"))

        val alarm = ToolCallEngine.tryFastPathDeviceCommand("Set an alarm for 7:30 am")
        assertNotNull(alarm)
        assertEquals("set_alarm", alarm!!.args.getString("action"))
        assertEquals(7, alarm.args.getInt("hour"))
        assertEquals(30, alarm.args.getInt("minute"))

        val flash = ToolCallEngine.tryFastPathDeviceCommand("Turn on the flashlight")
        assertNotNull(flash)
        assertEquals("toggle_flashlight", flash!!.name)
        assertTrue(flash.args.getBoolean("enabled"))

        val pause = ToolCallEngine.tryFastPathDeviceCommand("Pause music")
        assertNotNull(pause)
        assertEquals("control_media", pause!!.name)
        assertEquals("pause", pause.args.getString("command"))

        val vol = ToolCallEngine.tryFastPathDeviceCommand("Set volume to 50%")
        assertNotNull(vol)
        assertEquals("set_volume", vol!!.name)
        assertEquals(50, vol.args.getInt("percent"))

        val nav = ToolCallEngine.tryFastPathDeviceCommand("Navigate to nearest gas station")
        assertNotNull(nav)
        assertEquals("navigate_to", nav!!.name)
        assertEquals("nearest gas station", nav.args.getString("destination"))

        val bt = ToolCallEngine.tryFastPathDeviceCommand("Open Bluetooth settings")
        assertNotNull(bt)
        assertEquals("open_system_settings", bt!!.name)
        assertEquals("bluetooth", bt.args.getString("section"))

        val app = ToolCallEngine.tryFastPathDeviceCommand("Open Spotify")
        assertNotNull(app)
        assertEquals("open_app", app!!.args.getString("action"))
        assertEquals("Spotify", app.args.getString("target"))

        // Normal conversational questions must NOT be hijacked by fast-path
        assertNull(ToolCallEngine.tryFastPathDeviceCommand("What is the capital of France?"))
        assertNull(ToolCallEngine.tryFastPathDeviceCommand("Explain quantum entanglement"))
    }

    @Test
    fun responseCleanerAndContinuationStripUnclosedToolsAndGemmaEndOfTurn() {
        val cleaned = ResponseCleaner.cleanForFinal("Sure, calling now.<tool_call>{\"name\":\"make_phone_call\"")
        assertEquals("Sure, calling now.", cleaned)

        val cont = AgentTurnPipeline.sanitizeRawTurnForToolContinuation("Checking<end_of_turn><turn|>")
        assertFalse(cont.contains("<end_of_turn>"))
        assertFalse(cont.contains("<turn|>"))

        val twoLines = "Section Header Overview Here\nSome text\nSection Header Overview Here"
        assertFalse(RepetitionGuard.checkStreaming(twoLines).tripped)
    }
}
