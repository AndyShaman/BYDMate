package com.bydmate.app.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.domain.usage.RealRangeEstimates
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.initial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RealRangeRatesStoreTest {
    private fun rates(profileId: String) =
        RealRangeRates.initial(profileId, RealRangeEstimates(80.0, 800.0), 30, 83.0, 3, 0L)

    private fun newDb() =
        Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()

    @Test fun `getFor ignores a row of another profile`() = runBlocking {
        val db = newDb()
        try {
            val store = RealRangeRatesStore(db)
            assertNull(store.get())
            store.update { rates("a") }
            assertNotNull(store.getFor("a"))
            assertNull(store.getFor("b"))
            assertEquals("a", store.get()!!.profileId)
            store.clear()
            assertNull(store.get())
        } finally { db.close() }
    }

    @Test fun `update is atomic under 50 concurrent writers`() = runBlocking {
        val db = newDb()
        try {
            val store = RealRangeRatesStore(db)
            store.update { rates("a") }
            (1..50).map {
                async(Dispatchers.Default) { store.update { it!!.copy(learnedDrives = it.learnedDrives + 1) } }
            }.awaitAll()
            assertEquals(50, store.get()!!.learnedDrives)
        } finally { db.close() }
    }

    @Test fun `confirmNewVehicle clears the rates row`() = runBlocking {
        val db = newDb()
        try {
            val store = RealRangeRatesStore(db)
            val repository = UsageProfileRepository(db)
            store.update { rates("a") }
            assertNotNull(store.get())
            repository.confirmNewVehicle(null)
            assertNull(store.get())
        } finally { db.close() }
    }
}
