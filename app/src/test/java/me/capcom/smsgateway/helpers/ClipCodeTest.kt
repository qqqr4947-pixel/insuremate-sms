package me.capcom.smsgateway.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipCodeTest {
    @Test
    fun onlyOurLink() {
        assertEquals("AB12CD34EF56", ClipCode.from(" https://insuremate.co.kr/sms?c=ab12cd34ef56&e=1 "))
        assertEquals("AB12CD34EF56", ClipCode.from("https://insuremate.co.kr/sms?c=AB12CD34EF56"))
        listOf(
            null, "", "AB12CD34EF56", "01012345678",
            "https://insuremate.co.kr.evil.com/sms?c=AB12CD34EF56",
            "http://insuremate.co.kr/sms?c=AB12CD34EF56",
            "https://insuremate.co.kr/sms?c=AB12CD34EF567",
            "https://insuremate.co.kr/sms?c=AB12",
        ).forEach { assertNull(it, ClipCode.from(it)) }
    }

    @Test
    fun onlyJustCopied() {
        val now = 10_000_000_000L
        assertTrue(ClipCode.fresh(now - 60_000, now))
        assertFalse(ClipCode.fresh(now - ClipCode.FRESH_MS - 1, now))
        assertFalse(ClipCode.fresh(0, now))
        assertFalse(ClipCode.fresh(now + 1, now))
    }

    @Test
    fun `연결을 시작하기 전에 복사한 것은 안 쓴다`() {
        org.junit.Assert.assertFalse(ClipCode.fresh(1_000L, 9_000L, linkedAt = 5_000L))
        org.junit.Assert.assertTrue(ClipCode.fresh(6_000L, 9_000L, linkedAt = 5_000L))
    }
}
