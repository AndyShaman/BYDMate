# Adaptive battery and petrol statistics

Status: approved by the user on 2026-11-18; implementation plan in preparation.

## Problem

The user drives a BYD Leopard 5: mostly electric in town and petrol on longer journeys. The dashboard currently repeats `evRangeKm` and `fuelRangeKm` from the car for hybrids. One all-driving average would combine different operating conditions and cannot provide a useful independent prediction. The user's approximate 80 km observation is not calibration data.

`TripCounterMath`, `TripCounterResets`, and `DashboardViewModel.collectTripCounter` already implement two independent counters called TRIP 1 and TRIP 2. They preserve resets across restarts and account for trips crossing a reset. `TripCounterUi` currently has electrical energy and electricity-based live cost but no fuel totals. `TripEntity` already stores fuel and engine-distance counters. `CounterSnapshotWriter` stores hybrid counter snapshots without SOC or temperature; existing history cannot prove continuously engine-off driving.

[Human design view](/private/var/folders/x9/gtfrvfxj7xj6hmdfj89rdhv40000gn/T/agent-plan-byd-energy-8atyfxoc/design.html)

## Constraints

- Extend the existing two counters as Trip A and Trip B; preserve their independent reset anchors, existing charging-reset choices, historical totals, and restart/double-count protections. A reset affects the selected trip counter, never the learning history or the other counter.
- Preserve fully electric vehicle behavior and existing trip imports. Old rows remain usable for measured totals, not invented learning samples.
- Missing data is unknown, not zero. Each metric uses the distance covered by its own valid readings. Show coverage when partial; never divide partial litres by all kilometres.
- Petrol use includes engine charging and stationary engine operation. Hybrid electrical consumption counters are reported electricity, not necessarily net depletion of externally charged battery energy. Do not claim separate energy-source attribution without proving the signal semantics.
- Do not assume tank capacity, battery reserve, model year, or availability of a configured reserve signal on this car. App reserve settings describe the prediction endpoint and do not control the car.
- Room database schema is currently 23. New durable tables require an additive migration, exported schema and migration checks, preserving all existing data.
- No route, wind, terrain or HVAC forecast is currently verified. Speed and outside temperature are available readings, with potentially missing values.

## Decision

Build one local statistics system with two distinct outputs: factual accounting and adaptive predictions. Trip A, Trip B, the current drive and overall/selected-period history show distance, time, reported electrical kWh, petrol litres, kWh/100 km and L/100 km, measured coverage and separate/attributed costs when source and prices are known. Independently, learn consumption from valid driving windows, conditioned on speed pattern, stop fraction and temperature. A city-electric window must not become the default for long-distance petrol driving. Use a transparent weighted-history model, not a fixed percentage reduction of the car range. Predictions state the conditions they assume and how much comparable evidence exists.

## Options considered

1. **One rolling average per energy source.** Smallest change, but the user's city/long-distance pattern makes it misleading. Reject as the primary estimator; retain a broad-history fallback with explicit weak-evidence wording.
2. **Context-weighted driving windows (recommended).** Learns separate electric-only and charge-sustaining hybrid behavior from this vehicle. Works offline and can explain why the estimate changed. Requires durable learning samples and data-quality gates.
3. **Route-aware prediction with maps and weather.** Can predict upcoming roads rather than merely continuing current conditions. Requires route and environmental inputs not established by this request. Keep the estimator input contract extensible; do not claim this capability in the first implementation.

## Shape

```mermaid
flowchart TD
  Tick[Vehicle readings] --> Quality[Validity, continuity and counter checks]
  Quality --> Ledger[Durable open-drive checkpoint]
  Ledger --> Accounting[Current drive / Trip A / Trip B / Overall]
  Quality --> Windows[Non-overlapping learning windows]
  Windows --> EV[Engine-off battery depletion model]
  Windows --> HEV[Charge-sustaining petrol model]
  EV --> Match[Match current or selected driving conditions]
  HEV --> Match
  Match --> Prediction[Learned range + evidence + assumptions]
  Car[Car-reported EV and petrol range] --> Reference[Separate reference values]
```

