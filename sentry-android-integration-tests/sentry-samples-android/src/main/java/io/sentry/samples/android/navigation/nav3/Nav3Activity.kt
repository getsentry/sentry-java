package io.sentry.samples.android.navigation.nav3

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.NavDisplay
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.samples.android.BuildConfig
import io.sentry.samples.android.navigation.common.NavigationSampleConfig
import io.sentry.samples.android.navigation.common.NavigationSampleConfigSnapshot
import io.sentry.samples.android.navigation.common.RouteWorkOption
import io.sentry.samples.android.navigation.common.applyToCurrentOptions
import io.sentry.samples.android.navigation.common.currentNavigationSampleConfigSnapshot
import io.sentry.samples.android.navigation.common.hasOnlyActivityUiLoadTransactions
import io.sentry.samples.android.navigation.common.showRouteWorkDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Sample app Activity for testing Sentry's
 * [Nav3](https://developer.android.com/guide/navigation/navigation-3) integrations.
 *
 * Look at Google's [nav3-recipes](https://github.com/android/nav3-recipes) for helpful patterns to
 * test against. (This Activity doesn't address all of them yet, so update its implementation as
 * needed.)
 */
class Nav3Activity : ComponentActivity() {

  private lateinit var previousConfig: NavigationSampleConfigSnapshot

  private val performanceState =
    Nav3PerformanceState(
      measureRenderLatency = true,
      diagnosticsSurfaceName = "Nav3",
    )

  private var routeWorkOptions by mutableStateOf(setOf(RouteWorkOption.MANUAL_CHILD_SPAN))

  private var showTransactionHistorySheet by mutableStateOf(false)

  private var showActivityUiLoadTransactionDelayMessage = false

  private var showCrashConfirmation by mutableStateOf(false)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    previousConfig =
      intent.previousNav3SampleConfigSnapshot(currentNavigationSampleConfigSnapshot())

    val configuration = intent.nav3SampleConfig()
    configuration.applyToCurrentOptions()
    showActivityUiLoadTransactionDelayMessage = configuration.hasOnlyActivityUiLoadTransactions

    // When the toggle is off, cancel the already-started Activity transaction before Compose
    // installs SentryNavEffect, otherwise the lingering ui.load preempts the initial /Landing route
    // transaction.
    applyActivityUiLoadTransactionSetting(this, configuration.enableActivityUiLoadTransaction)

    NavigationTransactionHistory.install()

    // A recreated Activity doesn't repeat the requested run.
    val performanceLaunch = if (savedInstanceState == null) intent.nav3PerformanceLaunch() else null

    setContent {
      Nav3SampleTheme {
        Nav3SampleApp(
          performanceState = performanceState,
          performanceLaunch = performanceLaunch,
          configuration = configuration,
          transactions = NavigationTransactionHistory.transactions,
          showActivityUiLoadTransactionDelayMessage = showActivityUiLoadTransactionDelayMessage,
          routeWorkOptions = routeWorkOptions,
          showTransactionHistorySheet = showTransactionHistorySheet,
          showCrashConfirmation = showCrashConfirmation,
          onShowTransactionHistorySheet = { showTransactionHistorySheet = true },
          onDismissTransactionHistorySheet = { showTransactionHistorySheet = false },
          onShowRouteWorkSettings = { showRouteWorkSettings() },
          onShowCrashConfirmation = { showCrashConfirmation = true },
          onDismissCrashConfirmation = { showCrashConfirmation = false },
          onOpenTransaction = { url -> openTransactionInSentry(url) },
          onDumpTransactionUrl = { url -> dumpTransactionUrl(url) },
          onCopyTransactionUrl = { url -> copyTransactionUrl(url) },
        )
      }
    }
  }

  override fun onStop() {
    performanceState.stopAutomaticWork()
    super.onStop()
  }

  override fun onDestroy() {
    if (isFinishing) {
      previousConfig.applyToCurrentOptions()
    }
    super.onDestroy()
  }

  private fun openTransactionInSentry(url: String) {
    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
  }

  private fun dumpTransactionUrl(url: String) {
    Log.i(NAV3_TAG, "Sentry transaction URL: $url")
    Toast.makeText(this, "Dumped transaction URL to logcat.", Toast.LENGTH_SHORT).show()
  }

  private fun copyTransactionUrl(url: String) {
    val clipboard = getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(ClipData.newPlainText("Sentry transaction URL", url))
    Toast.makeText(this, "Copied transaction URL to clipboard.", Toast.LENGTH_SHORT).show()
  }

  private fun showRouteWorkSettings() {
    showRouteWorkDialog(this, routeWorkOptions) { selectedOptions ->
      routeWorkOptions = selectedOptions
    }
  }
}

