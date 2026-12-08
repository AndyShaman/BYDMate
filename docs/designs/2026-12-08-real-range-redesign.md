# Real range first: data, Home, Stats and Automate redesign

Status: direction approved by the user on 2026-12-08 from the mockup canvas. Revised after two design-review rounds (2026-12-08); approved by the user on 2026-12-08, with trip-history seeding added.

[Human design view](/private/tmp/agent-plan-byd-redesign.nT1nyp/design.html)

Mockups: [BYDMate redesign canvas](https://claude.ai/artifact/8oThGyGxPQZVrrtYMKR3Vu) (boards: Home · driving, Home · first days, Stats, How the real range works, Settings · Range setup, Floating widget, Automate · templates, Automate · add Warm start).

## Problem

The user drives a BYD Leopard 5 plug-in hybrid. On a full battery and tank the car shows about 116 km electric and 1,100 km petrol; the user observes about 80 km and 800 km. BYDMate repeats the car's numbers:

- `service/LiveRange.kt:10-11` returns `data.evRangeKm` for a hybrid. The dashboard, widget and notification read that value, and the fuel card shows the car's `fuelRangeKm`.
- The learned estimator from the 2026-11-18 design never reaches the screen. `AdaptiveUsageRepository.publish()` keeps only reasons (`UsageCandidateDiagnostic`, `:35`). Learning windows are stored only for a confirmed `UsageProfile` (`:391`), and no UI calls `UsageProfileRepository.save`, `confirmSameVehicle` or `confirmNewVehicle`. So no learning data has been recorded on the car, and the profile is most likely absent.

The user also finds the app hard to read in the car: the dashboard is dense, the trip list is prominent, and the realistic range is missing. They want a glanceable Home built around real range, a secondary Stats tab, a cleaner Automate tab with ready templates, and a Range setup in Settings.

## Supersedes (from the 2026-11-18 design, approved by the user on 2026-12-08)

| November rule | Now | Why |
| --- | --- | --- |
| Do not add electric and petrol into one total | Home leads with the combined real range | The user's question is "how far can I go"; both parts stay visible beside it |
| The user's 80 km observation is not calibration data | 80 km and 800 km are the starting rates, labelled "Using your estimates" until real data replaces them | The user asked for a usable number from day one |
| Never relax gates to show a number | A number is always shown, with its evidence label | A labelled estimate beats a blank Home |
| Do not assume tank capacity | Tank defaults to 83 L (two spec sources); the user confirms it in Range setup | Confirmation replaces the assumption |
| Widget, notification and agent keep their contract | Widget and notification show real range; voice, Telegram, agent and automation triggers keep the car's value | Display surfaces must agree; rule thresholds must not shift silently |
| Speed- and temperature-matched estimator | Phase 1 uses temperature-band rates only; the matched estimator stays in code for phase 2 | Simpler, always available, and learning is not yet proven on the car |

## Constraints

- Room schema 24 (`AppDatabase.kt:63`). Existing trips, charges, rules, places and settings must survive. The new learned rates live in a settings row, so no migration is needed.
- Fully electric cars keep their current range path (`RangeCalculator`, `RangeAvgSource`).
- `TrackingService.lastRangeKm` keeps its current meaning. It feeds voice (`VoiceModule.kt:266`), Telegram (`TelegramReporter.kt:377`) and automation range triggers (`AutomationEngine.kt:176`), and `LiveRangeTest` covers it.
- The head unit is a 1920 × 1080 landscape screen, and the app is dark-only. Glances must be short, and nothing needs interaction while driving.
- New strings are English only. Existing translations stay; missing ones fall back to English.
- No network dependency for range. No map, route, wind or HVAC prediction.
- BYDMate cannot read the car's engine start level (no signal in `FidMap.kt`), so the user enters it.

## Decision

1. **Range setup confirms the car.** On first launch of this version, Home opens a one-time Range setup sheet. It shows the engine start level (default 30%), usable tank (83 L), and the user's estimates (80 km from full battery to the engine start level, 800 km from a full tank to the reserve). **Save** confirms the profile and accepts the fuel gauge as approximate. This is the user's explicit consent, which `acceptApproximateGauge` encodes. Profile cases:
   - **None:** `save` a new confirmed profile (revision 1), then `save` again with `gaugeEligibility = APPROXIMATE`, `acceptApproximateGauge = true` and revision 2.
   - **Unconfirmed, this installation:** `confirmSameVehicle(install, existing, existing.id)`, then the same gauge `save`.
   - **Another installation** (restored backup): ask "Same car?". Yes: `confirmSameVehicle(install, existing, existing.id)`, which rebinds and keeps its windows. No: `confirmNewVehicle(existing)`, then the "None" path.
   After Save, `AdaptiveUsageRepository` stores learning windows as designed on 2026-11-18.
2. **Learned rates per temperature band, persisted.** A new `RealRangeRates` store (one settings row `real_range_rates_v1`, JSON, holding the profile id it belongs to) keeps, for each source (electric, petrol) and each band (below −10, −10 to 0, 0 to 10, 10 to 20, above 20 °C): a consumption rate, its exponentially weighted variance, learned km and window count. It also keeps one all-temperature rate per source. Rates are stored as consumption, so the window update matches a ratio of totals: **battery % per km** and **litres per km**. The display shows km per 1% and L/100 km. The user's km estimates are converted once, at Save:
   - `kmPerPercent = fullBatteryKm / (100 − engineStart%)`, so 80 / 70 = 1.14.
   - `litresPer100 = (tankL × (100 − petrolReserve%) / 100) / fullTankKm × 100`, so 80.5 / 800 × 100 = 10.1.
   Changing the engine start level later does not rescale learned rates. The row is ignored when its profile id differs from the active profile. It is cleared by `confirmNewVehicle` and by **Reset learning**.
3. **Update from qualifying windows at drive close.** Windows are inserted mid-drive with `driveCompleted = false` (`AdaptiveUsageRepository.kt:392`). They are marked completed in `closeDrive` (`:478`). In that same transaction, after `markDriveCompleted`, the learner reads the drive's windows. For each window that passes the existing quality rules (`UsagePolicy.electricQualifies` / `petrolQualifies`) and whose id is not in the row's `learnedWindowIds`, it updates the source's all-temperature rate and the band's rate, then records the id. Ids no longer in `driving_usage_windows` are pruned. A retried write cannot count a window twice. Drives that never reach `closeDrive` (process killed mid-drive) do not teach; that is accepted. A band is seeded from the all-temperature rate at its first window, so a fresh band never jumps back to the user's estimate. Windows with no temperature update only the all-temperature rate. The update is `r ← r + α·(x − r)` with `α = 1 − exp(−d / D)`, where `x` is the window's rate and `d` its km. `D` is 150 km electric and 600 km petrol. The variance updates the same way, using only electric windows with at least 10 SoC points, since 5-point windows carry about ±20% rounding noise. Band rates persist outside the 90-day window retention, so winter and summer bands survive.
3b. **Seed from trip history at Save.** The `trips` table already holds months of hybrid trips with `soc_start`/`soc_end`, `distance_km`, `hev_km`, `fuel_liters` and `exterior_temp`. Once, at the first Range setup Save, the learner replays them oldest first through the same update rule. Electric: trips with `hev_km` ≤ 5% of distance and a SoC drop ≥ 10 points give `(soc_start − soc_end) / (distance − hev_km)`. Petrol: trips that start at or below the engine start level + 2 points, with `fuel_liters` > 0, give `fuel_liters / distance`. Trips missing these fields are skipped. Seeded km counts toward evidence, so a user with history starts at "Learning" or "Learned". This also validates the signals before new windows exist. The replay result and counts show in Settings → Learned so far.
4. **Pick the rate for now.** Use the current outside temperature's band when its learned km ≥ 30 (electric) or 100 (petrol). Otherwise use the all-temperature rate, which starts at the user's estimate. No conditions or minimum driving are needed, so a number is ready at the start of every drive. The last `RealRange` and its time are persisted in the rates row and shown at service start, so Home is never blank. Missing inputs: with no outside temperature, use the all-temperature rate. With SoC or fuel % missing or older than 60 s, show the last persisted value labelled "Last known · 12 min ago". With neither, show "Waiting for car data".
5. **Publish `RealRange`** from `AdaptiveUsageRepository.publish()` through `UsageLiveBridge` to Home, Stats, the widget and the notification. The notification currently reads `_lastRangeKm` (`TrackingService.kt:2367`); for a hybrid it switches to the bridge's `RealRange.combined.km`.
6. **Shell:** a left navigation rail with Home · Stats · Automate · Settings. The Home route keeps the string `"dashboard"`, because it is the start route (`AppNavigation.kt:155`, `:233`) and appears in remote diagnostics (`RemoteDiagnosticEventParser.kt:124`). Trips and Charges open from Stats.
7. **Home** reuses `DashboardViewModel` with a rewritten `DashboardScreen` UI per the canvas. `DashboardInteractionsTest` and the dashboard layout tests (`FitWholeRowsTest` and others in `app/src/test/kotlin/com/bydmate/app/ui/dashboard/`) are updated or replaced with Home tests. **Stats** is a new screen; its period totals and the Trip A/B logic stay in `DashboardViewModel.collectTripCounter` and are shared. **Settings** gets Range setup at the top. **Widget** leads with real range. **Automate** gets a Templates view and Warm start.

## Options considered

1. **Persisted temperature-band rates (chosen).** The research recommended this method: a distance-weighted average per 10 °C band, with a spread from the weighted variance. It reuses the window collector's quality rules, always has a number, and survives the 90-day retention. It does not adjust for speed.
2. **Enable the November matched estimator and add a prior.** It is more detailed, matching speed and stop fraction. But it shows nothing until 1 km of driving conditions builds up (`AdaptiveUsageRepository.kt:515-519`, `UsageModels.kt:117`). Its weights are not distances, so a prior cannot fade cleanly. It is also unproven on the car. Deferred to phase 2, once windows are confirmed on the car.
3. **Fixed correction of the car's number** (for example × 0.69). It cannot follow temperature, which is the main reason the car is wrong. Rejected.

## Shape

### Data flow

```mermaid
flowchart LR
  Car[Car readings every 1 s] --> Collector[UsageObservationCollector]
  Collector --> Windows[(driving_usage_windows, 90 days)]
  Windows -->|qualifying, completed| Learner[RealRangeLearner]
  Setup[Range setup Save] --> Profile[(usage_profile_v1)]
  Setup -->|starting rates| Rates[(real_range_rates_v1)]
  Learner --> Rates
  Rates --> Calc[RealRangeCalculator]
  Live[SoC, fuel %, outside °C, car ranges] --> Calc
  Calc --> RR[RealRange] --> Bridge[UsageLiveBridge]
  Bridge --> Home & Widget & Notification & Stats
```

### RealRange

Per source (`electric`, `petrol`):

| Field | Meaning |
| --- | --- |
| `km` | Electric: `max(SoC − engineStart%, 0) × kmPerPercent`. Petrol: `max(fuel% − petrolReserve%, 0) / 100 × tankL / litresPer100 × 100` |
| `lowKm`, `highKm` | `km` at `rate ∓ 1 σ`, with σ from the weighted variance once ≥ 5 windows; before that, ± 20% labelled "rough" |
| `evidence` | `YOUR_ESTIMATE` (learned km < 30 electric / 100 petrol), `LEARNING` (< 150 / 600), `LEARNED` |
| `learnedKm`, `basis` | Learned distance behind the rate; `BAND` or `ALL_TEMPERATURES` |
| `carKm` | The car's `evRangeKm` / `fuelRangeKm`, shown small |

Combined: `km = electric.km + petrol.km`; the band is the sum of the lower bounds to the sum of the upper bounds (a cautious assumption that both are wrong in the same direction). Combined values and the petrol part round to 10 km; the electric part rounds to 1 km. The Home hero shows combined. Each source line shows its own evidence ("Using your estimates", "Learning · 64 km", "Learned from 1,240 km").

`temperatureEffectPercent`: the electric band rate now, against the 10–20 °C band rate, when both bands have ≥ 30 learned km. Otherwise the line is hidden.

### Stats

- **Car vs reality:** full-range equivalents, so the ratio does not drift as the battery drains. The real full battery is `kmPerPercent × (100 − engineStart%)` and the real full tank is `tankL × (100 − reserve%) / 100 / litresPer100 × 100`. The car's full values are snapshots of `evRangeKm` taken at SoC = 100% and of `fuelRangeKm` taken at fuel ≥ 97%, stored in the rates row. Each part is hidden until its snapshot exists.
- **Range by temperature:** the five bands from `RealRangeRates`, as full-battery km (or full-tank km on the Petrol toggle). Bands under the 30 / 100 km threshold show "Not enough drives yet". The current band is highlighted.
- **Period summary:** the existing hybrid period totals (`HybridPeriodTotals`), plus links to Drives, Charges and Trip A/B.

### Who shows which range

| Surface | Value |
| --- | --- |
| Home, Stats, widget, notification | `RealRange` (hybrid); unchanged for electric cars |
| Voice, Telegram, AI agent, automation range triggers | Unchanged (`lastRangeKm`, `evRangeKm`). Voice will still answer with the car's figure; switching voice is a follow-up the user can ask for. |

### Automate templates

- The **Templates** view lists `starterTemplates()` plus Warm start as cards. **Add** inserts an enabled copy and respects `MAX_RULES` (`AutomationViewModel.kt:1415`). When the limit is reached, it says so.
- New installs no longer get the templates inserted as disabled rules. They set both `templates_inserted` and `templates_tg_report_inserted`, so they don't fall into the pre-3.19 branch (`:1229-1241`). Existing rules are untouched.
- A template is "In your rules" when a rule has its name in any supported language. A disabled match offers **Turn on**. A renamed rule is not matched; that is accepted.
- **Warm start:** triggers `ServiceStart == true` (`kind = "service_start"`) AND `InsideTemp < 6`; actions `主驾座椅加热3档` and `方向盘加热`; `fireOncePerTrip = true`. The Add dialog edits the temperature, the driver seat level (0–5), passenger seat heat and wheel heat. It uses the same start mechanism as the existing Winter start template, which fires once per new app process, within 30 s, with the screen on (`AutomationEngine.kt:73`, `:232-252`).

### Visual system

Tokens come from the mockups:

- **Surfaces:** `#141619`, `#202226`, `#292C31`.
- **Text:** `#F1F2F4`, `#BDC1C7`, `#A4A8AE`.
- **Energy and status:** battery `#82C8AA`, petrol `#FB923C`, warning `#FBBF24`.
- **Spacing:** a 4-unit grid, card radius 28, card padding 32, gaps 24.
- **Type:** 22 minimum, 24 body, 26 label, 30 title, 40 page title, 64 drive value, 176 hero. Numbers use tabular figures.

The mockups are CSS px at 1920 wide. The plan converts them to dp using the head unit's measured density.

## Risks and what we are not doing

- **Live window learning is unproven on the car.** Trip history proves the signals are recorded, and seeding (3b) uses it, but no `DrivingUsageWindow` has ever been stored. Every check in `docs/usage/hybrid-range-validation.md` is still "Not supplied". The plan ships profile confirmation and window diagnostics, then checks on the car that windows are stored, before calling learning done. Until then Home honestly shows "Using your estimates".
- **Warm start depends on the process restarting with the car.** If the head unit keeps BYDMate alive overnight, `service_start` won't fire. The plan checks this on the car. If it fails, adding a car-on trigger becomes a follow-up.
- **Petrol learning is slow.** Petrol windows need 20 km of charge-sustaining driving, so the petrol rate may stay near the user's estimate for weeks. The evidence label shows this.
- **Unverified:** head-unit density, fuel gauge linearity, and the endpoint the car's 116 km counts down to.
- **No HVAC in the model.** Home shows the temperature effect only, not "heater on".
- **Not in this phase:**
  - Speed-matched prediction (phase 2).
  - Regrouping the other Settings sections.
  - Restyling the Drives, Charges and rule editor screens.
  - Route-aware prediction.
  - New translations.
  - The v6.4 auto-update work. It is paused because the update channel must be set up again on the rebuilt Mac mini.
