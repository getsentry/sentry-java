package io.sentry.samples.android.navigation.nav3

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.commit
import androidx.fragment.app.commitNow
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import io.sentry.samples.android.R
import io.sentry.samples.android.navigation.common.NavigationSampleConfig
import io.sentry.samples.android.navigation.common.applyToCurrentOptions

/**
 * Hosts Fragments that each own a Nav3 root (back stack, `SentryNavEffect`, and `NavDisplay`), to
 * exercise how separate effects hand off in three independently selectable scenarios:
 *
 * - `replace` + back stack (Products → Checkout), optionally with a slow enter animation;
 * - a full-screen `DialogFragment` overlay whose host Fragment stays resumed;
 * - a `ViewPager2` with three Nav3 Fragments and one plain Fragment, where neighbors preload at
 *   STARTED;
 * - two panes side by side, one with several NavDisplays (see `Nav3ListPaneFragment`).
 */
// FragmentActivity rather than AppCompatActivity: AppCompatActivity.setContentView doesn't install
// the NavigationEventDispatcherOwner that NavDisplay needs on the view tree.
class Nav3FragmentsActivity : FragmentActivity() {

  internal val mode: Nav3FragmentMode
    get() =
      Nav3FragmentMode.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_MODE) }
        ?: Nav3FragmentMode.REPLACE

  internal companion object {
    const val EXTRA_MODE = "io.sentry.samples.android.navigation.nav3.FRAGMENT_MODE"
    private const val STATE_SHOWS_DETAIL_PANE = "shows_detail_pane"
  }

  /** When true, Fragment `replace` uses a slow enter animation. */
  internal var slowTransitions by mutableStateOf(false)

  /** In the panes scenario, whether the detail pane is shown beside the list pane. */
  private var showsDetailPane by mutableStateOf(true)

  internal val configuration: NavigationSampleConfig
    get() = (intent.extras ?: Bundle()).nav3SampleConfiguration()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    showsDetailPane = savedInstanceState?.getBoolean(STATE_SHOWS_DETAIL_PANE, true) ?: true
    // Nav3Activity applies these options when the sample launches, but the system can restore
    // this Activity in a new process without Nav3Activity, so apply them here as well.
    configuration.applyToCurrentOptions()
    NavigationTransactionHistory.install()
    applyActivityUiLoadTransactionSetting(this, configuration.enableActivityUiLoadTransaction)

    val controls =
      ComposeView(this).apply {
        setContent {
          Nav3SampleTheme {
            MultiFragmentControls(
              mode = mode,
              slowTransitions = slowTransitions,
              onSlowTransitionsChanged = { slowTransitions = it },
              showsDetailPane = showsDetailPane,
              onShowsDetailPaneChanged = ::showDetailPane,
            )
          }
        }
      }
    val container =
      if (mode == Nav3FragmentMode.PANES) {
        LinearLayout(this).apply {
          orientation = LinearLayout.HORIZONTAL
          addView(
            FragmentContainerView(context).apply { id = R.id.nav3_list_pane_container },
            LinearLayout.LayoutParams(0, MATCH_PARENT, 1f),
          )
          addView(
            FragmentContainerView(context).apply { id = R.id.nav3_detail_pane_container },
            LinearLayout.LayoutParams(0, MATCH_PARENT, 1f),
          )
        }
      } else {
        FragmentContainerView(this).apply { id = R.id.nav3_multi_fragment_container }
      }
    // The controls above already pad for the status bar; keep Fragments from padding for it again.
    ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
      WindowInsetsCompat.Builder(insets)
        .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.NONE)
        .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.NONE)
        .build()
    }
    setContentView(
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(container, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
      },
    )

    if (savedInstanceState == null) {
      if (mode == Nav3FragmentMode.PANES) {
        supportFragmentManager.commit {
          setReorderingAllowed(true)
          add(R.id.nav3_list_pane_container, Nav3ListPaneFragment())
          add(R.id.nav3_detail_pane_container, Nav3DetailPaneFragment())
        }
      } else if (mode == Nav3FragmentMode.REPLACE) {
        supportFragmentManager.commit {
          setReorderingAllowed(true)
          add(R.id.nav3_multi_fragment_container, Nav3RootFragment.products())
        }
      } else {
        // Keep Products beneath the overlay or pager for dismissal and Back handoffs.
        supportFragmentManager.commitNow {
          setReorderingAllowed(true)
          add(R.id.nav3_multi_fragment_container, Nav3RootFragment.products())
        }
        if (mode == Nav3FragmentMode.DIALOG) {
          openCheckoutSheet()
        } else {
          openPager()
        }
      }
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putBoolean(STATE_SHOWS_DETAIL_PANE, showsDetailPane)
  }

  /** Adds or removes the detail pane, leaving the list pane the only nav root when removed. */
  private fun showDetailPane(shows: Boolean) {
    showsDetailPane = shows
    supportFragmentManager.commit {
      setReorderingAllowed(true)
      val detail = supportFragmentManager.findFragmentById(R.id.nav3_detail_pane_container)
      if (shows && detail == null) {
        add(R.id.nav3_detail_pane_container, Nav3DetailPaneFragment())
      } else if (!shows && detail != null) {
        remove(detail)
      }
    }
  }

  internal fun openCheckoutFragment(productId: String) {
    supportFragmentManager.commit {
      setReorderingAllowed(true)
      if (slowTransitions) {
        setCustomAnimations(
          R.anim.nav3_slow_fade_in,
          R.anim.nav3_slow_hold,
          R.anim.nav3_slow_fade_in,
          R.anim.nav3_slow_hold,
        )
      } else {
        setCustomAnimations(
          android.R.anim.fade_in,
          android.R.anim.fade_out,
          android.R.anim.fade_in,
          android.R.anim.fade_out,
        )
      }
      replace(R.id.nav3_multi_fragment_container, Nav3RootFragment.checkout(productId))
      addToBackStack("checkout")
    }
  }

  private fun openPager() {
    supportFragmentManager.commit {
      setReorderingAllowed(true)
      replace(R.id.nav3_multi_fragment_container, Nav3PagerFragment())
      addToBackStack("pager")
    }
  }

  private fun openCheckoutSheet() {
    Nav3CheckoutSheetFragment().show(supportFragmentManager, "checkout_sheet")
  }

  /** Pops this Activity's Fragment back stack, or finishes the Activity when it's empty. */
  internal fun finishRoot() {
    if (supportFragmentManager.backStackEntryCount > 0) {
      supportFragmentManager.popBackStack()
    } else {
      finish()
    }
  }
}

