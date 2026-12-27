package io.sentry.compose.navigation3.internal

import android.app.Application
import android.content.ComponentName
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Checks what's recorded for a Navigation 2 `NavHost` whose destinations each call a manual nav
 * effect with their own back stack, while the `NavHost` navigates and while it previews the
 * previous destination during a predictive back gesture.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class Nav2BackGestureIntegrationTest {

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

  @Serializable @SerialName("shop") private data object Shop

  @Serializable @SerialName("cart") private data object Cart

  private val recording = NavRecording()

  private lateinit var navController: NavHostController

  /** The destinations in the composition, in the order in which they entered it. */
  private val composedDestinations = mutableListOf<Any>()

  @Test
  fun `navigating records the new destination while the previous one is animating out`() {
    showShop()

    composeRule.mainClock.autoAdvance = false
    composeRule.runOnIdle { navController.navigate(CART_ROUTE) }
    advanceMidAnimation()
    val composedMidway = composedDestinations.toList()
    val screensMidway = recording.recordedScreens
    val screenMidway = recording.scope.screen
    finishAnimation()

    assertThat(composedMidway).containsExactly(Shop, Cart).inOrder()
    assertThat(screensMidway).containsExactly("/shop", "/cart").inOrder()
    assertThat(screenMidway).isEqualTo("/cart")

    assertThat(composedDestinations).containsExactly(Cart)
    assertThat(recording.recordedScreens).isEqualTo(screensMidway)
    assertThat(recording.transactions.map { it.name }).containsExactly("/shop", "/cart").inOrder()
    assertOnlyLastTransactionRunning()
    assertThat(recording.scope.screen).isEqualTo("/cart")
  }

  @Test
  fun `cancelling a back gesture records the previewed destination, then the current one again`() {
    showShop()
    navigateToCart()
    val screensBefore = recording.recordedScreens
    val cartTransaction = recording.scope.transaction

    previewShopWithBackGesture()
    val composedDuringGesture = composedDestinations.toList()
    val routeDuringGesture = navController.currentDestination?.route
    val screensDuringGesture = recording.recordedScreens
    val screenDuringGesture = recording.scope.screen
    val transactionDuringGesture = recording.scope.transaction
    val wasCartTransactionFinished = cartTransaction?.isFinished
    composeRule.runOnUiThread { backDispatcher.dispatchOnBackCancelled() }
    finishAnimation()

    assertThat(screensBefore).containsExactly("/shop", "/cart").inOrder()
    assertThat(cartTransaction?.name).isEqualTo("/cart")

    // The user is still on the cart, so everything recorded for the shop here is for its preview.
    assertThat(composedDuringGesture).containsExactly(Cart, Shop).inOrder()
    assertThat(routeDuringGesture).isEqualTo(CART_ROUTE)
    assertThat(screensDuringGesture).containsExactly("/shop", "/cart", "/shop").inOrder()
    assertThat(screenDuringGesture).isEqualTo("/shop")
    assertThat(transactionDuringGesture?.name).isEqualTo("/shop")
    assertThat(wasCartTransactionFinished).isTrue()

    assertThat(composedDestinations).containsExactly(Cart)
    assertThat(navController.currentDestination?.route).isEqualTo(CART_ROUTE)
    assertThat(recording.recordedScreens)
      .containsExactly("/shop", "/cart", "/shop", "/cart")
      .inOrder()
    assertThat(recording.transactions.map { it.name })
      .containsExactly("/shop", "/cart", "/shop", "/cart")
      .inOrder()
    assertOnlyLastTransactionRunning()
    assertThat(recording.scope.screen).isEqualTo("/cart")
  }

  @Test
  fun `completing a back gesture keeps the record that began when it previewed the destination`() {
    showShop()
    navigateToCart()

    previewShopWithBackGesture()
    val composedDuringGesture = composedDestinations.toList()
    val routeDuringGesture = navController.currentDestination?.route
    val screensDuringGesture = recording.recordedScreens
    val screenDuringGesture = recording.scope.screen
    val transactionDuringGesture = recording.scope.transaction
    composeRule.runOnUiThread { backDispatcher.onBackPressed() }
    finishAnimation()

    assertThat(composedDuringGesture).containsExactly(Cart, Shop).inOrder()
    assertThat(routeDuringGesture).isEqualTo(CART_ROUTE)
    assertThat(screensDuringGesture).containsExactly("/shop", "/cart", "/shop").inOrder()
    assertThat(screenDuringGesture).isEqualTo("/shop")
    assertThat(transactionDuringGesture?.name).isEqualTo("/shop")

    assertThat(composedDestinations).containsExactly(Shop)
    assertThat(navController.currentDestination?.route).isEqualTo(SHOP_ROUTE)
    assertThat(recording.recordedScreens).isEqualTo(screensDuringGesture)
    assertThat(recording.transactions.map { it.name })
      .containsExactly("/shop", "/cart", "/shop")
      .inOrder()
    assertOnlyLastTransactionRunning()
    assertThat(recording.scope.transaction).isSameInstanceAs(transactionDuringGesture)
    assertThat(recording.scope.screen).isEqualTo("/shop")
  }

  private val backDispatcher
    get() = composeRule.activity.onBackPressedDispatcher

  private fun showShop() {
    composeRule.setContent {
      navController = rememberNavController()
      NavHost(navController, startDestination = SHOP_ROUTE) {
        composable(SHOP_ROUTE) { Destination(Shop) }
        composable(CART_ROUTE) { Destination(Cart) }
      }
    }
    composeRule.waitForIdle()
  }

  private fun navigateToCart() {
    composeRule.runOnIdle { navController.navigate(CART_ROUTE) }
    composeRule.waitForIdle()
  }

  /** Starts a predictive back gesture and drags it halfway, without completing it. */
  private fun previewShopWithBackGesture() {
    composeRule.mainClock.autoAdvance = false
    composeRule.runOnUiThread { backDispatcher.dispatchOnBackStarted(backEvent(progress = 0f)) }
    advanceMidAnimation()
    // NavHost composes the previewed destination once the gesture progresses, not when it starts.
    composeRule.runOnUiThread {
      backDispatcher.dispatchOnBackProgressed(backEvent(progress = 0.5f))
    }
    advanceMidAnimation()
  }

  private fun advanceMidAnimation() {
    composeRule.mainClock.advanceTimeBy(100)
    composeRule.waitForIdle()
  }

  private fun finishAnimation() {
    composeRule.mainClock.autoAdvance = true
    composeRule.waitForIdle()
  }

  private fun assertOnlyLastTransactionRunning() {
    val transactions = recording.transactions
    assertThat(transactions.filterNot { it.isFinished }).containsExactly(transactions.last())
    assertThat(recording.scope.transaction).isSameInstanceAs(transactions.last())
  }

  private fun backEvent(progress: Float) =
    BackEventCompat(
      touchX = 0f,
      touchY = 0f,
      progress = progress,
      swipeEdge = BackEventCompat.EDGE_LEFT,
    )

  @Composable
  private fun Destination(screen: Any) {
    recording.ManualNavEffect(listOf(screen))
    Box(Modifier.fillMaxSize())
    DisposableEffect(Unit) {
      composedDestinations += screen
      onDispose { composedDestinations -= screen }
    }
  }

  private companion object {
    const val SHOP_ROUTE = "shop"
    const val CART_ROUTE = "cart"
  }
}
