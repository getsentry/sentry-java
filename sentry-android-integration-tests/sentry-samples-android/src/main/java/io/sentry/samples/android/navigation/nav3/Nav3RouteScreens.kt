package io.sentry.samples.android.navigation.nav3

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.sentry.ITransaction
import io.sentry.Sentry
import io.sentry.compose.SentryModifier.sentryTag
import io.sentry.compose.SentryTraced
import io.sentry.samples.android.R
import io.sentry.samples.android.getActivity
import io.sentry.samples.android.navigation.common.RouteNames
import io.sentry.samples.android.navigation.common.RouteSpec
import io.sentry.samples.android.navigation.common.RouteSpecs
import io.sentry.samples.android.navigation.common.RouteWorkApi
import io.sentry.samples.android.navigation.common.RouteWorkOption
import io.sentry.samples.android.navigation.common.displayArguments
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.HttpException

/**
 * Names the Activity or Fragment hosting the current Nav3 root, for the sample's transaction tags.
 * Defaults to the Activity's class name when unset.
 */
internal val LocalNav3SampleHost = staticCompositionLocalOf<String?> { null }

@ExperimentalComposeUiApi
@Composable
internal fun TracedNav3Route(
  route: Nav3Route,
  scenario: Nav3Scenario,
  content: @Composable BoxScope.() -> Unit,
) {
  val activityName = LocalContext.current.getActivity().javaClass.simpleName
  val hostName = LocalNav3SampleHost.current ?: activityName
  // Tag after composition is applied so abandoned compositions don't tag anything.
  SideEffect { tagCurrentNav3Scenario(route, scenario, hostName, activityName) }
  // Tag again on resume: a root can get its nav transaction without composing (e.g., a ViewPager2
  // page composes while it's dragged into view, but only gets the nav lease and a transaction once
  // it resumes). That transaction would otherwise go untagged and be missing from the history.
  //
  // This relies on the transaction starting before this effect runs. It does, as long as the root's
  // SentryNavEffect starts observing the host's lifecycle before its NavDisplay does, i.e., it's
  // composed first (see MultiRootNavDisplay) and isn't recreated afterwards (e.g., by new
  // SentryNavOptions). The NavDisplay's scene and entry lifecycle owners are children of the host's
  // lifecycle, so they only resume once its earlier observers have handled the resume.
  LifecycleResumeEffect(route, scenario, hostName, activityName) {
    tagCurrentNav3Scenario(route, scenario, hostName, activityName)
    onPauseOrDispose {}
  }
  // Not keyed on the scenario, so switching tabs doesn't record the outgoing screen again. A new
  // navigation or a new host instance composes this screen anew, so only a resume of the same
  // composition counts as shown again.
  val shownBefore = remember(route, hostName) { AtomicBoolean(false) }
  LifecycleResumeEffect(route, hostName) {
    NavigationSessionLog.recordScreenShown(route, hostName, shownBefore.getAndSet(true))
    onPauseOrDispose {}
  }
  SentryTraced(
    tag = "Nav3 /${route.routeName}",
    enableUserInteractionTracing = false,
    content = content,
  )
}

private fun tagCurrentNav3Scenario(
  route: Nav3Route,
  scenario: Nav3Scenario,
  hostName: String,
  activityName: String,
) {
  val sessionId = NavigationTransactionHistory.sessionId
  Sentry.configureScope { scope ->
    scope.withTransaction { transaction ->
      tagNavigationSampleTransaction(
        transaction,
        route,
        scenario,
        hostName,
        activityName,
        sessionId,
      )
    }
  }
}

private fun tagNavigationSampleTransaction(
  transaction: ITransaction?,
  route: Nav3Route,
  scenario: Nav3Scenario,
  hostName: String,
  activityName: String,
  sessionId: String,
) {
  // A covered root can remain composed and re-run this SideEffect after another root acquires the
  // navigation lease. Only tag this destination's transaction, or an untagged ui.load transaction
  // owned by its Activity.
  val activeTransaction = transaction ?: return
  val ownsNavigationTransaction = activeTransaction.name == "/${route.routeName}"
  val ownsUiLoadTransaction =
    activeTransaction.operation == ACTIVITY_UI_LOAD_OP &&
      activeTransaction.name == activityName &&
      activeTransaction.getTag(NAVIGATION_SAMPLE_ACTIVITY_TAG) == null
  if (!ownsNavigationTransaction && !ownsUiLoadTransaction) {
    return
  }

  activeTransaction.setTag(NAV3_SCENARIO_TAG, scenario.label)
  activeTransaction.setTag(NAVIGATION_SAMPLE_SCENARIO_TAG, scenario.label)
  activeTransaction.setTag(NAVIGATION_SAMPLE_ACTIVITY_TAG, hostName)
  activeTransaction.setTag(NAVIGATION_SAMPLE_SESSION_TAG, sessionId)
}

@Composable
internal fun Nav3RouteWorkEffect(
  route: Nav3Route,
  routeWorkOptions: Set<RouteWorkOption>,
) {
  val currentOptions = rememberUpdatedState(routeWorkOptions)

  if (RouteWorkOption.MANUAL_CHILD_SPAN in currentOptions.value) {
    // Keep this synchronous to verify that Nav3 route transactions are bound before destination
    // composition runs, not merely before destination effects are launched.
    runManualNav3RouteActivationSpan(route)
  }

  LaunchedEffect(route) {
    runNav3RouteWork(
      route = route,
      options = currentOptions.value,
    )
  }
}

private suspend fun runNav3RouteWork(
  route: Nav3Route,
  options: Set<RouteWorkOption>,
) {
  RouteWorkOption.entries.forEach { option ->
    if (option !in options || option == RouteWorkOption.MANUAL_CHILD_SPAN) {
      return@forEach
    }

    tagNav3SampleAction(option.tagName, route)
    when (option) {
      RouteWorkOption.HTTP_REQUEST -> {
        try {
          RouteWorkApi.runRequest()
        } catch (e: IOException) {
          Sentry.captureException(e)
        } catch (e: HttpException) {
          Sentry.captureException(e)
        } finally {
          withContext(Dispatchers.IO) { Sentry.flush(SENTRY_FLUSH_TIMEOUT_MILLIS) }
        }
      }
      RouteWorkOption.MANUAL_CHILD_SPAN -> Unit
    }
  }
}

internal fun captureSampleException(navName: String) {
  Sentry.captureException(RuntimeException("$navName sample capture exception button"))
  Thread { Sentry.flush(SENTRY_FLUSH_TIMEOUT_MILLIS) }.start()
}

@Composable
internal fun SentryControls(
  onCaptureException: () -> Unit,
  onCrashApp: () -> Unit,
) {
  Surface(shadowElevation = 8.dp) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Nav3SentryButton(
        label = "Capture Exception",
        onClick = onCaptureException,
        modifier = Modifier.weight(1f),
      )
      Nav3OpenPlainActivityButton(modifier = Modifier.weight(1f))
      Nav3SentryButton(
        label = "Crash App",
        onClick = onCrashApp,
        modifier = Modifier.weight(1f),
      )
    }
  }
}

@Composable
internal fun Nav3SentryButton(
  label: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  interactionLabel: String = label,
  testTag: String = nav3ButtonTag(label),
) {
  Button(
    onClick = onClick,
    modifier = modifier.sentryTag(nav3InteractionTag(interactionLabel)).testTag(testTag),
    colors =
      ButtonDefaults.buttonColors(
        containerColor = colorResource(R.color.colorAccentSoft),
        contentColor = Color.White,
      ),
  ) {
    Text(label)
  }
}

internal fun crashSampleApp(navName: String): Nothing {
  throw RuntimeException("Fatal $navName sample crash app button")
}

private fun runManualNav3RouteActivationSpan(route: Nav3Route) {
  val span =
    Sentry.getSpan()
      ?.startChild(
        "test.navigation.route_activation",
        "Nav3 /${route.routeName} route activation",
      )
  span?.setData("sample.route_activation", true)
  span?.finish()
}

private fun tagNav3SampleAction(action: String, route: Nav3Route) {
  Sentry.setTag("sample_action", "nav3_$action")
  Sentry.setTag("sample_nav3_route", route.routeName)
}

@Composable
internal fun RouteScaffold(
  routeSpec: RouteSpec,
  cardContent: (@Composable ColumnScope.() -> Unit)? = null,
  footerContent: (@Composable ColumnScope.() -> Unit)? = null,
  content: (@Composable ColumnScope.() -> Unit)? = null,
  testTagPrefix: String = nav3RouteTag(routeSpec.routeName),
) {
  Column(
    modifier =
      Modifier.fillMaxSize()
        .background(MaterialTheme.colorScheme.background)
        .padding(16.dp)
        .testTag("${testTagPrefix}_screen"),
  ) {
    Column(
      modifier =
        Modifier.weight(1f)
          .verticalScroll(rememberScrollState())
          .testTag("${testTagPrefix}_content"),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        routeSpec.title,
        style = MaterialTheme.typography.headlineMedium,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.testTag("${testTagPrefix}_title"),
      )
      routeSpec.description?.let {
        Text(
          it,
          style = MaterialTheme.typography.bodyMedium,
          modifier = Modifier.testTag("${testTagPrefix}_description"),
        )
      }
      if (cardContent != null) {
        Card(
          colors =
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
          modifier = Modifier.fillMaxWidth().testTag("${testTagPrefix}_card"),
        ) {
          Column(
            modifier = Modifier.padding(16.dp).testTag("${testTagPrefix}_card_content"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            cardContent()
          }
        }
      }
      content?.invoke(this)
    }

    if (footerContent != null) {
      Spacer(Modifier.size(12.dp))
      Column(
        modifier = Modifier.testTag("${testTagPrefix}_footer"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        footerContent()
      }
    }
  }
}

@Composable
internal fun RouteButton(
  label: String,
  onClick: () -> Unit,
  testTag: String = nav3ButtonTag(label),
) {
  Button(
    onClick = onClick,
    modifier = Modifier.fillMaxWidth().sentryTag(nav3InteractionTag(label)).testTag(testTag),
  ) {
    Text(label)
  }
}

@Composable
internal fun RouteInfo(label: String, value: String, testTag: String = nav3InfoTag(label)) {
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
        .padding(12.dp)
        .testTag(testTag),
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(label, fontWeight = FontWeight.Bold)
    Spacer(Modifier.size(12.dp))
    Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis)
  }
}

@Composable
internal fun SingleStackRoute(backStack: SnapshotStateList<Nav3Route>) {
  RouteScaffold(
    routeSpec = RouteSpecs.home,
    testTagPrefix = nav3RouteTag("single_stack"),
    cardContent = {
      RouteButton(
        "Browse Products",
        onClick = { backStack.add(Nav3Route.ProductList) },
        testTag = nav3TestTag("single_stack_browse_products"),
      )
    },
  )
}

@Composable
internal fun CustomRoute(
  mode: Nav3CustomTransactionMode,
  onModeSelected: (Nav3CustomTransactionMode) -> Unit,
  isAsyncBrowseProductsRunning: Boolean,
  onBrowseProducts: () -> Unit,
) {
  val helperText =
    when (mode) {
      Nav3CustomTransactionMode.ASYNC_FROM_USER_ACTION ->
        "This mode starts a manual transaction from the button tap, waits for async work, and " +
          "then pushes Product List."
      Nav3CustomTransactionMode.LINGERING ->
        "The lingering transaction stays active until you leave the Custom tab."
      else -> null
    }

  RouteScaffold(
    routeSpec = Nav3Route.Custom.routeSpec(),
    testTagPrefix = nav3RouteTag("custom"),
    cardContent = {
      Nav3CustomTransactionModeSelector(selected = mode, onSelected = onModeSelected)
      Text(
        mode.description,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.testTag(nav3TestTag("custom_mode_description")),
      )
      RouteButton(
        label =
          if (mode == Nav3CustomTransactionMode.ASYNC_FROM_USER_ACTION) {
            if (isAsyncBrowseProductsRunning) {
              "Starting async custom transaction..."
            } else {
              "Browse Products"
            }
          } else {
            "Browse Products"
          },
        onClick = onBrowseProducts,
        testTag = nav3TestTag("custom_browse_products"),
      )
    },
    content = {
      helperText?.let {
        Text(
          it,
          style = MaterialTheme.typography.bodyMedium,
          modifier = Modifier.testTag(nav3TestTag("custom_helper_text")),
        )
      }
    },
  )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Nav3CustomTransactionModeSelector(
  selected: Nav3CustomTransactionMode,
  onSelected: (Nav3CustomTransactionMode) -> Unit,
) {
  val sentryPink = colorResource(R.color.colorAccent)

  Text(
    "Mode",
    style = MaterialTheme.typography.titleSmall,
    modifier = Modifier.testTag(nav3TestTag("custom_mode_label")),
  )
  SingleChoiceSegmentedButtonRow(
    modifier =
      Modifier.fillMaxWidth()
        .testTag(nav3TestTag("custom_mode_selector"))
        .testTag(nav3CustomModeSelectionTag(selected)),
  ) {
    Nav3CustomTransactionMode.entries.forEachIndexed { index, mode ->
      SegmentedButton(
        modifier =
          Modifier.weight(1f)
            .defaultMinSize(minHeight = 72.dp)
            .testTag(nav3TestTag("custom_mode_${mode.name.lowercase()}")),
        shape =
          SegmentedButtonDefaults.itemShape(
            index = index,
            count = Nav3CustomTransactionMode.entries.size,
          ),
        onClick = { onSelected(mode) },
        selected = selected == mode,
        colors =
          SegmentedButtonDefaults.colors(
            activeContainerColor = sentryPink,
            activeContentColor = Color.White,
          ),
        icon = {},
        label = {
          Text(
            text = mode.label,
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.Center,
            maxLines = 2,
          )
        },
      )
    }
  }
}

@Composable
internal fun LandingRoute() {
  LaunchedEffect(Unit) { cancelCurrentActivityUiLoadTransaction() }
  RouteScaffold(routeSpec = RouteSpecs.landing, testTagPrefix = nav3RouteTag("landing"))
}

@Composable
internal fun DeepLinkRoute(backStack: SnapshotStateList<Nav3Route>) {
  RouteScaffold(
    routeSpec = Nav3Route.DeepLink.routeSpec(),
    testTagPrefix = nav3RouteTag("deep_link"),
    cardContent = {
      RouteButton(
        "Go to deep link destination",
        onClick = { backStack.openSyntheticProductDeepLink() },
        testTag = nav3TestTag("deep_link_open_destination"),
      )
    },
  )
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ProductListRoute(backStack: SnapshotStateList<Nav3Route>) {
  var showProductItems by rememberSaveable { mutableStateOf(false) }

  RouteScaffold(
    routeSpec = RouteSpecs.productList,
    testTagPrefix = nav3RouteTag("product_list"),
    cardContent = {
      SentryTraced(
        tag = "product_list_actions",
        modifier = Modifier.fillMaxWidth().testTag(nav3TestTag("product_list_actions")),
        enableUserInteractionTracing = false,
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          RouteButton(
            "Open Product 42",
            onClick = {
              backStack.add(
                Nav3Route.ProductDetail(
                  productId = "42",
                  source = "product-list",
                  campaign = "summer-sale",
                ),
              )
            },
            testTag = nav3TestTag("product_list_open_product_42"),
          )
          RouteButton(
            "Open Product 7",
            onClick = {
              backStack.add(Nav3Route.ProductDetail(productId = "7", source = "product-list"))
            },
            testTag = nav3TestTag("product_list_open_product_7"),
          )
        }
      }
    },
    content = {
      if (showProductItems) {
        SentryTraced(
          tag = "product_list_items",
          modifier = Modifier.fillMaxWidth().testTag(nav3TestTag("product_list_items")),
          enableUserInteractionTracing = false,
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(PRODUCT_LIST_ITEM_COUNT) { index -> Nav3ProductListItem(index + 1) }
          }
        }
      }
    },
    footerContent = {
      RouteButton(
        label = if (showProductItems) "Hide Product Items" else "Show Product Items",
        onClick = { showProductItems = !showProductItems },
        testTag = nav3TestTag("product_list_toggle_items"),
      )
    },
  )
}

@Composable
internal fun ProductDetailRoute(
  route: Nav3Route.ProductDetail,
  backStack: SnapshotStateList<Nav3Route>,
  onCheckout: () -> Unit = { backStack.add(Nav3Route.Checkout(route.productId)) },
  showOverlays: Boolean = true,
  extraActions: @Composable ColumnScope.() -> Unit = {},
) {
  LaunchedEffect(route.productId, route.source, route.campaign) {
    recordSimulatedBackgroundSpan(RouteNames.PRODUCT_DETAIL)
  }

  RouteScaffold(
    routeSpec = RouteSpecs.productDetail,
    testTagPrefix = nav3RouteTag("product_detail"),
    cardContent = {
      RouteSpecs.productDetail.displayArguments(route.arguments).forEach { (label, value) ->
        RouteInfo(label, value)
      }
      if (showOverlays) {
        RouteButton(
          "Show Promo Dialog",
          onClick = { backStack.add(Nav3Route.PromoDialog("detail-${route.productId}")) },
          testTag = nav3TestTag("product_detail_show_promo_dialog"),
        )
        RouteButton(
          "Open Share Sheet",
          onClick = { backStack.add(Nav3Route.ShareSheet(route.productId)) },
          testTag = nav3TestTag("product_detail_open_share_sheet"),
        )
      }
      RouteButton(
        "Go to Checkout",
        onClick = onCheckout,
        testTag = nav3TestTag("product_detail_go_to_checkout"),
      )
      extraActions()
    },
    footerContent = {
      RouteButton(
        "Emit a span",
        onClick = { emitSampleNavigationSpan(route.routeName) },
        testTag = nav3TestTag("product_detail_emit_span"),
      )
    },
  )
}

@Composable
internal fun CheckoutRoute(
  route: Nav3Route.Checkout,
  backStack: SnapshotStateList<Nav3Route>,
  onCompleteOrder: (orderId: String) -> Unit = { backStack.add(Nav3Route.Confirmation(it)) },
) {
  RouteScaffold(
    routeSpec = RouteSpecs.checkout,
    testTagPrefix = nav3RouteTag("checkout"),
    cardContent = {
      RouteSpecs.checkout.displayArguments(route.arguments).forEach { (label, value) ->
        RouteInfo(label, value)
      }
      RouteButton(
        "Complete Order",
        onClick = { onCompleteOrder("order-${route.productId}") },
        testTag = nav3TestTag("checkout_complete_order"),
      )
    },
  )
}

@Composable
internal fun ConfirmationRoute(
  route: Nav3Route.Confirmation,
  backStack: SnapshotStateList<Nav3Route>,
  rootRoute: Nav3Route,
) {
  RouteScaffold(
    routeSpec = RouteSpecs.confirmation,
    testTagPrefix = nav3RouteTag("confirmation"),
    cardContent = {
      RouteSpecs.confirmation.displayArguments(route.arguments).forEach { (label, value) ->
        RouteInfo(label, value)
      }
      RouteButton(
        "Reset Backstack",
        onClick = { backStack.resetTo(rootRoute) },
        testTag = nav3TestTag("confirmation_reset_backstack"),
      )
    },
  )
}

@Composable
internal fun PromoDialogRoute(
  route: Nav3Route.PromoDialog,
  backStack: SnapshotStateList<Nav3Route>,
  onCaptureException: () -> Unit,
  onCrashApp: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth().testTag(nav3TestTag("promo_dialog_card")),
    elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
  ) {
    Column(
      modifier = Modifier.padding(24.dp).testTag(nav3TestTag("promo_dialog_content")),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      val routeSpec = RouteSpecs.promoDialog
      Text(routeSpec.title, style = MaterialTheme.typography.headlineSmall)
      routeSpec.description?.let { Text(it) }
      routeSpec.displayArguments(route.arguments).forEach { (label, value) ->
        Text("$label=$value")
      }
      Nav3SentryButton(
        label = "Capture Exception",
        onClick = onCaptureException,
        modifier = Modifier.fillMaxWidth(),
        interactionLabel = "Promo Dialog Exception",
        testTag = nav3TestTag("promo_dialog_capture_exception"),
      )
      Nav3SentryButton(
        label = "Crash App",
        onClick = onCrashApp,
        modifier = Modifier.fillMaxWidth(),
        interactionLabel = "Promo Dialog Crash App",
        testTag = nav3TestTag("promo_dialog_crash_app"),
      )
      Button(
        onClick = { backStack.removeLastOrNull() },
        modifier =
          Modifier.fillMaxWidth()
            .sentryTag(nav3InteractionTag("Promo Dialog Dismiss"))
            .testTag(nav3TestTag("promo_dialog_dismiss")),
      ) {
        Text("Dismiss")
      }
    }
  }
}

@Composable
internal fun ShareSheetRoute(
  route: Nav3Route.ShareSheet,
  backStack: SnapshotStateList<Nav3Route>,
  onCaptureException: () -> Unit,
  onCrashApp: () -> Unit,
) {
  Column(
    modifier =
      Modifier.fillMaxWidth()
        .padding(horizontal = 24.dp, vertical = 12.dp)
        .testTag(nav3TestTag("share_sheet_content")),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    val routeSpec = RouteSpecs.shareSheet
    Text(routeSpec.title, style = MaterialTheme.typography.headlineSmall)
    routeSpec.description?.let { Text(it) }
    routeSpec.displayArguments(route.arguments).forEach { (label, value) -> Text("$label=$value") }
    Nav3SentryButton(
      label = "Capture Exception",
      onClick = onCaptureException,
      modifier = Modifier.fillMaxWidth(),
      interactionLabel = "Share Sheet Exception",
      testTag = nav3TestTag("share_sheet_capture_exception"),
    )
    Nav3SentryButton(
      label = "Crash App",
      onClick = onCrashApp,
      modifier = Modifier.fillMaxWidth(),
      interactionLabel = "Share Sheet Crash App",
      testTag = nav3TestTag("share_sheet_crash_app"),
    )
    Button(
      onClick = { backStack.removeLastOrNull() },
      modifier =
        Modifier.fillMaxWidth()
          .sentryTag(nav3InteractionTag("Share Sheet Done"))
          .testTag(nav3TestTag("share_sheet_done")),
    ) {
      Text("Done")
    }
    Spacer(Modifier.size(12.dp))
  }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Nav3ProductListItem(index: Int) {
  SentryTraced(
    tag = "product_list_item_$index",
    modifier = Modifier.fillMaxWidth().testTag(nav3TestTag("product_list_item_$index")),
    enableUserInteractionTracing = false,
  ) {
    Card(
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
      modifier = Modifier.fillMaxWidth(),
    ) {
      androidx.compose.foundation.layout.Row(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text("Product #$index", fontWeight = FontWeight.Bold)
        Text("SKU-$index")
      }
    }
  }
}

private const val PRODUCT_LIST_ITEM_COUNT = 20

private fun nav3RouteTag(routeName: String): String =
  nav3TestTag("route_${routeName.lowercase().replace(' ', '_').replace('/', '_')}")

private fun nav3ButtonTag(label: String): String =
  nav3TestTag(
    "button_${label.lowercase().replace(' ', '_').replace('/', '_').replace('.', '_').replace('-', '_')}",
  )

private fun nav3InfoTag(label: String): String =
  nav3TestTag(
    "info_${label.lowercase().replace(' ', '_').replace('/', '_').replace('.', '_').replace('-', '_')}",
  )

private fun nav3CustomModeSelectionTag(mode: Nav3CustomTransactionMode): String =
  nav3TestTag("custom_mode_selected_${mode.name.lowercase()}")