internal enum class Nav3FragmentMode(val scenario: Nav3Scenario) {
  REPLACE(Nav3Scenario.MULTI_FRAGMENT),
  DIALOG(Nav3Scenario.FRAGMENT_OVERLAY),
  PAGER(Nav3Scenario.VIEW_PAGER2),

  /**
   * The Multi-NavDisplay tab: two panes side by side, [Nav3ListPaneFragment] and
   * [Nav3DetailPaneFragment], each with its own nav root, so both are resumed at once. Only SAGP
   * builds show it, where each `NavDisplay` is auto-instrumented, so one nav root can hold several
   * effects. The list pane has two `NavDisplay`s and switches that add or remove each of them, both
   * at once, and the app's own `SentryNavEffect`. The header's "Detail pane" switch removes the
   * detail pane, which leaves the list pane holding the lease as the only nav root.
   *
   * Each row is a golden scenario in `sentry-android-navigation3`'s `NavLeaseSagpGoldenTest`, and
   * its steps here are what `scripts/check-nav3-lease-goldens-on-device.py --sagp` does to check it
   * on a device.
   *
   * |Golden scenario                                      |Steps in this tab                                                                                        |What it tests                                                                                           |
   * |-----------------------------------------------------|---------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------|
   * |`sagp-manual-effect-in-pane-beside-leaseholder`      |Turn "App calls SentryNavEffect" on, "Navigate list 1", turn it off, "Navigate list 1"                   |A manual effect joins and leaves a nav root while another nav root holds the lease, which shouldn't move|
   * |`sagp-sibling-nav-display-in-pane-beside-leaseholder`|Turn "NavDisplay 2" on, "Navigate list 2", turn "NavDisplay 1" off, "Navigate list 2"                    |A second `NavDisplay` outlives the first in a nav root beside the leaseholder                           |
   * |`sagp-leaseholder-manual-effect-joins-and-leaves`    |Turn "Detail pane" off, then as in the first row                                                         |The leaseholder's recording effect changes, which shouldn't drop the lease                              |
   * |`sagp-leaseholder-first-nav-display-leaves`          |Turn "Detail pane" off, then as in the second row                                                        |The leaseholder's recording `NavDisplay` leaves while another stays                                     |
   * |`sagp-nested-nav-display-in-leaseholder`             |Turn "Detail pane" off, "Open nested NavDisplay", "Navigate nested", "Back list 1"                       |A `NavDisplay` nested in another's entry, as a screen with tabs has                                     |
   * |`sagp-nested-nav-display-leaves-with-its-outer`      |Turn "Detail pane" off, "Open nested NavDisplay", "Navigate nested", turn "NavDisplay 1" off             |A `NavDisplay` and its nested one leave together, which shouldn't record the nested one                 |
   * |`sagp-sibling-nav-displays-leave-together`           |Turn "Detail pane" off, turn "NavDisplay 2" on, turn "Both NavDisplays" off                              |Two sibling `NavDisplay`s leave together, which shouldn't record the dormant one                        |
   * |`sagp-pane-host-recreated-with-several-effects`      |Turn "App calls SentryNavEffect" and "NavDisplay 2" on, then change the configuration, e.g., to dark mode|Recreation rebuilds a nav root that holds several effects                                               |
   */
  PANES(Nav3Scenario.MULTI_NAV_DISPLAY),
}

