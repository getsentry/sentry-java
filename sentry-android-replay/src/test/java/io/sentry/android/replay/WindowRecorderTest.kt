package io.sentry.android.replay

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewTreeObserver
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.SentryOptions
import io.sentry.android.replay.util.MainLooperHandler
import java.util.concurrent.ScheduledExecutorService
import kotlin.test.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.Robolectric.buildActivity
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class WindowRecorderTest {

  private val context = ApplicationProvider.getApplicationContext<Context>()

  @Test
  fun `a second root of another size opening and closing leaves one recorder on the first root`() {
    val options = SentryOptions()
    lateinit var recorder: WindowRecorder
    val windowCallback =
      object : WindowCallback {
        override fun onWindowSizeChanged(width: Int, height: Int) {
          recorder.onConfigurationChanged(
            ScreenshotRecorderConfig.fromSize(context, options.sessionReplay, width, height),
          )
        }
      }
    recorder =
      WindowRecorder(
        options,
        null,
        windowCallback,
        MainLooperHandler(),
        mock<ScheduledExecutorService>(),
      )
    val first = buildActivity(Activity::class.java).setup().get().window.decorView
    val second = buildActivity(Activity::class.java).setup().get().window.decorView
    first.layout(0, 0, 400, 800)
    second.layout(0, 0, 200, 300)

    recorder.start()
    recorder.onRootViewsChanged(first, true)
    recorder.onRootViewsChanged(second, true)
    recorder.onRootViewsChanged(second, false)

    assertThat(screenshotRecorders(first)).hasSize(1)
    assertThat(screenshotRecorders(second)).isEmpty()
  }

  private fun screenshotRecorders(root: View): List<ScreenshotRecorder> =
    ReflectionHelpers.getField<List<ViewTreeObserver.OnDrawListener>>(
        root.viewTreeObserver,
        "mOnDrawListeners",
      )
      .orEmpty()
      .filterIsInstance<ScreenshotRecorder>()
}
