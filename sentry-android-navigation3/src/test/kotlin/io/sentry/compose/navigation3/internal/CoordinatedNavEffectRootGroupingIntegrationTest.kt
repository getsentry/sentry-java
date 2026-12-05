package io.sentry.compose.navigation3.internal

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.window.Dialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.common.truth.Truth.assertThat
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import io.sentry.SentryTracer
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectGate
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseCoordinator
import io.sentry.compose.navigation3.internal.sagp.SentryNavAutoInstrumentation
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Composes a manual `SentryNavEffect` and an auto-instrumented `NavDisplay` in the hosts an app can
 * put them in, sharing one [NavEffectGate] and one [NavLeaseCoordinator], to check that the gate
 * groups them by the View tree's `LifecycleOwner`: within one host, the manual effect keeps the
 * auto-instrumented one dormant, so each navigation is recorded once.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class CoordinatedNavEffectRootGroupingIntegrationTest {

  @Serializable @SerialName("home") private data object Home

  @Serializable @SerialName("profile") private data object Profile

  @Serializable @SerialName("tab") private data object Tab

  @After
  fun tearDown() {
    Fixture.current = null
  }

  @Test
  fun `in an activity's content, a manual and an auto effect record each navigation once`() {
    val fixture = Fixture.create()
    val backStack = mutableStateListOf<Any>(Home)
    fixture.activityContent = {
      fixture.ManualNavEffect(backStack)
      fixture.AutoNavDisplay(backStack)
    }
    val activity = Robolectric.buildActivity(ComposeActivity::class.java).setup().get()
    fixture.idle()

    backStack += Profile
    fixture.idle()

    assertThat(fixture.autoNavRoots).containsExactly(activity)
    fixture.assertRecordedOnce("/home", "/profile")
  }

  @Test
  fun `in a fragment's compose view, a manual and an auto effect record each navigation once`() {
    val fixture = Fixture.create()
    val backStack = mutableStateListOf<Any>(Home)
    fixture.fragmentContent = {
      fixture.ManualNavEffect(backStack)
      fixture.AutoNavDisplay(backStack)
    }
    val activity = Robolectric.buildActivity(FragmentHostActivity::class.java).setup().get()
    fixture.idle()

    backStack += Profile
    fixture.idle()

    assertThat(fixture.autoNavRoots).containsExactly(activity.fragment.viewLifecycleOwner)
    fixture.assertRecordedOnce("/home", "/profile")
  }

  @Test
  fun `in a view pager page's compose view, a manual and an auto effect record each navigation once`() {
    val fixture = Fixture.create()
    val backStack = mutableStateListOf<Any>(Home)
    fixture.fragmentContent = {
      fixture.ManualNavEffect(backStack)
      fixture.AutoNavDisplay(backStack)
    }
    val activity = Robolectric.buildActivity(ViewPagerActivity::class.java).setup().get()
    fixture.idle()

    backStack += Profile
    fixture.idle()

    val page = activity.supportFragmentManager.fragments.single()
    assertThat(fixture.autoNavRoots).containsExactly(page.viewLifecycleOwner)
    assertThat(fixture.autoNavRoots).doesNotContain(activity)
    fixture.assertRecordedOnce("/home", "/profile")
  }

  @Test
  fun `a manual effect in an activity keeps an auto effect in its compose dialog from recording`() {
    val fixture = Fixture.create()
    val backStack = mutableStateListOf<Any>(Home)
    fixture.activityContent = {
      fixture.ManualNavEffect(backStack)
      Dialog(onDismissRequest = {}) { fixture.AutoNavDisplay(backStack) }
    }
    val activity = Robolectric.buildActivity(ComposeActivity::class.java).setup().get()
    fixture.idle()

    backStack += Profile
    fixture.idle()

    // The dialog's window inherits the View tree owner of the composition that shows it.
    assertThat(fixture.autoNavRoots).containsExactly(activity)
    fixture.assertRecordedOnce("/home", "/profile")
  }

  @Test
  fun `a manual effect in an activity doesn't keep an auto effect in a fragment's compose view from recording`() {
    val fixture = Fixture.create()
    fixture.activityContent = { fixture.ManualNavEffect(listOf(Home)) }
    fixture.fragmentContent = { fixture.AutoNavDisplay(listOf(Tab)) }

    val activity = Robolectric.buildActivity(FragmentHostActivity::class.java).setup().get()
    fixture.idle()

    assertThat(fixture.autoNavRoots).containsExactly(activity.fragment.viewLifecycleOwner)
    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/home", "/tab").inOrder()
    assertThat(fixture.transactions.map { it.name }).containsExactly("/home", "/tab").inOrder()
  }

  /** Shows [Fixture.activityContent] as its content view, as `setContent` does. */
  internal class ComposeActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
      super.onCreate(savedInstanceState)
      val fixture = Fixture.require()
      setContentView(composeView(this) { fixture.activityContent() })
    }
  }

  /**
   * Shows [Fixture.activityContent] in a ComposeView above a [ComposeFragment] that shows
   * [Fixture.fragmentContent].
   */
  internal class FragmentHostActivity : FragmentActivity() {

    lateinit var fragment: ComposeFragment

    override fun onCreate(savedInstanceState: Bundle?) {
      super.onCreate(savedInstanceState)
      val fixture = Fixture.require()
      setContentView(
        LinearLayout(this).apply {
          orientation = LinearLayout.VERTICAL
          addView(composeView(this@FragmentHostActivity) { fixture.activityContent() })
          addView(FrameLayout(this@FragmentHostActivity).apply { id = CONTAINER_ID })
        },
      )
      fragment = ComposeFragment()
      supportFragmentManager.beginTransaction().add(CONTAINER_ID, fragment).commitNow()
    }

    private companion object {
      val CONTAINER_ID: Int = View.generateViewId()
    }
  }

  /** Shows a single ViewPager2 page, a [ComposeFragment]. */
  internal class ViewPagerActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
      super.onCreate(savedInstanceState)
      setContentView(
        ViewPager2(this).apply {
          id = View.generateViewId()
          adapter =
            object : FragmentStateAdapter(this@ViewPagerActivity) {
              override fun getItemCount(): Int = 1

              override fun createFragment(position: Int): Fragment = ComposeFragment()
            }
        },
      )
    }
  }

  /** Shows [Fixture.fragmentContent] in a ComposeView. */
  internal class ComposeFragment : Fragment() {

    override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
    ): View {
      val fixture = Fixture.require()
      return composeView(requireContext()) { fixture.fragmentContent() }
    }
  }

  private class Fixture private constructor() {

    val options =
      SentryOptions().apply {
        dsn = "http://key@localhost/proj"
        setTracesSampleRate(1.0)
        isEnableScreenTracking = true
        idleTimeout = null
        deadlineTimeout = 0
      }
    val scope = Scope(options)
    val scopes = mock<IScopes>()
    val coordinator = NavLeaseCoordinator()
    val gate = NavEffectGate()
    val navOptions = SentryNavOptions()

    val breadcrumbs = mutableListOf<Breadcrumb>()
    val transactions = mutableListOf<SentryTracer>()

    /** The View tree owner seen by each auto-instrumented `NavDisplay`, the gate's key for it. */
    val autoNavRoots = mutableListOf<LifecycleOwner?>()

    var activityContent: @Composable () -> Unit = {}
    var fragmentContent: @Composable () -> Unit = {}

    init {
      whenever(scopes.options).thenReturn(options)
      whenever(scopes.getSpan()).thenAnswer { scope.span }
      doAnswer {
          (it.arguments[0] as ScopeCallback).run(scope)
          null
        }
        .whenever(scopes)
        .configureScope(any())
      doAnswer {
          val transactionContext = it.arguments[0] as TransactionContext
          val transactionOptions = it.arguments[1] as TransactionOptions
          SentryTracer(transactionContext, scopes, transactionOptions).also(transactions::add)
        }
        .whenever(scopes)
        .startTransaction(any<TransactionContext>(), any<TransactionOptions>())
      doAnswer {
          breadcrumbs += it.arguments[0] as Breadcrumb
          null
        }
        .whenever(scopes)
        .addBreadcrumb(any<Breadcrumb>(), any<Hint>())
    }

    fun idle() {
      shadowOf(Looper.getMainLooper()).idle()
    }

    fun assertRecordedOnce(vararg screens: String) {
      assertThat(breadcrumbs.map { it.data["to"] }).containsExactlyElementsIn(screens).inOrder()
      assertThat(transactions.map { it.name }).containsExactlyElementsIn(screens).inOrder()
      assertThat(scope.screen).isEqualTo(screens.last())
    }

    @Composable
    fun ManualNavEffect(backStack: List<Any>) {
      CoordinatedNavEffect(
        backStack,
        BackStackEntryMapper.SerialName,
        navOptions,
        scopes,
        coordinator,
        gate,
      )
    }

    /** What a `NavDisplay` redirected by the Gradle plugin calls, with this fixture's SDK state. */
    @Composable
    fun AutoNavDisplay(backStack: List<Any>) {
      val viewTreeOwner = LocalView.current.findViewTreeLifecycleOwner()
      DisposableEffect(viewTreeOwner) {
        autoNavRoots += viewTreeOwner
        onDispose {}
      }
      SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries(
        backStack = backStack,
        entryDecorators = emptyList(),
        entryProvider = { key -> NavEntry(key) {} },
        scopes = scopes,
        coordinator = coordinator,
        gate = gate,
      )
    }

    companion object {
      var current: Fixture? = null

      fun require(): Fixture = checkNotNull(current) { "Fixture.create() was not called" }

      fun create(): Fixture {
        val application: Application = ApplicationProvider.getApplicationContext()
        val packageManager = shadowOf(application.packageManager)
        listOf(
            ComposeActivity::class.java,
            FragmentHostActivity::class.java,
            ViewPagerActivity::class.java,
          )
          .forEach { activityClass: Class<out Activity> ->
            packageManager.addActivityIfNotPresent(
              ComponentName(application.packageName, activityClass.name),
            )
          }
        return Fixture().also { current = it }
      }
    }
  }

  private companion object {
    fun composeView(context: Context, content: @Composable () -> Unit): View =
      ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent(content)
      }
  }
}
