package com.bydmate.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

class PostUpdateAutostartTest {
    @Test fun updateToNewVersionOpensTheScreen() {
        assertEquals(PostUpdateAutostart.Action.OPEN, PostUpdateAutostart.decide("6.4", "6.5", freshInstall = false))
    }

    @Test fun sameVersionDoesNothing() {
        assertEquals(PostUpdateAutostart.Action.NONE, PostUpdateAutostart.decide("6.5", "6.5", freshInstall = false))
    }

    @Test fun freshInstallOnlyRecordsTheVersion() {
        assertEquals(PostUpdateAutostart.Action.RECORD_ONLY, PostUpdateAutostart.decide(null, "6.5", freshInstall = true))
        assertEquals(PostUpdateAutostart.Action.RECORD_ONLY, PostUpdateAutostart.decide("", "6.5", freshInstall = true))
    }

    // Builds from the private channel never recorded a version, so an update must still open the screen.
    @Test fun updateWithNoRecordedVersionOpensTheScreen() {
        assertEquals(PostUpdateAutostart.Action.OPEN, PostUpdateAutostart.decide(null, "6.5", freshInstall = false))
        assertEquals(PostUpdateAutostart.Action.OPEN, PostUpdateAutostart.decide("", "6.5", freshInstall = false))
    }
}