### Factual accounting and reset behavior

- Keep existing trip records as historical accounting authority. Approved recorder correction (2026-11-18): when native recording hands over to energydata, close its partial native row at the last observed reading; native resumption creates a new row/leg. Keep the whole drive and A/B scopes continuous, and count overlapping canonical car history once. A prior cold-reconciled row gets a unique prior checkpoint identity or remains unknown, never the new current drive identity. Add only a durable aggregate/checkpoint for the open drive, carrying its stable identity, known counter baselines, covered distances, quality and reset anchors. Keep learning windows separate. Extend finalized records with metric-specific coverage as needed rather than duplicating all trip history in a second ledger. Handoff is metric-specific and transactional/retry-safe: a finalized row can own distance while a still-unattached fuel measurement remains owned by the checkpoint. Native recording and energydata importing require explicit stable reconciliation identities; importing or later attaching fuel must not duplicate distance or erase known fuel. Honor tombstones, gaps and selected-period boundaries. Define this reconciliation contract in the implementation plan before coding.
- Extend `TripResetState`, `TripCounterUi`, `TripCounterMath`, `TripCounterResets`, the trip DAO aggregate and settings serialization to capture fuel and its covered distance at a reset, including a reset mid-drive. Unknown pre-reset fuel excludes the straddling fuel contribution and marks coverage incomplete; it does not erase known distance or energy totals.
- A and B are independent scopes, not electric and petrol categories. Each includes both sources. Hybrid Current drive follows the existing hybrid ignition boundary: keep a usage drive open across the service’s shorter idle timeout while its hybrid leg/grace remains open. Preserve both existing timing values; latch the original drive identity, cancel a pending idle close if activity returns, and close only after genuine leg closure at a recorded end edge. Missing ends remain unknown. Overall means recorded history, not vehicle lifetime; selected periods remain available.
- For each scope, petrol consumption is total known litres / matching covered km × 100. Electrical consumption uses its own matching known-energy km. Display both together in mixed driving, including engine-assisted distance where available. Zero use is valid only with continuous valid counter evidence. Retain stationary-only petrol litres even at zero distance; L/100 km is undefined there. Report missing time coverage as well as distance coverage so zero missing km cannot conceal unobserved idle fuel.
- When a missing interval prevents full totals, present a known subtotal with a partial-coverage label. Reported hybrid electrical kWh cannot be multiplied by the grid tariff and added to petrol: the engine may have generated some of it. Show petrol cost when priced and covered. Show independently measured external charging cost separately when available. Only show a combined owner cost when both inputs are independently attributed, priced and covered for the stated scope; otherwise say combined cost unavailable. Do not assign an external charge to a trip without a documented allocation rule.
- Preserve the existing approved reset interaction for fully electric cars. In the hybrid stats view, provide an accessible labelled reset action naming the selected counter; its interaction will be part of the user-approved view. Existing charging auto-reset preferences remain. Reset capture must be one coherent timestamped snapshot with independent fuel, distance, electricity and time coverage; a missing fuel baseline must not discard valid electrical or distance corrections. Migrate old reset keys explicitly. Distinguish live charging resets from post-charge catch-up and prevent repeat application. No automatic refuelling reset in this scope.

### Learning samples

Add a bounded `DrivingUsageWindow` store through Room and a pure Kotlin learner fed by the existing `TrackingService` loop. Store summaries, not location tracks: start/end timestamps, distance, duration, speed distribution, stationary fraction, outside-temperature coverage, SOC start/end, battery-energy source, fuel used, engine-on evidence, and source-quality flags. Bound each candidate by time and distance (final constants in the plan); never keep an arbitrarily long SOC-balancing candidate. Retain at most 90 days / 2,000 windows; exclude imported trips from learning unless equivalent evidence exists. A clear learned-history action is separate from trip resets.

Continuity is mandatory. Missing required readings, backwards timestamps, a polling gap, restart, ignition boundary, charge connection, refuelling, counter rollback, implausible distance or non-finite readings terminate the active candidate. Restart never joins two unobserved edges. Fuel level is not fuel burned; use the lifetime litres counter for consumption. Existing 0.1 L counter steps and integer SOC require accumulated windows, not per-poll division.

