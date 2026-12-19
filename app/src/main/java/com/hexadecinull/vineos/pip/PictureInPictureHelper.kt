package com.hexadecinull.vineos.pip

/**
 * Pure (framework-free) Picture-in-Picture logic for the guest display: aspect-ratio clamping,
 * availability / permission decisions, PiP session state and which host chrome may be shown.
 * Kept free of Android types so it can be covered by plain JVM unit tests.
 */
object PictureInPictureHelper {
    /** Android only accepts PiP aspect ratios within [1/2.39, 2.39]. */
    const val MAX_ASPECT = 2.39

    /** Smallest PiP API level (Android 8.0). */
    const val MIN_PIP_SDK = 26

    /** [android.app.PictureInPictureParams.Builder.setSeamlessResizeEnabled] exists from Android 12. */
    const val SEAMLESS_RESIZE_SDK = 31

    /** AppOpsManager.MODE_ALLOWED / MODE_DEFAULT both mean the app may enter PiP. */
    const val APP_OP_MODE_ALLOWED = 0
    const val APP_OP_MODE_DEFAULT = 3

    data class AspectRatio(val numerator: Int, val denominator: Int) {
        val value: Double get() = numerator.toDouble() / denominator.toDouble()
    }

    // Fallback when the guest has not reported a size yet: a typical phone portrait ratio
    private val DEFAULT_ASPECT = AspectRatio(9, 16)
    private val MIN_CLAMPED = AspectRatio(100, 239)
    private val MAX_CLAMPED = AspectRatio(239, 100)

    /**
     * Aspect ratio for PictureInPictureParams, clamped into [1/2.39, 2.39] so setAspectRatio can never
     * throw IllegalArgumentException. Zero or negative sizes fall back to 9:16.
     */
    fun aspectRatio(width: Int, height: Int): AspectRatio {
        if (width <= 0 || height <= 0) return DEFAULT_ASPECT
        val ratio = width.toDouble() / height.toDouble()
        return when {
            ratio > MAX_ASPECT -> MAX_CLAMPED
            ratio < 1.0 / MAX_ASPECT -> MIN_CLAMPED
            else -> AspectRatio(width, height)
        }
    }

    fun isAppOpAllowed(mode: Int): Boolean = mode == APP_OP_MODE_ALLOWED || mode == APP_OP_MODE_DEFAULT

    /** Whether the device / app may enter PiP, and if not, why. */
    enum class Availability { AVAILABLE, UNSUPPORTED, PERMISSION_DENIED }

    fun availability(sdkInt: Int, hasFeature: Boolean, appOpMode: Int): Availability = when {
        sdkInt < MIN_PIP_SDK || !hasFeature -> Availability.UNSUPPORTED
        !isAppOpAllowed(appOpMode) -> Availability.PERMISSION_DENIED
        else -> Availability.AVAILABLE
    }

    fun supportsSeamlessResize(sdkInt: Int): Boolean = sdkInt >= SEAMLESS_RESIZE_SDK

    /** Result of a request to enter PiP, as reported back to the screen. */
    enum class EnterResult { ENTERED, UNSUPPORTED, PERMISSION_DENIED, FAILED }

    /** Chinese prompt for a failed PiP request; null when PiP was entered. */
    fun promptFor(result: EnterResult): PipPrompt? = when (result) {
        EnterResult.ENTERED -> null
        EnterResult.UNSUPPORTED -> PipPrompt(
            title = "无法开启悬浮小窗",
            message = "此设备不支持画中画（悬浮小窗）功能。",
            offerSettings = false,
        )
        EnterResult.PERMISSION_DENIED -> PipPrompt(
            title = "画中画权限已关闭",
            message = "系统已关闭本应用的画中画权限，无法显示悬浮小窗。请在设置中允许「画中画」后重试。",
            offerSettings = true,
        )
        EnterResult.FAILED -> PipPrompt(
            title = "无法开启悬浮小窗",
            message = "系统未能进入画中画模式，请稍后重试。",
            offerSettings = false,
        )
    }

    /** Settings intents to try, in order, for the app's PiP permission page. */
    fun settingsActions(): List<String> = listOf(
        "android.settings.PICTURE_IN_PICTURE_SETTINGS",
        "android.settings.APPLICATION_DETAILS_SETTINGS",
    )
}

data class PipPrompt(val title: String, val message: String, val offerSettings: Boolean)

/** Lifecycle of the guest PiP window as seen by the host UI. */
enum class PipPhase {
    /** Normal fullscreen guest display. */
    FULLSCREEN,

    /** PiP requested, waiting for the system to confirm. */
    ENTERING,

    /** The guest is shown in the PiP window. */
    IN_PIP,

    /** The PiP window was closed (dragged to the X); the app is in the background. */
    DISMISSED,
}

enum class PipEvent {
    ENTER_REQUESTED,
    ENTER_FAILED,
    MODE_ENTERED,
    MODE_EXITED,
    STOPPED,
    STARTED,
}

object PipStateMachine {
    /**
     * @param visible true while the activity is at least STARTED (PiP windows keep the activity STARTED).
     */
    fun reduce(phase: PipPhase, event: PipEvent, visible: Boolean = true): PipPhase = when (event) {
        PipEvent.ENTER_REQUESTED -> if (phase == PipPhase.IN_PIP) phase else PipPhase.ENTERING
        PipEvent.ENTER_FAILED -> if (phase == PipPhase.ENTERING) PipPhase.FULLSCREEN else phase
        PipEvent.MODE_ENTERED -> PipPhase.IN_PIP
        PipEvent.MODE_EXITED -> when (phase) {
            PipPhase.IN_PIP, PipPhase.ENTERING -> if (visible) PipPhase.FULLSCREEN else PipPhase.DISMISSED
            else -> phase
        }
        // Leaving PiP by closing the window ends in onStop with the activity no longer in PiP
        PipEvent.STOPPED -> if (phase == PipPhase.IN_PIP || phase == PipPhase.ENTERING || phase == PipPhase.DISMISSED) {
            PipPhase.DISMISSED
        } else {
            phase
        }
        // Back in the foreground: always a normal fullscreen UI unless the system still reports PiP
        PipEvent.STARTED -> if (visible) PipPhase.FULLSCREEN else phase
    }

    /** True while the guest should be presented clean, without host chrome. */
    fun hidesChrome(phase: PipPhase): Boolean = phase == PipPhase.ENTERING || phase == PipPhase.IN_PIP
}

/** Which host UI pieces over the guest display are allowed to show. */
data class GuestChromeVisibility(
    val controls: Boolean,
    val revealHandle: Boolean,
    val statusOverlay: Boolean,
    val threeFingerMenu: Boolean,
)

object GuestChrome {
    fun visibility(
        inPip: Boolean,
        controlsRequested: Boolean,
        guestActive: Boolean,
        revealHandleWanted: Boolean,
        statusOverlayWanted: Boolean,
    ): GuestChromeVisibility = if (inPip) {
        GuestChromeVisibility(controls = false, revealHandle = false, statusOverlay = false, threeFingerMenu = false)
    } else {
        GuestChromeVisibility(
            controls = controlsRequested && guestActive,
            revealHandle = revealHandleWanted && !controlsRequested,
            statusOverlay = statusOverlayWanted,
            threeFingerMenu = true,
        )
    }
}
