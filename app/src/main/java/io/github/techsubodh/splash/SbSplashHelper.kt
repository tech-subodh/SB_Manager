package io.github.techsubodh.splash

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Java-friendly splash screen integration helper:
 * 1. Call [install] BEFORE `super.onCreate(savedInstanceState)` in the launcher Activity.
 * 2. Call [attachOverlayIfColdStart] right after `setContentView(...)`.
 *
 * Plays the dynamic server-driven [SbLaunchOverlayView] once per cold process start
 * while refreshing `launch-config.json` asynchronously for the next launch.
 */
object SbSplashHelper {

    private val overlayPlayedThisProcess = AtomicBoolean(false)

    /**
     * Installs `androidx.core.splashscreen` and immediately hands off to the Activity
     * so there is zero double-splash delay behind [SbLaunchOverlayView].
     */
    @JvmStatic
    fun install(activity: Activity?) {
        if (activity == null) return
        try {
            activity.installSplashScreen()
        } catch (_: Throwable) {
            // Never block cold launch if a custom OEM theme interferes.
        }
    }

    /**
     * Attaches [SbLaunchOverlayView] on cold start (`savedInstanceState == null`, once per
     * process) reading cached/asset JSON synchronously (0ms block), and triggers a silent
     * background refresh from GitHub HTTPS raw config for the next launch.
     */
    @JvmStatic
    @JvmOverloads
    fun attachOverlayIfColdStart(
        activity: Activity?,
        savedInstanceState: Bundle?,
        onFinished: Runnable? = null,
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        // Always refresh config asynchronously on cold launch so updates arrive for next start.
        if (savedInstanceState == null) {
            LaunchConfigRepository.refreshFromRemote(activity)
        }
        if (savedInstanceState != null || !overlayPlayedThisProcess.compareAndSet(false, true)) {
            return
        }
        val root = (activity.window?.decorView as? ViewGroup)
            ?: activity.findViewById(android.R.id.content)
            ?: return
        val config = LaunchConfigRepository.readLocal(activity)
        val controller = try {
            activity.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        } catch (_: Throwable) {
            null
        }
        val prevLightStatus = controller?.isAppearanceLightStatusBars
        val prevLightNav = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = config.statusBarDark
        controller?.isAppearanceLightNavigationBars = config.statusBarDark

        val overlay = SbLaunchOverlayView(activity, config) {
            if (prevLightStatus != null) controller.isAppearanceLightStatusBars = prevLightStatus
            if (prevLightNav != null) controller.isAppearanceLightNavigationBars = prevLightNav
            onFinished?.run()
        }
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        root.addView(overlay, params)
        overlay.elevation = 100f
        overlay.post { overlay.start() }
    }
}
