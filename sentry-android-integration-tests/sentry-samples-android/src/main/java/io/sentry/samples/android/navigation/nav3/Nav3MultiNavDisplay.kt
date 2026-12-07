package io.sentry.samples.android.navigation.nav3

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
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
import androidx.fragment.app.Fragment
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.samples.android.BuildConfig

/*
 * The panes of the Multi-NavDisplay tab. See Nav3FragmentMode.PANES for the scenarios they test.
 */

/** The list pane: two NavDisplays, and optionally the app's own `SentryNavEffect`. */
class Nav3ListPaneFragment : Fragment() {

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View = paneComposeView { ListPane() }
}

/** The detail pane: one NavDisplay, beside the list pane. */
class Nav3DetailPaneFragment : Fragment() {

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View = paneComposeView {
    val backStack = rememberSaveableNav3BackStack(Nav3Route.ProductList)
    PaneTitle("Detail pane")
    NavigateButton("Navigate detail", backStack, "detail")
    PaneNavDisplay(backStack)
  }
}

@Composable
private fun ColumnScope.ListPane() {
  val firstBackStack = rememberSaveableNav3BackStack(Nav3Route.ProductList)
  val secondBackStack = rememberSaveableNav3BackStack(Nav3Route.ProductList)
  var callsSentryNavEffect by rememberSaveable { mutableStateOf(false) }
  var showsFirst by rememberSaveable { mutableStateOf(true) }
  var showsSecond by rememberSaveable { mutableStateOf(false) }
  var showsNavDisplays by rememberSaveable { mutableStateOf(true) }

  PaneTitle("List pane")
  PaneSwitch("App calls SentryNavEffect", callsSentryNavEffect, "calls_sentry_nav_effect") {
    callsSentryNavEffect = it
  }
  PaneSwitch("NavDisplay 1", showsFirst, "shows_first") { showsFirst = it }
  PaneSwitch("NavDisplay 2", showsSecond, "shows_second") { showsSecond = it }
  // Hides both NavDisplays at once, so they leave the composition in one frame.
  PaneSwitch("Both NavDisplays", showsNavDisplays, "shows_nav_displays") { showsNavDisplays = it }
  NavigateButton("Navigate list 1", firstBackStack, "list_1")
  NavigateButton("Navigate list 2", secondBackStack, "list_2")
  // NavDisplay 1 shows a NavDisplay nested in this entry, as a screen with tabs does.
  OutlinedButton(
    onClick = { firstBackStack += Nav3Route.Checkout(NESTED_NAV_DISPLAY) },
    modifier = Modifier.testTag(nav3TestTag("multi_nav_display_open_nested")),
  ) {
    Text("Open nested NavDisplay")
  }
  OutlinedButton(
    onClick = { if (firstBackStack.size > 1) firstBackStack.removeLastOrNull() },
    modifier = Modifier.testTag(nav3TestTag("multi_nav_display_back_list_1")),
  ) {
    Text("Back list 1")
  }

  // The app's own effect observes the same back stack as NavDisplay 1.
  if (callsSentryNavEffect) {
    SentryNavEffect(
      backStack = firstBackStack,
      backStackEntryMapper = BackStackEntryMapper.SerialNameAndProperties,
    )
  }
  if (showsNavDisplays) {
    if (showsFirst) {
      HorizontalDivider()
      PaneNavDisplay(firstBackStack)
    }
    if (showsSecond) {
      HorizontalDivider()
      PaneNavDisplay(secondBackStack)
    }
  }
}

/** An entry's content with a NavDisplay of its own, as a screen with tabs has. */
@Composable
private fun NestedNavDisplay() {
  Column {
    Text("Nested NavDisplay")
    val backStack = rememberSaveableNav3BackStack(Nav3Route.ProductList)
    NavigateButton("Navigate nested", backStack, "nested")
    PaneNavDisplay(backStack)
  }
}

private const val NESTED_NAV_DISPLAY = "nested"

private fun Fragment.paneComposeView(content: @Composable ColumnScope.() -> Unit): ComposeView =
  ComposeView(requireContext()).apply {
    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
    setContent {
      Nav3SampleTheme {
        PaneColumn(content)
      }
    }
  }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PaneColumn(content: @Composable ColumnScope.() -> Unit) {
  Column(
    modifier = Modifier.fillMaxSize().padding(8.dp).semantics { testTagsAsResourceId = true },
    verticalArrangement = Arrangement.spacedBy(4.dp),
    content = content,
  )
}

@Composable
private fun PaneTitle(title: String) {
  Text(title, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun PaneSwitch(
  label: String,
  checked: Boolean,
  testTag: String,
  onCheckedChange: (Boolean) -> Unit,
) {
  // The whole row toggles, so tapping the label works too.
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
        .testTag(nav3TestTag("multi_nav_display_$testTag")),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(label, modifier = Modifier.weight(1f))
    Switch(checked = checked, onCheckedChange = null)
  }
}

@Composable
private fun NavigateButton(
  label: String,
  backStack: SnapshotStateList<Nav3Route>,
  testTag: String,
) {
  var navigations by rememberSaveable { mutableIntStateOf(0) }
  OutlinedButton(
    onClick = {
      navigations += 1
      backStack += Nav3Route.Confirmation("$testTag-$navigations")
    },
    modifier = Modifier.testTag(nav3TestTag("multi_nav_display_navigate_$testTag")),
  ) {
    Text(label)
  }
}

/**
 * A NavDisplay of [backStack]. Only SAGP builds show this scenario, so it renders through the
 * auto-instrumentation shim, as `MultiRootNavDisplay` does in a SAGP build.
 */
@Composable
private fun ColumnScope.PaneNavDisplay(backStack: SnapshotStateList<Nav3Route>) {
  val navEntryProvider = entryProvider {
    entry<Nav3Route.ProductList> { Text("Products") }
    entry<Nav3Route.Confirmation> { route -> Text("Confirmation ${route.orderId}") }
    entry<Nav3Route.Checkout> { NestedNavDisplay() }
  }
  Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
    if (BuildConfig.USE_SAGP) {
      NavDisplay(
        entries =
          rememberSagpSimulatedNavEntries(backStack = backStack, entryProvider = navEntryProvider),
        onBack = { backStack.removeLastOrNull() },
      )
    } else {
      NavDisplay(
        backStack = backStack,
        onBack = { backStack.removeLastOrNull() },
        entryProvider = navEntryProvider,
      )
    }
  }
}
