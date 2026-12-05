package io.sentry.samples.android.navigation.nav3

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import io.sentry.samples.android.navigation.common.NavArgs
import io.sentry.samples.android.navigation.common.RouteNames
import io.sentry.samples.android.navigation.common.RouteSpec
import io.sentry.samples.android.navigation.common.RouteSpecs
import io.sentry.samples.android.navigation.common.displayRoute
import kotlinx.serialization.EncodeDefault
import io.sentry.samples.android.BuildConfig
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal fun Nav3Route.displayRoute(): String =
  when (this) {
    // Shows the index and generation that tell the performance scenario's routes apart.
    is Nav3Route.Performance -> "/$previewName"
    else -> routeSpec().displayRoute(arguments)
  }

internal fun Nav3Route.routeSpec(): RouteSpec =
  when (this) {
    Nav3Route.Landing -> RouteSpecs.landing
    Nav3Route.SingleStack -> RouteSpecs.home
    Nav3Route.Custom ->
      RouteSpecs.home.copy(
        routeName = Nav3Route.Custom.routeName,
        title = "Custom Transactions",
        description =
          "Reuses the single-stack shopping flow while simulating a power user who starts their " +
            "own manual transactions.",
      )
    Nav3Route.MultiActivity ->
      RouteSpec(
        routeName = Nav3Route.MultiActivity.routeName,
        title = "Multi-Activity",
        description =
          "Tests how SentryNavEffect uses NavScopes to coordinate state updates between " +
            "SentryNavEffect instances. Each Activity owns its own SentryNavEffect and NavDisplay.",
      )
    Nav3Route.MultiFragment ->
      RouteSpec(
        routeName = Nav3Route.MultiFragment.routeName,
        title = "Multi-Fragment",
        description =
          "Replace a Products Fragment with a Checkout Fragment. Each Fragment owns its own " +
            "SentryNavEffect and NavDisplay. Try a slow transition and press Back during it.",
      )
    Nav3Route.FragmentOverlay ->
      RouteSpec(
        routeName = Nav3Route.FragmentOverlay.routeName,
        title = "Fragment: Overlay",
        description =
          "Open a full-screen Checkout DialogFragment over a Products Fragment. Both own a " +
            "SentryNavEffect and NavDisplay, and Products stays resumed underneath. Back dismisses " +
            "the dialog and reveals Products.",
      )
    Nav3Route.MultiNavDisplay ->
      RouteSpec(
        routeName = Nav3Route.MultiNavDisplay.routeName,
        title = "Multi-NavDisplay",
        description =
          "Two panes side by side, each a Fragment with its own nav root. The list pane has two " +
            "auto-instrumented NavDisplays, and switches to add or remove each of them and the " +
            "app's own SentryNavEffect.",
      )
    Nav3Route.ViewPager2 ->
      RouteSpec(
        routeName = Nav3Route.ViewPager2.routeName,
        title = "ViewPager2",
        description =
          "Pages 0–2 each have a SentryNavEffect and NavDisplay. Page 3 has no navigation " +
            "integration. Neighbors are preloaded at STARTED. Back returns to Products.",
      )
    Nav3Route.DeepLink ->
      RouteSpec(
        routeName = Nav3Route.DeepLink.routeName,
        title = "Deep Link",
        description =
          "Simulates opening a deep link that builds a synthetic backstack before landing on a " +
            "detail destination.",
      )
    Nav3Route.ProductList -> RouteSpecs.productList
    is Nav3Route.ProductDetail -> RouteSpecs.productDetail
    is Nav3Route.Checkout -> RouteSpecs.checkout
    is Nav3Route.Confirmation -> RouteSpecs.confirmation
    is Nav3Route.PromoDialog -> RouteSpecs.promoDialog
    is Nav3Route.ShareSheet -> RouteSpecs.shareSheet
    is Nav3Route.Performance -> RouteSpec(routeName = routeName, title = routeName)
  }

@Composable
internal fun rememberSaveableNav3BackStack(initialRoute: Nav3Route): SnapshotStateList<Nav3Route> {
  return rememberSaveable(saver = nav3BackStackSaver()) { mutableStateListOf(initialRoute) }
}

private fun nav3BackStackSaver() =
  listSaver<SnapshotStateList<Nav3Route>, Bundle>(
    save = { stack -> stack.map { route -> route.toSavedState() } },
    restore = { savedRoutes ->
      mutableStateListOf<Nav3Route>().apply {
        addAll(savedRoutes.map { savedRoute -> savedRoute.toNav3Route() })
        if (isEmpty()) {
          add(Nav3Route.SingleStack)
        }
      }
    },
  )

