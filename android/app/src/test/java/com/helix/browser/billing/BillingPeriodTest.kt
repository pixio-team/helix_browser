package com.helix.browser.billing

import org.junit.Assert.assertEquals
import org.junit.Test

class BillingPeriodTest {

    @Test fun `parses ISO 8601 periods Play uses for trials`() {
        assertEquals(7, BillingManager.isoPeriodToDays("P7D"))
        assertEquals(7, BillingManager.isoPeriodToDays("P1W"))
        assertEquals(14, BillingManager.isoPeriodToDays("P2W"))
        assertEquals(30, BillingManager.isoPeriodToDays("P1M"))
        assertEquals(365, BillingManager.isoPeriodToDays("P1Y"))
        assertEquals(10, BillingManager.isoPeriodToDays("P1W3D"))
    }

    @Test fun `unknown period means no trial`() {
        assertEquals(0, BillingManager.isoPeriodToDays(""))
        assertEquals(0, BillingManager.isoPeriodToDays("7 days"))
    }

    @Test fun `trial length comes from the free phase only`() {
        assertEquals(7, BillingManager.trialDays(listOf(0L to "P7D", 2_990_000L to "P1Y")))
        assertEquals(0, BillingManager.trialDays(listOf(2_990_000L to "P1Y")))
        // A discounted intro phase is not a free trial.
        assertEquals(0, BillingManager.trialDays(listOf(990_000L to "P1M", 2_990_000L to "P1Y")))
    }
}
