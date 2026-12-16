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
 * Launches the R8-minified check app once per built-in `BackStackEntryMapper`, and fails unless the
 * report it shows says every check passed.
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
      checkNotNull(report) { "The app showed no report. It may have crashed. Launch: $launch" }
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