private fun Nav3Route.toSavedState(): Bundle =
  Bundle().apply {
    when (this@toSavedState) {
      Nav3Route.Landing -> putString("type", "landing")
      Nav3Route.SingleStack -> putString("type", "single_stack")
      Nav3Route.Custom -> putString("type", "custom")
      Nav3Route.MultiActivity -> putString("type", "multi_activity")
      Nav3Route.MultiFragment -> putString("type", "multi_fragment")
      Nav3Route.FragmentOverlay -> putString("type", "fragment_overlay")
      Nav3Route.ViewPager2 -> putString("type", "view_pager2")
      Nav3Route.MultiNavDisplay -> putString("type", "multi_nav_display")
      Nav3Route.DeepLink -> putString("type", "deep_link")
      Nav3Route.ProductList -> putString("type", "product_list")
      is Nav3Route.ProductDetail -> {
        putString("type", "product_detail")
        putString("product_id", productId)
        putString("source", source)
        putString("campaign", campaign)
      }
      is Nav3Route.Checkout -> {
        putString("type", "checkout")
        putString("product_id", productId)
      }
      is Nav3Route.Confirmation -> {
        putString("type", "confirmation")
        putString("order_id", orderId)
      }
      is Nav3Route.PromoDialog -> {
        putString("type", "promo_dialog")
        putString("promo_id", promoId)
      }
      is Nav3Route.ShareSheet -> {
        putString("type", "share_sheet")
        putString("product_id", productId)
      }
      is Nav3Route.Performance -> {
        putString("type", "performance")
        putInt("index", index)
        putInt("generation", generation)
      }
    }
  }

private fun Bundle.toNav3Route(): Nav3Route {
  return when (getString("type")) {
    "landing" -> Nav3Route.Landing
    "single_stack" -> Nav3Route.SingleStack
    "custom" -> Nav3Route.Custom
    "multi_activity" -> Nav3Route.MultiActivity
    "multi_fragment",
    "fragment_replace" -> Nav3Route.MultiFragment
    "dialog_overlay",
    "fragment_overlay" -> Nav3Route.FragmentOverlay
    "view_pager_pages",
    "view_pager2" -> Nav3Route.ViewPager2
    "multi_nav_display" -> Nav3Route.MultiNavDisplay
    "deep_link" -> Nav3Route.DeepLink
    "product_list" -> Nav3Route.ProductList
    "product_detail" -> {
      val productId = getString("product_id") ?: return Nav3Route.SingleStack
      val source = getString("source") ?: return Nav3Route.SingleStack
      Nav3Route.ProductDetail(
        productId = productId,
        source = source,
        campaign = getString("campaign"),
      )
    }
    "checkout" ->
      Nav3Route.Checkout(productId = getString("product_id") ?: return Nav3Route.SingleStack)
    "confirmation" ->
      Nav3Route.Confirmation(orderId = getString("order_id") ?: return Nav3Route.SingleStack)
    "promo_dialog" ->
      Nav3Route.PromoDialog(promoId = getString("promo_id") ?: return Nav3Route.SingleStack)
    "share_sheet" ->
      Nav3Route.ShareSheet(productId = getString("product_id") ?: return Nav3Route.SingleStack)
    "performance" ->
      Nav3Route.Performance(
        index = getInt("index"),
        generation = getInt("generation"),
      )
    else -> Nav3Route.SingleStack
  }
}

internal fun SnapshotStateList<Nav3Route>.resetTo(route: Nav3Route) {
  clear()
  add(route)
}

internal fun SnapshotStateList<Nav3Route>.openScenario(scenario: Nav3Scenario) {
  when (scenario) {
    Nav3Scenario.LANDING -> resetTo(Nav3Route.Landing)
    Nav3Scenario.SINGLE_STACK -> resetTo(Nav3Route.SingleStack)
    Nav3Scenario.MULTI_ACTIVITY -> resetTo(Nav3Route.MultiActivity)
    Nav3Scenario.MULTI_FRAGMENT -> resetTo(Nav3Route.MultiFragment)
    Nav3Scenario.FRAGMENT_OVERLAY -> resetTo(Nav3Route.FragmentOverlay)
    Nav3Scenario.VIEW_PAGER2 -> resetTo(Nav3Route.ViewPager2)
    Nav3Scenario.MULTI_NAV_DISPLAY -> resetTo(Nav3Route.MultiNavDisplay)
    Nav3Scenario.DEEP_LINK -> resetTo(Nav3Route.DeepLink)
    Nav3Scenario.CUSTOM -> resetTo(Nav3Route.Custom)
    Nav3Scenario.PERFORMANCE -> resetTo(Nav3Route.Performance(index = 0, generation = 0))
  }
}