Electric windows require no engine operation detected across fresh, densely sampled observations, corroborated by unchanged fuel and engine-distance counters at their resolution, and no external charging, at least 5 km and at least 5 SOC percentage points of net depletion. Learn km per SOC point directly so unknown usable pack capacity does not create a false range. Report kWh only from a verified energy signal; estimated SOC × configured capacity must be explicitly labelled estimated and never silently replace measured kWh. This is observed engine-off operation at polling resolution, not proof that the engine never ran between polls. Unknown or stale RPM, a missed observation, changed fuel or changed engine odometer invalidates the candidate; do not infer engine-off from work mode alone. Establish feasible polling freshness and counter availability on the car before investing in prediction integration. Normal regenerative charging does not itself invalidate an engine-off drive; learning uses the net depletion over the complete window.

Petrol windows require valid fuel counters, at least 20 km and 1 L consumed, and charge-sustaining behavior: endpoint SOC within 1 point, SOC span no more than 5 points over the window. Thus an electrically assisted discharge or engine-driven recharge is counted in factual totals but excluded from petrol-range learning. Engine-off sections can be included in a charge-sustaining hybrid window; label this hybrid petrol consumption, not engine efficiency. Stationary petrol consumption stays in the window. Approved implementation correction (2026-11-18): after an electric section with no recorded fuel use and more than one SOC point of depletion, first fresh engine-operation or fuel-use evidence restarts the petrol learning window at the previous fresh valid reading. Retain the triggering interval, require no bridge over missing readings, and leave accounting totals unchanged. Thresholds are initial engineering policies to test, not vehicle specifications or claims of validated accuracy. Test selection bias explicitly: repeated short city trips may never reach these thresholds, and accepted petrol windows describe charge-sustaining driving only. If common city drives cannot produce enough valid evidence, that is a feasibility failure to resolve before implementation approval, not a reason to silently use the wrong source. Never merge across unobserved trip gaps to satisfy thresholds.

### Adaptation and evidence

- Characterize windows by distance in low/medium/high speed bands, average moving speed, stationary fraction and mean outside temperature. UI uses “Low-speed”, “Mixed”, and “High-speed” rather than claiming map-based city or motorway recognition. Define speed bands in tested model constants, with transition smoothing so a traffic light cannot flip the range assumption.
- Maintain separate electric and petrol candidates. Weight comparable windows by conditions, distance and recency; cap any single window's influence. Use ratios of weighted totals rather than averaging per-window ratios. Sparse temperature data falls back to speed matching; sparse speed matches fall back to source-specific overall history with a visible weaker-evidence label.
- Once there is enough comparable history, blend in valid current-drive windows gradually. Do not let a recent city-electric section inflate petrol distance. Record the assumptions and evidence used with every estimate for diagnostics.
- Default is “Current driving conditions”; also allow explicit low-speed/mixed/high-speed projections for planning a different next journey. At rest or before enough live data exists, use the last known pattern with its label; do not silently assume the next journey.
- Evidence states: “Learning” until at least three valid windows on two drives; “Limited history” until five windows on three drives; “Based on comparable driving” only with sufficient matched distance and recent evidence. Counts and covered km are visible. These labels describe data support, not statistical confidence percentages.
- Where enough windows exist, show the spread of comparable observed consumption as an indicative range, labelled historical variation, not a guaranteed bound or calibrated probability. Large variation, stale history and fallback matching weaken the evidence state. Exact weighting/threshold constants and numeric examples belong in the approval-stage implementation plan and must be tested for city-to-high-speed transitions, not invented while coding.

### Range contract and interface

Battery estimate = max(SOC − chosen battery reserve, 0) × learned km/SOC point. Ask the user to set the reserve before showing learned usable electric range; show the endpoint beside the result. It predicts distance to that reserve under the selected conditions, not when the engine is guaranteed to start.

