package com.hailbell

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * The reply time card's words on a real phone. ReplyTime uses java.util and java.text so it runs on
 * Android 7; Android's own date data must give the same words the JVM unit tests check.
 */
@RunWith(AndroidJUnit4::class)
class ReplyTimeDeviceTest {
    private val london = TimeZone.getTimeZone("Europe/London")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0, zone: TimeZone = london): Long =
        Calendar.getInstance(zone).apply { clear(); set(y, mo - 1, d, h, mi, 0) }.timeInMillis

    // Wednesday 26 November 2025, 15:00 in London.
    private val now = at(2025, 11, 26, 15)

    @Test fun dayPhrasesAndClock() {
        fun phrase(t: Long) = ReplyTime.whenPhrase(t, now, london, Locale.UK, true, "en")
        assertEquals("17:30 today", phrase(at(2025, 11, 26, 17, 30)))
        assertEquals("23:30 tonight", phrase(at(2025, 11, 26, 23, 30)))
        assertEquals("09:00 tomorrow", phrase(at(2025, 11, 27, 9)))
        assertEquals("09:00 on Saturday", phrase(at(2025, 11, 29, 9)))
        assertEquals("05:00 tomorrow", ReplyTime.whenPhrase(at(2025, 11, 26, 23, 30), now, TimeZone.getTimeZone("Asia/Kolkata"), Locale.UK, true, "en"))
        assertEquals("09:00 samedi", ReplyTime.whenPhrase(at(2025, 11, 29, 9), now, london, Locale.FRANCE, true, "fr"))
        assertTrue(ReplyTime.clock(at(2025, 11, 26, 23, 30), london, Locale.US, false).matches(Regex("11:30\\W*PM")))
        assertEquals("23:30", ReplyTime.clock(at(2025, 11, 26, 23, 30), london, Locale.US, true))
    }

    @Test fun ownerLine() {
        val e = Expect("soon", "Bello", ownerZone = "Asia/Kolkata", ownerCountry = "US")
        assertEquals("It’s 20:30 for Bello in the United States.", ReplyTime.words(e, now, london, Locale.UK, true, "en").ownerLine)
        assertNull(ReplyTime.words(e.copy(ownerZone = "Not/AZone"), now, london, Locale.UK, true, "en").ownerLine)
    }
}
