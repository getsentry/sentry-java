package io.sentry.compose.navigation3

import android.app.Application
import android.content.ComponentName
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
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
 * Composes the module's two entry points, i.e., the public [SentryNavEffect] and the Sentry Android
 * Gradle Plugin's [SentryNavAutoInstrumentation], against the initialized SDK.
 *
 * Only covers how they're connected to each other and to the SDK. `NavEffectTest` and the
 * integration tests beside it cover what a nav effect records.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class SentryNavEffectTest {

  private val breadcrumbs = mutableListOf<Breadcrumb>()

  // The outermost rule, so that the SDK is closed after the composition is disposed, which removes
  // this test's nav effects from the process-wide filter.
  @get:Rule(order = 0)
  val sdkRule =
    object : ExternalResource() {
      override fun before() {
        initSdk()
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
  fun `a SentryNavEffect and an auto-instrumented NavDisplay for one back stack record each navigation once`() {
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
  fun `a SentryNavEffect with its own LocalLifecycleOwner records instead of the NavDisplay beside it`() {
    val backStack = mutableStateListOf("Home")
    val customMapper = BackStackEntryMapper<String> { SentryBackStackEntry("custom-$it") }
    val destination = TestOwner()
    composeRule.setContent {
      // Navigation 2 provides a LocalLifecycleOwner to each destination, but not a View tree owner.
      CompositionLocalProvider(LocalLifecycleOwner provides destination) {
        SentryNavEffect(backStack, customMapper)
        AutoInstrumentedNavDisplay(backStack)
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(navigationDestinations())
      .containsExactly("/custom-Home", "/custom-Profile")
      .inOrder()
  }

  @Test
  fun `only the newest of an Activity's SentryNavEffects records, even if their LocalLifecycleOwners differ`() {
    val destination = TestOwner()
    val olderBackStack = mutableStateListOf("Home")
    composeRule.setContent {
      SentryNavEffect(olderBackStack, mapper)
      CompositionLocalProvider(LocalLifecycleOwner provides destination) {
        SentryNavEffect(listOf("Picker"), mapper)
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { olderBackStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(navigationDestinations()).containsExactly("/Home", "/Picker").inOrder()
  }

  @Test
  fun `a SentryNavEffect without a View tree LifecycleOwner belongs to its LocalLifecycleOwner`() {
    val owner = TestOwner()
    composeRule.setContent {
      val view = LocalView.current
      CompositionLocalProvider(
        LocalLifecycleOwner provides owner,
        // A View that isn't attached to a hierarchy has no View tree LifecycleOwner.
        LocalView provides remember { View(view.context) },
      ) {
        SentryNavEffect(listOf("Home"), mapper)
      }
    }
    composeRule.waitForIdle()
    val transactionNameBefore = currentTransactionName()

    // The destruction of a nav effect's owner unbinds its nav transaction.
    composeRule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.DESTROYED }

    assertThat(transactionNameBefore).isEqualTo("/Home")
    assertThat(currentTransactionName()).isNull()
  }

  @Test
  fun `a SentryNavEffect records navigation after the SDK is closed and initialized again`() {
    val backStack = mutableStateListOf("Home")
    composeRule.setContent { SentryNavEffect(backStack, mapper) }
    composeRule.waitForIdle()

    Sentry.close()
    initSdk()
    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(navigationDestinations()).containsExactly("/Home", "/Profile").inOrder()
    assertThat(currentTransactionName()).isEqualTo("/Profile")
  }

  private val mapper = BackStackEntryMapper<String> { SentryBackStackEntry(it) }

  /**
   * The call that an auto-instrumented `NavDisplay` makes instead of `rememberDecoratedNavEntries`.
   */
  @Composable
  private fun AutoInstrumentedNavDisplay(backStack: List<String>) {
    SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries(
      backStack = backStack,
      entryProvider = { key -> NavEntry(key) {} },
    )
  }

  private fun initSdk() {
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

  private fun navigationDestinations(): List<Any?> =
    breadcrumbs.filter { it.category == NAVIGATION_OP }.map { it.data[BREADCRUMB_TO_KEY] }

  private fun currentTransactionName(): String? {
    var name: String? = null
    Sentry.configureScope { name = it.transaction?.name }
    return name
  }

  private class TestOwner : LifecycleOwner {
    override val lifecycle =
      LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
  }
}
