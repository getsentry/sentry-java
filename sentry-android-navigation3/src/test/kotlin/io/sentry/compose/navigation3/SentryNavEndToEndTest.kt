package io.sentry.compose.navigation3

import android.app.Application
import android.content.ComponentName
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.ui.NavDisplay
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.Sentry
import io.sentry.SentryEnvelope
import io.sentry.compose.navigation3.internal.sagp.SentryNavAutoInstrumentation
import io.sentry.protocol.SentryTransaction
import io.sentry.test.MockSentryServer
import io.sentry.test.transaction
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Runs manual and auto-instrumented effects the way an app does, through the public entry points
 * and an initialized SDK, and checks the handoffs between them in the envelopes that reach Sentry.
 *
 * Idle timeouts are off, so a navigation transaction is sent only when the SDK finishes it: a later
 * navigation, or the effect that started it losing the nav lease or leaving.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class SentryNavEndToEndTest {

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

  private val server = MockSentryServer()

  @Before
  fun initSentry() {
    Sentry.init {
      it.dsn = server.dsn
      it.tracesSampleRate = 1.0
      it.isEnableScreenTracking = true
      it.idleTimeout = null
      it.deadlineTimeout = 0
    }
  }

  @After
  fun closeSentry() {
    Sentry.close()
    server.close()
  }

  @Test
  fun `a manual and an auto effect in one nav root send each navigation once with manual arguments`() {
    val backStack = mutableStateListOf<Route>(Home)
    composeRule.setContent {
      SentryNavEffect(backStack, manualMapper)
      AutoNavDisplay(backStack)
    }
    composeRule.waitForIdle()

    navigate { backStack += Profile }
    navigate { backStack += Done }

    val home = awaitTransaction("/Home")
    val profile = awaitTransaction("/Profile")
    assertThat(home.navigationTo()).isEqualTo("/Home")
    assertThat(profile.navigationTo()).isEqualTo("/Profile")
    assertThat(profile.navigationBreadcrumbsTo())
      .containsExactly("/Home", "/Profile", "/Done")
      .inOrder()
    assertThat(profile.extra("arguments")).isNotNull()
    assertThat(transactionsNamed("/Profile")).hasSize(1)
  }

  @Test
  fun `a covered nav root sends its next navigation after the covering nav root is destroyed`() {
    val backStack = mutableStateListOf<Route>(Home)
    val coveringRoot = TestRoot()
    val coveringBackStack = mutableStateListOf<Route>(Checkout)
    val isCoveringShown = mutableStateOf(false)
    composeRule.setContent {
      AutoNavDisplay(backStack)
      if (isCoveringShown.value) {
        InNavRoot(coveringRoot) { AutoNavDisplay(coveringBackStack) }
      }
    }
    composeRule.waitForIdle()
    navigate {
      composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
      coveringRoot.registry.currentState = Lifecycle.State.RESUMED
      isCoveringShown.value = true
    }

    navigate {
      coveringRoot.registry.currentState = Lifecycle.State.DESTROYED
      isCoveringShown.value = false
      composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }
    navigate { backStack += Profile }
    navigate { backStack += Done }

    val checkout = awaitTransaction("/Checkout")
    assertThat(checkout.navigationTo()).isEqualTo("/Checkout")
    val profile = awaitTransaction("/Profile")
    assertThat(profile.navigationTo()).isEqualTo("/Profile")
    assertThat(profile.navigationBreadcrumbsTo()).containsAtLeast("/Checkout", "/Profile").inOrder()
  }

  @Test
  fun `the auto effect records the current screen again when the manual effect leaves`() {
    val backStack = mutableStateListOf<Route>(Home)
    val isManualShown = mutableStateOf(true)
    composeRule.setContent {
      if (isManualShown.value) {
        SentryNavEffect(backStack, manualMapper)
      }
      AutoNavDisplay(backStack)
    }
    composeRule.waitForIdle()
    navigate { isManualShown.value = false }

    navigate { backStack += Profile }
    navigate { backStack += Done }

    // The gate activates the auto effect as a nav root that just arrived, so its first back stack
    // update starts a transaction for the screen that's already shown.
    val manualHome = awaitTransaction("/Home") { it.extra("arguments") != null }
    assertThat(manualHome.navigationTo()).isEqualTo("/Home")
    val autoHome = awaitTransaction("/Home") { it.extra("arguments") == null }
    assertThat(autoHome.navigationTo()).isEqualTo("/Home")
    val profile = awaitTransaction("/Profile")
    assertThat(profile.extra("arguments")).isNull()
    assertThat(profile.navigationBreadcrumbsTo())
      .containsExactly("/Home", "/Home", "/Profile", "/Done")
      .inOrder()
  }

  @Test
  fun `a second auto display in the same nav root sends nothing while the first is shown`() {
    val outerBackStack = mutableStateListOf<Route>(Home)
    val innerBackStack = mutableStateListOf<Route>(Tab)
    composeRule.setContent {
      AutoNavDisplay(outerBackStack)
      AutoNavDisplay(innerBackStack)
    }
    composeRule.waitForIdle()

    navigate { innerBackStack += TabDetail }
    navigate { outerBackStack += Done }

    val home = awaitTransaction("/Home")
    assertThat(home.navigationBreadcrumbsTo()).containsExactly("/Home", "/Done").inOrder()
    Thread.sleep(500)
    assertThat(transactionNames()).containsNoneOf("/Tab", "/TabDetail")
  }

  @Test
  fun `a manual effect joining a nav root sends the auto effect's transaction and takes over`() {
    val backStack = mutableStateListOf<Route>(Home)
    val isManualShown = mutableStateOf(false)
    composeRule.setContent {
      if (isManualShown.value) {
        SentryNavEffect(backStack, manualMapper)
      }
      AutoNavDisplay(backStack)
    }
    composeRule.waitForIdle()

    navigate { isManualShown.value = true }
    navigate { backStack += Profile }
    navigate { backStack += Done }

    val autoHome = awaitTransaction("/Home") { it.extra("arguments") == null }
    assertThat(autoHome.navigationTo()).isEqualTo("/Home")
    val profile = awaitTransaction("/Profile")
    assertThat(profile.extra("arguments")).isNotNull()
    assertThat(transactionsNamed("/Profile")).hasSize(1)
  }

  @Test
  fun `a NavDisplay in an auto display's entry sends nothing, even when both leave together`() {
    val outerBackStack = mutableStateListOf<Route>(Home)
    val innerBackStack = mutableStateListOf<Route>(Tab)
    val isShown = mutableStateOf(true)
    val otherBackStack = mutableStateListOf<Route>(Checkout)
    composeRule.setContent {
      if (isShown.value) {
        NavDisplay(
          entries =
            rememberAutoNavEntries(outerBackStack) { key ->
              NavEntry(key) {
                NavDisplay(entries = rememberAutoNavEntries(innerBackStack), onBack = {})
              }
            },
          onBack = {},
        )
      } else {
        AutoNavDisplay(otherBackStack)
      }
    }
    composeRule.waitForIdle()
    navigate { innerBackStack += TabDetail }

    navigate { isShown.value = false }
    navigate { otherBackStack += Done }

    val home = awaitTransaction("/Home")
    assertThat(home.navigationBreadcrumbsTo()).containsExactly("/Home")
    awaitTransaction("/Checkout")
    Thread.sleep(500)
    assertThat(transactionNames()).containsNoneOf("/Tab", "/TabDetail")
  }

  private fun navigate(action: () -> Unit) {
    composeRule.runOnIdle(action)
    composeRule.waitForIdle()
  }

  private fun awaitTransaction(
    name: String,
    matches: (SentryTransaction) -> Boolean = { true },
  ): SentryTransaction =
    server
      .awaitEnvelope { envelope ->
        envelope.transaction()?.let { it.transaction == name && matches(it) } ?: false
      }
      .transaction()!!

  private fun transactionNames(): List<String?> =
    server.envelopes.mapNotNull { it.transaction() }.map { it.transaction }

  private fun transactionsNamed(name: String): List<SentryEnvelope> =
    server.envelopes.filter { it.transaction()?.transaction == name }

  @Composable
  private fun <T : Any> AutoNavDisplay(backStack: List<T>) {
    rememberAutoNavEntries(backStack)
  }

  /** What a `NavDisplay(backStack = ...)` redirected by the Gradle plugin calls. */
  @Composable
  private fun <T : Any> rememberAutoNavEntries(
    backStack: List<T>,
    entryProvider: (T) -> NavEntry<T> = { key -> NavEntry(key) {} },
  ): List<NavEntry<T>> =
    SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries(
      backStack = backStack,
      entryProvider = entryProvider,
    )

  @Composable
  private fun InNavRoot(navRoot: LifecycleOwner, content: @Composable () -> Unit) {
    val context = LocalView.current.context
    val view = remember(navRoot) { View(context).apply { setViewTreeLifecycleOwner(navRoot) } }
    CompositionLocalProvider(LocalView provides view, content = content)
  }

  private class TestRoot : LifecycleOwner {
    val registry =
      LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.CREATED }
    override val lifecycle: Lifecycle = registry
  }

  @Serializable sealed interface Route

  @Serializable @SerialName("Home") data object Home : Route

  @Serializable @SerialName("Profile") data object Profile : Route

  @Serializable @SerialName("Done") data object Done : Route

  @Serializable @SerialName("Checkout") data object Checkout : Route

  @Serializable @SerialName("Tab") data object Tab : Route

  @Serializable @SerialName("TabDetail") data object TabDetail : Route

  private companion object {
    val manualMapper =
      BackStackEntryMapper<Route> {
        SentryBackStackEntry(it.toString(), arguments = mapOf("source" to "manual"))
      }

    fun SentryTransaction.navigationBreadcrumbsTo(): List<Any?> =
      breadcrumbs.orEmpty().filter { it.category == "navigation" }.map { it.data["to"] }

    @Suppress("UNCHECKED_CAST")
    fun SentryTransaction.navigationTo(): Any? =
      ((contexts["Navigation"] as? Map<String, Any?>)?.get("Back Stack")
          as? List<Map<String, Any?>>)
        ?.firstOrNull()
        ?.get("entry")

    fun SentryTransaction.extra(key: String): Any? = contexts.trace?.data?.get(key)
  }
}