internal fun SnapshotStateList<Nav3Route>.openSyntheticProductDeepLink() {
  clear()
  add(Nav3Route.SingleStack)
  add(Nav3Route.ProductList)
  add(Nav3Route.ProductDetail(productId = "42", source = "deep-link", campaign = "email"))
}

internal fun SnapshotStateList<Nav3Route>.openPerformanceStack(depth: Int, generation: Int) {
  clear()
  repeat(depth.coerceAtLeast(1)) { index ->
    add(Nav3Route.Performance(index = index, generation = generation))
  }
}

internal fun SnapshotStateList<Nav3Route>.mutatePerformanceLowerEntry(generation: Int) {
  if (isEmpty()) {
    add(Nav3Route.Performance(index = 0, generation = generation))
    return
  }

  val index = if (size > 1) 0 else lastIndex
  set(index, Nav3Route.Performance(index = index, generation = generation))
}

internal fun SnapshotStateList<Nav3Route>.replacePerformanceTop(generation: Int) {
  if (isEmpty()) {
    add(Nav3Route.Performance(index = 0, generation = generation))
    return
  }

  set(lastIndex, Nav3Route.Performance(index = lastIndex, generation = generation))
}

/**
 * The sample's serializable back stack keys, which `BackStackEntryMapper.SerialNameAndProperties`
 * maps: a route's `@SerialName` supplies its Sentry name, and each property's `@SerialName` its
 * argument name.
 *
 * Both use the Nav2 sample's [RouteNames] and [NavArgs], so the two samples send the same data.
 * Only constructor properties are serialized.
 *
 * [routeName] and [arguments] mirror the sample's mapper output so screens, tags, and transaction
 * checks can read them without invoking the mapper. Mapping stays in `SentryNavEffect`, keeping
 * setup and diagnostics out of composition and screens usable when mapping produces `/unknown`.
 */
internal sealed interface Nav3Route {
  /**
   * The route's name as Sentry records it, without the leading `/`. Each route returns the constant
   * it passes to `@SerialName`.
   */
  val routeName: String

  /**
   * The route's arguments as `SerialNameAndProperties` records them: each property under its
   * `@SerialName`, the Nav2 sample's [NavArgs] name, with a `null` campaign left out.
   */
  val arguments: Map<String, Any?>
    get() = emptyMap()

  val previewName: String
    get() = routeName

  val performanceSeed: Int
    get() = hashCode()

  @Serializable
  @SerialName(RouteNames.LANDING)
  data object Landing : Nav3Route {
    override val routeName: String
      get() = RouteNames.LANDING
  }

  @Serializable
  @SerialName(RouteNames.HOME)
  data object SingleStack : Nav3Route {
    override val routeName: String
      get() = RouteNames.HOME
  }

  @Serializable
  @SerialName(RouteNames.CUSTOM)
  data object Custom : Nav3Route {
    override val routeName: String
      get() = RouteNames.CUSTOM
  }

  @Serializable
  @SerialName(MultiActivity.NAME)
  data object MultiActivity : Nav3Route {
    const val NAME = "MultiActivity"

    override val routeName: String
      get() = NAME
  }

  @Serializable
  @SerialName(MultiFragment.NAME)
  data object MultiFragment : Nav3Route {
    const val NAME = "MultiFragment"

    override val routeName: String
      get() = NAME
  }

  @Serializable
  @SerialName(FragmentOverlay.NAME)
  data object FragmentOverlay : Nav3Route {
    const val NAME = "FragmentOverlay"

    override val routeName: String
      get() = NAME
  }

  @Serializable
  @SerialName(ViewPager2.NAME)
  data object ViewPager2 : Nav3Route {
    const val NAME = "ViewPager2"

    override val routeName: String
      get() = NAME
  }

  @Serializable
  @SerialName(MultiNavDisplay.NAME)
  data object MultiNavDisplay : Nav3Route {
    const val NAME = "MultiNavDisplay"

    override val routeName: String
      get() = NAME
  }

  @Serializable
  @SerialName(RouteNames.DEEP_LINK)
  data object DeepLink : Nav3Route {
    override val routeName: String
      get() = RouteNames.DEEP_LINK
  }

