package io.sentry.tests.nav3.r8.test

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Checks that the built-in `BackStackEntryMapper`s work in an app minified by R8.
 *
 * Each test launches the app with one mapper and passes if the report on screen says that all of
 * the app's checks passed.
 */
@RunWith(AndroidJUnit4::class)
class BuiltInBackStackMappersR8Test {

  private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

  @Test fun serialName() = check("SerialName")

  @Test fun serialNameAndProperties() = check("SerialNameAndProperties")

  private fun check(mapper: String) {
    // Also stops the app, as the SDK checks kotlinx.serialization only once per process.
    device.executeShellCommand("pm clear $APP_ID")
    // Not -W, which never returns if the app crashes before it draws.
    val launch =
      device.executeShellCommand(
        "am start -n $APP_ID/.BuiltInBackStackMappersActivity --es mapper $mapper",
      )

    val report = device.wait(Until.findObject(By.pkg(APP_ID).textStartsWith("MAPPER=")), TIMEOUT_MS)

    val lines =
      checkNotNull(report) {
          "The app showed no report. If it crashed, the stack trace is in this test's logcat file " +
            "in build/outputs/androidTest-results. Launch: $launch"
        }
        .text
        .lines()
    // The app checks SerialName if the extra is missing.
    assertThat(lines.first()).isEqualTo("MAPPER=$mapper")
    val failures = lines.filter { it.startsWith("FAIL") }
    assertWithMessage(failures.joinToString("\n")).that(lines.last()).isEqualTo("RESULT=PASS")
  }

  private companion object {
    const val APP_ID = "io.sentry.tests.nav3.r8"
    const val TIMEOUT_MS = 60_000L
  }
}