@SuppressLint("ContextCastToActivity")
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Nav3SampleApp(
  performanceState: Nav3PerformanceState,
  performanceLaunch: Nav3PerformanceLaunch?,
  configuration: NavigationSampleConfig,
  transactions: List<NavigationTransactionTrace>,
  showActivityUiLoadTransactionDelayMessage: Boolean,
  routeWorkOptions: Set<RouteWorkOption>,
  showTransactionHistorySheet: Boolean,
  showCrashConfirmation: Boolean,
  onShowTransactionHistorySheet: () -> Unit,
  onDismissTransactionHistorySheet: () -> Unit,
  onShowRouteWorkSettings: () -> Unit,
  onShowCrashConfirmation: () -> Unit,
  onDismissCrashConfirmation: () -> Unit,
  onOpenTransaction: (String) -> Unit,
  onDumpTransactionUrl: (String) -> Unit,
  onCopyTransactionUrl: (String) -> Unit,
) {
  val activity = LocalContext.current as? ComponentActivity
  val initialScenario =
    if (configuration.enableActivityUiLoadTransaction) {
      Nav3Scenario.SINGLE_STACK
    } else {
      Nav3Scenario.LANDING
    }
  val backStack = rememberSaveableNav3BackStack(initialScenario.initialRoute)
  val dialogSceneStrategy = remember { Nav3DialogSceneStrategy<Nav3Route>() }
  val bottomSheetSceneStrategy = remember { Nav3BottomSheetSceneStrategy<Nav3Route>() }

  var enableNavigationBreadcrumbs by remember {
    mutableStateOf(configuration.enableNavigationBreadcrumbs)
  }
  var enableNavigationTransactions by remember {
    mutableStateOf(configuration.enableNavigationTransactions)
  }
  var captureBackStack by remember { mutableStateOf(configuration.captureBackStack) }
  var maxCapturedBackStackEntries by remember {
    mutableIntStateOf(configuration.maxCapturedBackStackEntries)
  }
  var selectedScenario by rememberSaveable { mutableStateOf(initialScenario) }
  var customTransactionMode by rememberSaveable {
    mutableStateOf(Nav3CustomTransactionMode.PER_SCREEN)
  }
  var asyncBrowseProductsJob by remember { mutableStateOf<Job?>(null) }
  var isAsyncBrowseProductsRunning by remember { mutableStateOf(false) }
  val performanceScope = rememberCoroutineScope()
  val customTransactionsScope = rememberCoroutineScope()
  val customTransactionController = remember { Nav3CustomTransactionController() }

  if (selectedScenario == Nav3Scenario.PERFORMANCE) {
    @Suppress("UNUSED_EXPRESSION") performanceState.recompositionTick
  }

  val isPerformanceScenario = selectedScenario == Nav3Scenario.PERFORMANCE
  val sentryBackStack = if (isPerformanceScenario) backStack.toList() else backStack
  val integrationMode = performanceState.integrationMode
  val effectiveCaptureBackStack =
    if (isPerformanceScenario) integrationMode.captureBackStack else captureBackStack
  val sentryNavOptions =
    remember(
      enableNavigationBreadcrumbs,
      enableNavigationTransactions,
      effectiveCaptureBackStack,
      maxCapturedBackStackEntries,
    ) {
      SentryNavOptions {
        this.enableNavigationBreadcrumbs = enableNavigationBreadcrumbs
        this.enableNavigationTransactions = enableNavigationTransactions
        this.captureBackStack = effectiveCaptureBackStack
        this.maxCapturedBackStackEntries = maxCapturedBackStackEntries
      }
    }
  val performanceExtractorMode = performanceState.extractorMode
  val performanceArgumentMode = performanceState.argumentMode
  val performanceMapperMode = performanceState.mapperMode
  val backStackEntryMapper: BackStackEntryMapper<Nav3Route> =
    remember(
      isPerformanceScenario,
      performanceExtractorMode,
      performanceArgumentMode,
      performanceMapperMode,
      integrationMode.includeArguments,
    ) {
      if (!isPerformanceScenario) {
        BackStackEntryMapper.SerialNameAndProperties
      } else if (performanceMapperMode == Nav3PerformanceMapperMode.SERIAL_NAME_AND_PROPERTIES) {
        // Times the duration of each call to the built-in mapper. Properties are encoded later,
        // when SentryNavEffect reads the arguments, so its own timing includes them.
        val mapper =
          if (integrationMode.includeArguments) {
            BackStackEntryMapper.SerialNameAndProperties
          } else {
            BackStackEntryMapper.SerialName
          }
        BackStackEntryMapper { route ->
          performanceState.recordNameExtraction("Nav3Stress.serialNameAndPropertiesMapping") {
            mapper.map(route)
          }
        }
      } else if (performanceMapperMode == Nav3PerformanceMapperMode.SERIAL_NAME) {
        // Times each call to the built-in mapper, which records no arguments. Its result is
        // returned as is, so a null keeps the reason the mapper reported.
        BackStackEntryMapper { route ->
          performanceState.recordNameExtraction("Nav3Stress.serialNameMapping") {
            BackStackEntryMapper.SerialName.map(route)
          }
        }
      } else {
        // A custom mapper, so the performance scenario can time name and argument extraction
        // separately and substitute synthetic arguments. It names routes without SerialName, so
        // that its timings are a baseline for SerialName's.
        BackStackEntryMapper { route ->
          val name =
            performanceState.recordNameExtraction("Nav3Stress.nameExtraction") {
              consumeNav3PerformanceExtractorWork(
                performanceExtractorMode,
                route.performanceSeed,
              )
              route.routeName
            }

          val arguments =
            if (!integrationMode.includeArguments) {
              null
            } else {
              performanceState.recordArgumentExtraction("Nav3Stress.argumentsExtraction") {
                consumeNav3PerformanceExtractorWork(
                  performanceExtractorMode,
                  route.performanceSeed,
                )
                if (route is Nav3Route.Performance) {
                  nav3PerformanceArguments(
                    performanceArgumentMode,
                    route.index,
                    route.generation,
                  )
                } else {
                  route.arguments
                }
              }
            }

          SentryBackStackEntry(name = name, arguments = arguments)
        }
      }
    }

  val useSagp = BuildConfig.USE_SAGP
  val navigationInstrumented =
    !isPerformanceScenario || integrationMode != Nav3PerformanceIntegrationMode.DISABLED

  if (navigationInstrumented) {
    Nav3CustomTransactionEffect(
      selectedScenario = selectedScenario,
      mode = customTransactionMode,
      backStack = backStack,
      controller = customTransactionController,
    )

    // In a SAGP build the Gradle plugin wires navigation instrumentation (simulated at the
    // NavDisplay below until a plugin release targets the shim), so the sample must not also
    // install SentryNavEffect.
    if (!useSagp) {
      // Compose runs effects in composition order, so this and the effect after SentryNavEffect
      // bracket the SDK's synchronous back stack work, mapper calls included.
      if (isPerformanceScenario) {
        DisposableEffect(sentryBackStack.toList(), sentryNavOptions) {
          performanceState.beginSentryNavEffectTiming()
          onDispose {}
        }
      }

      SentryNavEffect(
        backStack = sentryBackStack,
        backStackEntryMapper = backStackEntryMapper,
        options = sentryNavOptions,
      )

      if (isPerformanceScenario) {
        DisposableEffect(sentryBackStack.toList(), sentryNavOptions) {
          performanceState.recordSentryNavEffect(
            processedCall = true,
            resolvedEntryCount =
              if (integrationMode.captureBackStack) {
                minOf(sentryBackStack.size, maxCapturedBackStackEntries)
              } else {
                0
              },
          )
          onDispose {}
        }
      }
    }
  }

  SideEffect { performanceState.recordComposition() }

  val applyPerformancePreset: (Nav3PerformancePreset) -> Unit = { preset ->
    if (!performanceState.performanceRunActive) {
      performanceScope.launch {
        prepareNav3PerformancePreset(
          preset = preset,
          state = performanceState,
          backStack = backStack,
          onMaxCapturedBackStackEntriesChange = { maxCapturedBackStackEntries = it },
        )
      }
    }
  }
  val runPerformance: (Nav3PerformanceRun) -> Unit = { run ->
    if (!performanceState.performanceRunActive) {
      performanceScope.launch {
        runNav3Performance(
          run = run,
          state = performanceState,
          backStack = backStack,
        )
      }
    }
  }

  val selectScenario: (Nav3Scenario) -> Unit = { scenario ->
    // Selecting a scenario resets its back stack and counters, so stop any run first.
    if (performanceState.performanceRunActive) {
      performanceState.cancelPerformanceRun()
    }
    selectedScenario = scenario
    performanceState.stopAutomaticWork()
    backStack.openScenario(scenario)
    if (scenario == Nav3Scenario.PERFORMANCE) {
      performanceState.resetCounters()
      performanceState.markNavigationMutation()
    }
  }

  if (performanceLaunch != null) {
    LaunchedEffect(Unit) {
      selectScenario(Nav3Scenario.PERFORMANCE)
      awaitNav3PerformanceFrames()
      val preset = performanceLaunch.preset
      if (
        preset != null &&
          !prepareNav3PerformancePreset(
            preset = preset,
            state = performanceState,
            backStack = backStack,
            onMaxCapturedBackStackEntriesChange = { maxCapturedBackStackEntries = it },
          )
      ) {
        // Leaving Performance cancels the preset. Don't start the run on another scenario.
        return@LaunchedEffect
      }
      performanceLaunch.integrationMode?.let { mode ->
        performanceState.updateIntegrationMode(mode)
      }
      performanceLaunch.run?.let { run ->
        awaitNav3PerformanceFrames()
        runNav3Performance(run = run, state = performanceState, backStack = backStack)
      }
    }
  }

  LaunchedEffect(selectedScenario, sentryBackStack.lastOrNull()) {
    tagCurrentNavigationSampleScenario(selectedScenario.label)
  }

  LaunchedEffect(selectedScenario, customTransactionMode) {
    if (
      selectedScenario != Nav3Scenario.CUSTOM ||
        customTransactionMode != Nav3CustomTransactionMode.ASYNC_FROM_USER_ACTION
    ) {
      asyncBrowseProductsJob?.cancel()
      asyncBrowseProductsJob = null
      isAsyncBrowseProductsRunning = false
    }
  }

  val openFragmentScenario: (Nav3FragmentMode) -> Unit = { mode ->
    activity?.let { host ->
      host.startActivity(
        Intent(host, Nav3FragmentsActivity::class.java)
          .putExtra(Nav3FragmentsActivity.EXTRA_MODE, mode.name)
          .putExtras(Bundle().apply { putNav3SampleConfiguration(configuration) }),
      )
    }
  }

  Scaffold(
    // Expose test tags as resource IDs so adb/uiautomator can target them.
    modifier =
      Modifier.fillMaxSize().safeDrawingPadding().semantics { testTagsAsResourceId = true },
    containerColor = MaterialTheme.colorScheme.background,
    topBar = {
      Nav3TopBar(
        backStack = backStack,
        selectedScenario = selectedScenario,
        maxCapturedBackStackEntries = maxCapturedBackStackEntries,
        onTransactionHistoryClick = onShowTransactionHistorySheet,
        onRouteWorkSettingsClick = onShowRouteWorkSettings,
        onScenarioSelected = selectScenario,
      )
    },
    bottomBar = {
      SentryControls(
        onCaptureException = { captureSampleException("Nav3") },
        onCrashApp = onShowCrashConfirmation,
      )
    },
  ) { innerPadding ->
    Box(
      modifier =
        Modifier.fillMaxSize()
          .padding(innerPadding)
          .background(MaterialTheme.colorScheme.background),
    ) {
      val navDisplayModifier =
        Modifier.fillMaxSize().drawWithContent {
          drawContent()
          performanceState.recordFirstDraw()
        }
      val navOnBack: () -> Unit = {
        NavigationSessionLog.recordBack(
          host = activity?.javaClass?.simpleName ?: "Nav3Activity",
          topRoute = backStack.lastOrNull(),
        )
        if (backStack.size > 1) {
          backStack.removeLastOrNull()
        } else {
          activity?.finish()
        }
      }
      val navSceneStrategies = listOf(dialogSceneStrategy, bottomSheetSceneStrategy)
      val navTransitionSpec:
        AnimatedContentTransitionScope<Scene<Nav3Route>>.() -> ContentTransform =
        {
          nav3RouteTransition(animate = !performanceState.performanceRunActive)
        }
      val navEntryProvider = entryProvider {
        entry<Nav3Route.SingleStack> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            SingleStackRoute(backStack)
          }
        }
        entry<Nav3Route.Custom> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            CustomRoute(
              mode = customTransactionMode,
              onModeSelected = { customTransactionMode = it },
              isAsyncBrowseProductsRunning = isAsyncBrowseProductsRunning,
              onBrowseProducts = {
                if (customTransactionMode == Nav3CustomTransactionMode.ASYNC_FROM_USER_ACTION) {
                  if (!isAsyncBrowseProductsRunning) {
                    customTransactionController.startAsyncBrowseProductsTransaction()
                    isAsyncBrowseProductsRunning = true
                    asyncBrowseProductsJob = customTransactionsScope.launch {
                      val span =
                        io.sentry.Sentry.getSpan()
                          ?.startChild(
                            "test.navigation.async_browse_products",
                            "Nav3 Custom async browse products",
                          )
                      try {
                        delay(250)
                        backStack.add(Nav3Route.ProductList)
                      } finally {
                        span?.finish()
                        isAsyncBrowseProductsRunning = false
                        asyncBrowseProductsJob = null
                      }
                    }
                  }
                } else {
                  backStack.add(Nav3Route.ProductList)
                }
              },
            )
          }
        }
        entry<Nav3Route.MultiActivity> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            MultiActivityRoute {
              activity?.startActivity(
                Intent(activity, Nav3ProductsActivity::class.java)
                  .putExtras(Bundle().apply { putNav3SampleConfiguration(configuration) }),
              )
            }
          }
        }
        entry<Nav3Route.MultiFragment> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            FragmentScenarioRoute(route, Nav3FragmentMode.REPLACE, openFragmentScenario)
          }
        }
        entry<Nav3Route.FragmentOverlay> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            FragmentScenarioRoute(route, Nav3FragmentMode.DIALOG, openFragmentScenario)
          }
        }
        entry<Nav3Route.ViewPager2> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            FragmentScenarioRoute(route, Nav3FragmentMode.PAGER, openFragmentScenario)
          }
        }
        entry<Nav3Route.MultiNavDisplay> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            FragmentScenarioRoute(route, Nav3FragmentMode.PANES, openFragmentScenario)
          }
        }
        entry<Nav3Route.Landing> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            LandingRoute()
          }
        }
        entry<Nav3Route.DeepLink> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            DeepLinkRoute(backStack)
          }
        }
        entry<Nav3Route.ProductList> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            ProductListRoute(backStack)
          }
        }
        entry<Nav3Route.ProductDetail> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            ProductDetailRoute(route, backStack)
          }
        }
        entry<Nav3Route.Checkout> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            CheckoutRoute(route, backStack)
          }
        }
        entry<Nav3Route.Confirmation> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            ConfirmationRoute(
              route = route,
              backStack = backStack,
              rootRoute =
                if (selectedScenario == Nav3Scenario.CUSTOM) {
                  Nav3Route.Custom
                } else {
                  Nav3Route.SingleStack
                },
            )
          }
        }

        entry<Nav3Route.PromoDialog>(metadata = Nav3DialogSceneStrategy.dialog()) { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            PromoDialogRoute(
              route = route,
              backStack = backStack,
              onCaptureException = { captureSampleException("Nav3") },
              onCrashApp = onShowCrashConfirmation,
            )
          }
        }
        entry<Nav3Route.ShareSheet>(metadata = Nav3BottomSheetSceneStrategy.bottomSheet()) { route
          ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            ShareSheetRoute(
              route = route,
              backStack = backStack,
              onCaptureException = { captureSampleException("Nav3") },
              onCrashApp = onShowCrashConfirmation,
            )
          }
        }

        entry<Nav3Route.Performance> { route ->
          TracedNav3Route(route, selectedScenario) {
            Nav3RouteWorkEffect(route, routeWorkOptions)
            Nav3PerformanceRoute(
              route = route,
              backStack = backStack,
              performanceState = performanceState,
              maxCapturedBackStackEntries = maxCapturedBackStackEntries,
              onMaxCapturedBackStackEntriesChange = { maxCapturedBackStackEntries = it },
              onApplyPreset = applyPerformancePreset,
              onRunPerformance = runPerformance,
            )
          }
        }
      }

      if (useSagp && navigationInstrumented) {
        // Simulates the plugin's redirect: builds the decorated entries through the shim, then
        // renders them with the entries-based NavDisplay overload the plugin's rewrite targets.
        val entries =
          rememberSagpSimulatedNavEntries(backStack = backStack, entryProvider = navEntryProvider)
        NavDisplay(
          entries = entries,
          modifier = navDisplayModifier,
          sceneStrategies = navSceneStrategies,
          transitionSpec = navTransitionSpec,
          popTransitionSpec = navTransitionSpec,
          onBack = navOnBack,
        )
      } else {
        NavDisplay(
          backStack = backStack,
          modifier = navDisplayModifier,
          onBack = navOnBack,
          sceneStrategies = navSceneStrategies,
          transitionSpec = navTransitionSpec,
          popTransitionSpec = navTransitionSpec,
          entryProvider = navEntryProvider,
        )
      }
    }
  }

  if (showTransactionHistorySheet) {
    NavigationTransactionHistorySheet(
      sampleName = "Nav3",
      transactions = transactions,
      showActivityUiLoadTransactionDelayMessage = showActivityUiLoadTransactionDelayMessage,
      onDismissRequest = onDismissTransactionHistorySheet,
      onOpenTransaction = onOpenTransaction,
      onDumpTransactionUrl = onDumpTransactionUrl,
      onCopyTransactionUrl = onCopyTransactionUrl,
    )
  }

  if (showCrashConfirmation) {
    AlertDialog(
      onDismissRequest = onDismissCrashConfirmation,
      title = { Text("Crash app?") },
      text = { Text("This will throw an uncaught exception and close the sample app.") },
      dismissButton = {
        TextButton(onClick = onDismissCrashConfirmation) { Text("Cancel") }
      },
      confirmButton = {
        TextButton(
          onClick = {
            onDismissCrashConfirmation()
            crashSampleApp("Nav3")
          },
        ) {
          Text("Crash")
        }
      },
    )
  }
}

private const val NAV3_TAG = "Nav3Activity"

// Performance runs navigate every two frames, so fades never finish and every outgoing route stays
// composed; when the run ends, they all recompose into the full panel at once and run out of
// memory.
private fun nav3RouteTransition(animate: Boolean): ContentTransform =
  if (animate) {
    fadeIn(animationSpec = tween(COMPOSE_ROUTE_TRANSITION_MILLIS))
      .togetherWith(fadeOut(animationSpec = tween(COMPOSE_ROUTE_TRANSITION_MILLIS)))
  } else {
    ContentTransform(EnterTransition.None, ExitTransition.None, sizeTransform = null)
  }

private const val COMPOSE_ROUTE_TRANSITION_MILLIS = 350
