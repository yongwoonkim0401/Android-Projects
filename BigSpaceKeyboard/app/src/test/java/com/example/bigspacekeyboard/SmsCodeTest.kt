package com.example.bigspacekeyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The rules for reading a one-time code out of a text message.
 *
 * Two kinds of mistake matter here and they are not equally bad. Missing a code costs a few
 * seconds of typing; offering the wrong number invites it to be typed into a box that then
 * rejects it, which costs the whole attempt. So the cases below lean on refusals.
 */
class SmsCodeTest {

    @Test
    fun `대괄호에 담긴 인증번호를 읽는다`() {
        assertEquals("583920", extractVerificationCode("[Web발신]\n인증번호 [583920] 입력해주세요"))
    }

    @Test
    fun `괄호 없이 이어지는 인증번호도 읽는다`() {
        assertEquals("4821", extractVerificationCode("인증번호는 4821 입니다."))
    }

    @Test
    fun `영문 메시지도 읽는다`() {
        assertEquals("483920", extractVerificationCode("Your verification code is 483920"))
        assertEquals("729104", extractVerificationCode("729104 is your one-time passcode."))
    }

    @Test
    fun `인증번호라는 말이 없으면 아무것도 주지 않는다`() {
        assertNull(extractVerificationCode("[Web발신] 홍길동님 결제가 완료되었습니다 주문번호 88213047"))
        assertNull(extractVerificationCode("내일 3시에 1234번 회의실에서 봐요"))
    }

    @Test
    fun `전화번호는 인증번호로 읽지 않는다`() {
        assertEquals(
            "902137",
            extractVerificationCode("인증번호 902137. 문의는 1588-1234 또는 010-2345-6789")
        )
    }

    @Test
    fun `금액과 날짜는 후보에서 빠진다`() {
        assertEquals(
            "310482",
            extractVerificationCode("[국민] 인증번호 310482 / 결제 1,250,000원 / 2026-08-27")
        )
    }

    @Test
    fun `단위가 붙은 숫자는 인증번호가 아니다`() {
        assertEquals(
            "665412",
            extractVerificationCode("인증번호 665412 를 1200초 안에 입력하세요")
        )
    }

    @Test
    fun `키워드에 가까운 숫자를 고른다`() {
        assertEquals(
            "223344",
            extractVerificationCode("주문 998877 건에 대한 인증번호 223344 입니다")
        )
    }

    @Test
    fun `대괄호에 담긴 쪽을 먼저 고른다`() {
        assertEquals(
            "556677",
            extractVerificationCode("인증번호 안내 112233 고객센터 참조 / 인증번호 [556677]")
        )
    }

    @Test
    fun `키워드에서 멀리 떨어진 숫자는 무시한다`() {
        val body = "인증번호 안내입니다. " + "가".repeat(80) + " 445566"
        assertNull(extractVerificationCode(body))
    }

    @Test
    fun `숫자 길이가 범위를 벗어나면 무시한다`() {
        assertNull(extractVerificationCode("인증번호 123"))
        assertNull(extractVerificationCode("인증번호 1234567890"))
    }

    @Test
    fun `글자에 붙은 숫자는 인증번호가 아니다`() {
        assertNull(extractVerificationCode("인증번호 확인은 앱 v2026 에서"))
    }

    @Test
    fun `인증번호가 없는 인증 안내문은 비어 있다`() {
        assertNull(extractVerificationCode("인증번호가 오지 않으면 고객센터로 문의해주세요"))
    }
}
