package com.bydmate.app.ui.navigation

import com.bydmate.app.ui.charges.ChargesPeriod
import com.bydmate.app.ui.dashboard.DashboardPeriod
import com.bydmate.app.ui.trips.TripPeriod

const val VERTICAL_RAIL_MIN_WIDTH_DP = 720

fun useVerticalNavRail(screenWidthDp: Int): Boolean =
    screenWidthDp >= VERTICAL_RAIL_MIN_WIDTH_DP

fun DashboardPeriod.toTripPeriod(): TripPeriod = when (this) {
    DashboardPeriod.TODAY -> TripPeriod.TODAY
    DashboardPeriod.WEEK -> TripPeriod.WEEK
    DashboardPeriod.MONTH -> TripPeriod.MONTH
    DashboardPeriod.YEAR -> TripPeriod.YEAR
    DashboardPeriod.ALL -> TripPeriod.ALL
}

fun DashboardPeriod.toChargesPeriod(): ChargesPeriod = when (this) {
    DashboardPeriod.TODAY -> ChargesPeriod.TODAY
    DashboardPeriod.WEEK -> ChargesPeriod.WEEK
    DashboardPeriod.MONTH -> ChargesPeriod.MONTH
    DashboardPeriod.YEAR -> ChargesPeriod.YEAR
    DashboardPeriod.ALL -> ChargesPeriod.ALL
}
