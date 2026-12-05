package com.hailbell

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Video attachments: what the server sends back, the session switch, and the compression numbers. */
class VideoTest {
    @Test fun parsesAVideoAttachment() {
        val a = Attachment.parse(
            JSONObject("""{"id":"att_1","type":"video/mp4","url":"/v1/files/att_1/k","width":720,"height":1280,"duration":42.7,"size":5123456}"""),
        )
        assertTrue(a.isVideo)
        assertFalse(a.expired)
        assertEquals(42.7, a.duration!!, 0.0)
        assertEquals(5123456.0, a.size!!, 0.0)
        assertEquals(a, Attachment.parse(a.json()))
    }

    @Test fun parsesAnExpiredVideo() {
        val a = Attachment.parse(JSONObject("""{"id":"att_2","type":"video/mp4","url":"/v1/files/att_2/k","expired":true}"""))
        assertTrue(a.isVideo)
        assertTrue(a.expired)
        assertNull(a.duration)
        assertEquals(a, Attachment.parse(a.json()))
    }

    @Test fun oldPhotoPayloadsStillParse() {
        val a = Attachment.parse(JSONObject("""{"id":"att_3","url":"/v1/files/att_3/k","width":10,"height":20}"""))
        assertFalse(a.isVideo)
        assertFalse(a.expired)
        assertEquals(Attachment("att_3", "/v1/files/att_3/k", 10.0, 20.0), a)
        val message = Message.parse(JSONObject("""{"id":"m","author":"user","body":"","createdAt":1,"attachments":[{"id":"v","type":"video/mp4","url":"/u","expired":true}]}"""))
        assertTrue(message.attachments.single().expired)
    }

    @Test fun sessionOffersVideoOnlyWhenTheServerSaysSo() {
        val base = """"token":"t","conversationId":"c""""
        assertNull(Session.parse(JSONObject("{$base}")).videos)
        assertNull(Session.parse(JSONObject("{$base,\"videos\":null}")).videos)
        val on = Session.parse(JSONObject("{$base,\"videos\":{\"maxBytes\":20000000,\"maxSeconds\":120}}")).videos
        assertEquals(VideoLimits(20_000_000, 120.0), on)
        assertNull(Session.parse(JSONObject("{$base,\"videos\":{}}")).videos)
    }

    @Test fun bitrateFollowsTheContract() {
        // Short videos get the 1.5 Mbps ceiling.
        assertEquals(1_500_000, VideoEncoder.bitrate(10.0))
        assertEquals(1_500_000, VideoEncoder.bitrate(0.0))
        // 120 s: 18 MB * 8 / 120 - 64 kbps.
        assertEquals(1_136_000, VideoEncoder.bitrate(120.0))
        assertEquals(1_376_000, VideoEncoder.bitrate(100.0))
        // The longest allowed video, with 64 kbps audio, fits under 20 MB.
        val bytes = (VideoEncoder.bitrate(120.0) + VideoEncoder.AUDIO_BITRATE) * 120.0 / 8
        assertTrue(bytes < 20_000_000)
    }

    @Test fun sizesKeepTheShapeAndStayEven() {
        assertEquals(720 to 1280, VideoEncoder.targetSize(1080, 1920))
        assertEquals(1280 to 592, VideoEncoder.targetSize(2532, 1170))
        // Never scaled up; odd sides round to even.
        assertEquals(640 to 360, VideoEncoder.targetSize(640, 360))
        assertEquals(886 to 1280, VideoEncoder.targetSize(1330, 1920))
        assertEquals(480 to 854, VideoEncoder.targetSize(479, 853))
    }

    @Test fun formatsDurations() {
        assertEquals("0:00", VideoEncoder.formatDuration(null))
        assertEquals("0:42", VideoEncoder.formatDuration(42.4))
        assertEquals("0:43", VideoEncoder.formatDuration(42.7))
        assertEquals("2:00", VideoEncoder.formatDuration(120.0))
        assertEquals("1:02:03", VideoEncoder.formatDuration(3723.0))
    }

    @Test fun tooLongNamesTheRealLimit() {
        assertEquals("Videos can be up to 2 minutes. Trim it and try again.", VideoEncoder.tooLongText(120.0, "en"))
        assertEquals("Videos can be up to 1 minute. Trim it and try again.", VideoEncoder.tooLongText(60.0, "en"))
        assertEquals("Videos can be up to 90 seconds. Trim it and try again.", VideoEncoder.tooLongText(90.0, "en"))
    }

    @Test fun videoWordsExistInEveryLanguage() {
        val keys = listOf(
            "attachMedia", "removeVideo", "preparingVideo", "videoTooLongMinutes", "videoTooLongMinute", "videoTooLongSeconds",
            "videoTooLarge", "videoFailed", "videoUnavailable", "playVideo", "closeVideo", "video",
        )
        for (lang in listOf("en", "es", "fr", "de", "it", "pt", "nl", "ja", "ko", "zh", "hi", "tr", "ru", "id")) {
            for (key in keys) assertFalse("$lang $key", L10n.text(key, emptyMap(), lang) == key)
            assertTrue(lang, L10n.text("videoTooLongMinutes", mapOf("n" to "2"), lang).contains("2"))
        }
    }
}
