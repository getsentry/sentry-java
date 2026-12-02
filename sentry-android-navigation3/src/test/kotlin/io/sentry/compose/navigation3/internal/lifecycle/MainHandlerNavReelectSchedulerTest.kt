package io.sentry.compose.navigation3.internal.lifecycle

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class MainHandlerNavReelectSchedulerTest {

  @Test
  fun `post() - runs the action on the main looper`() {
    val scheduler = MainHandlerNavReelectScheduler()
    var ranOnMainLooper = false

    scheduler.post { ranOnMainLooper = Looper.myLooper() === Looper.getMainLooper() }
    shadowOf(Looper.getMainLooper()).idle()

    assertThat(ranOnMainLooper).isTrue()
  }

  @Test
  fun `post() - returns before the action runs`() {
    val scheduler = MainHandlerNavReelectScheduler()
    var ran = false

    scheduler.post { ran = true }
    val ranBeforeIdle = ran
    shadowOf(Looper.getMainLooper()).idle()

    assertThat(ranBeforeIdle).isFalse()
    assertThat(ran).isTrue()
  }
}
