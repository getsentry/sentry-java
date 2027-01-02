package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Dialog
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class NavEffectOwnerTest {

  private val profileActivity = ProfileActivity()
  private val viewLifecycleOwner = ViewLifecycleOwner()

  @Test
  fun `an owner has the lifecycle of the LifecycleOwner it's created from, and the host activity`() {
    val owner = NavEffectOwner(viewLifecycleOwner, profileActivity)

    assertThat(owner.lifecycle).isSameInstanceAs(viewLifecycleOwner.lifecycle)
    assertThat(owner.hostActivity).isSameInstanceAs(profileActivity)
  }

  @Test
  fun `an owner that is the activity is named after the activity's class`() {
    val owner = NavEffectOwner(profileActivity, profileActivity)

    assertThat(owner.name).isEqualTo("ProfileActivity")
  }

  @Test
  fun `an owner that is the activity is named after the activity's class, even in an overlay window`() {
    val owner = NavEffectOwner(profileActivity, profileActivity, isInOverlayWindow = true)

    assertThat(owner.name).isEqualTo("ProfileActivity")
  }

  @Test
  fun `an owner whose LifecycleOwner shares the activity's lifecycle is named after the activity's class`() {
    val lifecycleOwner =
      object : LifecycleOwner {
        override val lifecycle: Lifecycle = profileActivity.lifecycle
      }

    val owner = NavEffectOwner(lifecycleOwner, profileActivity)

    assertThat(owner.name).isEqualTo("ProfileActivity")
  }

  @Test
  fun `an owner that isn't the activity is named Fragment`() {
    val owner = NavEffectOwner(viewLifecycleOwner, profileActivity)

    assertThat(owner.name).isEqualTo("Fragment")
  }

  @Test
  fun `an owner that isn't the activity and is in an overlay window is named Dialog`() {
    val owner = NavEffectOwner(viewLifecycleOwner, profileActivity, isInOverlayWindow = true)

    assertThat(owner.name).isEqualTo("Dialog")
  }

  @Test
  fun `an owner whose activity is unknown is named after its LifecycleOwner's class`() {
    val owner = NavEffectOwner(viewLifecycleOwner, hostActivity = null)

    assertThat(owner.name).isEqualTo("ViewLifecycleOwner")
  }

  @Test
  fun `an owner whose activity is unknown is named after its LifecycleOwner's class, even in an overlay window`() {
    val owner = NavEffectOwner(viewLifecycleOwner, hostActivity = null, isInOverlayWindow = true)

    assertThat(owner.name).isEqualTo("ViewLifecycleOwner")
  }

  @Test
  fun `isHostActivity - is true for an owner that is the activity`() {
    val owner = NavEffectOwner(profileActivity, profileActivity)

    assertThat(owner.isHostActivity).isTrue()
  }

  @Test
  fun `isHostActivity - is true for an owner whose LifecycleOwner shares the activity's lifecycle`() {
    val lifecycleOwner =
      object : LifecycleOwner {
        override val lifecycle: Lifecycle = profileActivity.lifecycle
      }

    val owner = NavEffectOwner(lifecycleOwner, profileActivity)

    assertThat(owner.isHostActivity).isTrue()
  }

  @Test
  fun `isHostActivity - is false for an owner that isn't the activity`() {
    val owner = NavEffectOwner(viewLifecycleOwner, profileActivity)

    assertThat(owner.isHostActivity).isFalse()
  }

  @Test
  fun `isHostActivity - is false if the activity isn't a LifecycleOwner`() {
    val owner = NavEffectOwner(viewLifecycleOwner, hostActivity = Activity())

    assertThat(owner.isHostActivity).isFalse()
  }

  @Test
  fun `isHostActivity - is false if the activity is unknown`() {
    val owner = NavEffectOwner(profileActivity, hostActivity = null)

    assertThat(owner.isHostActivity).isFalse()
  }

  @Test
  fun `findOverlayRootView() - returns null for a view in the activity's own window`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val view = View(activity)
    activity.setContentView(FrameLayout(activity).apply { addView(view) })
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(view.isAttachedToWindow).isTrue()

    assertThat(view.findOverlayRootView(activity)).isNull()
  }

  @Test
  fun `findOverlayRootView() - returns the root view of the dialog that displays the view`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val dialog = Dialog(activity)
    val view = viewInDialogShownBy(activity, dialog)

    assertThat(view.findOverlayRootView(activity)).isSameInstanceAs(dialog.window?.decorView)
  }

  @Test
  fun `findOverlayRootView() - returns null for a view that isn't attached to a window`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    assertThat(View(activity).findOverlayRootView(activity)).isNull()
  }

  @Test
  fun `findOverlayRootView() - returns null if the activity is unknown`() {
    val view = viewInDialogShownBy(Robolectric.buildActivity(Activity::class.java).setup().get())

    assertThat(view.findOverlayRootView(null)).isNull()
  }

  @Test
  fun `findOverlayRootView() - returns null while the activity has no decor view`() {
    val activity = Robolectric.buildActivity(Activity::class.java).get()
    val view = viewInDialogShownBy(Robolectric.buildActivity(Activity::class.java).setup().get())

    assertThat(view.findOverlayRootView(activity)).isNull()
  }

  /** An Activity that is a `LifecycleOwner`, as a `ComponentActivity` is. */
  private class ProfileActivity : Activity(), LifecycleOwner {
    override val lifecycle: Lifecycle = LifecycleRegistry.createUnsafe(this)
  }

  /**
   * The `LifecycleOwner` of the content of an owner that isn't an Activity, as a Fragment's view
   * `LifecycleOwner` is.
   */
  private class ViewLifecycleOwner : LifecycleOwner {
    override val lifecycle: Lifecycle = LifecycleRegistry.createUnsafe(this)
  }

  /** A view attached to the window of [dialog], which [activity] shows. */
  private fun viewInDialogShownBy(activity: Activity, dialog: Dialog = Dialog(activity)): View {
    val view = View(activity)
    dialog.apply {
      setContentView(view)
      show()
    }
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(view.isAttachedToWindow).isTrue()
    return view
  }
}
