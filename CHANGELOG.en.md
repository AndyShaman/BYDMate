# Changelog

All notable changes to BYDMate are listed here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/).

Full releases with APK builds: <https://github.com/AndyShaman/BYDMate/releases>.

## [Unreleased]

## [5.3.0] - 2026-12-28

### Added
- Fuel tank capacity in liters for hybrids (DM-i / DM-o): you can enter your tank size from the car manual (20-150 L) in Settings ("Car & Tariffs"). Once set, the Home screen, the Fuel details window, the Car screen, and voice assistant responses show estimated remaining liters and liters to full alongside the percentage, and Floating Widget settings let you choose between percentage and liters. Empty by default and hidden on pure EVs.

### Changed
- On-device speech recognition for all eleven assistant languages: Spanish (replacing the 147 MB Canary 180M model), Polish, Romanian, Ukrainian, Kazakh, Uzbek, Arabic, German, and Turkish now run locally on the head unit via the compact TinyASR model (30-36 MB per language) without sending audio to the cloud. Russian and English stay on GigaAM v4. The eight newly offline languages no longer require an OpenRouter key: the AI assistant now works with Google Direct and custom LLM servers too (existing Spanish Canary 180M installations smoothly switch to TinyASR after download).
- Major runtime speedup and lower memory usage: noticeably lower RAM footprint and faster cold start, instant voice button response and offline command loading, smooth map playback and scrubbing on long trips, streaming backup and restore without out-of-memory errors on large databases, faster tariff recalculation, charts, automations, and trip import, fewer unnecessary flash writes, and more resilient handling of slow connections, disconnects, and voice-agent failover.
- BYDMate license switched from PolyForm Noncommercial 1.0.0 to GNU GPL v3 (GPL-3.0-or-later).

