@file:Suppress("MatchingDeclarationName") // Compatibility typealiases for extracted data.charging layer

package com.bydmate.app.agent

// Zero-overhead typealias shims keeping existing callers and tests in com.bydmate.app.agent
// source-compatible after the charging data layer moved to com.bydmate.app.data.charging.
typealias ChargerSource = com.bydmate.app.data.charging.ChargerSource
typealias StationStatus = com.bydmate.app.data.charging.StationStatus
typealias StationConnector = com.bydmate.app.data.charging.StationConnector
typealias ChargerConnector = com.bydmate.app.data.charging.ChargerConnector
typealias ChargerStation = com.bydmate.app.data.charging.ChargerStation
typealias BetaMapClient = com.bydmate.app.data.charging.BetaMapClient
typealias MalankaGatewayClient = com.bydmate.app.data.charging.MalankaGatewayClient
typealias ChargerSearchClient = com.bydmate.app.data.charging.ChargerSearchClient

internal typealias LatLon = com.bydmate.app.data.charging.LatLon
internal typealias ChargerWhere = com.bydmate.app.data.charging.ChargerWhere
internal typealias RelPosition = com.bydmate.app.data.charging.RelPosition
internal typealias AheadOutcome = com.bydmate.app.data.charging.AheadOutcome
internal typealias ConnectorSummary = com.bydmate.app.data.charging.ConnectorSummary
internal typealias ChargerPick = com.bydmate.app.data.charging.ChargerPick
internal typealias ChargerChoice = com.bydmate.app.data.charging.ChargerChoice
internal typealias ChargerSelection = com.bydmate.app.data.charging.ChargerSelection
internal typealias BetaMapParser = com.bydmate.app.data.charging.BetaMapParser
internal typealias MapBadAnswer = com.bydmate.app.data.charging.MapBadAnswer
