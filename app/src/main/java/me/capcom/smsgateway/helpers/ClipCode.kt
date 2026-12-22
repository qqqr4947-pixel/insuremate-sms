package me.capcom.smsgateway.helpers

/** im17 · 설치 안내(insuremate.co.kr/sms)의 [앱 받기]가 복사해 둔 연결 주소에서 코드만 꺼낸다.
 *  우리 주소 모양이 정확히 맞을 때만 받는다 — 다른 데서 복사한 글자를 코드로 착각하지 않게. */
object ClipCode {
    private val LINK = Regex("^https://insuremate\\.co\\.kr/sms\\?c=([A-Za-z0-9]{12})(?:&.*)?$")

    fun from(text: String?): String? = LINK.find(text?.trim().orEmpty())?.groupValues?.get(1)?.uppercase()

    /** 방금 복사한 것 · 마지막으로 연결을 시작한 때보다 나중 것만 */
    fun fresh(copiedAt: Long, now: Long, linkedAt: Long = 0): Boolean = copiedAt > linkedAt && now - copiedAt in 0..FRESH_MS

    const val FRESH_MS = 40 * 60 * 1000L
}
