# DiLink 3.0: navigation on the instrument cluster

This fork adds cluster projection on DiLink 3.0 "1-for-2" head units: BYD Han EV 2023 and
other cars on the Qualcomm `trinket` (SM6125) platform with Android 10. On these units
BYDMate 5.0.0 stopped with "cluster display not found" (upstream issue #215).

## Why upstream BYDMate found no cluster display

On DiLink 5.0 / Leopard 3 the cluster projection surfaces (`fission_bg_XDJAScreenProjection_*`)
always exist, and BYDMate only has to find them. On DiLink 3.0 the cluster is drawn by a Qt
process in its own container. **The Android side has no cluster display until the head unit
asks for one.** The issue #215 dump shows this:

```
product=DiLink3.0 platform=trinket fission_single_os=0
services container=[AutoContainer, AutoContainerNative]
daemon displays: 0:"Built-in Screen" 1920x1080      <- only the main screen
```

## How the cluster display is requested

A shell-uid (`uid=2000`) process sends two commands to the `AutoContainer` binder service.
The call is transaction 2, `sendInfo(int type, int info, String str)`, with interface
`android.os.IAutoContainer`:

| Step | Command | Effect |
|------|---------|--------|
| 1 | `sendInfo(1000, 16, "")` | Qt switches the cluster into projection mode |
| 2 | wait ~3 s | |
| 3 | `sendInfo(1000, 35, "")` | Qt asks the container service for a surface. `AutoDisplayService.createVirtualDisplay()` creates `fission_bg_xdjaVirtualSurface`, 1920x720, `FLAG_PRESENTATION`, ~300 ms later |
| 4 | `am start --display <id> --windowingMode 5 <pkg>` (or a task move) | the navigator runs on the cluster |
| undo | `sendInfo(1000, 18, "")`, 1 s, `sendInfo(1000, 0, "")` | projection closed, Qt shows its own cluster again |

The same thing as a shell command: `service call AutoContainer 2 i32 1000 i32 35 s16 ""`.

Sources:

* **DashCast** ([Kiroha/byd-dashcast](https://github.com/Kiroha/byd-dashcast), MIT): a logcat
  capture on a BYD Seal EU with DiLink 3.0 on the same `trinket` platform. See
  `cluster/display/ClusterManager.kt` there.
* **On-car check**: BYD Han EV 2023, DiLink 3.0, `trinket`, `fission_single_os=0`. The
  fork's build projects the navigator onto the cluster with this sequence.

## What the fork changes

* `helper/ClusterActivation.kt`, `HelperDaemon.kt`: a new daemon verb,
  `TX_ACTIVATE_CLUSTER_DISPLAY` (wire number 79). It sends 16, waits 3 s, then sends 35. The
  daemon sends nothing unless all three conditions hold:
  * Android 10 (SDK 29);
  * `AutoContainerNative` is registered;
  * `ro.build.system.fission_single_os` is not `1`.

  Every other firmware gets the answer UNSUPPORTED and its cluster is left alone. This protects
  the Song family from the old black-rectangle problem (#85/#62). The auto_container allowlist
  grows from {16, 18, 0} to {16, 18, 0, 35}.
* `ClusterProjectionManager.project()`: when no cluster display is found and the
  "auto-container" setting is on, the app writes the compositor marker first, then asks the
  daemon for the activation and waits up to 10 s for the display. After that the normal direct
  or VD pipeline runs. If no display appears, the app sends 18 → 0 right away and shows the
  usual "no display" toast. Projection off and boot recovery reuse the existing 18 → 0
  power-down.
* `resolveClusterDisplay()`: if nothing else matched, the app-side lookup also accepts a
  `fission`/`xdja` display. The app can then build the overlay/VD fallback on it instead of
  being forced into direct-only mode.

## Testing on the car

1. Settings → cluster projection: pick the navigator. Leave "auto-container" on (the default).
2. Press the star key or start projection. Activation takes about 3–4 s the first time.
3. The first attempt may fall back to the VD pipeline, and BYDMate may say a reboot is needed
   for freeform. That is the normal `enable_freeform_support` behaviour. After one reboot the
   direct mode works.
4. If something goes wrong, send the log: Settings → "Service and data" → "Record logs". The
   cluster journal has `cluster activation …` lines, and the daemon logs
   `bydmate_helper: cluster activation sendInfo(1000, N) ok=…`.

Manual check without the app, over adb:

```sh
adb shell service call AutoContainer 2 i32 1000 i32 16 s16 '""'
sleep 3
adb shell service call AutoContainer 2 i32 1000 i32 35 s16 '""'
adb shell dumpsys display | grep -i xdja       # expect fission_bg_xdjaVirtualSurface
# undo:
adb shell service call AutoContainer 2 i32 1000 i32 18 s16 '""'; sleep 1
adb shell service call AutoContainer 2 i32 1000 i32 0 s16 '""'
```
