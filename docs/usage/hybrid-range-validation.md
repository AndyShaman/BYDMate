# Leopard 5 validation

The actual-car validation gate is open work. The owner confirmed that BYDMate is installed in the car and that any existing data is there, with no recording available on this MacBook. No vehicle readings, prediction accuracy, or fuel-gauge calibration have been verified.

Local unit tests and replay fixtures establish software behavior. They do not establish the meaning, freshness, or accuracy of the signals supplied by this Leopard 5. Learned-range integration remains gated on usable vehicle observations under the approved design.

## Retrieve existing evidence

In the installed app, use Settings → Service & Data → Data → Save configuration. Select **Tables** (trips, charging, statistics). The saved archive is in Download and has a Share action. Existing trip tables can establish recorded boundary counters and history; they may not contain the continuous readings needed to assess learning windows.

The sensor recorder is available in debug/test builds. Its output can help inspect changing vehicle readings. Do not assume that the installed build has this action or that an existing backup contains such a recording.

## Signal feasibility

For each supplied recording, record its file path, app version, vehicle identity, time basis, missing fields and sampling gaps. Preserve unknown values. Do not replace missing engine evidence with an assumption that the engine was off.

| Check | Required evidence | Status |
| --- | --- | --- |
| Battery | SOC and cumulative electrical usage with producer timestamps | Not supplied |
| Motion | Speed and observed distance or odometer, including stationary sections | Not supplied |
| Engine | Fresh RPM and engine-assisted distance where available | Not supplied |
| Petrol | Cumulative fuel use and tank percentage | Not supplied |
| City learning | Qualifying electric-only windows from ordinary city drives | Not supplied |
| Petrol learning | Qualifying charge-sustaining windows from longer drives | Not supplied |
| Tank conversion | Observed gauge behavior and owner-confirmed usable capacity/reserve | Not supplied |

Evaluate the approved thresholds without changing them to make a recording pass. Count rejected windows by reason. Report how often ordinary short trips produce no accepted window. Battery depletion during engine-assisted driving still belongs in factual usage, but does not prove electric-only range behavior.

The current energydata importer derives its start odometer through `OdometerMarks` from finish minus distance. That start is inferred, not an observed boundary. It cannot establish the strict imported-row/checkpoint match required by the approved design. Preserve this distinction when reviewing exported history; a non-null start value alone does not prove a match.

## Accounting acceptance

Verify known zero versus unknown, stationary fuel use, missing counters, restart, charging and refuelling, independent Trip A/B resets, and transitions between native recording and saved car history. A saved car trip and overlapping native fragments must contribute only once. Confirm that late fuel attachment does not erase electrical usage or count distance twice.

## Prediction acceptance

Keep complete drives separate between learning and evaluation. Record the drive IDs in each set; do not train on windows from a held-out drive. Compare independent city-electric and longer charge-sustaining drives with the car baseline. Record the prediction timestamp, selected conditions, reserve, evidence state, observed outcome, and comparable error for both predictions. Report sample counts and exclusions alongside errors.

Include changed temperatures, idling, stale or missing signals, and new readings after a restart. Verify that unsupported conditions show missing evidence rather than a substituted car value. There are no accuracy results yet.

## Release evidence

Record local test commands and their actual output in the temporary implementation plan. Record the final APK version, signature type and checksum at delivery. A built APK alone does not pass the actual-car gate. Installation, vehicle observations and held-out accuracy checks remain separate, pending work.
