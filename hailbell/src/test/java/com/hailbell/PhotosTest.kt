package com.hailbell

import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** People's public pictures: which failures are remembered, and what the SDK's own loader refuses. */
class PhotosTest {
    private val photo = "https://cdn.example.com/u/night-owl.jpg"

    @Before fun nothingRemembered() = FailedPhotos.clear()

    private fun answer(code: Int, body: ResponseBody? = "x".toResponseBody("image/jpeg".toMediaType()), url: String = photo) =
        Response.Builder().request(Request.Builder().url(url).build()).protocol(Protocol.HTTP_1_1).code(code).message("-").body(body).build()

    // which failures are remembered

    @Test fun aPictureThePhoneCouldNotReachIsNotRemembered() {
        for (error in listOf(
            java.net.UnknownHostException("cdn.example.com"), java.net.SocketTimeoutException("timeout"), java.io.InterruptedIOException("timeout"),
            java.net.ConnectException("refused"), java.io.IOException("unexpected end of stream"), javax.net.ssl.SSLException("reset"),
            kotlinx.coroutines.CancellationException("the row left the screen"),
        )) {
            assertFalse("$error", FailedPhotos.failed(photo, error))
            assertFalse("$error", FailedPhotos.has(photo))
        }
    }

    @Test fun aPictureTheServerSaysIsNotThereIsRemembered() {
        for (status in listOf(404, 403, 410, 500, 302)) {
            FailedPhotos.clear()
            assertTrue("$status", FailedPhotos.failed(photo, coil.network.HttpException(answer(status))))
            assertTrue("$status", FailedPhotos.has(photo))
        }
    }

    @Test fun anAnswerThatIsNotAnImageIsRemembered() {
        // What Coil's decoder throws for a page of HTML served at the address.
        assertTrue(FailedPhotos.failed(photo, IllegalStateException("BitmapFactory returned a null bitmap. Often this means BitmapFactory could not decode the image data")))
        assertTrue(FailedPhotos.has(photo))
        FailedPhotos.clear()
        assertTrue("too big, or not over https", FailedPhotos.failed(photo, Photos.Refused("The picture is larger than 5242880 bytes")))
        assertTrue(FailedPhotos.has(photo))
    }

    @Test fun everythingIsForgottenAtOnceAndRowsOnScreenHear() {
        val other = "https://cdn.example.com/u/river-fox.jpg"
        FailedPhotos.failed(photo, coil.network.HttpException(answer(404)))
        FailedPhotos.failed(other, coil.network.HttpException(answer(404)))
        val before = FailedPhotos.forgotten.value
        FailedPhotos.clear()
        assertFalse(FailedPhotos.has(photo))
        assertFalse(FailedPhotos.has(other))
        assertEquals("a row on screen tries again", before + 1, FailedPhotos.forgotten.value)
        FailedPhotos.clear()
        assertEquals("nothing to forget, nothing redrawn", before + 1, FailedPhotos.forgotten.value)
    }

    // the SDK's own loader

    @Test fun theLoadersClientHasNothingOfTheAppsInIt() {
        val http = Photos.http()
        assertSame(CookieJar.NO_COOKIES, http.cookieJar)
        assertEquals(listOf(Photos.guard), http.interceptors)
        assertTrue(http.networkInterceptors.isEmpty())
        assertFalse("https to http is not followed", http.followSslRedirects)
        assertTrue("and nothing is fetched in the clear", http.connectionSpecs.all { it.isTls })
        assertEquals(20_000, http.callTimeoutMillis)
    }

    @Test fun aPictureThatSaysItIsTooLargeIsRefusedBeforeItIsRead() {
        val body = Buffer().asResponseBody("image/jpeg".toMediaType(), Photos.MOST_BYTES + 1)
        try {
            Photos.capped(answer(200, body))
            fail("taken")
        } catch (e: Photos.Refused) {
            assertTrue(FailedPhotos.remembers(e))
        }
        // Exactly the limit is fine.
        Photos.capped(answer(200, Buffer().asResponseBody("image/jpeg".toMediaType(), Photos.MOST_BYTES)))
    }

    @Test fun aPictureThatTurnsOutTooLargeIsCutOffWhileItIsRead() {
        // No Content-Length (or one that understates it): counted as it arrives.
        val sent = Buffer().write(ByteArray(64))
        val capped = Photos.capped(answer(200, sent.asResponseBody("image/jpeg".toMediaType(), -1)), most = 10)
        try {
            capped.body!!.bytes()
            fail("read whole")
        } catch (e: Photos.Refused) {
            assertTrue(FailedPhotos.remembers(e))
        }
        val small = Photos.capped(answer(200, Buffer().write(ByteArray(10) { it.toByte() }).asResponseBody("image/png".toMediaType(), -1)), most = 10)
        assertEquals("image/png", small.body!!.contentType().toString())
        assertEquals(ByteArray(10) { it.toByte() }.toList(), small.body!!.bytes().toList())
    }

    @Test fun anErrorAnswerIsPassedOnForTheLoaderToReport() {
        val gone = answer(404)
        assertSame(gone, Photos.capped(gone))
        // A redirect to http is not followed, so it arrives as the answer itself.
        val redirect = answer(302)
        assertSame(redirect, Photos.capped(redirect))
    }

    @Test fun anAnswerThatDidNotComeOverHttpsIsRefused() {
        try {
            Photos.capped(answer(200, url = "http://cdn.example.com/u/night-owl.jpg"))
            fail("taken")
        } catch (e: Photos.Refused) {
            assertTrue(FailedPhotos.remembers(e))
        }
    }
}
