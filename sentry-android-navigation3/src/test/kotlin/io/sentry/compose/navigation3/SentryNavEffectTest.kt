package io.sentry.compose.navigation3

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation3.runtime.NavEntry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.Breadcrumb
import io.sentry.Sentry
import io.sentry.compose.navigation3.internal.contract.BREADCRUMB_TO_KEY
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_OP
import io.sentry.compose.navigation3.internal.sagp.SentryNavAutoInstrumentation
import io.sentry.test.initForTest
import io.sentry.transport.NoOpTransport
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Test suite composes our two Nav3 entry points against the initialized SDK, viz., the public
 * [SentryNavEffect] and the Sentry Android Gradle Plugin's [SentryNavAutoInstrumentation].
 *
 * Only verifies how they're wired to each other and to the SDK. `CoordinatedNavEffectTest` and its
 * integration tests cover the effect's core functionality.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class SentryNavEffectTest {

  private val breadcrumbs = mutableListOf<Breadcrumb>()

  // The outermost rule, so that the SDK is closed after the composition is disposed, which removes
  // this test's effects from the process-wide gate and coordinator.
  @get:Rule(order = 0)
  val sdkRule =
    object : ExternalResource() {
      override fun before() {
        initForTest(
          {
            it.dsn = "http://key@localhost/proj"
            it.setTracesSampleRate(1.0)
            it.idleTimeout = null
            it.deadlineTimeout = 0
            it.setTransportFactory { _, _ -> NoOpTransport.getInstance() }
            it.setBeforeBreadcrumb { breadcrumb, _ -> breadcrumb.also(breadcrumbs::add) }
          },
          true,
        )
      }

      override fun after() {
        Sentry.close()
      }
    }

  @get:Rule(order = 1)
  val addActivityToRobolectricRule =
    object : TestWatcher() {
      override fun starting(description: Description?) {
        super.starting(description)
        val appContext: Application = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(appContext.packageManager)
          .addActivityIfNotPresent(
            ComponentName(appContext.packageName, ComponentActivity::class.java.name),
          )
      }
    }

  @get:Rule(order = 2) val composeRule = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun `an effect and an auto-instrumented NavDisplay on the same back stack record each navigation once`() {
    val backStack = mutableStateListOf("Home")
    composeRule.setContent {
      SentryNavEffect(backStack, mapper)
      AutoInstrumentedNavDisplay(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(navigationDestinations()).containsExactly("/Home", "/Profile").inOrder()
    assertThat(currentTransactionName()).isEqualTo("/Profile")
  }

  @Test
  fun `an effect keeps an auto-instrumented NavDisplay composed before it dormant`() {
    val backStack = mutableStateListOf("Home")
    composeRule.setContent {
      AutoInstrumentedNavDisplay(backStack)
      SentryNavEffect(backStack, mapper)
    }
    composeRule.waitForIdle()
    breadcrumbs.clear()

    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(navigationDestinations()).containsExactly("/Profile")
    assertThat(currentTransactionName()).isEqualTo("/Profile")
  }

  private val mapper = BackStackEntryMapper<String> { SentryBackStackEntry(it) }

  /** What a `NavDisplay(backStack = ...)` redirected by the Gradle plugin calls. */
  @Composable
  private fun AutoInstrumentedNavDisplay(backStack: List<String>) {
    SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries(
      backStack = backStack,
      entryProvider = { key -> NavEntry(key) {} },
    )
  }

  private fun navigationDestinations(): List<Any?> =
    breadcrumbs.filter { it.category == NAVIGATION_OP }.map { it.data[BREADCRUMB_TO_KEY] }

  private fun currentTransactionName(): String? {
    var name: String? = null
    Sentry.configureScope { name = it.transaction?.name }
    return name
  }
}