Petrol estimate = max(fuel level − chosen fuel reserve, 0) / 100 × confirmed usable tank capacity / learned litres-per-km. Tank capacity and reserve must be supplied in settings; absent configuration shows the exact setup needed. The first tank conversion is explicitly an approximate linear percent-to-litres model, not a measured tank curve. A coarse/sloshing fuel gauge limits precision: round the estimate and mark the fuel amount approximate. Validate against observed levels and known refuelling amounts; suppress this projection if the car's mapping is unusable. Invalid/stale levels suppress the learned result, while known zero available fuel gives zero rather than “Learning”.

Petrol projection assumes charge-sustaining hybrid operation; electric projection assumes battery-only operation. Do not add them into a total range because they describe different assumptions.

The learned results are new, explicitly named dashboard state. Existing agent `range_km`, notifications and widget range semantics keep their current contract unless a later change is explicitly approved; those consumers must not silently receive a prediction with a new endpoint. Dashboard range cards lead with the learned result, condition label and evidence text. Car-reported range remains a secondary labelled reference. Empty cards show “Learning — not enough comparable driving”, “Set battery reserve”, “Set tank capacity”, or “Readings unavailable” as appropriate, not the car figure disguised as a learned result. A detail view explains covered distance, sample age and source, selected reserve, consumption and prediction assumptions.

Trip A / Trip B / Current drive / Overall share the same metric layout: distance and time, reported electricity, petrol, both consumption rates, coverage, petrol cost and separately attributed external charging cost where available. Preserve existing tokens and Compose controls; permit wrapping at narrow widths and enlarged text. Evidence always has text, not color alone. Use secondary readable text rather than small muted footnotes. No invented sample values in empty states.

### Backup, restore and vehicle identity

`BackupDatabaseFiles` classifies tables by name. Explicitly classify the open-drive checkpoint as runtime state (never portable), learning summaries as trip-history data, A/B reset state as table/history data and tank/reserve profile as settings. A settings-only archive must not contain learning rows or runtime checkpoints. History-only and partial restores must preserve consistent counter anchors and never leave checkpoints joined to replaced history. Any restore invalidates active correlation baselines; restoring an older archive without the new fields produces unknown coverage rather than fabricated values. Learning history and profile settings belong to this vehicle installation; cross-vehicle restore requires a confirmed matching profile or clears learning/configuration. Tests cover settings-only, history-only, full restore and old archives, including their SQL table classifications.

## Risks and verification boundaries

This is an observed-condition predictor, not a destination forecast. Engine operation, fuel-gauge quantization and signal semantics may limit estimates on the Leopard 5. Tight charge-sustaining gates may need several long journeys; missing engine evidence can prevent electric learning. Never relax validity gates merely to show a number.

Before release, verify available fuel, engine and SOC signals on the actual vehicle and compare complete held-out journeys with the car baseline (never windows from the same drive in training and evaluation). Replay and unit tests establish logic correctness, not on-car prediction accuracy. Include independent city-electric/high-speed-hybrid fixtures, weather changes, idling, charging, refuelling, restart, stale/null signals, reset mid-drive and live-to-history deduplication. Migration tests preserve existing history and both trip resets. No hardware accuracy result is claimed yet.

## References inspected

- `service/LiveRange.kt`, `ui/dashboard/DashboardScreen.kt`, `ui/dashboard/DashboardViewModel.kt`: hybrid car-range passthrough and existing period totals.
- `data/trips/TripCounterMath.kt`, `data/trips/TripCounterResets.kt`: current independent reset counters and straddling-trip correction.
- `data/trips/TripRecorder.kt`: hybrid electricity does not fall back to SOC; fuel comes from counters.
- `data/local/entity/TripEntity.kt`, `CounterSnapshotEntity.kt`, `TripPointEntity.kt`, `data/remote/DiParsData.kt`, `data/local/database/AppDatabase.kt`: available fields and schema boundary.
- [Tesla range guidance](https://www.tesla.com/support/range): distinguishes rated display from real-world energy use and recent-consumption projections.
- [Volvo trip computer](https://www.volvocars.com/us/support/car/v60-twin-engine/article/6fb2b9c588370c73c0a801517837d154/): manual/automatic trip meters and separate range information. This informs the separation of counters and prediction; it does not prescribe our reset behavior.
