package com.bydmate.app.helper

/**
 * DiLink 3.0 cluster display activation (TX_ACTIVATE_CLUSTER_DISPLAY).
 *
 * On DiLink 3.0 "1-for-2" fission firmware the instrument cluster is drawn by a Qt process in its
 * own container, and the Android side has no cluster display at all until the head unit asks
 * for one: sendInfo(1000, 16) puts Qt into projection mode, and sendInfo(1000, 35) makes the
 * container service create the `fission_bg_xdjaVirtualSurface` VirtualDisplay (1920x720 on a
 * 12.3" cluster) that an app can then be launched onto. The sequence is the one byd-dashcast
 * (MIT, BYD Seal EU, same Qualcomm "trinket" platform) captured from on-car logcat; it was also
 * verified on a BYD Han EV 2023.
 *
 * Gate: the commands go out only where that backend exists — Android 10 (DiLink 3.0/4.0),
 * `AutoContainerNative` registered, and not a single-OS fission build. Everywhere else the
 * daemon answers UNSUPPORTED without touching the cluster: powering the compositor up on a car
 * without a projection backend is what left the Song family with a black rectangle (#85/#62).
 */
internal object ClusterActivation {

    /** Android 10: DiLink 3.0 (and 4.0, whose cluster display pre-exists and never gets here). */
    const val SUPPORTED_SDK = 29

    /** auto_container command that switches Qt into projection mode (also the "power-up"). */
    const val CMD_PROJECTION_ON = 16

    /** auto_container command that makes the container create the cluster VirtualDisplay. */
    const val CMD_CREATE_DISPLAY = 35

    /**
     * Whether this firmware has the Qt projection backend the activation talks to.
     * [singleOs] is `ro.build.system.fission_single_os` (null/blank when absent);
     * [nativeServiceCheck] is the output of `service check AutoContainerNative`.
     */
    fun supported(sdkInt: Int, singleOs: String?, nativeServiceCheck: String): Boolean =
        sdkInt == SUPPORTED_SDK &&
            singleOs?.trim() != "1" &&
            nativeServiceCheck.contains("AutoContainerNative: found")

    /**
     * Testable core: [send] issues one auto_container command and reports whether it was
     * accepted, [sleep] waits between the two. The second command goes out even when the first
     * reports a failure (the shell exit code is not a reliable verdict on every firmware), but the
     * outcome is SENT only when both were accepted.
     */
    fun activate(send: (Int) -> Boolean, sleep: (Long) -> Unit): Int {
        val on = send(CMD_PROJECTION_ON)
        sleep(HelperBinderProtocol.CLUSTER_ACTIVATION_GAP_MS)
        val created = send(CMD_CREATE_DISPLAY)
        return if (on && created) {
            HelperBinderProtocol.CLUSTER_ACTIVATION_SENT
        } else {
            HelperBinderProtocol.CLUSTER_ACTIVATION_FAILED
        }
    }
}
