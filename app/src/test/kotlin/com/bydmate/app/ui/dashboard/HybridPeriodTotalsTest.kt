package com.bydmate.app.ui.dashboard

import com.bydmate.app.data.local.entity.TripEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class HybridPeriodTotalsTest {

    @Test
    fun `electricity subtotal excludes the stored petrol charge`() {
        val trips = listOf(
            TripEntity(startTs = 1L, cost = 3.0, fuelCost = 2.0),
            TripEntity(startTs = 2L, cost = 0.5),
            TripEntity(startTs = 3L, cost = 4.0, fuelCost = 4.0),
            TripEntity(startTs = 4L),
        )
        assertEquals(1.5, recordedElectricityCost(trips), 0.0)
    }
}
