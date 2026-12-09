package dev.wildware.agents.app

import androidx.compose.runtime.mutableIntStateOf
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIImageView
import platform.UIKit.UIView
import platform.UIKit.UIViewAutoresizingFlexibleHeight
import platform.UIKit.UIViewAutoresizingFlexibleWidth

/**
 * The on/off switch for [BackgroundDrawPause]. False puts things back as they were: Compose's own
 * pause only, with the screen rebuilds in [RenderRefreshPolicy] as the safety net.
 */
internal const val PauseDrawingInBackground = true

/**
 * Keeps the Compose screen from drawing while the app is in the background, so its letters can't
 * go blank (JetBrains CMP-5978, see [RenderRefreshPolicy]).
 *
 * Compose already stops its own frame loop when the app goes to the background. But its view still
 * draws one frame on the spot whenever iOS asks it to show itself: when it first joins a window (an
 * app started in the background for a push or a fetch), and when its size changes (iOS lays apps
 * out again in the background to take app-switcher pictures). iOS never asks a hidden view to show
 * itself. So the screen is hidden from the moment the app goes to the background until it is about
 * to come back, and from the start if it is built in the background. Showing it again makes Compose
 * draw a fresh frame. `IosRenderRefresh.kt` watches the app and calls [pause] and [resume].
 *
 * Hiding uses only UIKit's public `hidden`, on the view Compose hands us: no Compose internals, so a
 * Compose upgrade can't break it, only make it unneeded. While hidden, a still picture of the last
 * frame stands in its place, so the app switcher shows the app as it was.
 *
 * Compose's pop-ups (menus, dialogs) live in a view of their own beside the screen and are not hidden.
 * They are rarely open in the background, and draw with a graphics context of their own.
 */
@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
internal object BackgroundDrawPause {
    private var screen: WeakReference<UIView>? = null
    private var hidden: UIView? = null
    private var stillPicture: UIView? = null

    /** [view] is the new screen. Hidden at once if the app is in the background. */
    fun attach(view: UIView) {
        if (!PauseDrawingInBackground) return
        // The old screen is going away: take its picture down, wherever it was put.
        resume()
        screen = WeakReference(view)
        if (appInBackground()) pause()
    }

    /** The app went to the background: hide the screen. */
    fun pause() {
        if (!PauseDrawingInBackground || hidden != null) return
        val view = screen?.get() ?: return
        // Picture first: a hidden view has nothing to take a picture of.
        stillPicture = takeStillPicture(view)
        view.hidden = true
        hidden = view
    }

    /**
     * Read by the screen's root as it draws, and bumped by [resume]: a change makes Compose draw the
     * whole screen again, as showing the view alone may not.
     */
    val redraws = mutableIntStateOf(0)

    /** The app is coming back: show the screen again and draw a fresh frame. */
    fun resume() {
        stillPicture?.removeFromSuperview()
        stillPicture = null
        hidden?.hidden = false
        hidden = null
        redraws.intValue++
    }

    /**
     * A picture of what [view] shows now, put just above it. Copied from what is already on screen, so
     * Compose draws nothing for it. None if the view isn't on screen yet.
     */
    private fun takeStillPicture(view: UIView): UIView? {
        val parent = view.superview ?: return null
        if (view.window == null) return null
        val bounds = view.bounds
        val empty = bounds.useContents { size.width <= 0.0 || size.height <= 0.0 }
        if (empty) return null
        val image = UIGraphicsImageRenderer(bounds = bounds).imageWithActions { _ ->
            view.drawViewHierarchyInRect(bounds, afterScreenUpdates = false)
        }
        val picture = UIImageView(image = image)
        picture.setFrame(view.frame)
        picture.autoresizingMask = UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
        picture.userInteractionEnabled = false
        parent.insertSubview(picture, aboveSubview = view)
        return picture
    }
}
