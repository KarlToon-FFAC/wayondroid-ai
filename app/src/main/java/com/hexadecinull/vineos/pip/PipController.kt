package com.hexadecinull.vineos.pip

import android.app.Activity
import android.app.AppOpsManager
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Rational
import androidx.compose.runtime.staticCompositionLocalOf
import com.hexadecinull.vineos.pip.PictureInPictureHelper.EnterResult

/** Lets the guest display screen ask the hosting activity to float it in a PiP window. */
interface PipRequester {
    /** Current PiP phase, owned by the activity. */
    val phase: PipPhase

    /** True while host chrome over the guest must stay hidden (entering or in PiP). */
    val hidesChrome: Boolean get() = PipStateMachine.hidesChrome(phase)

    /** Dismiss-safe request; never throws. */
    fun enter(guestWidth: Int, guestHeight: Int, sourceRect: Rect?): EnterResult

    /** Keeps the PiP aspect ratio in sync when the guest resolution changes. */
    fun updateGuestSize(guestWidth: Int, guestHeight: Int, sourceRect: Rect?)

    /** Opens the app's PiP permission settings (falls back to the app details page). */
    fun openPipSettings()
}

val LocalPipRequester = staticCompositionLocalOf<PipRequester?> { null }

/** Android side of PiP: availability checks, params building and settings navigation. */
object PipController {
    fun availability(context: Context): PictureInPictureHelper.Availability {
        val sdk = Build.VERSION.SDK_INT
        if (sdk < PictureInPictureHelper.MIN_PIP_SDK) return PictureInPictureHelper.Availability.UNSUPPORTED
        val feature = context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        return PictureInPictureHelper.availability(sdk, feature, pipAppOpMode(context))
    }

    @Suppress("DEPRECATION")
    private fun pipAppOpMode(context: Context): Int = try {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
        if (ops == null) {
            PictureInPictureHelper.APP_OP_MODE_DEFAULT
        } else if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE, Process.myUid(), context.packageName)
        } else {
            ops.checkOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE, Process.myUid(), context.packageName)
        }
    } catch (e: RuntimeException) {
        // Unknown op on an unusual ROM: let enterPictureInPictureMode decide
        PictureInPictureHelper.APP_OP_MODE_DEFAULT
    }

    fun buildParams(guestWidth: Int, guestHeight: Int, sourceRect: Rect?): PictureInPictureParams {
        val aspect = PictureInPictureHelper.aspectRatio(guestWidth, guestHeight)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(aspect.numerator, aspect.denominator))
        if (sourceRect != null && !sourceRect.isEmpty) builder.setSourceRectHint(Rect(sourceRect))
        if (PictureInPictureHelper.supportsSeamlessResize(Build.VERSION.SDK_INT)) builder.setSeamlessResizeEnabled(true)
        return builder.build()
    }

    fun enter(activity: Activity, guestWidth: Int, guestHeight: Int, sourceRect: Rect?): EnterResult {
        when (availability(activity)) {
            PictureInPictureHelper.Availability.UNSUPPORTED -> return EnterResult.UNSUPPORTED
            PictureInPictureHelper.Availability.PERMISSION_DENIED -> return EnterResult.PERMISSION_DENIED
            PictureInPictureHelper.Availability.AVAILABLE -> Unit
        }
        return try {
            if (activity.enterPictureInPictureMode(buildParams(guestWidth, guestHeight, sourceRect))) {
                EnterResult.ENTERED
            } else {
                EnterResult.FAILED
            }
        } catch (e: IllegalStateException) {
            // PiP turned off for the app, or the activity is not in a state that allows PiP
            if (availability(activity) == PictureInPictureHelper.Availability.PERMISSION_DENIED) {
                EnterResult.PERMISSION_DENIED
            } else {
                EnterResult.FAILED
            }
        } catch (e: SecurityException) {
            EnterResult.PERMISSION_DENIED
        } catch (e: IllegalArgumentException) {
            EnterResult.FAILED
        }
    }

    fun updateParams(activity: Activity, guestWidth: Int, guestHeight: Int, sourceRect: Rect?) {
        if (Build.VERSION.SDK_INT < PictureInPictureHelper.MIN_PIP_SDK) return
        try {
            activity.setPictureInPictureParams(buildParams(guestWidth, guestHeight, sourceRect))
        } catch (e: RuntimeException) {
            // Params are best-effort; a failure here must never disturb the running guest
        }
    }

    fun openPipSettings(context: Context) {
        val uri = Uri.fromParts("package", context.packageName, null)
        for (action in PictureInPictureHelper.settingsActions()) {
            try {
                context.startActivity(Intent(action, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: ActivityNotFoundException) {
                // try the next fallback
            } catch (e: SecurityException) {
                // try the next fallback
            }
        }
    }
}