### Fixed
- Trips chart: switching the chart metric (consumption / cost / distance) no longer shows bars from the previous metric under the new unit while recalculating (PR #607, thanks @stevenwsg).

## [5.2.1] - 2026-12-26

### Added
- Organic Maps and Maps.me navigation: the voice assistant and Automations can now build routes and search places in Organic Maps or Maps.me, with clear fallback prompts when a chosen navigator is not installed (PR #600, thanks @goghAta).
- Added the Denza N9 silhouette to the Home screen appearance presets (#602).

### Changed
- Home and Car screens visual polish: softer translucent cards, sculpted SOC ring, capsule period chips and navigation rail highlight, recessed gauge wells and trip chart card, and sculpted tyre tiles.
- TRIP 1 and TRIP 2 counters on the Home screen now reset immediately on long-press without a confirmation dialog.
- Performance improvements for weaker head units (including DiLink 3.0 on Android 10): faster cold start, much lower database and background work on Home, Trips, and the floating widget, batched vehicle polling, and priority for driver commands over background polling.

### Fixed
- Telemetry webhook: a sample the server did not accept is no longer dropped - it stays in a queue of up to 1000 samples and catches up oldest-first in batches after the next accepted sample, without stalling live telemetry or ABRP. Can be disabled in webhook settings via "Send archived samples if the connection was lost" (PR #599, thanks @BASM).
- Hybrid diagnostics: recorded logs now include engine coolant temperature candidate readings to help verify hybrid models (#587).

## [5.2.0] - 2026-12-23

### Added
- "Only if" constraints in Automations: instant events (BYDMate startup, power off, steering-wheel button, internet available, charging finished, one-time schedule) can now be paired with state checks (car parameters, internet, Bluetooth, place, time window) using All or Any logic. Live state badges show current readings right in the editor, and existing rules offer a one-tap move into "Only if" (#551).
- Hold time, wait-for-condition, and voice assistant: car parameter triggers can require a condition to hold for up to 10 minutes before firing, and action sequences gain a "Wait for condition" step with a timeout of up to 5 minutes and Stop or Continue fallback. The voice assistant can now build these rules as well, including picking paired Bluetooth devices by name (#551).
- Battery cells on DiLink 3.0 and 4.0 (Android 10): the live per-cell voltage and temperature window and automatic daily captures now work on DiLink 3.0 and 4.0 head units as well, adapting to the slower stream rate; DiLink 5.0 behavior is unchanged (PR #590, #589, #581, thanks @BlaCatRUz and @bolatbekb).

### Changed
- Existing rule triggering: rules using "Any" (OR) logic now fire when each individual condition turns true, and a state that is already true when a sensor first reports is remembered without false firing (#551).

### Fixed
- AC/DC charging classification: strong regenerative braking while driving is no longer counted as charging power and no longer misclassifies the next home AC session as DC (PR #583, thanks @stevenwsg).
- Deleting a charging session: under the weighted-average charge pricing rule, trips after the deleted session are now re-priced right away, matching the edit flow (PR #582, thanks @stevenwsg).
- Rule sharing and diagnostics: exported rule files omit Bluetooth device addresses, incomplete imported rules stay locked off until missing fields are filled in, and recorded logs now include battery cell stream and capture entries (#551, PR #590).

## [5.1.1] - 2026-12-19

### Added
- Selectable floating widget theme: next to the existing "Classic" look (still the default) there is now "Calm", a translucent card without the colored frame, where a low SOC or weak 12V colors the number itself (PR #570, #567, thanks @morphal).

### Fixed
- Log-recording and Telegram-bot hints in Settings now point to the current "Data & Services" section (PR #571, #555, thanks @stevenwsg).
- Split screen: apps that open an auxiliary window on a secondary display (such as automotive builds of Google Maps) no longer falsely trigger the replacement app picker over a live split.
- Blind-spot camera on Leopard 8 and other cars with native surround-view cameras no longer restarts the system camera stack or triggers a driver-monitoring fault; added protection against repeated camera failures (#552).
- Hybrids (DM-i / DM-o): fixed missing fuel consumption on trips that start in EV mode with zero fuel consumption and later switch to the engine (#492).
- Voice assistant: turning off the screen now works while moving, without a speed restriction, matching the stock button.
- Wiper service position: if the car refuses to raise the wipers while auto wipers are enabled, the app now suggests turning off auto wipers and trying again.
- Custom car photo: on both the Home screen and the Year-in-Review card the photo now fits centered without cropping the edges or roof (#545).

## [5.1.0] - 2026-12-18

### Added
- Battery Cells screen: opens by tapping the battery card or cells block on the Car screen. Shows live voltage for every cell (including packs over 255 cells such as BYD Han) and battery temperature sensors; strictly read-only and automatically stops polling when the app goes to the background. Tapping any cell shows its trend across recent snapshots.
- Daily cell dynamics: automatically captures up to two short snapshots per day while parked and not charging (cold and warmed up) plus a snapshot on closing the cells window, highlighting persistently lagging cells.
- 12V battery trend on the Charges tab next to SoH: plots daily minimum 12V voltage with spike filtering and adds an early analytics alert when drops below 12.5 V repeat across several days.
- Cluster projection on DiLink 3.0 (Android 10, e.g. BYD Han EV 2023): automatically requests cluster display creation on firmwares where it does not exist at boot; behavior on all other cars is unchanged (PR #543, #215, thanks @BlaCatRUz).
- Added the BYD Seal 06 GT silhouette to the Home screen appearance presets (#565).
- Floating widget: text and numbers scale down symmetrically when resizing the widget smaller so long TRIP figures no longer wrap across lines.

### Fixed
- ADB recovery on Leopard 8 and firmwares with 7-day wireless debugging key expiry: disabled automatic key expiry and surfaced a clear message when the head unit rejects the key (#568).
- Tyres card on the Car screen no longer disappears when the car rejects tyre pressure sensors: wheel tiles stay visible with dashes and show a clickable link to the sensor faults in Diagnostics (#561).
- Charges list: manually added DC sessions now display the DC badge instead of AC (PR #564, #562, thanks @stevenwsg).
- Hybrids (DM-i / DM-o): fixed rear motor and inverter temperature readings on newer firmwares, cleared false 1 rpm idle readings, and filtered the 128 kWh remaining-energy placeholder (#536).

## [5.0.1] - 2026-12-13

### Added
- Tyre pressure sensor ID writing unlocked for six more verified BYD models: Yuan Plus 2025, Song Plus EV 2025, Sea Lion 05 EV 2025, SeaLion 06 EV, Denza N7, and Yuan Up 2025 (#461, #481, #514, #517, #524, #538).
- Smarter range estimate with no extra settings: the app auto-calibrates effective usable battery capacity from recent metered trips (accounting for battery SoH and winter LFP drop) and calculates baseline consumption over the last 150-200 km including idling and ambient temperature (#535).
- Offline voice commands for wiper service position in Russian, English, and Spanish ("raise wipers into service position", "park wipers", and variants) (#527).
- Added a short recommended aspect-ratio hint (1:1 or 4:5) next to the custom car photo picker in Settings.

### Fixed
- Tyre pressures: cars with PSI and bar clusters no longer show inflated readings because the primary tyre module is queried first; on DiLink 150, when a wheel reading becomes corrupted, the app surgically switches that wheel to the cluster reading (#539, #513).
- Helper status after ADB recovery: the "Helper failed to start" banner no longer sticks after the daemon comes back up, and cancelling a check no longer leaves a stale debugging prompt state (#544).
- Wiper service park: returning already raised wipers to rest now works on DiLink 3.0 firmwares where the support flag drops while the wipers are raised (#527).
- Door locks on Tang DM (DiLink 3.0): lock and unlock now use the address confirmed by the car's own firmware catalog (#531).
- Front trunk safety: opening now requires Park (P) at zero speed, with a final check right before sending the command to the car (the same last-instant check now protects rear trunk opening as well).
- Consumption, trip, and charge accounting: rolling consumption no longer clips in slow city traffic; trips with missing distance or energy no longer skew averages; resetting TRIP 1 or TRIP 2 mid-session across ACC pauses preserves post-reset distance, energy, and time; editing a saved charge's tariff or meter no longer overwrites car-measured kWh with a percent estimate (#535).
- Voice assistant: battery state and route range estimates no longer apply SoH twice and now account for outside temperature so voice answers match the screen.
- Home screen silhouette auto-detection: added confirmed codes for Song Plus, Yuan Plus, Yuan Up, and Tang DM, and removed mismatched silhouettes for Sea Lion 05 EV and Denza N7.
- Fixed an untranslated section label in the Belarusian localization.

## [5.0.0] - 2026-12-11

### Added
- Light and Dark themes with automatic Day/Night switching driven by car display settings and headlight signals (with smooth hysteresis so tunnels do not cause flicker). Every screen, dialog, floating widget, assistant pill, and overlay notification follows the active theme.
- Home screen car backdrop: 18 monochrome BYD silhouettes with automatic model detection, manual preset picker, or a custom car photo from local storage.
- Adaptive left vertical navigation rail with 6 tabs (Home, Car, Trips, Charges, Automations, Settings), live interactive Dashboard cards, and safer TRIP 1 / TRIP 2 counter reset.
- Reorganized Settings with 7 sections (Status & Monitor, Appearance, Car & Tariffs, Assistant, Screens & Widget, Data & Services, Help & About) and instant search across settings.
- Status & Monitor section: compact service readiness traffic light (tracking, vehicle data, ADB, autostart, widget, accessibility, and notifications), strictly read-only head-unit resource monitor (CPU, temperature, memory, storage space, and up to 40 processes sortable by tapping the CPU / RAM column headers, never stopping or killing apps), PII-free support summary copy, and one-time Wi-Fi QR download for the latest recorded log file.
- QR transfer from a phone for integration tokens and keys (Telegram bot, ABRP, telemetry webhook), matching the assistant key flow.
- Three floating widget visibility modes: Everywhere, Hide in selected (blacklist), or Only in selected (whitelist, with an optional Show on home screen toggle), plus live preview while configuring and inclusion in settings presets.
- Built-in offline User Guide and What's New reader inside Settings -> Help & About with full-text search, deep links into matching settings sections, and a quiet update badge after upgrading.
- Voice assistant: media playback control (play, pause, next, previous track, and what is currently playing).
- Voice assistant: extended vehicle state (charging power and status, HV voltage and current, remaining battery energy, front trunk state, tyre pressure in the user's chosen unit bar/psi, and lifetime fuel counter on hybrids).
- Voice assistant: strictly read-only car health summary (service interval countdown, cluster warnings, last saved module fault scan, TPMS sensor battery and signal state, HV insulation, full-charge and calibration ages, motor and inverter temperatures, and on-demand PM2.5 air quality). The assistant never starts scans, erases fault codes, or writes sensor IDs.
- Voice assistant: recent trips with hybrid fuel details, TRIP 1 / TRIP 2 counters, active tariff periods, local insight takeaways inside the stats summary, and last run status for each automation rule.
- Voice assistant: switch app theme (auto, dark, light), check app service status and read-only head-unit load, search the offline User Guide, and answer what changed in app versions on demand.
- Voice assistant: slotted driver memory and same-day conversation recall, push-to-talk barge-in to interrupt a reply, vehicle passport context, and full 11-language coverage.
- Thank you to everyone who drove through 2026 with BYDMate! Wishing you happy upcoming holidays, Merry Christmas and a Happy New Year - good luck, good fortune and safe roads ahead. A small holiday gift is hidden inside this update - no spoilers, attentive drivers will spot it themselves, and the most active ones will find one more surprise inside )

### Changed
- Reduced voice assistant tool schema size by more than half for faster responses and lower token usage.
- Shortened the Russian sidebar label for the Automation tab from "Автоматизация" to "Сценарии" so all 6 tabs fit cleanly on screen, removed redundant top screen headers, and moved Settings search into the top of the left sidebar column.
- Made the Car tab more compact: help hints open by tapping anywhere on the row instead of separate icon boxes.
- By popular request, added a convenient way to support the project with international cards via Lava.top (worldwide $/€ cards, Apple Pay, PayPal, plus RU cards and SBP), with a dedicated Support item in Settings.
- Expanded diagnostic log headers with theme, backdrop, widget mode, and service readiness summaries for faster troubleshooting.

### Fixed
- Cold-boot ADB recovery on DiLink 5.0 (firmware 2606 and newer): write cooldown resets across cold reboots, bind and retry timers use monotonic clocks immune to NTP/GPS clock jumps, wireless debugging dialog auto-allow scans across all displays, and local offline Wi-Fi triggers recovery even without internet.
- Voice assistant: enabled 400 ms speech pre-roll on all Android versions so the first syllable is not clipped, hardened noise-flush handling to prevent recognition crashes, preserved coordinates across follow-up turns ("drive to the second one"), stabilized navigator launch from split screen, and fixed rapid double-press PTT lockups.
- Per-wheel tyre pressures now prefer the Instrument module on DiLink 150 firmwares that expose them to avoid corrupted shared readings, and short trip dates follow the selected app language order (PR #518, #513).
- Fixed Light/Dark theme switching in release builds and DiLink system bar insets across screens.
- Improved hybrid vehicle handling across voice tools and consistent 11-language voice prompts and safety confirmations.
- Hardened prompt prefix stability across turns and automation edits for reliable prompt caching.

## [4.7.1] - 2026-12-04

### Added
- Tyre sensors on cars where sensor ID writing is locked: added a "Check access" button. It asks the tyre module once whether it permits writing, without writing anything; works only in P. The answer appears on screen and is recorded in "Record logs", so we can determine whether writing can be unlocked on other models (#461, #465, #474, #481).
- Automation and voice assistant: "Wipers: service position" and "Wipers: return to rest". Raising the wipers works only in P while the car is stopped; on cars without this function the action reports that it is unavailable.
- Built-in rule template "Wipers on power-off" (disabled by default): when the car is turned off and the outside temperature is below 0 °C, the wipers move to the service position so they do not freeze to the windshield. Fires only in P. Enable it on the Automation tab.
- Live telemetry webhook: payload now includes the 12V battery voltage as `aux_voltage` in volts.

### Fixed
- Hybrids: when there were no electric trips during the week, the Dashboard advice card no longer shows "Consumption ▼100%" and "Average 0.0 kWh/100"; instead it states that weekly consumption has not been calculated (#511).
- Voice settings: the caption under online voices no longer starts with "No network:" and no longer reads as a connectivity error. It now says: "If there is no internet, the reply will be spoken with an offline voice."
- Restore ADB after reboot: if the accessibility service that automatically taps "Allow" on the wireless debugging prompt did not come back up after boot, the app now re-enables it itself instead of waiting for ADB to recover. Previously the dialog had to be confirmed manually on affected cars (#440).

## [4.7.0] - 2026-12-03

### Added
- Spanish interface language (PR #500, thanks to `@kolmant`).
- Offline Spanish support for the voice assistant (PR #499, thanks to `@kolmant`): the local Canary 180M speech recognition model downloads only when Spanish is selected, with a built-in dictionary of vehicle commands and questions, plus Mark and Sofia voices with bundled audio previews.
- Settings → Service & Data → "Settings preset": save and apply a safe `bydmate_setup_*.json` file from the Download folder. The preset covers 9 areas: appearance and units, battery and consumption thresholds, widget, cluster, HUD, blind-spot camera, split screen, vehicle system and navigator, and assistant behavior. Keys, tokens, places, trips, tariffs, battery capacity, steering-wheel key codes, and auto-backup settings are excluded. Before applying, the app shows a diff summary and warnings (missing apps, permissions, reboot required, or assistant language change).
- Telegram report: the Trip, TRIP 1, and TRIP 2 blocks now show the average outside temperature across recorded trips (including the current trip) when data is available (#392).
- Telegram report: added a "Sentry mode" field showing whether sentry mode is active (when the car exposes this flag; off by default, enabled in report settings and in the rule action).

### Fixed
- Voice assistant popup (command confirmation, "Running", refusal, "Didn't understand", and built-in error reasons) is now shown in the chosen assistant language for all 11 languages.
- Increased the read timeout when downloading speech recognition and TTS voice models to 60 seconds so large files fail less often on slow connections.
- Added an "Energy" category to the automation action picker: battery preheating on/off commands are now available directly in the picker.
- Test run of a single command in the rule editor (green arrow button) now blocks opening windows and the sunroof when vehicle speed data is unavailable.
- On cars where only the "Extended" cluster output mode works, turning cluster projection off now resets the system `enable_freeform_support` flag (when split screen is off), and also applies the reset on the next startup if the helper daemon was unavailable at toggle time.
- Fixed the "Check for updates" toggle description in all languages: the check runs immediately on open rather than after 30 seconds.

## [4.6.0] - 2026-11-29

### Added
- Assistant setup wizard: Settings → Assistant → "Set up again", plus a "Set up assistant" button at the end of the first-launch welcome flow. Walks step by step through mode (car commands offline or smart assistant), connection, API key, voice with preview, speech recognition, steering-wheel button, and a test phrase.
- Send API keys from a phone: scan the QR code while the phone is on the same Wi-Fi network to open a page and paste the key. In the car you can paste or type the key directly. Keys are verified before saving: if invalid, the reason is shown on both screens and the key is not saved; if verification cannot run (for example offline), the key is saved with the reason so you can re-check later. Exa and MiniMax keys are saved without verification.
- "Google direct" connection with a free daily quota. Availability depends on country: where Google blocks access, the key will not connect.
- Each connection now displays whether the key works and when it was last verified.
- Currency picker matching the automation style, plus "Custom currency" where you enter the display symbol. Also available in the welcome flow.
- Downloaded offline voices can now be deleted with a button next to "Preview".
- Saved OpenRouter and Google direct keys can be removed with a "Delete key" button, matching Exa and MiniMax.
- Seed online voice via OpenRouter: on the Voice page you can pick from Russian voices of the chosen gender and preview each one.
- Gemini online voice: on the Voice page all 30 voices of the chosen gender are available with preview; Charon and Kore remain the defaults.
- "Preview" plays a bundled voice sample immediately without internet and before downloading for all offline voices in their supported languages, and for Gemini and Seed in Russian. Other online voices synthesize the sample live and require internet and a key.
- The assistant speaks ten languages: Russian, English, Polish, Romanian, Ukrainian, Kazakh, Uzbek, Arabic, German, and Turkish. The language is chosen in the first wizard step or via the "Language" tile under Assistant (Russian by default), independent of the app UI language.
- Russian and English work offline: a single 153 MB recognition model handles both languages on the head unit, downloaded once. Frequent car commands in English also run offline via their own phrase list ("open the driver's window and close the sunroof").
- The other eight languages work online with an OpenRouter key: spoken phrases are transcribed via OpenRouter and handled by the same agent. Polish, Romanian, German, Turkish, and Arabic transcribe in about 1.5 seconds; Ukrainian, Kazakh, and Uzbek use a more accurate model taking about 3 seconds. No large recognition model is downloaded for these languages, only the 2 MB speech detector. If cloud transcription fails, an error tone plays and the conversation continues. For online languages the wizard selects Smart Assistant and OpenRouter automatically, the key step cannot be skipped, and Smart Assistant stays enabled in settings.
- Voices are filtered by the assistant language: Mark and Sofia speak all languages except Kazakh and Uzbek; Gemini voices speak all ten; Pavel and Olena (Seed) work across other languages; MiniMax is Russian-only. Switching language picks a matching voice automatically, and "Preview" plays a sample in that language.
- The "Assistant language" page shows what is missing for the selected language (recognition model, speech detector, OpenRouter key, or voice), with an action button for each item.
- The test phrase at the end of the wizard is shown in the chosen assistant language.
- "Track on the cluster" now displays album artwork when provided by the media player, with no internet required; tracks without cover art keep the stock note icon. Works under the same toggle; cars that do not support cover art keep showing title and artist as before (#425).

### Changed
- The "Voice Agent" settings section is now called "Assistant": a status card and Connection / Voice / Button tiles sit at the top, with personality, name, and memory below. LLM connections and the Exa key moved here from Integrations; advanced options (model test, debug chat, voice log, disable stock assistant) moved under "More".
- Voices are grouped by a "Male / Female" switch.
- Ruslan and Irina are labeled in Russian in Russian UI.
- Russian speech recognition now uses the new GigaAM v4 model shared with English: fewer errors on live commands and a smaller download (153 MB instead of 226 MB). Existing users download the new model automatically on the next assistant trigger while keeping the old model active until the download finishes, after which the old file is removed.
- Mark and Sofia speak Russian more clearly: text is passed directly without inserted stress marks.
- Updated the "Dmitri" offline voice to a newer build (21 MB), auto-downloaded on next assistant use while the previous voice continues speaking.
- Removed the z.ai connection. If a z.ai key was saved and "Custom connection" is empty, the key is migrated there automatically; if Custom connection is already configured, the old z.ai key is removed.
- Removed call-contact-by-name and contacts permission because DiLink head-unit contacts were never readable. Also removed "Custom command phrases" (use voice-phrase triggers in Automation instead).
- When no model is chosen for OpenRouter or Google direct, the assistant defaults to Gemini 3.5 Flash Lite. In the OpenRouter model picker, Gemini 3.5 Flash Lite (fast, default) and Gemini 4 Hydrogen (smarter) appear at the top. Custom connections specify the model manually.
- After completing a vehicle command, the assistant replies "Done" immediately without a second LLM round-trip, making responses faster. Questions still get full replies from the model.
- Custom voice phrases in Automation now match reliably across languages: Turkish dotted İ, apostrophes, Arabic diacritics, and Arabic-Indic digits no longer break matching.
- Removed interrupt-by-name: saying the agent's name no longer cuts off its reply, though a leading wake name is still stripped from commands. Press the steering-wheel button again to stop a reply.

### Fixed
- Parked cars with sentry mode enabled on Android 12 (DiLink 5.0): when sentry mode wakes the head unit while the car is locked, BYDMate no longer mistakes it for the car starting. Rules using the "BYDMate startup" trigger (such as "Winter start") no longer fire, and the app no longer keeps the head unit awake until the driver returns. The same applies after background head-unit reboots while parked. Genuine starts, including remote preheating, work as before (#493).
- In online assistant languages, the assistant now filters echo of its own voice reply just like in Russian and English, even when cloud transcription takes longer.

## [4.5.1] - 2026-11-27

### Added
- Automation: "Cruise control active" trigger in the Driving section. Fires when adaptive cruise or lane assist (ACC, ICC, NOA) is active. Verified on Tang L and Leopard 3 logs (#383).
- Automation and voice assistant: "Steering wheel heating: level" action. On cars with multi-step heating (3 or 5 levels) it turns heating on and sets the chosen level, and the editor displays the exact number of levels reported by the car. On cars without level selection the app reports that clearly (#408).
- Automation: "Bluetooth: device connected" and "Bluetooth: device disconnected" triggers. Pick a paired device (such as your phone) and fire a rule when it connects or disconnects. Uses standard Bluetooth permission granted at install time. When sharing a rule, the paired device is stripped so the recipient chooses their own (#486).
- Automation: "Media: play / pause" toggle action.
- Automation: steering-wheel button double-press trigger. In the "Steering-wheel button" trigger you can select double-press so one button can drive two rules. Buttons without a double-press rule behave with zero delay as before; when a double-press rule is configured, single-press waits under half a second to detect a second tap. Shared double-press rules require BYDMate 4.5.1 or newer (#451).
- Currencies: Brazilian real (R$) and Indonesian rupiah (Rp) (#485).
- Tyre pressure on the Car screen and in the Tyre sensors window can now be displayed in psi: Settings → Units and currency → Tyre pressure.
- Live telemetry webhook: hybrid payload now includes fuel data (tank level, fuel range, litres, electric range, engine and battery mileage, engine RPM). ABRP payload is unchanged (#459).
- Telegram report: added an optional "Battery energy counter" field showing lifetime kWh throughput (off by default) (#450).
- Diagnostics on DiLink 3 and 4: on firmware using the legacy diagnostic service, "Scan", "ECU firmware", and reading tyre sensor IDs now work. Erasing fault codes and writing tyre sensor IDs remain disabled on those firmwares, and the UI notes read-only support. Yuan Plus body module codes are now labeled "Body" like on Leopard 3 (thanks to matiidenys, PR #475).
- Tyre sensors: ID writing is now enabled for Song L EV 2025 after confirming its tyre module response. Other models keep the same safety check and allow writing only when the module matches Leopard 3.

### Fixed
- Parked cars on Android 12 (DiLink 5.0): when the head unit reboots on its own while the car is locked, BYDMate no longer starts while the screen is dark, and shuts down when the screen turns off if it started with the screen lit. Previously the app launched after every silent reboot and kept the head unit awake overnight.
- Automation: renamed "Auto AC" to "Turn climate on" to match what it actually does; automatic climate mode uses the separate "Climate: auto mode" action (#453).
- BYDMate helper daemon now restarts automatically as soon as wireless debugging comes back up on its own, eliminating up to 2.5-minute delays (#491).
- Android 14 (UI7): BYDMate helper now finds the app when installed under a secondary Android user and grants its permissions (#472).
- Projection to cluster on Android 13: fixed lookup of the required system call so cluster projection works again (#483).
- Projection to cluster: on cars whose cluster cannot display projected apps, BYDMate now reports this instead of staying silent (#478).
- Car screen on Song Plus EV 2025 and similar models: battery power and current no longer stay at 0; the app now reads the alternate current encoding used by these firmwares (#429).
- Car screen: if a car has no rear motor, the app remembers this and stops showing bogus rear motor and inverter temperatures on every launch (#403).
- Automation: consecutive climate commands inside one rule are now spaced 0.15 s apart so the climate module does not drop commands such as temperature changes (#457).
- Two-level front seat heating (on cars using the fallback seat channel): level 3 now engages high heat instead of doing nothing, and toggle actions now read the actual heating state so they can turn it off (#441).
- Blind-spot cameras on a fresh install: the app now grants the "Display over other apps" permission automatically via the helper daemon, or opens the system permission screen if the helper is unavailable (#476).
- On firmwares lacking the "Display over other apps" system settings screen, tapping the permission button no longer crashes the app and shows a clear message instead (#454).
- Log recording: if a recorded log was already auto-sent to Telegram, the "Send to Telegram" button is no longer shown for that file so it is not sent twice (#417).
- Steering-wheel button learning: while the learning dialog is open, pressing a button no longer triggers an existing rule bound to it. For track skip buttons, the dialog now warns that stock track switching will still fire because firmware handles it first (#455).
- Hybrid trips: day and month summary rows containing petrol trips now show both kWh/100 and l/100 instead of dropping kWh/100 (#458).
- Tyre sensors window on firmware without a diagnostic service now reports unavailability clearly, matching "Scan", instead of asking to retry.
- Tyre sensors window: an unassigned wheel position now displays "sensor not registered" instead of ID FFFFFFFF with battery "OK" (#460).
- Tyre sensors window: the on-screen keyboard no longer covers the bottom sensor ID input field; the dialog now scrolls.
- Split screen on Android 10 (DiLink 3 and 4): when the BYD split command does not split the screen, the app falls back to native Android split screen via the helper daemon (based on PR #444, thanks to Dmitrijsmok) (#385).
- Blind-spot cameras: when the camera window remains black, "Record logs" now captures extra camera diagnostics to help trace the cause (#409).

## [4.5.0] - 2026-11-20

### Added
- Tyre sensors (experimental): tap the car graphic with tyre pressures on the Car screen. The window shows each sensor's ID, pressure, temperature, and sensor battery state. You can store two sets ("Winter" and "Summer") and write the chosen set into the car after swapping wheels without a service visit. Drag a wheel tile onto another after a rotation, or long-press a wheel to replace a single sensor. Writing works only in P, requires two confirmations, and provides a "Restore previous" button. Verified on Leopard 3; on other cars writing is enabled only when the tyre module responds identically. Thanks to Alexander ("Кит на море") and Vadim for making this possible.
- ECU firmware: new row in the Diagnostics card. Tapping "Check now" in P reads firmware versions and dates of all modules and highlights any that changed since the previous check. Read-only, with optional send to Telegram. After a head-unit update, the card shows a prompt to check module firmware.
- Module fault codes: scans 38 modules instead of 18, and erasing is supported on all of them. A full scan takes up to 3 minutes.
- Georgian lari (GEL, ₾) added to currencies: Settings → App → Units and currency.

### Fixed
- Telegram report: TRIP 1 and TRIP 2 now display distance with one decimal place, matching the widget (#452).

## [4.4.2] - 2026-11-19

### Added
- Record logs: now captures cruise control and lane-keeping signals (ADAS mode, cruise state, navigation pilot) to support adding an ICC active rule trigger (#383).
- Offline voice commands: "open front trunk" and "close front trunk". The front trunk opens only while the car is stopped; "open trunk" still opens the rear trunk.
- Automation: new "Back" and "Home" actions under System ("Back" triggers the system Back button; "Home" opens the car's home screen). The voice assistant can also trigger "Back" and add it to rules.
- Currency: added Azerbaijani manat (₼) in Settings and the first-launch wizard.
- Dashboard: TRIP 1 and TRIP 2 cards now show distance to one decimal place, matching the details dialog.
- Record logs: captures additional battery current signals to identify the right source on models where the Car screen reports 0 W battery power (#429).
- Record logs: captures blind-spot camera frame brightness one second after opening to diagnose black camera windows (#409, #397).

### Fixed
- Power-off Telegram report: the first line now includes the date (for example, "BYDMate: car turned off 14.11 at 18:42") so delayed messages still show which day the car stopped (#413).
- Car screen, "Full cycles": the count no longer drops to 1 after the car sleeps; the app retains the last battery energy counter until the car reports a fresh reading. The Charges screen uses the same logic.
- Voice assistant: now knows how to raise, lower, and enable auto mode for the electric spoiler, and how to put those actions into rules (#383).
- Offline voice commands: added short phrases to raise, lower, and turn on auto mode for the spoiler (#383).
- Voice assistant: can now turn the rear logo light on and off, matching Automation.
- Automation: when a command was sent to the car but the result could not be read back, the step now reports "Car did not confirm the command" instead of "Command did not reach the car" (for steering-wheel and rear seat heating, HUD, battery preheating, and spoiler).
- Voice assistant: if an online voice fails to respond, the reply falls back to the local voice and displays the reason on screen instead of staying silent. If OpenRouter rejects the request due to account privacy settings, the message explains why and points to the settings URL. Failure reasons are also logged.
- Voice commands at highway speed: tire and wind noise no longer hold the microphone open indefinitely; in a noisy cabin the phrase ends once volume returns to the ambient floor, while quiet cabins behave as before (thanks to Dmitrijsmok, PR #436).
- Speech recognition model is no longer deleted and re-downloaded on its own when DiLink 3/4 restarts the app during initial model loading; files are removed only when genuinely corrupted, and pressing the voice button during loading no longer says "Voice model not loaded" (thanks to Dmitrijsmok, PR #436).
- Legacy firmwares where vehicle telemetry was missing (such as Yuan Pro 2022 on DiLink 3.0): the app now locates the right signals and displays SOC, mileage, speed, and other live values (#443).
- Car screen: a motor the car does not have now shows dashes instead of bogus temperatures (#426).

## [4.4.1] - 2026-11-14

### Added
- Automation: new "Spoiler: raise", "Spoiler: lower", and "Spoiler: automatic mode on" actions for cars with an electric spoiler (Song L and others) (#383). Lowering and enabling automatic mode work only while moving—on a parked car with the spoiler raised, the app refuses to lower it, matching BYD's built-in voice assistant. Commands are also declined whenever the car forbids movement or on cars without a spoiler.
- Car screen, "Battery · now" card: shows minimum and maximum battery temperatures next to the average when the car reports them, e.g. "23°C (21…25)".

### Fixed
- TRIP 1 and TRIP 2 with auto-reset after charging: when arriving at a charger without powering off the car, resetting the counter no longer adds the pre-charge trip distance and duration back in (affected models where the charging gun signal is not reported, such as Song).
- Car screen: updated the "power" hint in the "Motors and inverters" card to explain accurately that it shows total vehicle power (negative while charging).
- Trips recorded directly by the app (Song, Atto, and other models without BYD's energydata trip log): a 12V reset can no longer record impossible energy values like 54,300 kWh that skewed weekly totals and consumption chips; existing affected trips are repaired automatically on first launch (#428).

## [4.4.0] - 2026-11-13

### Added
- Telegram report: added a "Battery temperature" option showing average battery temperature on its own line, plus min and max when reported (#414).
- Blind-spot cameras: added a "Hide camera after" slider from 5 to 60 seconds ("no limit" by default). When a turn signal stays on for a long time, the camera and warning frame leave the screen after the timeout and return on the next turn signal.
- Offline voice commands: "drive home", "route to work", "open navigator", and similar phrases now work without the AI agent. Routes go to the BYDMate "Home" or "Work" place, or fall back to the navigator's saved Home/Work address (#416).
- Blind-spot cameras: logs first-frame brightness and firmware camera descriptors on cars where the camera window stays black; unaffected cars behave identically (#409, #397).

### Fixed
- Telegram reports: queued offline reports now deliver in order—power-off reports first, then other reports from oldest to newest (other reports wait up to 5 minutes for power-off reports) (#413).
- Voice assistant: migrated the Gemini online voice to the `gemini-3.8-flash-tts` model before Google retires the previous model on November 17, 2026 (#423).
- Restore ADB after reboot: the app now tries re-enabling standard ADB first without any dialog. If the "Allow wireless debugging" prompt appears, the app taps it automatically only when the prompt matches the car's current Wi-Fi network; when geolocation is off and the network address is hidden, the dialog is matched by text so geolocation is not required (#368).
- Car screen: moved the "power" row from "Battery · now" to "Motors and inverters" since it represents motor power rather than battery power.
- Battery temperature color: cold battery temperature on the Dashboard no longer turns the reading and frame red; below 5 °C and above 45 °C are yellow, and red is reserved for overheating above 50 °C. The Car screen now uses the same color scale.
- Hybrids: engine charging of the battery while driving is no longer logged as a charging session (#426).
- Hybrids: trips no longer lose their kWh figure if the car stops reporting the energy counter right at power-off (#426).
- Hybrids on older firmware (such as Tang DM 2021): the app now detects fuel signals and identifies the car as a hybrid instead of an EV (#394).
- Split screen on Android 10 and 11 (DiLink 3 and 4): the app attempts to split the screen again instead of immediately refusing, and reports honestly when the firmware does not split it instead of saying "Done" (#385).
- Hazard lights: if the car accepts the command without actually turning hazards on, the rule step now reports "Car did not perform the command" instead of success. Added a tip under "Hazard lights: on" explaining how to turn them off and build a reverse-gear rule (#412).
- Windows half-open and vent commands: on firmwares without percentage window positioning, the app now sends standard window commands and remembers this capability instead of failing with "Command did not reach the car" (#417).

## [4.3.2] - 2026-11-12

### Added
- Automation: the "Wait" action between commands now accepts seconds, minutes, or hours up to 24 h (previously capped at 1 minute). While a rule is waiting, its trigger does not launch a second run, while widget, steering-wheel button, and voice triggers still work.
- Renamed the "Tech" tab to "Car" with a car icon, and gave the Trips tab a route icon.
- Unified warning colors across all screens: 12V battery turns yellow below 12.5 V and red below 12.0 V; traction battery SOC turns yellow below 20% and red below 10%.

### Fixed
- Automation import: one-time schedule triggers in the preview dialog now read in plain language (e.g. "tomorrow at 08:00, once") instead of raw ISO timestamps.
- Split screen 1/3 + 2/3: when cluster projection is set to "Factory", split screen no longer keeps asking for a reboot after every head-unit restart because the app stopped resetting the window-mode flag on startup.
- Automation: geofence "enter place" no longer fires when starting the car already inside the place, and "leave place" no longer fires when starting outside. Inside/outside state now persists across restarts (#418).
- Restore ADB: the "Allow wireless debugging" dialog no longer stacks repeatedly every 15 seconds while waiting for confirmation.
- "BYD cloud over Wi-Fi": on unsupported firmwares (DiLink 3 and 4), after the first attempt the row clearly states it is unavailable on this firmware and disables re-enabling (#330).
- Projection to cluster: on cars that support only "Extended" mode (DiLink 4.0), the settings row now says "Only 'Extended' works on this car" instead of showing "Factory" selected (#194).
- "Restore ADB after reboot": updated the description to clarify which firmwares need it, removed the promise that the dialog is always tapped automatically, and replaced the disabled toggle on Android 10 with "Not available on Android 10".
- Settings → Display: clearer labels and help text for "Auto-switch the cluster", "Cluster output mode", "Full cluster screen", "Steering wheel volume knob", and a top hint in the HUD card pointing to "HUD check".
- Automation: unified the wait-action label as "Wait" across editor, rule summary, and import preview, keeping "Cooldown" distinct.
- Hybrid Telegram report: shortened the fuel line to "Fuel: 7.6 l, avg 1.8 l/100 km", averaged across all trips with fuel data including electric driving.
- Car screen: renamed the Ah row to "Current battery capacity" so it is not confused with the rated capacity setting (#402).
- 12V battery advice now displays voltage to two decimal places so 12.45 V no longer reads "currently 12.5 V, below 12.5 V".

## [4.3.1] - 2026-11-06

### Added
- Automation: "Rear logo light: on" and "off" actions. Verified on Leopard 3 (#383).

### Fixed
- Automation import now validates rules with the same checks as the editor (invalid parameters, commands, schedules, wait duration, or more than 20 actions are flagged by number and rejected instead of silently failing later). Weekday values outside 1..7 are no longer treated as every day.
- Automation import now also scans subfolders of Download, such as Download/Telegram.
- Car screen: renamed "available battery power" to "battery capacity" in Ah to match diagnostic scanners; the voice assistant also uses the right name (#402).
- Car screen: inverter temperature of 30 °C now displays as a dash since the car does not report below 30 °C (#403).
- Trip details window now opens full-screen with nearly double the map height, the Close button at the top-left closer to the driver, and Play / Speed-Consumption / Segment controls in the header bar.

## [4.3.0] - 2026-11-05

### Added
- Moved the "Car" tab (then "Tech") to the bottom navigation bar as the second tab; tapping the Dashboard battery card still opens it as well.
- Offline voice commands for climate airflow direction: face, feet, face and feet, feet and windshield, and windshield ("turn on windshield defrost" still toggles the defrost button). Verified on Leopard 3 (#334).
- Trip details window: drag your finger along the chart under the map to scrub the trip position with live speed and battery-based consumption. Includes a Speed/Consumption color toggle, elevation, segment selection with its own stats, a Play button, and a direction arrow. Point-level consumption is available for trips recorded from this version onward. Idea and prototype by specdron (#349).
- Trip GPS points are now kept at full resolution for 30 days, then thinned to 1 point every 5 seconds (previously 1 per minute).

### Fixed
- Waze: "Home" and "Work" commands now open Waze favorites when Waze is set as the navigator (#334).
- Split screen on Android 10 and 11: reports that split screen is unavailable on this firmware instead of saying "Done" (#385).

## [4.2.0] - 2026-11-03

### Added
- Car screen → Diagnostics: fault codes can now be erased ("Erase all" or per-module erase), only in P. After erasing, the app re-scans modules and shows each result; active faults return immediately until their cause is fixed. Experimental feature used at your own risk—send codes to Telegram first if heading to a service center. Verified on Leopard 3, Han L, and Song Plus EV.
- Added a "Don't change the time zone from the network" setting for border areas where the head unit resets itself to Beijing time (#379).
- When no Telegram bot is configured, recorded logs now open the Android Share sheet (just like the fid catalog) so you can send them manually (#380).
- Added MDL and RON currencies (#376).

### Fixed
- Cluster and HUD navigation hints on Han 2022 and other cars without a factory HUD channel: maneuver arrows now appear immediately after head-unit reboot without running "HUD check" (#325).
- Diagnostics on Song L EV: fault codes are now decoded from the Song L manual rather than similar models (#377).
- Diagnostics: modules answering on two addresses are shown once without duplicating codes. Firmwares without a diagnostic service show a clear message suggesting firmware 1.6.0.
- Clearer labels: "URE" module renamed to "Powertrain", seat heating/ventilation tiles labeled "level 1–5 or off", and display actions labeled "Center screen: off / on".

## [4.1.0] - 2026-10-29

### Added
- Car screen: merged climate and tyres into one "Vehicle status" card with a top-down car silhouette showing pressure and temperature per wheel cleanly even at large font sizes. Displays cabin and outside PM2.5 air quality when the car has sensors.
- Car screen: new "Diagnostics" card displaying cluster warnings, days/km until service (when enabled in the car), and a manual "Scan" button (P only, read-only) that reads module fault codes formatted as in BYD service manuals (SAE style) with bundled descriptions and a hint for the benign remote-start key code. Codes can be sent to Telegram. Built on the read method from denza-lab (thanks to xor777).
- Automation: rear left and rear right seat heating actions (off, 1, 2), shown only on cars reporting rear seat heating (#327).

### Fixed
- Two short trips starting less than 5 minutes apart no longer merge and overwrite the first trip.
- Cluster navigation hints on Han 2022 and other cars without a factory HUD channel: turn arrows work again with Yandex Navigator 24.x (#325).
- Pressing the steering-wheel volume knob now pauses music on DiLink 3 and 4 (Han 2022, Seal 2022) when the setting is enabled (#326, #367).
- "By charges" tariff mode: Dashboard trip counters and Telegram cost lines now price the current trip using the stored battery energy cost instead of the home tariff.
- The "Disable built-in voice assistant" confirmation dialog now warns that BYD's Shortcuts app disappears along with it.

## [4.0.3] - 2026-10-27

### Fixed
- Car screen → "Battery · history": last full charge and calibration dates now refresh immediately after a charge finishes instead of requiring a screen reopen.
- Cluster music card (Song L and other non-UI7 cars): returns within a second after switching apps instead of disappearing for up to 10 seconds (#369).
- Trips resume recording after a head-unit reset or firmware update when BYDMate was restored from backup; reset trip IDs are no longer mistaken for already-imported trips, and deleting a trip hides only that trip (#348).
- Voice assistant: replies are now clearly audible on cars with an external amplifier; the car ducks music as with the stock assistant and plays replies on the voice volume channel (#353).

## [4.0.2] - 2026-10-26

### Added
- Car screen → "Battery · history": shows the last 100% charge, days since then, and the last battery calibration (a charge from 9% or below to 100%), color-coded at 7/14 days for full charge and 90/180 days for calibration (#359).
- Telegram report: optional fields for trip start/end times, kWh consumed, and trip cost (off by default, available in both rules and power-off reports).
- Split screen: added a "How to launch" block in settings to assign a steering-wheel toggle button (with conflict checks), toggle the left-third widget tap, and view voice/automation tips.
- Split screen remembers the last app pair until the car powers off, then returns to the configured default pair.
- Automation and voice assistant: "Sunshade open 50%" and "Sunshade stop" actions (#362).
- Record logs now includes stock climate lines for seat heating to assist with rear-seat support (#327).

### Fixed
- Voice assistant on Android 10 (DiLink 3 and 4) no longer clips the start of spoken phrases (thanks to Dmitrijsmok, PR #358).
- Telegram report: editing custom text no longer causes the field list to jump on each keystroke (#344).
- Voice assistant: "open navigator" now launches the app selected under "Navigator for routes", falling back to Yandex Navigator if uninstalled (#334).
- Voice assistant: replaced generic "No connection to server" errors with clear messages when provider credits are exhausted, the model is not found, or the request is rejected (#363).
- Voice settings: removed the "Contacts access" item and post-restore check since call-by-name is not supported on DiLink.
- Driver seat heating level 3 now engages properly on cars using the fallback seat channel (#341).
- The app service no longer restarts and stays running while parked when BYDMate was open at power-off.
- Trips continue saving even if the head-unit clock once jumped ahead into the future; stuck sync recovers automatically, and "Reset trip source detection" re-reads vehicle history (#348).
- Trip GPS tracks are still recorded when the head unit woke on its own before the drive while the car was off (#361).
- HUD: on cars where windshield hints froze while Yandex Navigator stayed in the foreground, hints now keep updating whenever BYDMate's accessibility service is active (#325).

## [4.0.1] - 2026-10-14

### Added
- Recorded logs can now be sent directly to your Telegram bot with a "Send to Telegram" button after stopping, or automatically via the "Auto-send recorded log to Telegram" toggle (#324).

### Fixed
- Tapping "change" next to the fuel price on the Dashboard now opens the Tariffs screen instead of general Settings (#184).
- Android 14 head units: fixed an issue where the app misread certain vehicle responses (#329).
- Power-off Telegram report no longer fires falsely when pressing brake and Start in an already-on car; power-off detection now matches the car's own state.

## [4.0.0] - 2026-10-11

### Added
- DM-i and DM-o hybrid support (Song Pro, Song Plus, Tang L, Seal U, Leopard 5, Leopard 7, Leopard 8, Sealion 06, and more): the app detects hybrids automatically from the car's own counters with no manual profile. Shows the car's battery range under the SOC ring, adds a "Fuel" card on Dashboard and Car screen (tank level, fuel range, RPM, engine and battery mileage, lifetime litres), adds tank level and fuel range to the widget, displays hybrid period consumption as l/100 and kWh/100 over total distance, adds an "l" column to Trips, and supports fuel price per litre inside tariff periods. ABRP receives traction battery power; the voice assistant and Telegram reports know about fuel level and range. Electric vehicles are unaffected. Thanks to baileileicn and bolatbekb for dumps (#184).
- Automation and voice assistant: "Battery preheating: on" and "off" actions for EVs equipped with battery preheating in the stock Energy menu. Declines with a reason when the battery is warm, a cable is plugged in, or the car is a hybrid (#311).
- Automation and voice assistant: "Center screen: off" and "on" actions—turns off only the center display while music and apps keep running; tapping the screen wakes it again (#275).
- ABRP: restored the "Send coordinates to ABRP" setting (off by default) for tracking the car from a phone when ABRP is not running on the head unit. Leave it off when ABRP runs on the car. Thanks to `@ptuchik` (#302).

### Fixed
- BYD cloud over Wi-Fi: when BYD's server rejects the car, the status line now states this and notes that a Chinese VPN is required, and the timeout was raised from 5 s to 30 s (#310).
- Cluster navigation hints on DiLink 3.0: displays real maneuver distance and remaining trip distance instead of "-1", and formats travel time as "3 min" without the Chinese "分" character (#301).
- Maneuver arrow on HUD and cluster: clears properly after passing a turn and no longer disappears while stopped when the navigator is quiet (#294, #301).
- Floating widget on cars where the cluster and projection displays run as separate apps (Leopard 8, DiLink 5.1): their background windows are no longer treated as foreground app switches on the center screen (#303).

[Unreleased]: https://github.com/AndyShaman/BYDMate/compare/v5.3.0...HEAD
[5.3.0]: https://github.com/AndyShaman/BYDMate/compare/v5.2.1...v5.3.0
[5.2.1]: https://github.com/AndyShaman/BYDMate/compare/v5.2.0...v5.2.1
[5.2.0]: https://github.com/AndyShaman/BYDMate/compare/v5.1.1...v5.2.0
[5.1.1]: https://github.com/AndyShaman/BYDMate/compare/v5.1.0...v5.1.1
[5.1.0]: https://github.com/AndyShaman/BYDMate/compare/v5.0.1...v5.1.0
[5.0.1]: https://github.com/AndyShaman/BYDMate/compare/v5.0.0...v5.0.1
[5.0.0]: https://github.com/AndyShaman/BYDMate/compare/v4.7.1...v5.0.0
[4.7.1]: https://github.com/AndyShaman/BYDMate/compare/v4.7.0...v4.7.1
[4.7.0]: https://github.com/AndyShaman/BYDMate/compare/v4.6.0...v4.7.0
[4.6.0]: https://github.com/AndyShaman/BYDMate/compare/v4.5.1...v4.6.0
[4.5.1]: https://github.com/AndyShaman/BYDMate/compare/v4.5.0...v4.5.1
[4.5.0]: https://github.com/AndyShaman/BYDMate/compare/v4.4.2...v4.5.0
[4.4.2]: https://github.com/AndyShaman/BYDMate/compare/v4.4.1...v4.4.2
[4.4.1]: https://github.com/AndyShaman/BYDMate/compare/v4.4.0...v4.4.1
[4.4.0]: https://github.com/AndyShaman/BYDMate/compare/v4.3.2...v4.4.0
[4.3.2]: https://github.com/AndyShaman/BYDMate/compare/v4.3.1...v4.3.2
[4.3.1]: https://github.com/AndyShaman/BYDMate/compare/v4.3.0...v4.3.1
[4.3.0]: https://github.com/AndyShaman/BYDMate/compare/v4.2.0...v4.3.0
[4.2.0]: https://github.com/AndyShaman/BYDMate/compare/v4.1.0...v4.2.0
[4.1.0]: https://github.com/AndyShaman/BYDMate/compare/v4.0.3...v4.1.0
[4.0.3]: https://github.com/AndyShaman/BYDMate/compare/v4.0.2...v4.0.3
[4.0.2]: https://github.com/AndyShaman/BYDMate/compare/v4.0.1...v4.0.2
[4.0.1]: https://github.com/AndyShaman/BYDMate/compare/v4.0.0...v4.0.1
[4.0.0]: https://github.com/AndyShaman/BYDMate/compare/v3.20.0...v4.0.0
