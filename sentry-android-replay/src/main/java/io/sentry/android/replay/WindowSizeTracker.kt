package io.sentry.android.replay

import android.graphics.Point
import android.view.View
import android.view.ViewTreeObserver
import io.sentry.SentryLevel.WARNING
import io.sentry.SentryOptions
import io.sentry.android.replay.util.addOnPreDrawListenerSafe
import io.sentry.android.replay.util.hasSize
import io.sentry.android.replay.util.removeOnPreDrawListenerSafe
import io.sentry.util.AutoClosableReentrantLock
import io.sentry.vendor.curtains.OnRootViewsChangedListener
import io.sentry.vendor.curtains.phoneWindow
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Reports the size of the app's latest root view to [windowCallback] whenever it changes. */
internal class WindowSizeTracker(
  private val options: SentryOptions,
  private val windowCallback: WindowCallback,
) : OnRootViewsChangedListener {

  private val rootViews = ArrayList<WeakReference<View>>()
  private val lastKnownWindowSize = Point()
  private val rootLayoutListeners = WeakHashMap<View, View.OnLayoutChangeListener>()
  private val rootViewsLock = AutoClosableReentrantLock()

  val currentRoot: View?
    get() = rootViewsLock.acquire().use { rootViews.lastOrNull()?.get() }

  override fun onRootViewsChanged(root: View, added: Boolean) {
    if (added && root.phoneWindow == null) {
      options.logger.log(WARNING, "Root view does not have a phone window, skipping.")
      return
    }
    // sized outside the lock: the size callback reaches the recorder, which may call back in
    val rootToSize: View?
    rootViewsLock.acquire().use {
      if (added) {
        rootViews.add(WeakReference(root))
        attachLayoutListener(root)
        rootToSize = root
      } else {
        detachLayoutListener(root)
        rootViews.removeAll { it.get() == root }

        val newRoot = currentRoot
        if (newRoot != null && root != newRoot) {
          attachLayoutListener(newRoot)
          rootToSize = newRoot
        } else {
          rootToSize = null
        }
      }
    }
    rootToSize?.let { determineWindowSize(it) }
  }

  /**
   * Activities that handle their own configuration changes (e.g. Unity, video players via
   * `android:configChanges="orientation|screenSize|..."`) keep the same root view across rotations,
   * so [onRootViewsChanged] never fires and [determineWindowSize] would never re-detect the new
   * dimensions. Watch the root for layout-time size changes to catch these cases.
   */
  private fun attachLayoutListener(root: View) {
    if (rootLayoutListeners.containsKey(root)) return
    val listener =
      View.OnLayoutChangeListener {
        v,
        left,
        top,
        right,
        bottom,
        oldLeft,
        oldTop,
        oldRight,
        oldBottom ->
        val width = right - left
        val height = bottom - top
        val oldWidth = oldRight - oldLeft
        val oldHeight = oldBottom - oldTop
        if (width == oldWidth && height == oldHeight) return@OnLayoutChangeListener
        // ignore non-latest roots so a dialog stays sized for itself, not its background activity.
        if (v != currentRoot) return@OnLayoutChangeListener
        determineWindowSize(v)
      }
    rootLayoutListeners[root] = listener
    root.addOnLayoutChangeListener(listener)
  }

  private fun detachLayoutListener(root: View) {
    rootLayoutListeners.remove(root)?.let { root.removeOnLayoutChangeListener(it) }
  }

  fun determineWindowSize(root: View) {
    if (root.hasSize()) {
      if (root.width != lastKnownWindowSize.x || root.height != lastKnownWindowSize.y) {
        lastKnownWindowSize.set(root.width, root.height)
        windowCallback.onWindowSizeChanged(root.width, root.height)
      }
    } else {
      root.addOnPreDrawListenerSafe(
        object : ViewTreeObserver.OnPreDrawListener {
          override fun onPreDraw(): Boolean {
            // in case the root changed in the meantime, ignore the preDraw of the outdate root
            if (root != currentRoot) {
              root.removeOnPreDrawListenerSafe(this)
              return true
            }
            if (root.hasSize()) {
              root.removeOnPreDrawListenerSafe(this)
              if (root.width != lastKnownWindowSize.x || root.height != lastKnownWindowSize.y) {
                lastKnownWindowSize.set(root.width, root.height)
                windowCallback.onWindowSizeChanged(root.width, root.height)
              }
            }
            return true
          }
        },
      )
    }
  }

  fun reset() {
    lastKnownWindowSize.set(0, 0)
    rootViewsLock.acquire().use {
      rootViews.forEach { it.get()?.let { root -> detachLayoutListener(root) } }
      rootViews.clear()
    }
  }
}