/** A Fragment that owns one Nav3 root. Pager pages are child Fragments of [Nav3PagerFragment]. */
class Nav3RootFragment : Fragment() {

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    val args = requireArguments()
    val host = requireNotNull(args.getString(ARG_HOST))
    val activity = requireActivity() as Nav3FragmentsActivity
    val initialRoute =
      when (args.getString(ARG_KIND)) {
        KIND_CHECKOUT -> Nav3Route.Checkout(requireNotNull(args.getString(ARG_PRODUCT_ID)))
        KIND_PAGE -> pageRoots[args.getInt(ARG_PAGE)]
        else -> Nav3Route.ProductList
      }
    val opensCheckoutFragment =
      args.getString(ARG_KIND) == KIND_PRODUCTS && activity.mode == Nav3FragmentMode.REPLACE

    return nav3RootComposeView(
      activity = activity,
      host = host,
      initialRoute = initialRoute,
      configuration = activity.configuration,
      onFinish = activity::finishRoot,
      onCheckout = if (opensCheckoutFragment) activity::openCheckoutFragment else null,
    )
  }

  internal companion object {
    private const val ARG_KIND = "kind"
    private const val ARG_HOST = "host"
    private const val ARG_PRODUCT_ID = "product_id"
    private const val ARG_PAGE = "page"
    private const val KIND_PRODUCTS = "products"
    private const val KIND_CHECKOUT = "checkout"
    private const val KIND_PAGE = "page"

    internal val pageRoots: List<Nav3Route> =
      listOf(Nav3Route.ProductList, Nav3Route.Checkout("7"), Nav3Route.Confirmation("page-2"))

    fun products() =
      Nav3RootFragment().apply {
        arguments = bundleOf(ARG_KIND to KIND_PRODUCTS, ARG_HOST to "ProductsFragment")
      }

    fun checkout(productId: String) =
      Nav3RootFragment().apply {
        arguments =
          bundleOf(
            ARG_KIND to KIND_CHECKOUT,
            ARG_HOST to "CheckoutFragment",
            ARG_PRODUCT_ID to productId,
          )
      }

    fun page(index: Int) =
      Nav3RootFragment().apply {
        arguments = bundleOf(ARG_KIND to KIND_PAGE, ARG_HOST to "Page$index", ARG_PAGE to index)
      }
  }
}

/** A full-screen dialog with its own Nav3 root. The Fragment underneath stays resumed. */
class Nav3CheckoutSheetFragment : DialogFragment() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setStyle(STYLE_NO_TITLE, R.style.AppTheme_Main)
  }

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    val activity = requireActivity() as Nav3FragmentsActivity
    return nav3RootComposeView(
      activity = activity,
      host = "CheckoutSheet",
      title = "Checkout dialog",
      initialRoute = Nav3Route.Checkout("42"),
      configuration = activity.configuration,
      onFinish = ::dismiss,
      onCheckout = null,
    )
  }

  override fun onStart() {
    super.onStart()
    dialog?.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
  }
}

/**
 * A `ViewPager2` with three Nav3 roots and a plain page without a navigation effect. With
 * `offscreenPageLimit = 1`, neighbors are capped at STARTED; only the current page is RESUMED.
 */
class Nav3PagerFragment : Fragment() {

  private var currentPage by mutableIntStateOf(0)
  private var pager: ViewPager2? = null

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    val viewPager =
      ViewPager2(requireContext()).apply {
        id = R.id.nav3_multi_fragment_pager
        offscreenPageLimit = 1
      }
    pager = viewPager
    val header =
      ComposeView(requireContext()).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
          Nav3SampleTheme {
            PagerHeader(currentPage = currentPage, onSelectPage = { viewPager.currentItem = it })
          }
        }
      }
    return LinearLayout(requireContext()).apply {
      orientation = LinearLayout.VERTICAL
      addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
      addView(viewPager, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    val viewPager = requireNotNull(pager)
    viewPager.adapter =
      object : FragmentStateAdapter(childFragmentManager, viewLifecycleOwner.lifecycle) {
        override fun getItemCount(): Int = PAGER_PAGE_COUNT

        override fun createFragment(position: Int): Fragment =
          if (position == PAGER_PAGE_COUNT - 1) Nav3PlainFragment()
          else Nav3RootFragment.page(position)
      }
    viewPager.registerOnPageChangeCallback(
      object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
          currentPage = position
        }
      },
    )
  }

  override fun onDestroyView() {
    pager = null
    super.onDestroyView()
  }
}

