package com.ytaudio.offline

import com.ytaudio.offline.data.network.AudioQualityPref
import com.ytaudio.offline.data.network.YouTubeExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod

class YouTubeUrlAndAudioSelectorTest {

    @Test
    fun `supported YouTube URL validation filters non-YouTube domains`() {
        assertTrue(YouTubeExtractor.isSupportedYouTubeUrl("https://youtube.com/playlist?list=PLG5bpInXG8Sc&si=ZuR3WBp2MtKMHgdU"))
        assertTrue(YouTubeExtractor.isSupportedYouTubeUrl("https://www.youtube.com/watch?v=jNQXAC9IVRw"))
        assertTrue(YouTubeExtractor.isSupportedYouTubeUrl("https://youtu.be/jNQXAC9IVRw"))
        assertTrue(YouTubeExtractor.isSupportedYouTubeUrl("https://music.youtube.com/playlist?list=PL123"))
        assertFalse(YouTubeExtractor.isSupportedYouTubeUrl("https://vimeo.com/12345"))
        assertFalse(YouTubeExtractor.isSupportedYouTubeUrl("not a url"))
    }

    @Test
    fun `playlist detection handles user playlist link and excludes auto mixes`() {
        val userPlaylist = "https://youtube.com/playlist?list=PLG5bpInXG8Sc&si=ZuR3WBp2MtKMHgdU"
        assertTrue(YouTubeExtractor.isPlaylistUrl(userPlaylist))
        assertEquals("PLG5bpInXG8Sc", YouTubeExtractor.extractPlaylistId(userPlaylist))

        val autoMix = "https://www.youtube.com/watch?v=abc123&list=RDabc123"
        assertFalse(YouTubeExtractor.isPlaylistUrl(autoMix))
    }

    @Test
    fun `video id extraction supports watch, youtu_be, and shorts`() {
        assertEquals("jNQXAC9IVRw", YouTubeExtractor.extractVideoId("https://www.youtube.com/watch?v=jNQXAC9IVRw&t=5s"))
        assertEquals("jNQXAC9IVRw", YouTubeExtractor.extractVideoId("https://youtu.be/jNQXAC9IVRw?si=xyz"))
        assertEquals("shortId99", YouTubeExtractor.extractVideoId("https://www.youtube.com/shorts/shortId99"))
        assertNull(YouTubeExtractor.extractVideoId("https://youtube.com/playlist?list=PLG5bpInXG8Sc"))
    }

    @Test
    fun `duration formatter renders mm_ss and hh_mm_ss`() {
        assertEquals("--:--", YouTubeExtractor.formatDuration(0))
        assertEquals("0:19", YouTubeExtractor.formatDuration(19))
        assertEquals("3:48", YouTubeExtractor.formatDuration(228))
        assertEquals("1:01:05", YouTubeExtractor.formatDuration(3665))
    }

    @Test
    fun `selectBestAudioStream picks highest progressive Opus or M4A stream`() {
        val m4aLow = AudioStream.Builder()
            .setId("139")
            .setContent("https://example.com/139.m4a", true)
            .setMediaFormat(MediaFormat.M4A)
            .setDeliveryMethod(DeliveryMethod.PROGRESSIVE_HTTP)
            .setAverageBitrate(48)
            .build()

        val opusHigh = AudioStream.Builder()
            .setId("251")
            .setContent("https://example.com/251.webm", true)
            .setMediaFormat(MediaFormat.WEBMA_OPUS)
            .setDeliveryMethod(DeliveryMethod.PROGRESSIVE_HTTP)
            .setAverageBitrate(158)
            .build()

        val selected = YouTubeExtractor.selectBestAudioStream(listOf(m4aLow, opusHigh), AudioQualityPref.BEST_ORIGINAL)
        assertNotNull(selected)
        assertEquals("https://example.com/251.webm", selected!!.streamUrl)
        assertEquals("webm", selected.extension)
        assertEquals(158, selected.bitrateKbps)

        val dataSaver = YouTubeExtractor.selectBestAudioStream(listOf(m4aLow, opusHigh), AudioQualityPref.DATA_SAVER)
        assertNotNull(dataSaver)
        assertEquals("https://example.com/139.m4a", dataSaver!!.streamUrl)
        assertEquals(48, dataSaver.bitrateKbps)
    }
}