  @Serializable
  @SerialName(RouteNames.PRODUCT_LIST)
  data object ProductList : Nav3Route {
    override val routeName: String
      get() = RouteNames.PRODUCT_LIST
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Serializable
  @SerialName(RouteNames.PRODUCT_DETAIL)
  data class ProductDetail(
    @SerialName(NavArgs.PRODUCT_ID) val productId: String,
    @SerialName(NavArgs.SOURCE) val source: String,
    // Omitted from the arguments when null, like the Nav2 sample.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName(NavArgs.CAMPAIGN)
    val campaign: String? = null,
  ) : Nav3Route {
    override val routeName: String
      get() = RouteNames.PRODUCT_DETAIL

    override val arguments: Map<String, Any?>
      get() = buildMap {
        put(NavArgs.PRODUCT_ID, productId)
        put(NavArgs.SOURCE, source)
        campaign?.let { put(NavArgs.CAMPAIGN, it) }
      }

    override val previewName: String
      get() = "ProductDetail($productId)"
  }

  @Serializable
  @SerialName(RouteNames.CHECKOUT)
  data class Checkout(@SerialName(NavArgs.PRODUCT_ID) val productId: String) : Nav3Route {
    override val routeName: String
      get() = RouteNames.CHECKOUT

    override val arguments: Map<String, Any?>
      get() = mapOf(NavArgs.PRODUCT_ID to productId)

    override val previewName: String
      get() = "Checkout($productId)"
  }

  @Serializable
  @SerialName(RouteNames.CONFIRMATION)
  data class Confirmation(@SerialName(NavArgs.ORDER_ID) val orderId: String) : Nav3Route {
    override val routeName: String
      get() = RouteNames.CONFIRMATION

    override val arguments: Map<String, Any?>
      get() = mapOf(NavArgs.ORDER_ID to orderId)

    override val previewName: String
      get() = "Confirmation($orderId)"
  }

  @Serializable
  @SerialName(RouteNames.PROMO_DIALOG)
  data class PromoDialog(@SerialName(NavArgs.PROMO_ID) val promoId: String) : Nav3Route {
    override val routeName: String
      get() = RouteNames.PROMO_DIALOG

    override val arguments: Map<String, Any?>
      get() = mapOf(NavArgs.PROMO_ID to promoId)

    override val previewName: String
      get() = "PromoDialog($promoId)"
  }

  @Serializable
  @SerialName(RouteNames.SHARE_SHEET)
  data class ShareSheet(@SerialName(NavArgs.PRODUCT_ID) val productId: String) : Nav3Route {
    override val routeName: String
      get() = RouteNames.SHARE_SHEET

    override val arguments: Map<String, Any?>
      get() = mapOf(NavArgs.PRODUCT_ID to productId)

    override val previewName: String
      get() = "ShareSheet($productId)"
  }

  @Serializable
  @SerialName(Performance.NAME)
  data class Performance(val index: Int, val generation: Int) : Nav3Route {
    override val routeName: String
      get() = NAME

    override val arguments: Map<String, Any?>
      get() = mapOf("index" to index, "generation" to generation)

    override val previewName: String
      get() = "Performance($index:$generation)"

    override val performanceSeed: Int
      get() = 31 * index + generation

    companion object {
      const val NAME = "Performance"
    }
  }
}

internal enum class Nav3Scenario(val label: String, val showTab: Boolean = true) {
  LANDING(RouteNames.LANDING, showTab = false),
  SINGLE_STACK("Single Stack"),
  DEEP_LINK("Deep Link"),
  MULTI_ACTIVITY("Multi-Activity"),
  MULTI_FRAGMENT("Multi-Fragment"),
  FRAGMENT_OVERLAY("Fragment: Overlay"),
  VIEW_PAGER2("ViewPager2"),
  // Only a SAGP build has more than one effect per nav root to coordinate.
  MULTI_NAV_DISPLAY("Multi-NavDisplay", showTab = BuildConfig.USE_SAGP),
  CUSTOM("Custom"),
  PERFORMANCE("Performance"),
}

internal val Nav3Scenario.initialRoute: Nav3Route
  get() =
    when (this) {
      Nav3Scenario.LANDING -> Nav3Route.Landing
      Nav3Scenario.SINGLE_STACK -> Nav3Route.SingleStack
      Nav3Scenario.MULTI_ACTIVITY -> Nav3Route.MultiActivity
      Nav3Scenario.MULTI_FRAGMENT -> Nav3Route.MultiFragment
      Nav3Scenario.FRAGMENT_OVERLAY -> Nav3Route.FragmentOverlay
      Nav3Scenario.VIEW_PAGER2 -> Nav3Route.ViewPager2
      Nav3Scenario.MULTI_NAV_DISPLAY -> Nav3Route.MultiNavDisplay
      Nav3Scenario.DEEP_LINK -> Nav3Route.DeepLink
      Nav3Scenario.CUSTOM -> Nav3Route.Custom
      Nav3Scenario.PERFORMANCE -> Nav3Route.Performance(index = 0, generation = 0)
    }