@Composable
internal fun FragmentScenarioRoute(
  route: Nav3Route,
  mode: Nav3FragmentMode,
  onOpenFragments: (Nav3FragmentMode) -> Unit,
) {
  RouteScaffold(
    routeSpec = route.routeSpec(),
    testTagPrefix = nav3TestTag("route_${mode.name.lowercase()}_fragments"),
    cardContent = {
      RouteButton(
        when (mode) {
          Nav3FragmentMode.REPLACE -> "Open Products Fragment"
          Nav3FragmentMode.DIALOG -> "Open Checkout dialog"
          Nav3FragmentMode.PAGER -> "Open ViewPager2"
          Nav3FragmentMode.PANES -> "Open panes"
        },
        onClick = { onOpenFragments(mode) },
        testTag =
          nav3TestTag(
            if (mode == Nav3FragmentMode.REPLACE) "multi_fragment_open_fragments"
            else "${mode.name.lowercase()}_open_fragments",
          ),
      )
    },
  )
}

private fun Fragment.nav3RootComposeView(
  activity: Nav3FragmentsActivity,
  host: String,
  title: String = host,
  initialRoute: Nav3Route,
  configuration: NavigationSampleConfig,
  onFinish: () -> Unit,
  onCheckout: ((String) -> Unit)?,
): ComposeView =
  ComposeView(requireContext()).apply {
    // Dispose with the Fragment's view, so the root's SentryNavEffect leaves the composition when
    // the Fragment's view is destroyed (e.g., when it's replaced and put on the back stack).
    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
    setContent {
      Nav3SampleTheme {
        CompositionLocalProvider(LocalNav3SampleHost provides host) {
          MultiRootNavDisplay(
            activity = activity,
            title = title,
            initialRoute = initialRoute,
            scenario = activity.mode.scenario,
            configuration = configuration,
            onFinish = onFinish,
            onCheckout = onCheckout,
          )
        }
      }
    }
  }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun MultiFragmentControls(
  mode: Nav3FragmentMode,
  slowTransitions: Boolean,
  onSlowTransitionsChanged: (Boolean) -> Unit,
  showsDetailPane: Boolean,
  onShowsDetailPaneChanged: (Boolean) -> Unit,
) {
  Surface(
    shadowElevation = 4.dp,
    modifier = Modifier.statusBarsPadding().semantics { testTagsAsResourceId = true },
  ) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
      Text(mode.scenario.label, style = MaterialTheme.typography.titleMedium)
      when (mode) {
        Nav3FragmentMode.REPLACE -> {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Slow Fragment transitions", modifier = Modifier.weight(1f))
            Switch(
              checked = slowTransitions,
              onCheckedChange = onSlowTransitionsChanged,
              modifier = Modifier.testTag(nav3TestTag("multi_fragment_slow_transitions")),
            )
          }
        }
        Nav3FragmentMode.PANES -> {
          Row(
            modifier =
              Modifier.toggleable(
                value = showsDetailPane,
                role = Role.Switch,
                onValueChange = onShowsDetailPaneChanged,
              ),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text("Detail pane", modifier = Modifier.weight(1f))
            Switch(
              checked = showsDetailPane,
              onCheckedChange = null,
              modifier = Modifier.testTag(nav3TestTag("multi_nav_display_detail_pane")),
            )
          }
        }
        Nav3FragmentMode.DIALOG,
        Nav3FragmentMode.PAGER -> Unit
      }
    }
  }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PagerHeader(currentPage: Int, onSelectPage: (Int) -> Unit) {
  Column(
    modifier =
      Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).semantics {
        testTagsAsResourceId = true
      },
  ) {
    Text(
      "ViewPager2 page $currentPage (neighbors preloaded at STARTED)",
      modifier = Modifier.testTag(nav3TestTag("multi_fragment_current_page")),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      (0 until PAGER_PAGE_COUNT).forEach { index ->
        OutlinedButton(
          onClick = { onSelectPage(index) },
          modifier = Modifier.testTag(nav3TestTag("multi_fragment_page_$index")),
        ) {
          Text("Page $index")
        }
      }
    }
  }
}

private const val PAGER_PAGE_COUNT = 4

private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT
