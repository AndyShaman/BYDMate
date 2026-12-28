<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="120" alt="BYDMate icon">

# BYDMate

### Trip Logger & Energy Analytics & Touch of Magic for BYD DiLink

[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack_Compose-Material3-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![License](https://img.shields.io/badge/License-GPLv3-blue?style=flat-square)](LICENSE)
[![GitHub release](https://img.shields.io/github/v/release/AndyShaman/BYDMate?style=flat-square)](https://github.com/AndyShaman/BYDMate/releases)
[![Website](https://img.shields.io/badge/Website-bydmate.app-4ADE80?style=flat-square)](https://bydmate.app/en/)
[![Sponsor](https://img.shields.io/badge/Sponsor-FF69B4?style=flat-square&logo=githubsponsors&logoColor=white)](SUPPORT.md)

**English** | [中文](README.zh.md) | [Русский](README.md)

**Real consumption, GPS routes, automation, local AI analytics.**

Split screen 1/3 and 2/3, navigation on the instrument cluster, Yandex Navigator guidance on the windshield, turn-signal blind-spot cameras, a voice assistant in eleven languages, Light/Dark Day/Night theme, ABRP telemetry.

Tested on Leopard 3 (Fangchengbao Tai 3), with support for Sea Lion 07, Song, Atto 3, Seal, Han and the DM-i and DM-o hybrids (Song Pro DM-i, Leopard 5, Leopard 8, Sealion 06). DiLink 3.0, 4.0, 5.0, 5.1, and firmware with the new UI7 interface (OTA V1.6).

[Safety](#safety-do-no-harm) | [Features](#features) | [Screenshots](#screenshots) | [Automation](#automation) | [Projection to cluster](#projection-to-cluster) | [HUD](#hud) | [Split screen](#split-screen) | [Voice AI Agent](#voice-ai-agent) | [Car](#the-car-screen) | [Diagnostics](#diagnostics-module-faults) | [Firmware](#ecu-firmware) | [Tyre sensors](#tyre-sensors) | [AI Insights](#ai-insights) | [ABRP](#abrp-live-telemetry) | [Install](#install) | [Build](#build-from-source) | [What's new](CHANGELOG.en.md) | [Releases](https://github.com/AndyShaman/BYDMate/releases) | [Sponsor](SUPPORT.md)

</div>

---

## Why This Matters

The stock BYD onboard computer **underestimates consumption by 10-30%**. BYDMate reads data straight from the BMS (energydata) and shows the real consumption. Plus data the stock system does not have at all: idle drain, cell balance, trip cost, AI analytics.

All core features (trips, charges, automations, local insights, offline voice agent) run locally on DiLink and need no internet. Cloud features are off by default and turn on only when you enter a key by hand. What exactly leaves the device and when is described in the [Data & Network](#data--network) section.

---

## Safety: Do No Harm

The main rule of BYDMate is: do no harm. It matters more than any feature.

**What the app does not touch.** Brakes, steering, cruise control, driver assistance (ADAS) and airbags. The app has no commands for them. These systems work on their own, as they did from the factory, with or without BYDMate.

**What the app controls.** The things the driver controls from the car's screen: windows, sunroof and shade, locks, trunks, climate, seats, steering wheel heating, lights and hazard lights, mirrors, fridge, drive mode, spoiler, battery preheating, sentry mode, HUD. And functions of the head unit itself: Wi-Fi hotspot, screen backlight, volume, launching and closing apps. A command goes to the car only if it is in a closed list inside the app. A command that is not on the list does not run, and the app says so.

**What is limited.**

- Windows do not open above 120 km/h, the sunroof above 80 km/h.
- Doors do not unlock above 30 km/h.
- The front trunk opens only while the car is standing still.
- Off-road modes (Snow, Sand, Mud, Mountain, Rock and the smart mode) turn on only below 15 km/h.
- If the app does not know the speed, a rule, the voice agent and a quick voice command will not run any of these actions.
- A rule or the agent cannot turn off the car's power, send a CAN bus command or a shell command: such commands are blocked.
- Module fault codes are read and erased only in P and only when you press the button.

The limits are the same for automation, the voice agent and quick voice commands. One exception: the green icon next to a single command in the rule editor, see "Test run" in [Automation](#automation).

**What the app asks about first.** Before unlocking the doors, opening the rear trunk, turning off sentry mode or making a call, the voice agent shows a "Cancel / Run" window and waits for your answer. If display over other apps is not allowed, there is nowhere to show the window, and the agent will not run such an action. In an automation rule the same window is turned on with the "Ask before running" setting; a rule with such actions that the agent built itself is created with this setting on. Quick voice commands without the agent ("открой машину" - unlock the car, "открой багажник" - open the trunk) run right away, without the window, with the same speed limits.

**What the app changes in the car's system and how to undo it.** Each setting in the table works only when you turned it on yourself, or the feature it belongs to. Before uninstalling BYDMate, turn off everything you turned on from this table: after the uninstall the app can no longer restore anything.

| What you turned on | What changes | How to undo it |
|---|---|---|
| The "Extended" cluster output mode, split screen | a system window-mode setting | switch the mode to "Factory", turn off split screen and reboot the head unit. On cars where only "Extended" works, the app cannot turn it off, see below |
| "Auto-switch the cluster" (works for projection to cluster and for blind-spot cameras shown on the cluster) | the cluster switches to projection mode by itself | turn the toggle off if ADAS or the stock widget disappears from the cluster |
| HUD, methods 2 and 3 | the car's navigation mode is on while a route runs | end the route or turn off the windshield output |
| "Disable built-in voice assistant" | the stock BYD assistant is disabled, and the Shortcuts app (quick commands) disappears with it | turn the toggle off and reboot the head unit. Do this before uninstalling BYDMate |
| "Restore ADB after a reboot" | after a reboot the app turns on ADB debugging, wireless debugging and its own accessibility service, which presses the wireless debugging permission window | turn the toggle off: wireless debugging turns off. Regular ADB debugging and the accessibility service stay on |
| "Steering wheel volume knob" | pressing the knob pauses the music | turn the toggle off |
| "Don't change the time zone from the network" | the car stops changing the time zone by itself | turn the toggle off |
| "BYD cloud over Wi-Fi" | the car's settings for the link to the BYD cloud | turn the toggle off, the previous settings come back |
| The "Car interface language" button (UI7 only) | the firmware itself changes the language. For some owners, auto-parking stops working in Russian | switch back to English with the same button |

**What cannot be undone.** Erased module fault codes. That is why erasing is manual only, only in P, no later than 10 minutes after a scan, and through a confirmation window. Details in [Diagnostics: Module Faults](#diagnostics-module-faults). And one system setting: on cars where projection to cluster works only in "Extended" mode, the window-mode setting stays on even after projection to cluster is turned off, and the app cannot turn it off.

**What the app does not do by itself.** It does not scan the modules or erase faults without your press. Cloud features stay off until you enter your own key or token. What goes to the internet and where is listed in [Data & Network](#data--network).

---

## Features

| | Feature | Description |
|---|---------|-------------|
| **BMS** | Real consumption | BMS data (energydata), not the onboard computer. Trend over a 25 km rolling window |
| **GPS** | Trip tracking | GPS routes, distance, speed |
| **Charge** | Charges | Automatic AC/DC logging, period and lifetime stats, manual add and edit |
| **AI** | Insights | Driving analysis: on-device rules, no internet |
| **TRIP** | TRIP 1/2 counters | Distance, consumption, time, and cost since the last reset (like in the car); long-press to reset, tap for details |
| **Bat** | Battery health and "Car" | Card: SoH (Leopard 3, DiLink 3.0), temperature, 12V, cell balance, insulation. The "Car" tab (a tap on the card opens it too) with live battery, motor, climate, and tire parameters, including the front/rear power split in percent |
| **DTC** | Module faults | "Diagnostics" card on the "Car" screen: fault codes from the car's modules with descriptions from BYD manuals, cluster warnings, time until the next service. Scanning only in P and only on a press, it changes nothing in the car. You can erase the codes by hand, this cannot be undone |
| **DM-i** | Hybrids | The app detects a hybrid from the car's own counters. Battery and fuel range from the car, a «Fuel» card (tank, range, rpm, engine and battery mileage), litres and engine kilometres per trip from the car's counter, litre price per tariff period. Nothing changes on EVs |
| **Map** | Route map | osmdroid (OpenStreetMap) in trip details |
| **Rules** | Automation | WHEN→THEN rules: parameter triggers → vehicle control commands |
| **Cluster** | Projection to cluster | Mirrors the chosen app onto the instrument cluster with a steering-wheel button (right star by default) |
| **HUD** | Windshield projection | Maneuvers, distance, and the speed limit sign from Yandex Navigator on the factory head-up display |
| **Split** | Split screen | Two apps at once: BYDMate windows in a 1/3 and 2/3 layout, or the firmware's own split |
| **Cam** | Blind-spot cameras | The camera of the matching side while the turn signal is on: on the cluster or in a small window on the screen |
| **Voice** | Voice agent | Assistant in eleven languages, offline in Russian, English, and Spanish: on-device speech recognition, AI agent (over 35 tools: vehicle control, media player, strictly read-only car health, theme switch, app status, offline user guide search), neural TTS |
| **Widget** | Floating widget | 7 fields over other apps: SOC, range, consumption + trend, time, cabin t°, battery t°, 12V; on a hybrid the fuel range and tank level replace consumption. Three visibility modes: Everywhere, Hide in selected (blacklist), or Only in selected (whitelist) |
| **Theme** | Theme & visual backdrop | Light and Dark themes with automatic Day/Night switching from car display settings and headlights; adaptive left navigation rail; 18 monochrome BYD silhouettes with auto-detect or a custom car photo on Home |
| **Status** | Status & Monitor | 7-section Settings with search, service readiness traffic light, strictly read-only head-unit resource monitor (CPU/RAM/t°/top processes), QR transfer for keys and recorded logs, built-in What's New and offline User Guide |
| **Auto** | Autostart | WorkManager, starts on boot |
| **Backup** | Configuration backup | Trips, charges, settings, and keys in one archive in Download, restore by parts, scheduled auto-save with a copy in your Telegram bot |
| **Share** | Automation sharing | A rule saved to a file without phone numbers, contacts, or your places; import someone else's rule with a preview |
| **Aa** | Text size | Normal, large, or extra large text on the app screens and in the voice agent windows |

---

## Screenshots

**Dashboard**

<img src="docs/screenshots/dashboard.jpg" alt="Dashboard" width="800">

Around the SOC ring there are four fields laid out like the floating widget: at the top, trip duration, odometer, and temperature (cabin and outside temperature share one slot; if the car does not report outside temperature, the slot shows only cabin temperature, as before); at the bottom, the current trip's distance, the estimated range, and the current trip's consumption with a trend arrow. The colors and trend logic are the same as in the floating widget, so the information reads the same on the home screen and over other apps. On a hybrid, the car's own battery range sits under the ring, with no calculation of ours, and below it is a “Fuel” card: the tank level and the fuel range; a tap shows engine rpm, engine and battery mileage, litres for all time and the litre price of the current period. Consumption for a period on a hybrid is shown as l/100 and kWh/100 over all kilometres, as on the instrument cluster.

Below the ring: an AI insight, a small battery health card (SoH on Leopard 3 and DiLink 3.0, temperature, 12V), the two TRIP 1 and TRIP 2 counters, recent trips, a period filter. Each counter shows distance, consumption in kWh (including parked drain), time on the road, and cost since the last reset. A long press resets the counter, a tap opens the details. In the counter's window you can turn on reset after charging: after any charge, AC only, DC only, or only after charging to 100%.

**AI Insights**

<img src="docs/screenshots/dashboard-insight-expanded.jpg" alt="AI Insight expanded" width="800">

*Driving efficiency analysis: consumption, trends, battery, recommendations (computed on the device)*

**Car**

<img src="docs/screenshots/tech-screen-en.jpg" alt="The Car screen" width="800">

*Battery, motors, BMS limits, cells, battery history, climate, tyres, diagnostics. Opens from the "Car" tab or with a tap on the battery card on the Dashboard*

**Tyre sensors**

<img src="docs/screenshots/tyre-ids.jpg" alt="The tyre sensors window" width="800">

*Tyre sensor IDs, Winter and Summer sets, writing them into the car without a service visit. Opens with a tap on the car with tyre pressures*

**Trips**

<img src="docs/screenshots/trips.jpg" alt="Trips accordion" width="800">

*Month > Day > Trip accordion with filters and color-coded consumption*

The **"Temperature"** chip above the list opens the "Consumption and Temperature" screen: a dot for every trip longer than 5 km, a median line over 5-degree bands, medians for cold (below 0 °C), mid-season (0 to 15 °C), and warm (above 15 °C), and a note on how many percent higher consumption is in the cold. Trips under 5 km never make it into the chart, warm-up eats up everything there. It takes 8 trips with temperature data and a spread of at least 15 °C, otherwise the screen honestly says what is missing.

The trip window shows the odometer at the start and finish, time in motion, cost per 100 km, the charge change in percent, and the outside temperature at the start and end. The odometer is recorded only for trips after the update.

Under the map in the trip window there is a chart. Slide a finger along it, and a dot on the map shows where you were, with the speed and consumption at that spot. The "Speed" / "Consumption" switch colors the track, and the chart shows speed or battery power. There is also altitude, a stretch of the trip with its own stats, a "Play" button and a direction arrow. Consumption at a point is figured from the battery, so it exists only for trips recorded since version 4.3. Route points are kept in full for 30 days, after that one point per 5 seconds remains.

On a hybrid the list has an “l” column. In the “/100” column a trip with petrol shows litres per 100 km with an “l” mark and no color, an electric trip shows kWh/100 with color as before. Litres are the difference of the car's fuel counter at the trip boundaries, in 0.1 l steps; if one of the boundaries has no snapshot, a dash is shown, and someone else's petrol is never put on the trip. In the trip window litres, engine and battery kilometres and fuel cost are separate rows.

**Automation**

<img src="docs/screenshots/automation-en.jpg" alt="Automation" width="800">

*WHEN→THEN rules, condition and action editor, trigger settings*

**Settings**

<img src="docs/screenshots/settings.jpg" alt="Settings" width="800">

*7 sections: Status & Monitor, Appearance, Car & Tariffs, Assistant, Screens & Widget, Data & Services, Help & About*

**Split Screen**

<img src="docs/screenshots/split-screen.jpg" alt="Split screen: Yandex Music on the left, Yandex Navigator on the right" width="800">

*Two panes, 1/3 and 2/3, with the BYDMate widget on top*

---

## Automation

The **Automation** tab lets you create rules that control the car automatically, straight through the car's system interface.

### How It Works

**WHEN** the condition holds (optionally checked against **ONLY IF** constraints) **→ THEN** run the command.

Examples:
- SOC < 20% → turn on recirculation
- Speed > 0 → close the sunshade
- BYDMate startup, only if outside temperature < 0 → turn on mirror heating

A car parameter trigger can also require the condition to hold for up to 10 minutes before firing, preventing brief spikes from triggering a rule. In the action sequence, **Wait for condition** pauses for up to 5 minutes until a state holds (continuing right away if it already does) and either stops or continues on timeout.

### Capabilities

| | Description |
|---|-------------|
| **Triggers** | SOC, speed, temperature, turn signal, gear, doors, windows, sunroof, trunks, tire pressure, drive mode, geofence places, time of day, exact time and a time range with weekdays, steering-wheel key, widget tap, voice phrase, service start, internet available, seat belts and seat occupancy, rain, key fob battery, headlights and ambient light, charging status, climate, and more. Turn signals, gear, doors, windows, trunks, and blind-spot sensors reach the app the moment they happen, not by polling |
| **Vehicle commands** | Sections in the picker: Windows (all, front, rear, and each one separately), Climate (including airflow direction, recirculation and windshield airflow), Seats, Sunroof (sunroof and shade), Locks, Body (trunks and spoiler), Light (cabin, ambient, DRL, hazard lights, rear logo light, HUD), Mirrors, Drive mode, Fridge. Steering wheel heating and rear seat heating on cars that have them. Battery preheating is not in the picker: add any vehicle command and choose battery preheating in its dropdown |
| **Other actions** | Besides vehicle commands, the picker has these sections. **Messages**: notification, speak text, ask the agent, send a Telegram report. **Apps**: launch app, close app, Yandex Music, media play and pause, call, route in Yandex Navigator, open URL. **Screen**: projection to cluster, split screen (start, close, toggle). **System**: sentry mode, Wi-Fi hotspot, center screen off and on, media volume, Back (the system Back button), Home (the car's home screen). **Wait** between actions, up to 24 hours. Vehicle commands, sentry mode, and projection to cluster also have a "Toggle" option. Rules built by the voice agent can also have a YouTube video, it is not in the picker |
| **Edge trigger** | Fires only on a false→true transition (not every 3 seconds) |
| **Cooldown** | Configurable delay between firings |
| **Ask before running** | A "Cancel / Run" popup before the action, with no answer in 15 seconds the action is canceled. If drawing over other apps is not allowed, the question comes as a notification and waits 30 seconds |
| **Safety** | Windows do not open above 120 km/h, the sunroof above 80 km/h, doors do not unlock above 30 km/h, the front trunk opens only while the car is standing still, off-road modes turn on only below 15 km/h. If the speed is unknown, a rule does not run these actions. A rule cannot turn off the power, send a CAN bus command or a shell command. Details in [Safety: Do No Harm](#safety-do-no-harm) |
| **Log** | Full trigger history with outcomes |
| **Templates** | 8 ready-made rules for a quick start, two of them about the Telegram report. All are added turned off |
| **How many rules** | Up to 50 |
| **Test run** | A button in the editor: runs all the rule's actions right away, bypassing triggers and cooldown. A single vehicle command has a green arrow icon that runs only that command. The icon checks the speed against the last data from the car; if there is no data or it is stale (the app's service is stopped), the command can go out without a speed check, so press it only while the car is standing still |

**"Toggle" is a third option next to the action itself, there is no separate item for it.** In the command list, under the "open / close" pair there is a line like "Trunk: toggle", and sentry mode and projection to cluster gained a "Toggle" button next to "Enable" and "Disable".

Toggle works for: trunk, front trunk, sunroof, locks, hazard lights, climate, driver and passenger seat heating and ventilation, steering wheel heating, projection to cluster, and sentry mode. The state comes from the car: whatever is open closes, whatever is off turns on. A seat that is currently running turns off, and one that is off returns to the level you last set (level 3 by default). If the car does not report the state, the action honestly declines and says so instead of guessing.

Rules created in earlier versions keep working and open for editing as before, nothing needs to change.

**Command and parameter lists are collapsed by section.** Only the section with the current choice is open, the rest expand with a tap on the header.

**Test run.** In the rule editor, the "Test run" button runs all the actions right away, as if the condition had fired. This does not count as a real trigger. Opening windows, the sunroof, or the front trunk, and unlocking doors, are skipped if there is no fresh speed data: no older than 10 seconds while the service is running. An unrecognized command is skipped too, with an explanation. Closing the editor stops the run.

**List or cards.** A toggle in the tab header shows rules as a compact list or as cards in three columns, the choice is remembered. Each rule shows how many times and when it last fired.

**Places.** The "Places" button moved from Settings to the header of the "Automation" tab, next to "Journal". You can add and edit points right there.

**Steering wheel heating.** The "Steering wheel heating" action turns heating on, off, and toggles it. The result is checked against the car's state, and on a car without steering wheel heating the action honestly says it is not there. On a car that has it, the command is not yet field-confirmed, we are waiting for reports.

**Rear seat heating.** Left and right separately: off, 1 or 2. The actions show only on cars that report having this heating.

**Spoiler.** The "Spoiler: raise", "Spoiler: lower" and "Spoiler: automatic mode on" actions are in the "Body" section and work only on a car with a spoiler. On a standing car with the spoiler raised, the app does not lower it and does not turn on the automatic mode: the stock BYD voice assistant behaves the same way. The command is also not sent when the car itself forbids it: spoiler repair mode, a spoiler warning, motor protection, or navigation pilot on.

**Battery warm-up.** The action does not turn on warm-up if the charging cable is connected, if the car itself decides warm-up is not needed (the battery is warm), or if the car is a hybrid.

**Sentry mode.** The action turns BYD's sentry mode on or off directly through the system setting, without the stock app's confirmation dialog.

**Close app.** The app closes completely: a route or music in it that is not saved will be lost.

### Logic

- **AND**: every condition must hold
- **OR**: any one condition is enough
- **Only if**: a separate section of state checks (car parameters, internet, Bluetooth, place, time window) joined by All or Any. They are checked when the event fires and never start the rule on their own; live badges show current readings right in the editor, and existing rules offer a one-tap move into "Only if"
- **Only in Park (P)**: the rule fires only when the car is in Park

### Checking a Condition Every Time the Car Is Turned On

A rule fires at the moment a value crosses its threshold while the app is running. If you get into a car where the cabin is already at 32 degrees and the threshold is 29, nothing crossed the threshold, so the rule does not fire. To have the condition checked every time the car is turned on, add a second rule next to the first one:

1. First condition: **"BYDMate startup"**.
2. Second condition: **"Cabin Temp"** above 29.
3. Choose **"All conditions"**.
4. Same actions as in the first rule.

Do not choose **"Any condition"**: the rule would then fire on every startup, whatever the temperature.

### Share and Import an Automation

A finished rule can be handed to another owner, and someone else's rule can be added to yours.

**How to share**

1. Tap **"Share"** on the rule card or in the editor.
2. Check what will go into the file: the window shows this before saving.
3. Tap **"Continue"**. The rule is saved to the Download folder as `bydmate_rule_<name>.json`, the file name shows up in a popup message, and the system "Share" window opens.

What the app strips from the file:

- phone numbers and contact names;
- links to your places and Bluetooth device addresses;
- the login and password from URLs, and URL parameters that look like keys (token, api_key, and similar). Regular parameters stay.

What stays in the file: the URL itself, notification and phrase texts, agent query prompts, and route points. Check them before sending.

**How to add someone else's rule**

1. Put the `bydmate_rule_*.json` file into the Download folder on DiLink.
2. On the "Automation" tab tap **"Import"** in the header and pick the file from the list.
3. Check the rule in the preview window. The real parameters are visible there: all conditions or any, the phone number and auto-dial for a call, the URL, the vehicle command, the agent query text, where the route will actually go, and whether the app will tap "Go" by itself.
4. If you do not have the place or contact used in the rule, pick your own with the **"Choose place"** and **"Choose contact"** buttons.
5. Tap **"Add"**. The rule is added turned off by default; the "Turn on right away" checkbox turns it on immediately.

A rule with an unpicked place, Bluetooth device, contact, or URL is added turned off and cannot be enabled until the missing fields are filled in. If key-like parameters were stripped from the URL, the window asks you to check the address. The app rejects files with excessive nesting or very long strings.

---

## Projection to Cluster

BYDMate can mirror the chosen app (navigation by default) onto the instrument cluster in front of the driver, so the map and maneuvers stay in view while the center screen remains free.

### Steering-Wheel Button Control

- **A short press of the chosen button** moves the app to the cluster.
- **Another short press** brings it back to the center screen.
- **Holding the right star** works as usual (the car's menu), BYDMate does not intercept it.

The right star turns on the projection by default. You can reassign the button, see "Choosing the Button" below.

### Enabling

Open **Settings → Screens & Widget** and in the "Cluster projection" card turn on the "Projection to cluster via wheel button" toggle. The app enables the needed service itself (this requires the ADB activation done during install, see "Install") and switches the cluster into projection mode by itself: that is what the "Auto-switch the cluster" toggle does, on by default. Nothing needs to be set up by hand on the head unit.

After that, a short press of the chosen steering-wheel button (right star by default) moves the chosen app to the cluster and back.

If you turn "Auto-switch the cluster" off, you will need to put the cluster into projection mode once yourself: the projection icon on the head unit's home screen, then the **IPC** button on the map that appears. It is worth turning off if, after projecting, ADAS or the native widget disappears from the cluster and does not come back by itself (on some DiLink 5.0 firmware the projection screen lives inside the native mini-map): with the toggle off the app does not touch the cluster mode at all, including for blind-spot cameras, and the picture is visible in the mini-map.

<img src="docs/screenshots/settings-display-en.jpg" alt="Settings → Screens & Widget: cluster projection, what each option does" width="800">

### Cluster Output Modes: Factory and Extended

In **Settings → Screens & Widget**, next to the projection toggle, you choose the cluster output mode. There are two, and they differ in whether the app touches the car's system settings.

**"Factory" (default).** The app does not change a single system setting: the projection works through a virtual display (the picture is mirrored onto the cluster), and the window adjustment sliders work more precisely. Installs and uninstalls without a trace. Limitation: the voice agent and the HUD cannot see the navigator screen during projection, the agent gets maneuver hints only from the Navigator notification.

**"Extended".** The navigator launches as a separate window right on the cluster display, so the voice agent and the HUD see the route during projection. To do this, the app turns on a system window-mode setting (enable_freeform_support). The mode turns on only through a dialog that explains it, and after turning it on you need a one-time head-unit reboot (long-press the volume wheel). The new mode applies the next time you project.

On some firmware (DiLink 4.0, Song Plus 2021, and similar) the cluster screen is hidden from apps, and "Factory" mode cannot work there: the app finds the cluster through a service channel by itself and projects the navigator in "Extended" mode. There is no choice there: the "Cluster output mode" line says "Only “Extended” works on this car". This is confirmed on a car with DiLink 4.0. On these cars the system window-mode setting turns on by itself, without choosing a mode, and stays on even after projection to cluster is turned off: you cannot go back to "Factory" there, and the app cannot turn this setting off. In this mode, the "Scale" slider in the "Cluster window" setting does not work.

**How to restore factory settings.** Switch the mode back to "Factory": the app immediately restores the system setting to its factory value, and rebooting DiLink completes the rollback. After that the system is in the same state as before BYDMate was installed.

In the same place, under the mode choice, there is a "Full cluster screen" toggle. By default the map takes up the top of the cluster, and the native strip with speed and key readings stays at the bottom. Turn the toggle on if you want the map to fill the whole cluster without that strip. It only works on firmware with the new interface, on the rest it changes nothing; it applies the next time you project.

If you used the projection in versions before 3.7, updating keeps the old behavior automatically: the mode stays "Extended". For those who never turned the projection on, the app never touches system settings at all.

### Choosing the Button

The right star on the wheel turns on the projection by default. If your car does not have this button or another one is more convenient, tap the "Trigger button" line under the toggle and press the button you want on the wheel, the app remembers it. You can assign any steering-wheel button the system can see. System buttons (volume, power, and so on), the 360 view, and the cluster carousel cannot be assigned.

### Which App to Project

Yandex Navigator projects to the cluster by default. Below the enable toggle there is the "App on cluster" line: you can choose any installed app (another navigator, a media player, and so on). The new choice applies the next time you press the button.

### Window Size and Position

**Settings → Screens & Widget → "Cluster window"** has five sliders. If the projection already fills the whole cluster on your car (Leopard 3, for example), there is nothing to adjust: the defaults give the same full-screen behavior as before.

- **Width** and **Height** (20-100%): the window size as a percentage of the cluster. A smaller window frees up space, and the native cluster shows through around it.
- **Horizontal offset** (0-100%): window position: 0 = left edge, 50 = center, 100 = right edge. Only applies when width is below 100%.
- **Vertical offset** (0-100%): the same for the vertical axis: 0 = top, 50 = center, 100 = bottom.
- **Scale** (50-150%): the size of the projected app's interface, the lower the value, the smaller the text and the more of the map fits in the window.

Changes apply right away, during the projection itself: move a slider and watch the cluster.

### Track on the Cluster

The "Track on the cluster" toggle in **Settings → Screens & Widget** shows the title and artist on the cluster music card for players the stock firmware skips: Yandex Navigator (Alice), Yandex Music, Spotify, internet radio and others. The firmware fills in the stock players and Bluetooth by itself.

If the player provides the track's cover, the card shows it instead of the stock note. The cover comes from the player itself, no internet needed. A track without a cover keeps the note.

### Cars With a Mini Cluster Window (Sea Lion 07 and Similar)

On some models the stock cluster shows the projection not full screen but in a fixed zone (on Sea Lion 07, the right third). A full-screen window gets cropped there. Fix: shrink the window and move it into the visible zone with the sliders above.

Values confirmed by a Sea Lion 07 owner: **width 32%, height 92%, horizontal offset 100%, vertical offset 6%, scale 90%**.

<img src="docs/screenshots/cluster-mini-settings.jpg" alt="Window settings for Sea Lion 07" width="800">

<img src="docs/screenshots/cluster-mini-view.jpg" alt="Yandex Navigator in the Sea Lion 07 mini cluster zone" width="800">

You cannot make the window fill the whole cluster on these cars: the display zone is set by the cluster's own firmware and cannot be controlled.

### Under the Hood

The projection runs in one of the two modes described above. In "Factory" mode, BYDMate creates a virtual display and mirrors the chosen app into it, without changing any system settings. In "Extended" mode, the app launches as a separate window right on the instrument-cluster display, so the voice agent and the HUD see the route during projection. To catch steering-wheel button presses, the app turns on its own accessibility service. It catches the steering-wheel button only while the toggle is on. Two more features need the same service: "Restore ADB after a reboot" (it presses the wireless debugging permission window) and route building by the voice agent while split screen is on. It does not change the firmware or the car itself.

---

## HUD

If the car has a factory head-up display, BYDMate draws Yandex Navigator guidance on the windshield: the maneuver icon, the distance to it, the street name and the arrival time. A separate toggle adds the speed limit sign, sent as a number. While the Navigator warns about a speed camera, the camera icon and the distance to it replace the maneuver arrow. Guidance keeps running even when the Navigator is minimized or projected to the cluster; Yandex Maps works as a guidance source alongside the Navigator.

Enable it in **Settings → Screens & Widget**, the "Windshield projection (HUD)" card: the toggle on the card itself and, separately, "Speed sign under the arrow". In the same card, the "Glass output method" line picks the method: Method 1 is the default, Methods 2 and 3 are for cars where the glass is empty in Method 1. Guidance travels over the HUD's own factory channel, so a car equipped with a head-up display is required. If the car has no head-up display, the app says so in the card. On some of these cars, with the toggle on, the hints go to the stock navigation card on the cluster, and the status says so: "This car has no HUD: hints go to the stock navigation card on the cluster". Where there is no such path either, the feature does not turn on.

**What the app changes in the car.** In Method 1, nothing: hints go over the HUD's own channel. In Methods 2 and 3, while the windshield output is on and the navigator is guiding a route, BYDMate turns on the car's navigation mode and writes the arrow, the meters and the street to the navigation card on the cluster. In Method 3 the remaining time and distance to the end of the route and the arrival time go there too. Once the route ends, the method is changed or the toggle is off, everything returns to how it was. With the toggle off, the app does not touch anything in the car.

**If nothing shows up on the glass.** Open **Settings → Screens & Widget**, the "Windshield projection (HUD)" card, and tap **"Start"** in the "HUD check" line. The car needs to be parked, with no route running in the navigator. The check takes about a minute and a half and shows the numbers 111, 222, 333 and 444 on the glass one after another: 111 is Method 1, 222 and 333 are Method 2, 444 is Method 3. At the end it asks which number you saw and sets the right method itself. If the glass showed nothing, record a log with the log recording button and send it in a GitHub issue along with your car model.

**Which navigator.** The maneuver arrow comes from Yandex Navigator 31.0.2 or newer. Older versions (24.5.1) give only the distance and the street, without the arrow. Yandex Maps gives the arrow intermittently, so use Navigator for the HUD and the cluster.

---

## Blind-Spot Cameras

With the turn signal on, BYDMate shows the side camera picture by itself: the left turn signal puts the left camera on the cluster, the right one shows a small window on the main screen. If the sensor sees a car behind and to the side, the window lights up with an orange frame.

<img src="docs/screenshots/settings-blindspot-en.jpg" alt="Settings → Screens & Widget → Blind spots" width="800">

Enable it in **Settings → Screens & Widget**, "Blind spots" section (off by default). The same place has the speed threshold below which the camera does not show, the window width, and its position: the "Adjust position" button shows an empty window you drag with a finger to where the camera should be. The "Hide the camera after" slider (5 to 60 seconds, "no limit" by default) is for a turn signal that stays on for a long time: the camera leaves the screen after that time and comes back the next time the turn signal goes on, and the warning frame leaves with it. If the left camera on the cluster gets in the way, turn on "Both cameras on the main screen" there too: both pictures show on the tablet, the cluster is left alone. The opposite option is "Both cameras on the instrument cluster": the left and right cameras show on the cluster, and the main screen stays free. The orange frame is turned on with the "Highlight when an object is in the blind spot" toggle. The left window mirrors the right one by default, and the "Left camera position" button under the toggle gives it its own spot. The "Vertical camera window" toggle turns the window vertical and rotates the picture 90 degrees, like a mirror: if the picture ends up facing the wrong way after turning it on, open an issue. Requires a car equipped with a surround-view system. On some cars with DiLink 4.0 the firmware does not let apps access the cameras, the feature does not work there.

---

## Voice AI Agent

A voice assistant built into BYDMate that speaks eleven languages. In Russian, English, and Spanish, speech is recognized right on the head unit with no internet (GigaAM v4 for Russian and English, Canary 180M for Spanish). In the other eight languages, speech is recognized in the cloud with an OpenRouter key. Simple commands run instantly through local parsing, and the AI agent handles everything else: a language model with over 35 tools that reads vehicle data and read-only diagnostics, controls body functions and media playback, builds routes, runs automations, searches the built-in guide, and answers by voice.

### Languages

The assistant language is picked in the first wizard step or with the "Language" tile in **Settings → Assistant**, Russian by default. It does not depend on the interface language.

| Language | Offline | Where speech is recognized | Wait for recognition |
|----------|---------|----------------------------|----------------------|
| Русский, English | yes | in the car, one model for both languages, 153 MB | no network needed |
| Polski, Română, Deutsch, Türkçe, العربية | no | in the cloud, with an OpenRouter key | about 1.5 seconds |
| Українська, Қазақша, Oʻzbekcha | no | in the cloud, with an OpenRouter key | about 3 seconds |

- In Russian and English frequent car commands run offline, from a phrase list of their own for each language (see [Quick Commands](#quick-commands-without-the-agent-and-without-internet)). Everything else goes to the agent.
- The eight online languages have no phrase list: the recognized phrase goes straight to the agent. Ukrainian, Kazakh and Uzbek are recognized by a slower model: in these languages it makes far fewer mistakes than the fast one.
- If the cloud could not recognize a phrase, an error tone plays and the conversation goes on: just say it again.
- In Uzbek the cloud sometimes mixes up similar words, for example "yoq" (turn on) and "yoʻq" (no). If a command did the wrong thing, say it in other words.
- The agent answers in the assistant language. The voice lists show only voices that speak it (see [Voices](#voices)).

### What You Need

| How you want to use it | What you need |
|------------------------|---------------|
| Russian or English, car commands only: windows, climate, heating, music | Nothing but the recognition model (153 MB, downloaded once). No key, no internet |
| Russian or English, smart assistant: any questions, routes, chargers, weather | Internet and one key: OpenRouter (recommended), Google direct or a custom connection |
| Any of the other eight languages | Internet and an OpenRouter key. Without it the assistant does not work in that language, even if the agent is connected through Google or your own server: speech is recognized only through OpenRouter |

### Getting an OpenRouter Key

1. On your phone or computer open [openrouter.ai/keys](https://openrouter.ai/keys) and sign up. In the wizard the "No key yet?" hint on the "Connection" step opens this page: a QR code appears on the screen, point your phone camera at it.
2. Top up your balance under Credits. A question to the assistant costs a fraction of a cent, you pay only for your own requests.
3. On the Keys page create a key (Create Key) and copy it. The key starts with `sk-or-`.

This one key works for the agent, for the Gemini and Seed online voices, and for speech recognition in the eight online languages.

### Setup with the Wizard

The wizard walks you step by step to a working assistant. The list of steps is on the left, the current step on the right. You can go back to a step with "Back".

1. **Open the wizard.** **Settings → Assistant → "Set up again"**. On first launch the last welcome step offers the same: the **"Set up assistant"** button.
2. **Language.** Pick the language you will speak. Each language is marked "offline" or "online".

   <img src="docs/screenshots/assistant-setup-language-en.jpg" alt="Assistant setup wizard, Language step: ten languages marked offline and online" width="800">

3. **Mode.** "Car commands only" works offline and for free. "Smart assistant" understands any phrase and answers questions, it needs a key and internet. For an online language the wizard picks the smart assistant right away: such languages have no other option.
4. **Connection.** Choose what the agent runs through. We recommend OpenRouter. Google direct has a free daily limit but does not work in every country: where Google closed access, the key will not connect. "Custom connection" is for experienced users: the address of an OpenAI-compatible server, a key and a model. For an online language OpenRouter is selected and cannot be changed in the wizard.

   <img src="docs/screenshots/assistant-setup-connection-en.jpg" alt="Connection step: OpenRouter, Google direct, custom connection and the No key yet hint" width="800">

5. **Key.** Send the key one of two ways.
   - **From phone.** The car and the phone must be on the same Wi-Fi network, the car's hotspot works too. Point the phone camera at the QR code, paste the key on the page that opens and tap "Send to car".
   - **In the car.** Tap "Paste" if the key is already copied on the head unit, or type it into the "Enter key" field, then tap "Check".

   *What should happen:* you see "Key works". If the key is wrong, the reason shows on the screen and on the phone, and the key is not saved. If the check could not run, for example with no connection, the key is saved together with the reason, and you can check it again on the "Connection" page. In Russian and English the step can be skipped and done later, in the other languages it cannot.

   <img src="docs/screenshots/assistant-setup-key-en.jpg" alt="Key step: a QR code to send the key from a phone and a field to enter the key in the car" width="800">

6. **Voice.** A "Male / Female" switch. Offline voices on the left, downloaded once. Online voices on the right sound livelier but need internet and a key. The lists show only voices that speak the chosen language. The button next to a voice plays a sample.

   <img src="docs/screenshots/assistant-setup-voice-en.jpg" alt="Voice step: offline voices on the left, online voices on the right, each with a sample button" width="800">

7. **Recognition.** Russian and English download a 153 MB model, Wi-Fi is better. Other languages download only the 2 MB speech detector: it hears where a phrase starts and ends. You can move on, the download continues by itself.
8. **Button.** Allow the microphone and press the wheel button you will use to call the assistant. On Leopard 3 the voice button is already assigned.
9. **Test.** Press the wheel button and say the test phrase, the wizard shows it in the assistant language. In English it is "What is the battery charge?". *What should happen:* the screen shows what the assistant heard and its answer.

Everything chosen in the wizard shows up in **Settings → Assistant**. The "Language", "Connection", "Voice" and "Button" tiles open their own pages, you do not need the wizard for changes. The "Assistant language" page shows what the chosen language still lacks: the recognition model, the speech detector, the OpenRouter key or the voice, each with its own button. On the "Connection" page you can pick a fallback model: if the main one fails, the agent switches to it by itself. Rare settings live under **"More"**: model test and a text chat with the agent to check it without the microphone, the voice journal, disabling BYD's built-in assistant.

<img src="docs/screenshots/settings-assistant-en.jpg" alt="Settings → Assistant: status, language, connection, voice and button" width="800">

### If Something Goes Wrong

- **The QR code does not open on the phone.** Make sure the phone and the car are on the same Wi-Fi network and turn off VPN on the phone. If the phone is connected to the car's hotspot, turn off its mobile data for a minute. If the car is not on Wi-Fi, connect it or turn on its hotspot. You can also just paste or type the key in the car.
- **"Code expired" or "Too many invalid attempts".** Tap "New code" and scan it again.
- **The key does not work.** The reason is written under the field. Check that the whole key was copied and that your OpenRouter balance is not empty.
- **The assistant is silent in an online language.** Check the car's internet. The "Assistant language" page shows what is missing: the OpenRouter key or the speech detector.
- **The answer is too quiet or too loud.** The assistant speaks through the car's voice channel, its volume follows the system voice volume, not the music volume.

### How to Talk to It

- Press the voice button on the wheel. On Leopard 3 it is recognized out of the box, on other models you can teach any button in Settings (catching the button press needs the accessibility service, which turns on automatically).
- A "Listening" pill indicator appears on the screen. You can drag it anywhere, the position is remembered. The pill shows the last lines: "You:" and "Agent:".
- Speak in normal phrases. The session stays open: after the agent answers, you can keep talking right away, no need to press the button again.
- The session ends by itself after 30 seconds of silence, with its own sound cue. There is no limit on how long the conversation runs: while the dialog continues, the agent keeps listening. Short beeps confirm a command was received and signal an error.
- **Agent name.** If you give the agent a name (the "Agent name" field in Settings), a name at the start of a phrase is dropped ("Штурман, открой окна" is understood as "открой окна", open the windows). This is not a wake word like Alice's: the agent does not listen to the microphone without a button press.
- **Stopping or interrupting an answer.** Press the wheel button while the agent speaks: it goes quiet and is ready for your next phrase (or ends the session).

### What the Agent Can Do

The agent has over 35 tools. Example phrases:

**Car, climate, and diagnostics**
- "Сколько заряда?" (How much charge is left?), "Какая мощность зарядки?" (What is the charging power?), "Какое давление в шинах?" (What is the tire pressure in bar/psi?), "Закрыт ли передний багажник?" (Is the front trunk closed?) (live vehicle status)
- "Сколько осталось до ТО?" (How long until service?), "Есть ли ошибки в блоках?" (Any saved fault codes?), "Как батарейки в датчиках колёс?" (How are the TPMS sensor batteries?), "Какая температура моторов?" (What are the motor temperatures?), "Какое качество воздуха PM2.5?" (What is the PM2.5 air quality?) (strictly read-only diagnostics: reads saved scans only and never starts scanning or erases codes)
- "Открой окна" (Open the windows), "Включи подогрев сиденья" (Turn on seat heating), "Поставь климат на 22" (Set the climate to 22) (the catalog has over 100 commands, see below)
- "Сделай музыку громче" (Turn the music up), "Потише" (Quieter) (media volume)

**Trips, charges, statistics**
- "Покажи последние три поездки" (Show my last three trips), "Сколько на счётчике TRIP 1?" (What's on TRIP 1?), "Какие сейчас тарифы?" (What are the current tariffs?), "Покажи поездки за неделю" (Show my trips for the week)
- "Когда я последний раз заряжался?" (When did I last charge?)
- "Запиши зарядку на 30 киловатт-часов за 200 рублей" (Log a charge of 30 kWh for 200 rubles) (manual entry in the charging log)
- "Какой у меня средний расход и какие советы за неделю?" (What's my average consumption and weekly insights?) (dynamics plus local insight findings)

**Navigation and places**
- "Поехали домой" (Let's go home), "Поехали на работу" (Let's go to work), "Поехали на дачу" (Let's go to the dacha) (saved places). On "поехали" (let's go) the assistant taps "Go" in Yandex Navigator by itself, on "построй маршрут домой" (build a route home) it only builds the route
- With split screen on, the assistant first collapses it, builds the route, and puts the panes back: otherwise the firmware recreates the Navigator and the route is lost. Requires the BYDMate accessibility service to be on
- Say "в картах" (in Maps): "поехали домой в картах" (let's go home in Maps), "найди заправку в яндекс картах" (find a gas station in Yandex Maps); the route, search, or point display go to Yandex Maps, without these words the route goes to the navigator chosen in the "Navigator for routes" setting (Settings → Assistant), Yandex Navigator by default; 2GIS, Yandex Maps and Waze are the other choices
- "Найди зарядки рядом" (Find charging stations nearby)
- "Хватит ли заряда до Казани?" (Is there enough charge to reach Kazan?), "Сколько ехать до аэропорта?" (How long to the airport?)
- "Запомни это место как дача" (Remember this place as dacha), "Какие места сохранены?" (What places are saved?)
- "Выведи навигацию на приборку" (Put navigation on the cluster), "Убери с приборки" (Take it off the cluster) (Yandex Navigator projection)

**Media and apps**
- "Поставь на паузу" (Pause), "Продолжи музыку" (Resume), "Следующий трек" (Next track), "Предыдущий трек" (Previous track), "Что сейчас играет?" (What's playing?) (active media player control)
- "Включи мою волну" (Turn on my wave), "Включи джаз" (Play jazz) (Yandex Music)
- "Включи на ютубе лекции по истории" (Play history lectures on YouTube)
- "Открой навигатор" (Open the navigator), "Открой камеры" (Open the cameras), "Открой регистратор" (Open the dash cam app), "Открой браузер" (Open the browser), and other apps by their Russian names

**Automation**
- "Запусти сценарий домой" (Run the "home" automation), "Какие у меня сценарии?" (What automations do I have?)
- "Выключи автоматизацию прогрева" (Turn off the warm-up automation)
- "Создай сценарий: когда приезжаю домой, открывай окна" (Create an automation: when I get home, open the windows) (the agent assembles the rule from a trigger and actions itself)

**Internet**
- "Какая погода?" (What's the weather?), "Какая погода в Москве завтра?" (What's the weather in Moscow tomorrow?)
- "Поищи в интернете, когда выйдет обновление DiLink" (Search the web for when the DiLink update comes out)

**Calls, sentry and system**
- "Где я?" (Where am I?) (the nearest towns and the distance to them)
- "Поставь на охрану" (Arm the car), "Сними с охраны" (Disarm the car) (BYD sentry mode). Before disarming the agent shows a confirmation window
- "Включи точку доступа" (Turn on the hotspot), "Выключи раздачу" (Turn off internet sharing) (sharing the internet from the car)
- "Погаси экран" (Turn off the screen), "Включи экран" (Turn on the screen) (only the center screen backlight goes off, music and apps keep running, a touch lights the screen up again)
- "Включи светлую тему" (Switch to light theme), "Включи тёмную тему" (Switch to dark theme), "Поставь автотему" (Set auto theme) (BYDMate appearance mode)
- "Всё ли работает в приложении?" (Is everything working in the app?), "Какая сейчас нагрузка на магнитолу?" (How busy is the head unit?) (service readiness and strictly read-only head-unit load)
- "Как настроить HUD?" (How do I set up HUD?), "Что нового в приложении?" (What's new in the app?) (offline search in the built-in User Guide and changelog)
- "Назад", "Вернись" (Back) (the system Back button: the app's previous screen)

### Vehicle Control: Command Catalog

The catalog has over 100 commands. The agent picks from the app's closed list of commands and cannot send an arbitrary command to the car.

| Group | What's available |
|--------|--------------|
| Windows | all, front, rear, driver, passenger, rear left and rear right; open, close, halfway, vent, per group and per individual window |
| Climate | on, off, auto mode, temperature from 16 to 33, fan speed from 1 to 7, airflow direction (face, feet, windshield), recirculation, windshield airflow |
| Seat heating | driver and passenger, levels 1-5 and off |
| Seat ventilation | driver and passenger, levels 1-5 and off |
| Mirrors | mirror and rear window heating on/off |
| Steering wheel | heating on/off, on cars with steering wheel heating |
| Lights | cabin dome light, ambient lighting, daytime running lights, rear logo light: on, off |
| Locks | lock, unlock |
| Sunroof and shade | sunroof: open, close, halfway, tilt to vent, comfort position, stop; shade: open, close, halfway, stop |
| Trunk | open, close |
| Front trunk | open, close |
| Spoiler | raise, lower, turn on auto mode; on cars with a spoiler. While the car stands still with the spoiler up, it cannot be lowered and auto mode cannot be turned on |
| Fridge | cooling from -6 to +6, heating from 35 to 50, off |
| Hazard lights | on, off |
| Drive mode | ECO, Normal, Sport; Snow, Sand, Mud, Mountain, Rock and the smart mode only below 15 km/h |
| HUD | windshield projection: on, off |
| Battery preheating | on, off. Does not turn on with the charging cable connected, on a warm battery, or on a hybrid |

Safety: window opening is blocked above 120 km/h, the sunroof above 80 km/h, door unlocking above 30 km/h; the front trunk only opens while the car is parked. If the speed is unknown, the agent does not run these actions. Before unlocking the doors, opening the rear trunk, disarming sentry mode and making a call, the agent shows a "Cancel / Run" window on the screen and waits for an answer: without one the action does not run. All the rules are in [Safety: Do No Harm](#safety-do-no-harm).

### Quick Commands Without the Agent and Without Internet

Frequent commands run instantly, without the language model and without the network. For this, the app has fixed phrase lists in Russian and English: windows and sunroof, seat heating and ventilation, steering wheel heating, mirrors, climate, fan, volume, locks, trunk, spoiler, lights, and navigation.

How it works:

- A phrase runs offline only if said in full and exactly as in the list. A different wording of the same thing goes to the agent.
- Polite words do not get in the way: "пожалуйста" (please), "можешь" (can you), "слушай" (listen), "спасибо" (thanks) are simply dropped.
- "A and B" runs both commands if each one is in the list: "открой окно водителя и закрой люк" (open the driver's window and close the sunroof).
- Windows and the sunroof open by a fraction: "наполовину" (halfway), "на 50 процентов" (at 50 percent), "чуть-чуть" (just a bit), "полностью" (all the way), "на треть" (a third). The percent is rounded down to the nearest supported position, the window never opens wider than asked.
- Everything else goes to the cloud AI agent, if it is on. Without the agent, such a phrase gets "didn't understand" as the answer, while the phrases from the list keep working.

Examples from the list. Full list with wording variants: [docs/VOICE_COMMANDS.md](docs/VOICE_COMMANDS.md).

| Phrase | What happens |
|-------|----------------|
| "Открой окна" (Open the windows) | all windows open all the way |
| "Открой окно на 50 процентов" (Open the window 50 percent) | the driver's window opens halfway |
| "Приоткрой окно водителя" (Crack the driver's window) | the driver's window opens to vent |
| "Режим проветривания" (Airing mode) | all windows go to vent, the sunroof lifts |
| "Выключи режим проветривания" (Turn off airing mode) | the windows and sunroof close |
| "Открой люк наполовину" (Open the sunroof halfway) | the sunroof opens halfway |
| "Включи подогрев сиденья пассажира на второй уровень" (Turn on the passenger seat heater, level two) | passenger seat heating, level 2 |
| "Включи подогрев руля" (Turn on the steering wheel heater) | steering wheel heating |
| "Поставь температуру 22" (Set the temperature to 22) | climate set to 22 degrees |
| "Громкость 20" (Volume 20) | media volume set to 20 |
| "Включи Яндекс Музыку", "Яндекс Музыка" (Turn on Yandex Music, Yandex Music) | starts "My Wave" in Yandex Music |
| "Поехали домой", "Маршрут на работу" (Let's go home, Route to work) | a route to the BYDMate Place "Дом" (Home) or "Работа" (Work), or, without one, to the home or work saved in the navigator |
| "Открой навигатор", "Навигация" (Open the navigator, Navigation) | opens the navigator chosen for routes |
| "Запри машину" (Lock the car) | doors lock |

The list follows the assistant's language, not the interface language. The English list works the same way, with its own polite words ("please", "can you", "thanks") and the joins "and", "and then": "open the driver's window and close the sunroof". The other eight languages have no list, every phrase goes to the agent.

### Keys: What to Enter and What's Optional

| Key | Required | Why |
|------|------------|-------|
| OpenRouter | Any one LLM key is enough; OpenRouter is recommended for speed | The agent's brain. Fast models (Gemini Flash, for example) answer almost instantly, price: fractions of a cent per request. Required for the online-only languages: speech is recognized through it |
| Google | Alternative | The agent's brain directly through Google, with a free daily limit. Does not work in every country: where Google closed access, the key will not connect |
| Your own server | Alternative | Any OpenAI-compatible endpoint: URL, key, model |
| Exa | No | Better web search. Without it, "search the web" runs through OpenRouter's built-in search; Google direct and your own connection have no built-in search, they need Exa |
| MiniMax | No | Only for the MiniMax online voice, does not affect the agent |

All keys are entered in the app and stored locally, there are none in the code or in the secrets repository.

### Voices

Offline voices (work without internet, downloaded one at a time):

| Voice | Gender | Size | Quality | Languages |
|-------|-----|--------|----------|-----------|
| Dmitri (default) | male | 21 MB | standard | Russian |
| Alyona | female | 18 MB | standard | Russian |
| Ruslan | male | 21 MB | standard | Russian |
| Irina | female | 21 MB | standard | Russian |
| Mark | male | 145 MB | improved | all but Kazakh and Uzbek |
| Sofia | female | 145 MB | improved | all but Kazakh and Uzbek |

Mark and Sofia (the Supertonic engine) sound noticeably more natural than the standard voices, but weigh more and share one download: once you get either one, the other needs no extra download. Speed and intonation liveliness are set with sliders, with a "Play a sample" button next to them.

Online voices (optional, sound more natural): Gemini and Seed through the OpenRouter key (on the "Voice" page you can pick a specific voice and listen to a sample), MiniMax through its own key (three connection methods: the official API, fal.run, replicate). If the online voice does not answer, the reply is spoken with the local voice, and the reason is shown on the screen. Kazakh and Uzbek have no local voice of their own, so there the fallback sounds unclear or stays silent.

Gemini voices speak all ten languages. Of the Seed voices, Pavel and Olena speak the other languages besides Russian (all but Kazakh and Uzbek); MiniMax speaks only Russian. Kazakh and Uzbek are left with Gemini. When the language changes, the assistant picks a voice that speaks it, and "Play a sample" plays a sample in that language.

About volume: agent replies go through BYD's own voice channel (the same one native prompts use), its volume is set by the car's system voice setting. The "turn it up" command changes the music volume, not the agent's voice. If the agent sounds too quiet or too loud, adjust the system voice volume.

### What Determines Response Speed

An answer is made of three steps, and the delay adds up on each.

1. **Speech to text.** In Russian and English the phrase is recognized right in the car, no network needed. In the other languages the phrase goes to the cloud: in Polish, Romanian, German, Turkish and Arabic recognition takes about 1.5 seconds, in Ukrainian, Kazakh and Uzbek about 3 seconds.
2. **Understanding the phrase.** Quick commands in Russian and English run at once, without the agent. Everything else is handled by the language model: Gemini 3.5 Flash Lite through OpenRouter answers in about a second. After a car command the assistant confirms it right away and does not ask the model a second time.
3. **Speaking the answer.** Offline voices start speaking almost at once. Online voices add the time to reach their server.

For example, "turn on the steering wheel heating" in German takes about 3 seconds until the confirmation on good internet, in Ukrainian about 4 seconds. All figures were measured on a good connection, on weak internet the answer takes longer.

For maximum speed, turn off the "Speak agent replies aloud" toggle. There is no speech then, the reply stays as text on the screen. Quick commands run with no internet at all.

### More Settings

- **"Close the agent after a completed command"** (Settings → Assistant → More): after a completed command or answer the agent closes by itself. If the agent asked a question, it waits for the answer.

### Agent Personality

In Settings you pick one of three response personalities (Navigator by default) and the agent gender (male or female), which shapes the wording and spoken lines. The agent name is also set there.

### Privacy

- In Russian and English, microphone audio never leaves the car: speech recognition is offline. In the other eight languages, every phrase said to the assistant goes to OpenRouter to be recognized, while the assistant is listening.
- Only text goes to the cloud (to the LLM provider): your phrase and the data the agent fetched with its tools to answer it.
- The voice journal (the last 50 recognitions with their outcomes, for self-diagnosis) is stored only on the head unit and survives restarts. It ends up in the log recording file: what the head unit heard, what command it became, and why it was declined. Journal screen: Settings → Assistant → More → "Voice journal", it shows how a phrase was recognized, where it went, and how it ended.
- To check the agent without a microphone there is a text chat (a debug screen in Settings).

### Turning Off BYD's Built-In Assistant

At the bottom of Settings → Assistant → More there is the "Disable built-in voice assistant" toggle: it disables BYD's built-in voice assistant, so it does not wake up alongside the agent. The Shortcuts app (quick commands) disappears together with the assistant, it is part of it. Fully reversible: turn the toggle off and reboot the head unit, both come back. Applies after a reboot (both turning it on and off). Off by default.

The stock assistant is disabled in the car's system, so turn this toggle off before uninstalling BYDMate, otherwise the stock assistant stays disabled. How to bring the stock assistant back if BYDMate is already uninstalled: install BYDMate again, turn the toggle off, and restart the head unit.

### Requirements

- Disk space: for Russian and English, one recognition model for both languages: a 153 MB download, about 230 MB on disk. Plus a TTS voice: in Russian a regular one is 18-21 MB or the improved Mark/Sofia share a 145 MB download, in English Mark or Sofia. Roughly 250 to 380 MB in total. Other languages need only the 2 MB speech detector.
- Internet: in Russian and English, needed only by the AI agent (language model), weather, search, and online voices; speech recognition, quick commands, and offline voices work without the network. In the other languages the assistant does not work without the internet.
- Permissions: the microphone (requested when you turn it on) and the accessibility service for the wheel button (turns on automatically).
- Confirmed on Leopard 3 (DiLink 5.0). The voice wheel button is set up for Leopard 3 out of the box, on other models teach your own button in Settings.

### Memory About the Driver

Tell the agent your name or what you usually prefer, and it remembers this between conversations. Saying "Забудь ..." ("Forget ...") removes one fact. The list of facts and the "Forget everything" button: Settings → Assistant, the "Driver memory" block. Facts are stored only on the head unit and only go out in the request to the language model you chose.

---

## Floating Widget

A compact 260×108 dp overlay over other apps, visible on the map, in media, and inside BYD apps.

<img src="docs/screenshots/widget-infographic.jpg" alt="Widget legend: what is shown where" width="900">

### What Is Shown

Seven fields across 3 rows. Colors: icons gray, values white. The frame and SOC% glow with the status color (whichever of SOC or 12V is worse).

**Top row** (small, 13sp):
- ⏱ **Current trip duration**: `N min` or `X h Y min` (e.g. `47 min`, `1 h 12 min`). Start is ignition on, end is ignition off. Standstills with the car running (parked with the AC on, a passenger stepping out for water, a red light) belong to the trip: as long as the electrical system is alive, the counter does not reset
- 🚗 **Cabin temperature**: °C

**Center row** (large, key values):
- **SOC %** (18sp bold, colored): traction battery charge. Green from 20%, yellow below 20%, red below 10%
- **~N km** (28sp white): estimated range, `SOC × battery capacity ÷ baseline consumption × 100`. The tilde marks it as an estimate, not the onboard computer's reading. More on how baseline consumption is figured is below, in "Range"
- **On a hybrid**: `~N km` is the car's own battery range, not our calculation; the fuel range from the car stands instead of consumption, and the tank level is shown in the top row.
- **X.X ↓** (18sp, colored by trend): **current trip consumption**, kWh/100km, with a trend arrow (see below)

**Bottom row** (small, 13sp):
- 🔋 **Battery temperature**: °C
- ⚡ **12V**: onboard network voltage, V. Below 12.5 V the widget frame is yellow, below 12.0 V red; the number itself stays white

### Consumption and the Trend Arrow (Right Block)

The number on the right is the current trip's consumption in kWh/100km. It is the energy spent since ignition on, divided by the kilometers covered since the same moment. As you drive, the figure converges to what will end up recorded in the trip history: whatever the widget shows the moment you stop is what lands in the trip card.

**For the first 2 kilometers** the widget blends smoothly from the previous trip's average consumption to the current one: up to 300 m it shows the previous value, from 300 m to 2 km it mixes in the current value linearly, after 2 km it shows only the current value. This avoids scary 50-60 kWh/100km numbers from a cold start and acceleration: while the trip is still short, the already-settled average from the previous trip is used as the base, and only once the distance becomes representative does the figure switch to the trip's own consumption.

**When parked** (ignition off) the widget shows the average consumption of the last completed trip, the same value it showed at its last moment.

**Range** `~N km` is figured from a blend: 50% weight from the last completed trip, 30% from the one before it, and 20% from the one before that (trips under 3 km do not count, they are not representative mileage). On a long drive, consumption over the last 10 km of the current trip is added to this blend: its share grows from zero in the first three kilometers to half by 25 kilometers. This way the forecast quickly picks up a change in driving style (a city tail before the highway, or back from the highway into the city), but does not jump around on short trips or on standstills with the climate running.

This is the automatic calculation. If it does not suit you, **Settings → Car & Tariffs → "Range calculation method"** has a "Manual" method: your own table of 5 points, battery temperature from +20 to -20 °C and the consumption at each, optionally with the range at 100% charge.

**The trend arrow** appears after 2 km of driving and compares a rolling 25-kilometer average against your usual style (the average of your last 10 trips):

- **↓ green**: driving more efficiently than usual
- **→ white** (straight): within your usual range
- **↑ yellow**: consumption higher than usual

The arrow does not jump around at every red light, there is some inertia built in: for the arrow to change color, consumption has to clearly differ from your usual and hold that way for half a minute.

**What counts as a "trip"** for this number: one ignition cycle, from on to off. A standstill with the AC running inside the trip is accounted for naturally, the extra kWh land in the shared denominator. Short blips (a red light, a reconnect) do not split a trip into two. If DiLink kills the app in the middle of a highway drive, after a restart the count continues from the real ignition-on moment, not from zero.

### Controls

- **Regular tap**: open BYDMate
- **Long tap (1.5 sec)**: hide until BYDMate opens next
- **Drag to the trash**: turn off completely

Everything else is in **Settings → Screens & Widget**:

- **"Show SOC widget"**: turns the widget on and off. Next to it are "Opacity", "Size", live preview, and "Reset position".
- **"Widget theme"**: "Classic" (default, described above) or "Calm": a translucent card without the colored frame. While everything is normal the numbers share one color; when SOC or 12V drops below its threshold, that number itself turns yellow or red and the background gets denser. The critical level adds a red outline. While the assistant is listening, the outline gently pulses blue. Each theme keeps its own "Opacity"; in "Calm" it changes only the background and the text stays crisp.
- **"Tap zoning"**: a tap on the left third of the widget opens the chosen app or split screen (the "Left tap action" item), a tap on the rest opens BYDMate. Off by default; the default app on the left is Yandex Navigator.
- **"Widget buttons"**: off by default. When on, a single tap slides out a button panel, and BYDMate opens with a double tap. A button runs an automation rule with the "Button press" trigger; if there is no rule for the button, the app says so. You pick the button icon in the rule itself.
- **Widget visibility mode**: **"Everywhere"**, **"Hide in selected"** (blacklist, including hiding over YouTube), or **"Only in selected"** (whitelist with an optional **"Show on home screen"** toggle).

---

## Split Screen

Two apps on screen at once: one takes two thirds, the other takes a third. A typical pair is a wider navigator and narrower music or a messenger. The sides can be swapped, the apps changed on the fly, and the chosen pair is remembered.

<img src="docs/screenshots/split-screen.jpg" alt="Split screen 1/3 + 2/3" width="800">

### Enabling

1. Open **Settings → Screens & Widget → Split screen** and turn on the "Split screen 1/3 + 2/3" toggle.
2. If a note about rebooting shows up under the toggle, reboot the head unit once (long-press the volume wheel). If you already use "Extended" output mode, no reboot is needed: everything required is already running.

While the feature is off, the app does not touch the car's system settings. Turning the toggle off restores the setting to its factory value, unless the window mode is also needed by "Extended" projection: then it returns to factory once you turn that off too.

<img src="docs/screenshots/settings-split-en.jpg" alt="Settings → Screens & Widget → Split screen" width="800">

### Split Mechanism

Under the toggle you choose what splits the screen: "BYDMate windows" (default) or "Native split".

- **BYDMate windows**: the same 1/3 and 2/3 layout with the control pill described below.
- **Native split**: the car's own firmware splits the screen. This works even where BYDMate windows are not available (DiLink 5.1). The look depends on the firmware: where thirds are supported it opens 1/3 and 2/3 panes, on the rest the screen splits in half and the second app is picked in a system window.

On firmware with the new UI7 interface the mechanism choice does not appear: the car does the split itself there, the 1/3 and 2/3 panes are native, and no head-unit reboot is needed to turn it on.

### Launching

Three ways. The "?" badge next to the section header in Settings reminds you of them right in the car.

- **From the widget** (the most convenient). In Settings, "Widget tap" section, turn on "Tap zoning", and set "Left tap action" to "Launch split screen". A tap on the left third of the widget now opens the split, tapping again closes it.
- **From automations.** Rules have three actions: "Split Screen", "Close Split Screen", and "Toggle Split Screen". You can, for example, turn on the split whenever navigation starts.
- **By voice.** Tell the agent "включи разделение экрана" (turn on split screen).

### First Launch and Choosing Apps

On the first launch the app asks what to show: first you pick the app for the wide part (2/3), then for the narrow one (1/3). The pair is remembered, and the next launch opens it right away. You can change the apps through the pill or in Settings; "Reset last pair" is there too.

### The Control Pill

While the split is active, a small pill sits at the bottom of the screen. Tapping it opens a menu: swap sides, swap apps, pick a different app for the left or right pane, or exit to a normal full screen. When the split closes, the pill disappears by itself.

### How It Fits With the Rest

- If something fullscreen opens on top (reverse gear, cameras, video), the split closes by itself. Bring it back the usual way: a widget tap or by voice.
- The Back button from BYDMate returns you to the split.
- If you start DiLink's own split screen, ours closes cleanly: two splits do not run at once.

---

## Charges

The **Charges** tab automatically logs every real charge: a list of charges by month, stats for a period and for all time, AC and DC filters. Not every plug-in becomes a record: a record is created only if SoC actually went up. If someone just touches the plug and pulls it out a minute later, nothing gets logged.

### What Counts as a Charge

A record is written if either the battery capacity or the SoC rose during the session. BYDMate tries three data sources in order and takes the first usable one:

1. **Capacity gain** in kWh, if the onboard system reports an updated value.
2. **SoC gain** over the active session, converted to kWh using the current battery capacity.
3. **A rough estimate** from the SoC delta against the full rated capacity, if the first two are empty.

If BYDMate is running during the charge, the record shows up right away. If the plug-in happened before the app started, or the car went into deep sleep, BYDMate catches up on the record at the next start, as soon as it sees the SoC jumped up compared to before the charge. That is why even offline garage charges make it into the log.

### How AC or DC Is Determined

The charge type is determined from two signals, in priority order:

1. **Connector type** from the onboard system: gun-state 2 is AC, 3 or 4 is DC. On some BYD models this value does not always arrive, in which case the next point applies.
2. **Average session power**: above 15 kW is DC, otherwise AC. AC charging physically cannot exceed 11 kW, DC stations start at 22 kW (CCS slow), so the 15 kW threshold reliably splits the two modes.

The Charges tab has three filters: "All", "AC", "DC".

### Manual Add and Edit

If a record did not appear automatically, or the numbers look off:

- **The `+ charge` button** in the tab header: add a session manually with the date, duration, kWh, and tariff.
- **Long-press a record**: an "Edit" / "Delete" menu opens. In edit mode you can fix any field of an already saved charge.

> The feature is under active testing. It logs reliably on Leopard 3. On other BYD models the automation may be off: for example, the onboard system may not report power or connector type, and AC/DC may then be detected wrong. In such cases edit records manually and, if you can, send logs to [Issues](https://github.com/AndyShaman/BYDMate/issues).

---

## Tariffs and Cost

BYDMate figures the cost of every charge and every trip itself. For the numbers to be honest, it needs two things: your price per kilowatt-hour, and the date that price started applying. On a hybrid, also the litre price.

### Where to Set the Tariff

**Settings → Car & Tariffs → "Tariffs and periods" → "Open"**. A separate window opens with the list of periods, it does not clutter Settings.

A period is "the date a price starts applying". A period has a start date, a home (AC) price, a fast-charging (DC) price, on a hybrid the litre price, losses, and a trip cost rule. A period has no end: it applies until the next period, or until today if there is no next one. The very first period covers all the history before it, so old trips never end up without a price.

When you set a tariff for the first time (or update from an older version), BYDMate creates one period "from the start of history" with your current numbers. Until you add a second period, everything works as before.

### How to Change a Tariff Retroactively

The price went up on September 1, but you only remembered on the 16th? No problem.

1. Open "Tariffs and periods" and tap **"Add period"**.
2. In the **"Applies from"** field pick September 1.
3. Enter the new prices and save.

Everything that happened on September 1 and later recalculates automatically: both charges and trips. August stays at the old price. There is no separate "recalculate" button, and none is needed, the recalculation runs by itself when you save the period.

It works the same with petrol. You refuelled at a new price: add a period from the refuelling date and enter the litre price. Trips before that date stay at the old price, trips from it on are counted at the new one. History is not rewritten.

Editing works the same way: changing the price in an existing period recalculates everything from its date to the end of history.

### Charging Losses

50 kWh went into the car, but the meter at home counted 55. The difference goes into the charger and heat: some of the energy simply never reaches the battery. You pay for 55, but BYDMate only sees 50, so without a correction the cost comes out too low.

Every period has two fields: **AC losses** and **DC losses**. The defaults are 10% for home (AC) and 5% for fast (DC) charging, typical figures from ADAC measurements and DLR research: slow charging through the onboard charger loses around 10%, fast DC charging loses less, around 5%. The current goes into the car directly, so the losses are smaller.

The cost is figured like this: how much went into the battery, divided by (1 minus the losses), times the price per kilowatt-hour. 50 kWh at 10% losses is 55.6 kWh paid for.

**How to fine-tune it for your car.** Note your home meter's reading before and after charging, open that charge's card (long-press the record, then "Edit"), and enter the difference in the **"Meter"** field. For that charge, BYDMate uses your figure instead of an estimate. Once you have a few such charges, the tariffs window shows a line, "Your losses by meter: AC ...%, DC ...%", the average percent from your own measurements. Enter it into the loss fields, and from then on every charge is figured using your real number.

### How Trip Cost Is Calculated

A trip has no receipt, so its kilowatt-hour price has to come from somewhere. A period offers four rules to choose from:

| Rule | How it's figured | Who it fits |
|---------|-------------|---------------|
| **Home** | By the period's home price | You mostly charge at home. This is the default |
| **DC** | By the period's fast-charging price | You never charge at home at all |
| **Custom** | By the number you enter | You know your own average price and want to fix it |
| **By charges** | By the actual price of what went into the battery | You charge both at home and on the road and want accuracy |

The "By charges" rule tracks the price of the energy in the battery: after every charge the new energy mixes with what is left, and the price becomes a weighted average. A cheap night charge makes the kilowatt-hour cheaper, an expensive fast charge makes it more expensive. If there were no charges before a trip, or the last one was more than 60 days ago, BYDMate uses the period's home price so the trip is never left without a cost.

On a hybrid, fuel is added to electricity: the trip's litres are multiplied by the litre price of the period the trip falls into. If the period has no litre price, the fuel part is not counted and the trip cost is for electricity only; if the trip has no litres, it is counted as on an EV.

### What Never Gets Recalculated

A recalculation never touches charges where you set the price by hand:

- a charge added with the **"+ charge"** button with a tariff entered;
- a charge where you edited the tariff by hand in its card;
- a charge where you entered a meter reading.

This is deliberate: you saw the receipt and the meter, the app did not. Such records stay as they are through any tariff change.

**How to put a record back into the shared calculation.** Open its card and tap **"Use period rate"**. The meter reading and the manual mark are cleared, the cost is recalculated using the period's tariff and losses, and from then on the record changes along with the rest.

---

## Configuration Backup and Telegram Bot

Everything you set up and collected is saved as one archive. It can bring your data back after a reinstall, move BYDMate to another head unit, or just keep a copy in Telegram.

Everything is in **Settings → Data & Services → "Configuration"**.

### Save Configuration

1. In the "Save configuration" line, tap **"Save"**.
2. In the "What to save" window, check the parts you want:
   - **Tables**: trips, charges, statistics.
   - **Car and app settings**: settings, tariffs, automations, places, widget, voice.
   - **Keys and tokens**: OpenRouter, ABRP, Telegram bot, and others. Unchecked by default. Leave them unchecked if you are giving the file to someone else.
3. Tap **"Save"**. The archive `bydmate_backup_<date>.zip` appears in the Download folder. If a Telegram bot is connected, a copy goes there too.
4. In the "Saved" window you can tap **"Share"** right away. The archive holds your trip history, so only share it with someone you trust.

### Restore Configuration

1. In the "Restore config" line, tap **"Choose file"**. A list of `bydmate_backup_*.zip` archives from the Download folder opens, automatic copies are there too. This is the app's own list, not the system file picker, so it works even on firmware where the system picker cannot reach the file.
2. Pick an archive.
3. In the "What to restore" window, check the parts you need. Parts that are not in the archive cannot be picked. Unchecked parts stay as they are.
4. Tap **"Restore"**. The chosen data is replaced with the archive's contents, and the app restarts.

**On a clean install** it works the same way: install BYDMate, put the archive in Download, and restore it. The app restores the permission to draw over other apps by itself, if ADB works. What is left to do by hand is shown in one "After restore" window: microphone, the speech recognition model, the TTS voice, a head-unit reboot. There are "Allow" and "Download" buttons next to the items.

### Auto-Save

1. In the **"Auto-save"** line, pick a frequency: "Daily", "Weekly", or "Monthly". "Off" turns auto-save off.
2. Use the "Tables", "Settings", and "Keys" chips to choose what goes into the copy. Tables and settings by default, without keys.

A copy is made when the car starts, if more than the chosen interval has passed since the last one. "Daily" means: at the first start of the day, once 24 hours have passed since the last copy. Download keeps the 5 most recent automatic copies, older ones are deleted. Archives saved with the manual button are left alone.

If a Telegram bot is connected, every copy is sent to your chat with the bot. If sending fails because of the network, the app retries later. Under the line you can see the time of the last copy and the outcome: sent to Telegram, saved locally, or an error.

### How to Connect a Telegram Bot

You need your own bot: copies arrive only in your chat with the bot or in your group where you added it.

1. In Telegram, open **@BotFather**, send it `/newbot`, and pick a name and address for the bot. BotFather sends back a token, a long string like `123456789:AA...`.
2. In BYDMate open **Settings → Data & Services**, the **"Telegram bot"** block. Paste the token into the "Bot token" field (or transfer it from your phone via QR code) and tap **"Check"**.
3. The app shows a short code made of digits. Open the chat with your bot in Telegram and send it this code. You can copy the code with the "Copy code" button. To get reports and copies in a shared chat, for example for everyone who drives the car, add the bot to your private group and send `/start@your_bot CODE` there.
4. Go back to BYDMate and tap **"Check"** again. The bot sends a message to the chat, "BYDMate connected. Backups will arrive here.", and the block shows a "Connected" mark with the bot's and chat's name.

Errors show up right under the button: a wrong token, no network, the code has not arrived yet, a file over 50 MB, and others. The "Back" button on the code step returns you to the token, "Disconnect" forgets the bot, and copies stay in Download only.

The archive is not encrypted. The bot and the chat should be yours alone. If the bot is already connected to a webhook or another program, Telegram will not deliver the code message to the app: turn off the webhook.

### Telegram Report When the Car Is Turned Off

The same bot can send a short report every time you turn off the car. Handy for seeing where it is parked, how much charge is left, and whether everything is closed.

It is turned on in the same **"Telegram bot"** block: the **"Report when the car is turned off"** switch. Below it, checkboxes pick what goes into the report:

- **Location on the map**: an "Open on the map" link at the end of the message;
- **Charge** and **Range**, as on the Dashboard;
- **Odometer**: the car's total distance;
- **Trip**: kilometers, consumption and driving time of the last trip. Separate checkboxes are **Trip time** (when it started and ended), **Trip energy** (how many kWh were used) and **Trip cost** (at your tariff);
- **TRIP 1** and **TRIP 2**: the Dashboard counters, each with its own checkbox. A counter that was never reset is marked "all time";
- **Temperature**: outside and in the cabin;
- **Battery temperature**: the average battery temperature on its own line, plus the lowest and highest if the car reports them;
- **What is open**: doors, windows, sunroof, trunk, hood. If everything is closed, the report says so;
- **Tire pressure**: all four wheels.

The report goes out in the first seconds after you turn the car off, over the car's mobile internet. If there is no connection, it arrives the next time the car is turned on, with a note on when the data was recorded. Reports that waited for the network arrive in order: car turn-off reports first.

The same report can be sent from an automation: the **"Send a Telegram report"** action. It has its own set of items and, if you want, your own text under the title. For example, a rule for "entering the Home zone" can send the charge and what is open.

---

## Battery Health (SoH)

SoH (State of Health) is the percentage "health" of the traction battery, calculated by the car's own onboard system with its own internal algorithms.

On **BYD Leopard 3 (Fangchengbao Tai 3)** BYDMate reads this value directly from the onboard system and shows it in the battery card on Home. This is the **real SoH from the car**, not an estimate from the SoC difference: BYDMate simply reads what the car writes about itself.

SoH is confirmed on Leopard 3 and on DiLink 3.0 (Yuan UP). On other BYD models, access to this value is not yet confirmed, and the card has no SoH field. The rest of the card (battery temperature, 12V, cell balance, insulation resistance) works on every supported model.

Tapping the card opens the **"Car"** tab with detailed battery, motor, climate and tyre data plus diagnostics, see [The "Car" Screen](#the-car-screen).

If SoH is available on your car and you want to help add support, open an [Issue](https://github.com/AndyShaman/BYDMate/issues) with your model and year.

---

## SoH and Automatic Charge Logging (Leopard 3)

SoH and automatic charge logging on Leopard 3 work automatically, there is nothing separate to turn on. BYDMate reads the values directly from the car's onboard system as soon as wireless ADB debugging is active.

1. Make sure ADB debugging is active (see the "Install" section).
2. SoH shows up in the battery card on Home, and charges start logging automatically with real kWh values.

> These features are confirmed on Leopard 3, and SoH is also confirmed on DiLink 3.0 (Yuan UP). On other BYD models access to this data is not confirmed: SoH and precise charge power may not show up, the rest of BYDMate works as usual.

---

## The "Car" Screen

"Car" is the screen with the car's detailed data: battery, motors, battery limits, climate, tyres and diagnostics. The values come from the car itself and update live.

### How to Open It

There are two ways:

- the **"Car"** tab in the bottom bar, the second one after "Dashboard";
- on the **"Dashboard"** tab, tap the battery card: the row with SoH, battery temperature, 12V system, cell delta and insulation. It has a yellow outline in the picture. The same "Car" tab opens.

<img src="docs/screenshots/tech-entry-en.jpg" alt="Dashboard: the battery card that opens Car" width="400">

### What Is on the Screen

<img src="docs/screenshots/tech-screen-en.jpg" alt="The whole Car screen" width="900">

Six cards, three per row. You can change their order: hold a card and drag it.

- **Battery · now**: charge (SoC), remaining energy in kWh as the battery itself estimates it, SoH, battery temperature, traction battery voltage, how much the battery is giving out right now and how many percent of charge per hour that eats, the 12V system, insulation resistance.
- **Motors and inverters**: power at the motors on top, then front and rear separately. Motor and inverter temperatures on a scale, rpm, accelerator and brake pedal, power.
- **BMS limits**: the charge and discharge power the battery controller (BMS) allows right now and how much power the battery can give. Below are the cells: the weakest, the strongest and the difference between them.
- **Battery · history**: when the last full charge to 100 % and the last calibration happened, mileage by battery data, how much energy has passed through the battery in total, the number of full cycles (with the numbers it is figured from), average charge since the last charge and over all time.
- **Car status**: how much the A/C compressor draws, whether climate is on, cabin and outside temperature. Below are the pressure and temperature of each tyre on a picture of the car. If the car has a PM2.5 sensor, it is shown too.
- **Diagnostics**: cluster warnings, time left until the next service, and module fault codes with the **"Scan"** button. Details in [Diagnostics: Module Faults](#diagnostics-module-faults).

Hybrids get a seventh card, **"Fuel"**.

### How to Read It

- Parameters have a **"?"** badge next to them. Tap it for a plain-language tip: what the number means and what value is normal.
- If the car does not report a parameter, the line shows "-". A card with no data is hidden.
- The set of parameters depends on the model. Everything on the screen is tested on Leopard 3; on other cars some lines may be empty.
- The screen only reads data and changes nothing in the car. One exception: erasing fault codes in the "Diagnostics" card, which is done only by hand (see the section below). It needs active wireless ADB debugging, like the rest of the car data (see "Install").

---

## Diagnostics: Module Faults

A car has dozens of electronic modules: battery, brakes, steering, airbags, driver assistance and more. When a module notices a problem, it stores a fault code. A service shop reads these codes with a scanner. Since version 4.1 BYDMate can read them too, right on the car's screen, with no scanner and no internet.

<img src="docs/screenshots/tech-diagnostics.jpg" alt="The Car status and Diagnostics cards on the Car screen" width="800">

The screenshots show the app in Russian; in English the labels are the ones quoted below.

### Where to find it

The **"Car"** tab (or Dashboard → tap the battery card) → the **"Diagnostics"** card. The card has three parts:

- **Cluster warnings**: what the car itself shows on the instrument cluster. "none" means the cluster shows nothing right now.
- **Next service**: days and km left until the scheduled service. The row shows only if the service reminder is on in the car. On Leopard 3 it is turned on in the car settings: Vehicle → Maintenance → Maintenance Interval or Maintenance Mileage.
- **Module faults**: the result of the last scan and the **"Scan"** button.

### How to scan

1. Stop and shift to **P**. While driving the button is inactive and says "Scanning only in P".
2. Press **"Scan"**. The app asks the modules one by one, and the screen shows how many are done.
3. A window with the result opens. You can close it and open it again by tapping the list in the card; the car is not asked again.

Wireless ADB debugging has to be active, as for the rest of the car data (see "Install"). The app never scans on its own: not when the car turns on, not on a schedule, not before a Telegram report. Only when you press the button.

### How to read the result

<img src="docs/screenshots/dtc-window.jpg" alt="The Diagnostics · module faults window" width="800">

- **At the top**: when the check ran and how many modules answered, for example "30 of 38 modules answered". That is normal: not every module exists on every model, and some modules do not always answer.
- **"Present now"**: the fault is active right now. These codes are yellow.
- **"Old"**: the fault happened before and the module remembers it. These are gray. Almost every car has old codes, a module remembers even a short loss of communication. If the cluster shows no warnings and the car behaves as usual, there is usually nothing to worry about.
- **Codes are grouped by module**: the module address (for example 0x712) and its name (on Leopard 3; on other models some modules are labelled with the address only).
- **The code** is written the same way as in BYD manuals and service scanners: **U1166-87**. The first letter tells where the problem is: P is the powertrain (motor, battery, charging), C is the chassis (brakes, steering, suspension), B is the body and cabin, U is communication between modules. The digits after the dash say what kind of fault it is.
- **The description** sits next to the code, with a line under it saying where it comes from:
  - "from the BYD manual for this model": text from the BYD diagnostic manual for your exact model;
  - "from similar BYD models": we have no manual for your model, but in the manuals of other BYD models this code in this module has the same description;
  - "No description of this code in the database": only the code is shown; you can look it up online or show it to a service.
- **Description language**: English in every app language, the manual's Chinese original in Chinese. BYD manuals are written in Chinese; the English translation was made for BYDMate.
- **A hint at U1166-87** in the driver assistance (ADAS) module: the car did not see the key. This happens after a remote start from the phone. If the code goes away when the key is near, nothing is broken.

The descriptions are stored inside the app, no internet needed. They come from 54 diagnostic manuals of BYD, Denza and Fangchengbao: about 8,500 distinct codes, with a description for each module.

### Send to yourself in Telegram

The **"Send to Telegram"** button in the window sends the codes with their descriptions to your bot, handy to show a mechanic or forward to a chat. Connect the bot first (see "How to Connect a Telegram Bot"), otherwise the app says "No Telegram bot connected". The app never sends the codes anywhere by itself.

### Good to know

- **Scanning only reads.** It changes nothing in the car, does not erase faults and does not change module settings. The app sends the modules read requests only.
- **Faults can be erased, the feature is experimental.** "Erase all" in the window or "erase ›" next to one module. It works only in P and no later than 10 minutes after the scan: if more time has passed, the app asks you to scan again. Before erasing, the app asks for confirmation. Erased codes cannot be brought back, this is the only BYDMate action that cannot be undone. The app never erases codes by itself. After the erase the app re-reads the modules and shows the result for each. A fault that is present right now comes back at once while its cause remains. You erase at your own risk; if you are going to a service, send the codes to Telegram first.
- **This is not a repair or a diagnosis.** A code says what a module noticed, not what broke or what to replace. The service decides: show them the codes.
- **Tested only on Leopard 3** (Fangchengbao Tai 3). On other BYD models the scan may not work and show "Not available on this car", fewer modules may answer, and module names will show as addresses. If you have another model, tell us in an [Issue](https://github.com/AndyShaman/BYDMate/issues) what the scan showed and attach a log recording.
- **Only in P and only on a press.** We chose not to query the car's modules while driving.
- **"Could not check"** happens if the gear left P during the scan or the app lost its connection to the car. Press "Scan" again. If it keeps happening, send a log recording in an [Issue](https://github.com/AndyShaman/BYDMate/issues).

At the bottom of the window there is a line about supporting the project. Diagnostic apps are usually paid, BYDMate is free, and every description is available without a donation.

---

## ECU Firmware

Versions and dates of the firmware of all the car's modules. It helps to see what an update changed: afterwards you can see which modules were reflashed, was → now.

<img src="docs/screenshots/ecu-firmware.jpg" alt="The Module firmware window" width="800">

1. The **"Car"** tab → the **"Diagnostics"** card → the **"Module firmware"** row.
2. Stop and shift to **P**, press **"Check now"**. Asking all the modules takes a couple of minutes.
3. At the top are the modules that were updated, with the date of the check, below are the ones that did not change. On the first check all modules go to "Read for the first time".

- **Read only.** Nothing is written to the modules.
- **The app does not ask the modules on its own.** It only notices that the head unit firmware was updated, and then the card shows the row **"Head unit updated · check firmware"**.
- **"Send to Telegram"** sends the result to your bot in one message.
- Modules that are not in our list of names are shown by address only.

## Tyre Sensors

Tyre pressure sensor IDs and the "Winter" and "Summer" sets. Changed tyres: write the right set into the car yourself, without a service.

<img src="docs/screenshots/tyre-ids.jpg" alt="The Tyre sensors window" width="800">

### How to open

The **"Car"** tab → tap the car picture with the tyre pressure. If the car is in **P**, the window reads the sensor IDs straight from the module. While driving it shows the IDs from the last read.

### What is in the window

- **On the left** is the car picture: each wheel shows pressure, temperature, the sensor ID and the battery. **OK** means the battery is fine, a yellow battery means the module sees a low charge in this sensor right now, **"no signal"** means the module does not hear the sensor.
- **On the right** is the table of the "Winter" and "Summer" sets by wheel: FL, FR, RL, RR. You can type the IDs by hand or press **"Take from car to Winter"** (or "Summer"), then **"Save"**. The sets are included in the app's backup.

### How to write a set

1. The car is on and in **P**.
2. Press **"Write winter"** or **"Write summer"**. If you swapped the wheels around, drag a tile onto another one and they swap.
3. Tick "I understand the feature is experimental and write at my own risk", press "Next".
4. Check "what will change" and press **"Write"**.

Only the wheels whose ID changes are written. After writing, the app re-reads the module and shows the result for each wheel. The **"Undo"** button brings the previous IDs back, also with both confirmations.

<img src="docs/screenshots/tyre-confirm.jpg" alt="Confirmation of writing one wheel" width="800">

**Replaced one sensor?** Press and hold that wheel in the window and type the new ID. The ID is 8 characters, digits and letters A-F, it is on the sensor body or in the window of a service tool.

### Good to know

- **The feature is experimental.** Tested on Leopard 3. On another car, writing turns on only if the tyre module answers the same way as on Leopard 3. Otherwise the window only shows the IDs.
- **Only in P.** If the car was taken out of P during the write, the app still exits the module's write mode correctly.
- **One ID cannot be written to two wheels**, the app will not allow it.
- After a new ID is written, the tile stays green until the module hears the sensor. Usually you need to drive for that. If the ID is typed wrong, the car shows a sensor error.
- If the write was interrupted, the window re-reads the module by itself when you return to P and offers "Undo".

---

## If You Don't Have a Leopard 3

BYDMate is developed and tested on BYD Leopard 3 (Fangchengbao Tai 3). On other BYD models most features work too, but there are differences. Before the first launch, check:

- **Trip history**: on Leopard 3 (Fangchengbao Tai 3) BYDMate reads trips from the built-in BMS database `energydata`. On models without this database (Song, Yuan, and similar) trips are now recorded natively, by polling the car's parameters in the background (source NATIVE_POLLING), so the list is no longer empty. Consumption in such trips is figured from the SoC delta, so it is a bit coarser than on Leopard 3, where the data comes from the BMS.
- **DM-i and DM-o hybrids**: the app detects them by itself from the engine mileage and the tank level, there are no settings; until the type is confirmed, the screen is the same as on an EV. This is the first version of the support, built from the dumps of two cars: some values may show a dash. If you see a dash where the car knows the number, attach the parameter catalog (below) to the Issue, and a photo of the cluster with the battery and fuel ranges.
- **Battery capacity**: defaults to 72.9 kWh for Leopard 3. Go to **Settings → Car & Tariffs** and set your own capacity. For example, Atto 3 is 60.5 kWh, Seal AWD is 82.5 kWh, Han EV is 85.4 kWh. Without this, range and trip cost calculations will be off.
- **SoH**: confirmed on Leopard 3 and on DiLink 3.0 (Yuan UP). On other models the "Battery health" card works without the SoH field.
- **Charges**: the AC and DC algorithm was designed around Leopard 3. On other models a record may appear late or with imprecise power, especially for DC. Use manual add and edit when the automation misses.
- **Automation and the floating widget**: work the same on any model, because they use the car's system interface.

If something does not work or shows something odd, open an [Issue](https://github.com/AndyShaman/BYDMate/issues) with your car model and DiLink firmware version, and attach your car's parameter catalog: **Settings → Status & Monitor → "Save fid catalog"**. A `fid-dump-….txt` file appears in the Download folder. It only holds technical parameter identifiers, no VIN, no location, no personal data.

Why this matters. Different BYD models have different parameter sets: a command that turns on seat ventilation on a Leopard 3 may have a different number on a Song, or may not exist at all. That is exactly why some features fail on other cars. The catalog from your car shows how the parameters are named and numbered on your exact firmware, and we fix things using that data instead of guessing.

---

## Target Device

| Parameter | Value |
|----------|----------|
| Platform | DiLink 5.0 (Android 12, API 32) |
| Processor | Snapdragon 780G |
| Screen | 15.6" landscape, 1920x1200 |
| GMS | None (AOSP without Google Play Services) |
| Tested on | BYD Leopard 3 (Fangchengbao Tai 3) |

---

## How It Works

```
BYD energydata (BMS SQLite)  →  HistoryImporter    →  Room DB  →  Compose UI
autoservice (system Binder)  →  TrackingService     ↗     ↓
Android LocationManager      →  TripTracker (GPS)   ↗   LocalInsightEngine
autoservice (command writes) ←  AutomationEngine   ←  Rules (Room DB)
```

| Data | Source |
|------|--------|
| Consumption, mileage, duration | BYD energydata (BMS) |
| SOC, speed, temperatures | Car system service (autoservice Binder) |
| Cell voltage, 12V, SoH | Car system service (autoservice Binder) |
| GPS coordinates | Android LocationManager |
| AI analytics | On-device rules, no internet |
| Vehicle control | Car system service (command writes) |

**No OBD adapter** and **no third-party D+**. BYDMate reads data and controls the car directly through the `autoservice` system service (the same one BYD's own system uses), under shell access over wireless ADB.

---

## Data & Network

| Feature | Destination | What is sent | When active |
|---|---|---|---|
| Voice agent (LLM) | OpenRouter / Google / your own server | command text, vehicle state (SOC, climate, etc.), GPS coordinates for navigation requests | only after setting up a provider |
| Agent web search | Exa / OpenRouter | search query text | a key is entered and the agent called the tool |
| Weather (agent) | Open-Meteo | GPS coordinates or a place name (geocoding) | the agent called the tool |
| Charging stations (agent) | Overpass (overpass-api.de, overpass.openstreetmap.fr); for Belarus also beta.by and Malanka | GPS coordinates go to Overpass; from beta.by and Malanka the common station list is downloaded, coordinates do not go there | the agent called the tool |
| "Where am I" (agent) | Overpass; if it does not answer, Nominatim (nominatim.openstreetmap.org) | GPS coordinates | the agent called the tool |
| Online TTS voices | MiniMax / fal.ai / Replicate / OpenRouter | text of the spoken reply | only if an online voice is chosen |
| Map in trip details | OpenStreetMap tile servers (or Amap, if chosen in Settings) | coordinates of the visible map area | when the trip map or the places editor is opened |
| Update check | GitHub API | nothing about you or the car: a request for the release list, versions are compared on the device. The update file is downloaded from GitHub only with the "Download and install" button | when the app is opened, at most once every 10 minutes; turned off with the "Check for updates" toggle in Settings → Help & About |
| Internet check | Yandex and Quad9 DNS servers (77.88.8.8, 77.88.8.1, 9.9.9.9, port 53) | nothing, only a connection attempt | when the car gets a network; needed for the "internet available" automation trigger and for Telegram reports that waited for the network |
| ABRP live telemetry | api.iternio.com (the ABRP server) | SOC, power, speed, temperatures, odometer, tire pressure, charging status, battery capacity, SoH, kWh of the current charging session, car model (coordinates only with a separate toggle, for following the car from a phone) | only after entering a token |
| Telegram bot | api.telegram.org, your bot | configuration copies with the chosen parts; the report when the car is turned off and reports from automations (with a map link, if "Location on the map" is checked); fault codes with the "Send to Telegram" button; the recorded log, if "Send the recorded log to Telegram" is on | only after connecting a bot |
| Telemetry webhook | Settings → Data & Services → Webhook | the same JSON as ABRP, POST to your URL every 1/8/30 s (driving/charging/parked); coordinates only with a separate toggle | off by default |

Without any keys entered and without a connected bot, these leave the device: the update check (GitHub), map tiles when viewing a trip route, the internet check, and voice model downloads on your button press (github.com). API keys are stored locally in the app's database and are never sent anywhere except the provider itself.

---

## Install

### 1. Enable ADB

Without ADB, BYDMate works as an offline trip logger: history from the stock database, the route map, configuration backup, AI insights on data already collected.

Enabled ADB debugging is needed for everything that reads or writes vehicle parameters: live figures in the widget and on the dashboard (SOC, range, temperatures, 12V), SoH, automatic charge logging, automation, projection to cluster, split screen, HUD guidance, blind-spot cameras, voice control of the car, and log recording.

**ADB status line.** On Home and in Settings, a status line shows why vehicle control does not work: ADB is not enabled, ADB turned off after a reboot, there is no access to ADB, or the helper did not start. Tapping it opens a tip with an action. The first-run wizard has an "ADB" step with a "Check" button.

These features turn on automatically, no separate switch is needed. The first time BYDMate starts, DiLink shows the "Allow ADB debugging" dialog once, tap **Allow** and check **"Always allow from this computer"** so it does not ask again.

- **DiLink 3 / 4**: you can enable ADB yourself with the BydDevelopmentTools engineering app: go to *Settings → Version Management*, tap *Reset to factory default* 10 times, then turn on *Debug Mode when USB is Connected* and *Wireless adb debug switch*. On updated DiLink 3/4 firmware ADB may be locked the same way as on DiLink 5, then follow the path below.
- **DiLink 5.0**: ADB debugging is **locked** and can only be unlocked remotely: the engineering menu is opened using a QR code from the car's screen, after which ADB turns on as usual.

  Step-by-step guide: [PDF guide (Russian)](docs/guides/dilink5-adb-activation-ru.pdf), included in the repository.

#### ADB Turns Off After Every Reboot

On DiLink firmware from summer 2026 ("2606" builds), the ADB port closes at every head-unit reboot, and every vehicle control feature stops working until ADB is turned on by hand. For these cars, **Settings → Status & Monitor → Car system** has a **"Restore ADB after a reboot"** toggle (off by default): the app brings ADB back up through Android's own built-in wireless debugging. A "?" badge next to the toggle has a detailed explanation, and there is a status line under it.

Things to know:

- **Wi-Fi in the car must be on and connected to a network** (home, a phone's hotspot, any). Without Wi-Fi, Android does not let you turn on wireless debugging, and there is no way around this.
- With the toggle on, the app first tries to switch regular ADB back on by itself, without any dialog. If that does not work and the "Allow wireless debugging on this network?" dialog appears, the app taps it by itself, but only after its own attempt and only in the wireless debugging dialog for the network the car is connected to. Nothing has to be switched on for this, location included. If the dialog stays on screen anyway, check "Always allow on this network" and tap ALLOW.
- Once, while ADB still works, the app grants itself the `WRITE_SECURE_SETTINGS` system permission (a single command over ADB). Without it, wireless debugging cannot be turned on: the status line shows "Activation needed".
- After booting, the app keeps retrying by itself as long as Wi-Fi is connected, and reacts to the screen unlocking. ADB usually comes back 10 to 30 seconds after the car connects to Wi-Fi. It works best if the phone's hotspot is already on by the time the car starts.
- If ADB on your firmware survives a reboot anyway, there is no need to turn the toggle on: the status line shows "Not needed".
- Confirmed on DiLink 5.0 (Song L) with August 2026 firmware.
- Head units with Android 10 do not have this method: the status line shows "Not available on Android 10".

### 2. DiPlus (D+) Is No Longer Needed

Starting with version 3.0.0, BYDMate works directly with the car's system and **does not require** the third-party D+ (迪加) app. All data is read and every command is sent through the car's system service.

If you used earlier versions and installed D+, you can remove it from DiLink once you have checked that BYDMate works.

### 3. Install BYDMate

1. Download the BYDMate APK from [**Releases**](https://github.com/AndyShaman/BYDMate/releases)
2. Move it onto DiLink: over USB flash drive, over the network, or with ADB (`adb install BYDMate.apk`)
3. Allow installing from unknown sources if asked

### 4. First Launch

1. Open BYDMate, a first-run wizard with four steps appears: app language, battery and tariffs, ADB check, autostart.
2. Grant **location** and **storage** permissions. As you turn features on, the app asks for more: microphone for the voice agent, camera for blind-spot cameras, drawing over other apps for the widget and notifications, and usage access to detect the active app. The app grants itself notification access over ADB: with it, the app learns which music is playing (track on the cluster) and reads turn hints from the Yandex Navigator and Yandex Maps notification (HUD). BYDMate does not read or store notifications from other apps. BYDMate's persistent notification in the shade cannot be removed (Android requires it to run in the background), but it can be made silent: Settings → Status & Monitor → "Quiet tracking notification".
3. Set your **electricity tariffs** (for figuring trip cost). You can change them retroactively later, see [Tariffs and Cost](#tariffs-and-cost)

### 5. Background Work

**Important:** turn off "Disable background Apps" for BYDMate, otherwise DiLink kills the app:

<img src="docs/screenshots/dilink-whitelist.jpg" alt="Disable background apps: toggle OFF for BYDMate" width="600">

*DiLink > Settings > General > Disable background Apps > BYDMate = **OFF***

### 6. Configuration (Optional)

In **Settings** you can change:
- **Battery capacity**: 72.9 kWh by default (Leopard 3)
- **Tariffs and periods**: home (AC) and fast-charging (DC) prices, losses, the trip cost rule, and currency. Details in [Tariffs and Cost](#tariffs-and-cost)
- **Consumption thresholds**: the bounds for color coding (green/yellow/red)
- **Charging connector** (Settings → Car & Tariffs): the voice agent looks for chargers with this connector.
- **Units and currency** (Settings → Appearance): "Distance" in kilometers or miles, and "Currency".
- **Map tile source** (Settings → Appearance): OpenStreetMap or Amap for the map in the trip window.
- **Updates** (Settings → Help & About): the "Check for updates" toggle and the "Check for updates now" button. The app offers a new version, but downloads and installs it only with your "Download and install" button.
- **Language** and **Text size** (Settings → Appearance).
- **Autostart** (Settings → Status & Monitor): BYDMate starts together with the car. If autostart stopped working after a firmware update, the "Autostart setting" button opens the system setting where you turn it on.
- **Reset seat channel** (Settings → Help & About): if seat heating or ventilation does not work after changing cars.
- **Reset trip source detection** (same place): if trips are not recorded. The app checks again whether the car keeps its own trip database and turns on its own recording if needed.
- **Send the recorded log to Telegram** (Settings → Data & Services → Telegram): after log recording stops, the file goes to your bot.
- **Theme, car backdrop, and text size** (Settings → Appearance): Light/Dark/Auto Day/Night theme, 18 BYD silhouettes with auto-detect or a custom Home photo.
- **User Guide & What's New** (Settings → Help & About): offline searchable guide and version history right on the head unit.

---

## Vehicle System

**Settings → Status & Monitor → Car system** has items that change the car's own behavior, not the app's.

**Steering wheel volume knob.** A toggle that makes a press pause and resume playback instead of switching the audio source. Needed after a firmware update that made the press switch the source. Off by default.

**BYD cloud over Wi-Fi.** Connects the car to the BYD cloud over Wi-Fi, so the BYD phone app sees the car, over-the-air updates arrive and the NFC key works. Cars on the new BYD servers need a Chinese VPN: the server only lets in connections from a Chinese address. A VPN on the router the car connects to is best, because it does not depend on the head unit. The other option is a VPN app on the head unit itself, it works only while the head unit is on. Needs ADB. If the car has its own mobile data, the setting changes nothing; switching it off returns the previous connection settings.

**Don't change the time zone from the network.** For cars near a border, where the time zone keeps resetting to Beijing time. First pick the right time zone in the car settings, then turn on the toggle: the app turns off the system's automatic time zone from the network. Off by default. When the toggle is turned off, the previous value of the system setting comes back.

**Car interface language.** UI7 firmware only. The button opens BYD's hidden stock dialog with the full list of languages, including Russian, Ukrainian, and Polish. The firmware itself changes the language, the app writes nothing. For some owners, auto-parking stops working in Russian, then switch back to English with the same button.

---

## AI Insights

The dashboard card analyzes your stats for the last 7 days (compared with the previous 7) and shows a title, a short summary, a metrics table, and up to **5 recommendations**. It works **without internet**.

Everything is figured right on the device from trip and battery data. It refreshes itself once a day, and the result is cached. In the card's expanded window, the period switches between week and month.

### Where the Data Comes From

Everything is figured from the local Room database, **with no GPS, routes, or personal identifiers**:

- **Trips**: km, kWh, average consumption, speed, short trips (under 5 km), best/worst by consumption, cost
- **Idle drain with the motor running**: kWh and hours (`idle_drains`)
- **Night idle**: sessions that started between **10pm and 6am**
- **Charges**: AC/DC kWh, session count, price per kWh, total cost for the week
- **12V**: current voltage and the weekly trend (up to 7 days of history)
- **Cells**: max-min spread in mV from the car's live data
- **Temperature**: average outside temperature across trips

**Minimum for analysis:** at least **5 trips** in the last 7 days. Otherwise the card shows "Not enough data to analyze".

### How the Card Is Built

1. **Title and summary**: one main message for the week, chosen by the highest-priority rule (see below).
2. **Dynamics**: a week-over-week table: consumption, trips, % of short trips, average distance, idle drain with the motor running, night idle.
3. **Recommendations**: up to 5 bullets from matching rules, sorted by importance.

The local engine's logic lives in `LocalInsightEngine.kt`: deterministic thresholds plus string templates (`local_insight_*` in `strings.xml`). The text is localized into 6 languages (ru / en / zh / pt / pl / be).

### Title Priority

Whatever matters most goes in the title. The first rule to fire with the highest priority wins:

| Priority | Condition | Example title |
|-----------|---------|------------------|
| 90 | 12V under 12.0 V | "12V critically low" |
| 85 | Cell spread of 90 mV or more | "Large cell spread" |
| 80 | Consumption up over 15% vs. last week | "Consumption up 15% this week" |
| 78 | Night drain of 4+ kWh and 35%+ of idle | "Night idle drain" |
| 70 | Consumption up over 5% | "Consumption up 8% this week" |
| 60 | Consumption down over 5% | "Consumption down 10%" |
| 10 | Otherwise | "Consumption is stable" |

### Recommendations (Bullets)

A set of rules is checked in parallel, and the **top 5** by priority land in the card. Example topics:

| Topic | When it fires |
|------|-------------------|
| Night idle | 0.3+ kWh spent overnight with the motor running |
| DC costs more than AC | Both types are 3+ kWh, DC is 15%+ pricier |
| Heavy DC use | 2+ DC sessions, DC over AC × 1.5 |
| Short trips | 40%+ of trips are under 5 km |
| Idle with the motor running | 2+ kWh while parked |
| 12V low / falling | 12.0 to 12.5 V, or a downward weekly trend |
| Cell spread | 50-89 mV |
| Winter plus higher consumption | 5 °C or below and consumption rose |
| Best vs. worst trip | Spread of 5+ kWh/100 |
| Consumption improved | Down over 5% vs. last week |
| Highway driving | Average speed of 75+ km/h |
| High / low consumption | 28+ or 16 or under kWh/100 |
| More mileage / trips | +20% vs. last week |
| Heat plus AC | 25 °C or above, consumption of 22+ |
| Mixed charging | Both AC and DC in the same week |
| Cost | Currency per 100 km, or the week's charging cost |
| Good habits | Low night/day idle share, healthy 12V/cell balance |

Full rules and thresholds are in `LocalInsightEngine.kt` and the `LocalInsightEngineTest.kt` tests.

---

## ABRP: Live Telemetry

BYDMate can send live vehicle data to [A Better Route Planner](https://abetterrouteplanner.com/) (ABRP) through the official Iternio Telemetry API. ABRP uses this data so the route plan and the remaining-range estimate update from your battery's real state, instead of average book values.

<img src="docs/screenshots/settings-integrations-en.jpg" alt="Settings → Data & Services: ABRP" width="800">

The feature is **optional**, off by default, and turned on by hand in Settings.

ABRP version on the head unit: install 7.1.2 or older, for example from [APKMirror](https://www.apkmirror.com/apk/iternio-planning-ab/a-better-routeplanner-abrp/a-better-routeplanner-abrp-7-1-2-release/). In 7.1.4 and newer the car marker on the map moves in jumps or freezes. This is a bug in ABRP itself, BYDMate does not affect it.

### How to Get the Token

ABRP uses a "Generic Live Data Token", a separate token for each car in the garage:

1. Open [abetterrouteplanner.com](https://abetterrouteplanner.com/) and sign in.
2. Go to your garage and open the car you want live data for. The car must be **saved in the garage**, otherwise the token does not appear.
3. The gear icon, **"Car settings"** → **"Data"** → **"Connect live data"**.
4. Pick **"Generic"** from the provider list and tap **"Link"**. A long token string appears, this is the `User Token`.

**If "Generic" is not in the list**: switch the car model code in the ABRP garage to any popular BYD model (BYD Atto 3 or BYD Seal, for example), save, and Generic appears. After linking the token, you can switch the model code back.

### Setup in BYDMate

1. **Settings → Data & Services** → the **"ABRP - telemetry"** block.
2. Paste the token you got into the **"Live data token from ABRP"** field.
3. There is nothing else to set up: the send interval picks itself, once a second while driving, every 8 seconds while charging, every 30 seconds while parked. The old "interval" and "model code" fields from earlier versions are gone.
4. Tap **"Save ABRP"**, then turn on the **"Live data -> A Better Route Planner"** toggle. Without a saved token the toggle stays off and unusable.
5. The ABRP app on DiLink (or a browser on your phone) will now see live SOC, power, temperatures, and charge.

### What Is Sent

Only aggregated vehicle figures, no identifiers:

- **SOC**: current traction battery percent
- **Speed**: km/h
- **Power**: current traction power (negative while charging, as Iternio requires). On a hybrid the power is taken only from the battery voltage and current or from charging; if the car does not give them, the field is not sent.
- **Voltage / current**: traction battery voltage and current
- **HVAC setpoint**: the set climate temperature
- **Battery / cabin / exterior temp**: battery, cabin, and outside temperatures
- **Capacity**: rated battery capacity
- **Odometer**: mileage, km
- **Tire pressures**: pressure in all 4 tires
- **is_charging / is_parked**: state flags
- **is_dcfc / kwh_charged**: charging station type (DC vs. AC) and the kWh in the current session
- **soh**: real battery SoH, if the car reports it (confirmed on Leopard 3 and on DiLink 3.0, Yuan UP)

### What Is NOT Sent

- **No GPS coordinates by default.** ABRP runs as a separate Android app right on DiLink and reads its own location from the OS. When coordinates also come from BYDMate, the car on ABRP's map jumps between the two sources. The "Send coordinates to ABRP" setting is for one case: following the car in ABRP on a phone while ABRP in the car itself is not running. If ABRP is open in the car, leave it off.
- Also not sent: VIN, device ID, trip history, routes, user settings.

### How ABRP Figures the Remaining Range

ABRP picks a forecast from its own model library plus telemetry: current SOC, battery temperature, driving speed, wind, road profile, elevation changes. BYDMate does not send its own "estimated range" to ABRP, ABRP has its own, more accurate estimate for the specific route, which also factors in weather and terrain.

### Webhook: The Same Data to Your Own Server

The same JSON that goes to ABRP can be POSTed to your own address: Home Assistant, Node-RED, your own script on a VPS. If the server is unreachable, the sample is not dropped: it stays in a buffer of up to 1000 (the oldest are discarded once it is full). The next new sample is sent first, and if the server accepts it, buffered samples follow in bounded batches, oldest first, without blocking live samples or ABRP (use `utc` to determine the latest state; a timed-out reply may cause a duplicate). While the server is not answering, a retry is at most once a minute, and samples due during that pause are buffered too. The buffer lives in service memory until restart and is cleared whenever the URL changes, location sharing is turned off, or the webhook is disabled. The "Send archived samples if the connection was lost" toggle is on by default: turn it off to clear the buffer and send only the fresh sample after an outage.

**Setup**

1. **Settings → Data & Services** → the **"Webhook - telemetry"** block.
2. **URL**: `https://` only. Plain `http://` will not work (Android blocks unencrypted traffic, it is allowed only for `localhost`). If your server has no certificate, put Caddy or nginx with Let's Encrypt in front of it, or use a tunnel like Cloudflare Tunnel.
3. **Secret** (optional): a string sent in the `Authorization: Bearer <secret>` header. It lets your server tell your car apart from someone else's requests.
4. **"Send coordinates to the webhook"**: off by default. Turn it on only if the server is yours: `lat`, `lon`, `heading` are added to the JSON.
5. Tap **"Save webhook"**, then turn on the **"Live data -> your own server"** toggle.

**What Arrives**

`POST <your URL>`, `Content-Type: application/json`, one sample in the body:

```json
{"utc":1756040000,"soc":67,"speed":52.0,"power":18.4,"batt_temp":29.0,"ext_temp":24.5,
 "capacity":72.9,"odometer":12345.6,"cabin_temp":22.0,
 "tire_pressure_fl":2.5,"tire_pressure_fr":2.5,"tire_pressure_rl":2.4,"tire_pressure_rr":2.4,
 "is_charging":0,"is_parked":0,"soh":98.5,"car_model":"byd:leopard3"}
```

Fields and units follow the Iternio Telemetry API: `utc` in seconds, `power` in kW (as the car reports it), temperatures in °C, tire pressure in bar, `odometer` in km. Fields with no data (`speed` while parked, or `kwh_charged` outside a charging session, for example) are simply missing. Cadence: once a second while driving, every 8 seconds while charging, every 30 seconds while parked. The server's response is not read, only a 2xx status matters; after a failure the next attempt is 60 seconds later, and buffered samples catch up in bounded batches once the connection recovers.

The webhook works independently of ABRP: you can turn on just the webhook, just ABRP, or both.

**Home Assistant.** The third-party integration [byd-leopard3-ha-integration](https://github.com/vasyl127/byd-leopard3-ha-integration) can receive this webhook and shows the car in Home Assistant. It is made by another author: we do not review or support its code, so please send questions about it to its author.

---

## Build From Source

```bash
# Requires: JDK 17, Android SDK 34
git clone https://github.com/AndyShaman/BYDMate.git
cd BYDMate
./gradlew assembleDebug
```

---

## Tech Stack

- **Kotlin** 2.1 + **Jetpack Compose** + Material 3
- **Room** (SQLite) + **Hilt** (DI) + **OkHttp**
- **osmdroid** (OpenStreetMap) + **Coroutines/Flow**
- Min SDK 29 / Target SDK 29 / Compile SDK 34

---

## Troubleshooting

If something does not work, go through these steps, most of the time the first one solves it, and if not, you will help us find the cause fast.

**1. Reboot the head unit.** Press and hold the volume wheel until the screen reboots. Some features (split screen, for example) flip a system flag that only applies at boot, without a reboot the feature looks "broken" while everything is actually fine.

**2. Record logs.** Settings, "Status & Monitor" section, the **"Record logs"** button. Reproduce the problem (tap whatever does not work), then tap **"Stop recording"**. A `bydmate_logs_<date>.txt` file appears in `Download` (recording stops on its own after 2 hours if you forget). You can download the recorded file to your phone via a one-time local Wi-Fi QR code, and tap **"Copy summary"** for a PII-free technical support summary.

**3. Save the fid catalog.** Settings, "Status & Monitor" section, the **"Save fid catalog"** button. A `fid-dump-<date>.txt` file appears in `Download`. Different BYD models have different command catalogs, this file is how we adapt the app to your car.

**4. Send it to us.** Open a ticket in [GitHub Issues](https://github.com/AndyShaman/BYDMate/issues) and attach: your car model and DiLink generation, the BYDMate version, what you tapped and what you expected to see, and the files from steps 2-3.

Common cases:

- **Split screen or projection to cluster does not work**: reboot the head unit (step 1).
- **A command runs but the car does not react** (windows, sunroof, climate): your model most likely has a different command catalog, send logs and the fid catalog (steps 2-4).
- **Something broke after an update**: reboot the head unit; if that does not help, send logs.
- **The "Test model" button is gray, or the reply is an error**: the language model key was not saved, or the server does not answer, check it in Settings → Assistant → Connection. The button itself is under "More".
- **The wheel button does not react**: assign it again (Settings → Assistant → Button) and check that BYDMate's accessibility service has permission.
- **The agent replies with text, not voice**: turn on the "Speak agent replies" toggle and download a voice (Settings → Assistant → Voice).
- **The agent's voice is barely audible**: it goes through the system Voice channel, its volume is set separately from the music, use the volume buttons during the reply or the car's sound settings.
- **"Test model" passes, but the agent declines mid-conversation**: send logs in an Issue and note which connection and which model are selected.

---

## Credits

- **[BYD Trip Info](https://www.byd-seal-forum.de/forum/thread/1811-byd-trip-info-app/)** (`org.jayb.bydapp`) by jayb: the original DiLink trip app, an inspiration for BYDMate
- **[DiPlus](https://www.dilink.cn/)** (迪加) by Van Design: the bridge app to vehicle data, used in early BYDMate versions (no longer needed since 3.0.0)
- Weather data by [Open-Meteo.com](https://open-meteo.com/)
- **[@klimuts](https://github.com/klimuts)**: pointed out the auto_container mechanism for projecting the navigator to the cluster
- **@RBGboost**: reverse-engineered the factory HUD's SOME/IP protocol and built the original YandexHUD implementation. Yandex Navigator guidance on the head-up display in BYDMate is his code and his achievement. You can thank him on Telegram: [@RBGboost](https://t.me/RBGboost)
- **[byd-turnsignal-cameraview](https://github.com/sunlixWhyNotAvailable/byd-turnsignal-cameraview)** by sunlixWhyNotAvailable: open research into the DiLink camera and window interfaces that the turn-signal blind-spot camera feature is built on. The BYDMate implementation is written from scratch, but this research saved weeks of reverse engineering, thank you!
- **[denza-lab](https://github.com/xor777/denza-lab)** by xor777 (MIT licence): the way to read the car modules' fault codes and parse their answers. The manual scan in the "Diagnostics" card is built on his research and code.
- **[danijar2000](https://github.com/danijar2000)**: fix for 2GIS's projection to the cluster (2GIS used to quit when its task moved to the cluster display)

---

## Sponsor the Project

The project is non-commercial, built as a hobby. If you want to say thanks, the primary and easiest way is **Lava.top**: https://app.lava.top/ai-handler (international cards $/€, Apple Pay, PayPal, RU cards & SBP).

Other options (USDT EVM and YooMoney) and QR codes are in [SUPPORT.md](SUPPORT.md). If not, thanks anyway for your trust.

---

## License

**GNU General Public License v3.0 or later (`GPL-3.0-or-later`)**: free and open-source software.
See [LICENSE](LICENSE) for details and [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) for third-party components.

Copyright (C) 2026 [AndyShaman](https://github.com/AndyShaman)
