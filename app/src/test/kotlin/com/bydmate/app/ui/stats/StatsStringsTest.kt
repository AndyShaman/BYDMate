package com.bydmate.app.ui.stats

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class StatsStringsTest {
    @Test fun `car vs reality percent and its tail read as one sentence with a space`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val text = ctx.getString(R.string.stats_cvr_percent, 81) + ctx.getString(R.string.stats_cvr_of_car)
        assertEquals("81% of what the car shows", text)
    }
}
