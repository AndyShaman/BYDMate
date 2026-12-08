package com.bydmate.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

class PostUpdateAutostartTest {
    @Test fun updateToNewVersionOpensTheScreen() {
        assertEquals(PostUpdateAutostart.Action.OPEN, PostUpdateAutostart.decide("6.4", "6.5"))
    }

    @Test fun sameVersionDoesNothing() {
        assertEquals(PostUpdateAutostart.Action.NONE, PostUpdateAutostart.decide("6.5", "6.5"))
    }

    @Test fun freshInstallOnlyRecordsTheVersion() {
        assertEquals(PostUpdateAutostart.Action.RECORD_ONLY, PostUpdateAutostart.decide(null, "6.5"))
        assertEquals(PostUpdateAutostart.Action.RECORD_ONLY, PostUpdateAutostart.decide("", "6.5"))
    }
}
