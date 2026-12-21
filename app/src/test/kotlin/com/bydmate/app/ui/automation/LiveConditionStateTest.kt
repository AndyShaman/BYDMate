package com.bydmate.app.ui.automation

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.SunTimeCalculator
import com.bydmate.app.data.automation.TimeOfDay
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.util.appLocalizedContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LiveConditionStateTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        LocalePreferences(ctx).setLanguage("ru")
    }

    private fun param(name: String, op: String, value: String) =
        TriggerDef(param = name, chineseName = "", operator = op, value = value, displayName = name, kind = "param")

    private fun loc(lat: Double, lon: Double) = Location("test").apply {
        latitude = lat
        longitude = lon
    }

    @Test
    fun `param numeric condition evaluates YES, NO with formatted value and NO_DATA on null`() {
        val trigger = param("ExtTemp", "<", "10")

        val yes = evaluateLiveCondition(trigger, EditorLiveSnapshot(data = diParsData(exteriorTemp = 6)), ctx)
        assertEquals(LiveMatch.YES, yes.match)
        assertNotNull(yes.actualText)
        assertTrue(yes.actualText!!, yes.actualText!!.contains("6"))

        val no = evaluateLiveCondition(trigger, EditorLiveSnapshot(data = diParsData(exteriorTemp = 14)), ctx)
        assertEquals(LiveMatch.NO, no.match)
        assertNotNull(no.actualText)
        assertTrue(no.actualText!!, no.actualText!!.contains("14"))

        val missing = evaluateLiveCondition(trigger, EditorLiveSnapshot(data = diParsData(exteriorTemp = null)), ctx)
        assertEquals(LiveMatch.NO_DATA, missing.match)

        val noData = evaluateLiveCondition(trigger, EditorLiveSnapshot(data = null), ctx)
        assertEquals(LiveMatch.NO_DATA, noData.match)
    }

    @Test
    fun `param enum condition evaluates YES, NO with localized label and NO_DATA on null`() {
        val lc = ctx.appLocalizedContext()
        val trigger = param("OccupancyFL", "==", "2")

        val yes = evaluateLiveCondition(
            trigger,
            EditorLiveSnapshot(data = diParsData().copy(occupancyFL = 2)),
            ctx,
        )
        assertEquals(LiveMatch.YES, yes.match)
        assertEquals(lc.getString(R.string.auto_enum_seat_occupied), yes.actualText)

        val no = evaluateLiveCondition(
            trigger,
            EditorLiveSnapshot(data = diParsData().copy(occupancyFL = 1)),
            ctx,
        )
        assertEquals(LiveMatch.NO, no.match)
        assertEquals(lc.getString(R.string.auto_enum_seat_free), no.actualText)

        val missing = evaluateLiveCondition(
            trigger,
            EditorLiveSnapshot(data = diParsData().copy(occupancyFL = null)),
            ctx,
        )
        assertEquals(LiveMatch.NO_DATA, missing.match)
    }

    @Test
    fun `RangeKm condition reads snapshot rangeKm`() {
        val trigger = param("RangeKm", "<", "50")

        val yes = evaluateLiveCondition(trigger, EditorLiveSnapshot(rangeKm = 30.0), ctx)
        assertEquals(LiveMatch.YES, yes.match)
        assertTrue(yes.actualText.orEmpty(), yes.actualText.orEmpty().contains("30"))

        val no = evaluateLiveCondition(trigger, EditorLiveSnapshot(rangeKm = 80.0), ctx)
        assertEquals(LiveMatch.NO, no.match)
        assertTrue(no.actualText.orEmpty(), no.actualText.orEmpty().contains("80"))

        val missing = evaluateLiveCondition(trigger, EditorLiveSnapshot(rangeKm = null), ctx)
        assertEquals(LiveMatch.NO_DATA, missing.match)
    }

    @Test
    fun `internet_connected handles online, offline and probePending NO_DATA`() {
        val wantOnline = TriggerDef(
            param = "InternetConnected",
            chineseName = "",
            operator = "==",
            value = "1",
            displayName = "",
            kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
        )
        val wantOffline = wantOnline.copy(value = "0")

        assertEquals(
            LiveMatch.YES,
            evaluateLiveCondition(wantOnline, EditorLiveSnapshot(online = true, probePending = false), ctx).match,
        )
        assertEquals(
            LiveMatch.NO,
            evaluateLiveCondition(wantOnline, EditorLiveSnapshot(online = false, probePending = false), ctx).match,
        )
        assertEquals(
            LiveMatch.NO_DATA,
            evaluateLiveCondition(wantOnline, EditorLiveSnapshot(online = false, probePending = true), ctx).match,
        )

        assertEquals(
            LiveMatch.YES,
            evaluateLiveCondition(wantOffline, EditorLiveSnapshot(online = false, probePending = false), ctx).match,
        )
        assertEquals(
            LiveMatch.NO,
            evaluateLiveCondition(wantOffline, EditorLiveSnapshot(online = true, probePending = false), ctx).match,
        )
        assertEquals(
            LiveMatch.NO_DATA,
            evaluateLiveCondition(wantOffline, EditorLiveSnapshot(online = false, probePending = true), ctx).match,
        )
    }

    @Test
    fun `bt_connected and bt_disconnected handle connected, disconnected and unknown null state`() {
        val addr = "AA:BB:CC:DD:EE:FF"
        val connectedTrigger = TriggerDef(
            param = "Bluetooth",
            chineseName = "",
            operator = "==",
            value = addr,
            displayName = "My Phone",
            kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
        )
        val disconnectedTrigger = connectedTrigger.copy(kind = AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED)

        val connectedSnap = EditorLiveSnapshot(connectedBt = setOf(addr.lowercase()))
        val disconnectedSnap = EditorLiveSnapshot(connectedBt = emptySet())
        val unknownSnap = EditorLiveSnapshot(connectedBt = null)

        assertEquals(LiveMatch.YES, evaluateLiveCondition(connectedTrigger, connectedSnap, ctx).match)
        assertEquals(LiveMatch.NO, evaluateLiveCondition(connectedTrigger, disconnectedSnap, ctx).match)
        assertEquals(LiveMatch.NO_DATA, evaluateLiveCondition(connectedTrigger, unknownSnap, ctx).match)

        assertEquals(LiveMatch.NO, evaluateLiveCondition(disconnectedTrigger, connectedSnap, ctx).match)
        assertEquals(LiveMatch.YES, evaluateLiveCondition(disconnectedTrigger, disconnectedSnap, ctx).match)
        assertEquals(LiveMatch.NO_DATA, evaluateLiveCondition(disconnectedTrigger, unknownSnap, ctx).match)
    }

    @Test
    fun `place_enter and place_exit handle inside, outside and missing GPS location`() {
        val home = PlaceEntity(id = 1L, name = "Дом", lat = 53.9, lon = 27.56, radiusM = 100)
        val enterTrigger = TriggerDef(
            param = "Place",
            chineseName = "",
            operator = "==",
            value = "enter",
            displayName = "",
            kind = "place_enter",
            placeId = home.id,
            placeName = home.name,
        )
        val exitTrigger = enterTrigger.copy(value = "exit", kind = "place_exit")

        val insideSnap = EditorLiveSnapshot(location = loc(53.9, 27.56), places = listOf(home))
        val outsideSnap = EditorLiveSnapshot(location = loc(54.5, 28.5), places = listOf(home))
        val noGpsSnap = EditorLiveSnapshot(location = null, places = listOf(home))

        assertEquals(LiveMatch.YES, evaluateLiveCondition(enterTrigger, insideSnap, ctx).match)
        assertEquals(LiveMatch.NO, evaluateLiveCondition(enterTrigger, outsideSnap, ctx).match)
        assertEquals(LiveMatch.NO_DATA, evaluateLiveCondition(enterTrigger, noGpsSnap, ctx).match)

        assertEquals(LiveMatch.NO, evaluateLiveCondition(exitTrigger, insideSnap, ctx).match)
        assertEquals(LiveMatch.YES, evaluateLiveCondition(exitTrigger, outsideSnap, ctx).match)
        assertEquals(LiveMatch.NO_DATA, evaluateLiveCondition(exitTrigger, noGpsSnap, ctx).match)
    }

    @Test
    fun `time_of_day handles missing location as NO_DATA and matches SunTimeCalculator phase`() {
        val location = loc(53.9, 27.56)
        val phase = SunTimeCalculator.currentPhase(location)
        val otherPhase = TimeOfDay.entries.first { it != phase }

        val matchTrigger = TriggerDef("TimeOfDay", "", "==", phase.name, "", kind = "time_of_day")
        val otherTrigger = matchTrigger.copy(value = otherPhase.name)

        assertEquals(LiveMatch.NO_DATA, evaluateLiveCondition(matchTrigger, EditorLiveSnapshot(location = null), ctx).match)
        assertEquals(LiveMatch.YES, evaluateLiveCondition(matchTrigger, EditorLiveSnapshot(location = location), ctx).match)
        assertEquals(LiveMatch.NO, evaluateLiveCondition(otherTrigger, EditorLiveSnapshot(location = location), ctx).match)
    }

    @Test
    fun `time_range evaluates non-exact schedule using snapshot nowMinute and nowDow`() {
        // Weekdays 08:00-10:00
        val spec = ScheduleSpec(fromMinute = 480, toMinute = 600, days = setOf(1, 2, 3, 4, 5))
        val trigger = TriggerDef("Schedule", "", "==", spec.toJson(), "", kind = "time_range")

        assertEquals(
            LiveMatch.YES,
            evaluateLiveCondition(trigger, EditorLiveSnapshot(nowMinute = 540, nowDow = 1), ctx).match,
        )
        assertEquals(
            LiveMatch.NO,
            evaluateLiveCondition(trigger, EditorLiveSnapshot(nowMinute = 660, nowDow = 1), ctx).match,
        )
        assertEquals(
            LiveMatch.NO,
            evaluateLiveCondition(trigger, EditorLiveSnapshot(nowMinute = 540, nowDow = 6), ctx).match,
        )
    }
}
