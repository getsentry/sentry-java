package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Dialog
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class IsInDialogWindowOfTest {

  @Test
  fun `isInDialogWindowOf() - returns false for a view in the activity's own window`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val view = View(activity)
    activity.setContentView(FrameLayout(activity).apply { addView(view) })
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(view.isAttachedToWindow).isTrue()

    assertThat(view.isInDialogWindowOf(activity)).isFalse()
  }

  @Test
  fun `isInDialogWindowOf() - returns true for a view in a dialog shown by the activity`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val view = View(activity)
    Dialog(activity).apply {
      setContentView(view)
      show()
    }
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(view.isAttachedToWindow).isTrue()

    assertThat(view.isInDialogWindowOf(activity)).isTrue()
  }

  @Test
  fun `isInDialogWindowOf() - returns false for a view that isn't attached to a window`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    assertThat(View(activity).isInDialogWindowOf(activity)).isFalse()
  }

  @Test
  fun `isInDialogWindowOf() - returns false without an activity`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val view = View(activity)
    Dialog(activity).apply {
      setContentView(view)
      show()
    }
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(view.isAttachedToWindow).isTrue()

    assertThat(view.isInDialogWindowOf(null)).isFalse()
  }

  @Test
  fun `isInDialogWindowOf() - returns false while the activity has no decor view`() {
    val activity = Robolectric.buildActivity(Activity::class.java).get()
    val dialogActivity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val view = View(dialogActivity)
    Dialog(dialogActivity).apply {
      setContentView(view)
      show()
    }
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(view.isAttachedToWindow).isTrue()

    assertThat(view.isInDialogWindowOf(activity)).isFalse()
  }
}
