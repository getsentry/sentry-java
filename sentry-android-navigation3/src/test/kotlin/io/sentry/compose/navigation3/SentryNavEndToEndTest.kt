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
 * and an initialized SDK, and checks the nav lease handoffs in the envelopes that reach Sentry.
 *
 * Idle timeouts are off, so a navigation transaction is sent only when the SDK finishes it: a later
 * navigation, a demotion or a withdrawal.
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
  fun `a navigation pushed in the same frame the manual effect leaves is sent with its breadcrumb`() {
    val backStack = mutableStateListOf<Route>(Home)
    val isManualShown = mutableStateOf(true)
    composeRule.setContent {
      if (isManualShown.value) {
        SentryNavEffect(backStack, manualMapper)
      }
      AutoNavDisplay(backStack)
    }
    composeRule.waitForIdle()

    navigate {
      isManualShown.value = false
      backStack += Profile
    }
    navigate { backStack += Done }

    val profile = awaitTransaction("/Profile")
    assertThat(profile.navigationBreadcrumbsTo())
      .containsExactly("/Home", "/Profile", "/Done")
      .inOrder()
    assertThat(profile.extra("arguments")).isNull()
    assertThat(awaitTransaction("/Home").extra("arguments")).isNotNull()
  }

  @Test
  fun `a shadowed auto effect's transaction is sent when a manual effect joins its covered nav root`() {
    val backStack = mutableStateListOf<Route>(Home)
    val isManualShown = mutableStateOf(false)
    val coveringRoot = TestRoot()
    val coveringBackStack = mutableStateListOf<Route>(Checkout)
    val isCoveringShown = mutableStateOf(false)
    composeRule.setContent {
      if (isManualShown.value) {
        SentryNavEffect(backStack, manualMapper)
      }
      AutoNavDisplay(backStack)
      if (isCoveringShown.value) {
        InNavRoot(coveringRoot) { AutoNavDisplay(coveringBackStack) }
      }
    }
    composeRule.waitForIdle()
    navigate { backStack += Profile }

    navigate {
      composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
      coveringRoot.registry.currentState = Lifecycle.State.RESUMED
      isCoveringShown.value = true
    }
    navigate { isManualShown.value = true }

    val profile = awaitTransaction("/Profile")
    assertThat(profile.navigationTo()).isEqualTo("/Profile")
    Thread.sleep(500)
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
  fun `the auto effect sends the next navigation after the winning manual effect leaves`() {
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

    val home = awaitTransaction("/Home")
    assertThat(home.extra("arguments")).isNotNull()
    val profile = awaitTransaction("/Profile")
    assertThat(profile.extra("arguments")).isNull()
    assertThat(profile.navigationTo()).isEqualTo("/Profile")
    assertThat(profile.navigationBreadcrumbsTo())
      .containsExactly("/Home", "/Profile", "/Done")
      .inOrder()
  }

  @Test
  fun `a nested auto display in the same nav root sends nothing while the outer display is shown`() {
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

  private fun navigate(action: () -> Unit) {
    composeRule.runOnIdle(action)
    composeRule.waitForIdle()
  }

  private fun awaitTransaction(name: String): SentryTransaction =
    server.awaitEnvelope { it.transaction()?.transaction == name }.transaction()!!

  private fun transactionNames(): List<String?> =
    server.envelopes.mapNotNull { it.transaction() }.map { it.transaction }

  private fun transactionsNamed(name: String): List<SentryEnvelope> =
    server.envelopes.filter { it.transaction()?.transaction == name }

  @Composable
  private fun <T : Any> AutoNavDisplay(backStack: List<T>) {
    SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries(
      backStack = backStack,
      entryProvider = { key -> NavEntry(key) {} },
    )
  }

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
