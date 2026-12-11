package com.bydmate.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class DonateLinksTest {

    @Test
    fun `DONATION_LAVA_URL points to Lava top ai-handler page`() {
        assertEquals("https://app.lava.top/ai-handler", DONATION_LAVA_URL)
    }

    @Test
    fun `DonateMethod defines Lava top, USDT EVM, and YooMoney`() {
        assertEquals(
            listOf(DonateMethod.LAVA_TOP, DonateMethod.USDT_EVM, DonateMethod.YOOMONEY),
            DonateMethod.entries,
        )
    }

    @Test
    fun `DONATION_METHODS_ORDER puts Lava top first above USDT EVM and YooMoney`() {
        assertEquals(DonateMethod.LAVA_TOP, DONATION_METHODS_ORDER.first())
        assertEquals(
            listOf(DonateMethod.LAVA_TOP, DonateMethod.USDT_EVM, DonateMethod.YOOMONEY),
            DONATION_METHODS_ORDER,
        )
    }

    @Test
    fun `existing USDT EVM address and YooMoney URL remain intact`() {
        assertEquals("0xBca867Ae608428ac869D4B44C875446C6137b803", DONATION_ADDRESS)
        assertEquals("https://yoomoney.ru/fundraise/1K60HLUIS32.260908", DONATION_YOOMONEY_URL)
    }
}
