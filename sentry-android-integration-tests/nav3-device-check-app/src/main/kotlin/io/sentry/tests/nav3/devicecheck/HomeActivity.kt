package io.sentry.tests.nav3.devicecheck

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.activity.compose.setContent
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.window.Dialog
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.Lifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController

/**
 * The golden scenarios' `HomeActivity`.
 *
 * It shows the [HomeContent] that the [HomeContent.EXTRA] intent extra names, or
 * [HomeContent.NAV_EFFECT] without the extra.
 */
// FragmentActivity for every HomeContent, so that the decision log names one class in each.
class HomeActivity : FragmentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    when (val content = HomeContent.of(intent)) {
      HomeContent.NAV_EFFECT -> showObservedNavDisplay()
      HomeContent.SEVERAL_NAV_EFFECTS -> showSeveralNavEffects()
      HomeContent.CROSSFADE -> showCrossfade()
      HomeContent.NAV2_DESTINATIONS -> showNav2Destinations()
      HomeContent.PANES -> showPanes(savedInstanceState == null)
      HomeContent.LIST_FRAGMENT,
      HomeContent.LIST_FRAGMENT_WITH_HIDDEN_FRAGMENT,
      HomeContent.MAIN_FRAGMENT,
      HomeContent.MAIN_FRAGMENT_WITH_DIALOG -> showFragments(content, savedInstanceState == null)
    }
  }

  private fun showObservedNavDisplay() {
    setContent {
      // Saveable, so that the Dialog is shown again after the Activity is recreated.
      var showsDialog by rememberSaveable { mutableStateOf(false) }

      Column(Modifier.safeDrawingPadding()) {
        ControlButton("Open DetailActivity") { open(DetailActivity::class.java) }
        ControlButton("Open auto-instrumented DetailActivity") {
          startActivity(DetailActivity.autoInstrumentedIntent(this@HomeActivity))
        }
        ControlButton("Open TranslucentDetailActivity") {
          open(TranslucentDetailActivity::class.java)
        }
        ControlButton("Open SettingsActivity") { open(SettingsActivity::class.java) }
        ControlButton("Show Compose Dialog") { showsDialog = true }
        ObservedNavDisplay("Home", navigatesTo = "Detail")
      }
      if (showsDialog) {
        Dialog(onDismissRequest = { showsDialog = false }) {
          Column {
            ControlButton("Close Dialog") { showsDialog = false }
            ObservedNavDisplay("Picker", navigatesTo = "Picked")
          }
        }
      }
    }
  }

  private fun showSeveralNavEffects() {
    val navEffects = NavEffects.of(intent)
    setContent { Column(Modifier.safeDrawingPadding()) { SeveralNavEffects(navEffects) } }
  }

  private fun showCrossfade() {
    setContent {
      var isLoggedIn by remember { mutableStateOf(false) }

      Column(Modifier.safeDrawingPadding()) {
        ControlButton("Log in") { isLoggedIn = true }
        Crossfade(isLoggedIn) { showsHome ->
          if (showsHome) {
            ObservedNavDisplay("Home", navigatesTo = "Detail")
          } else {
            ObservedNavDisplay("Login")
          }
        }
      }
    }
  }

  private fun showNav2Destinations() {
    val navEffects = NavEffects.of(intent)
    setContent {
      val navController = rememberNavController()

      Column(Modifier.safeDrawingPadding()) {
        ControlButton("Open cart") { navController.navigate("cart") }
        NavHost(navController, startDestination = "shop") {
          composable("shop") { SeveralNavEffects(navEffects) }
          // A different entry than the shop's, because a nav effect that takes over doesn't record
          // an entry that equals the last one recorded.
          composable("cart") { SeveralNavEffects(navEffects, firstName = "Cart") }
        }
      }
    }
  }

  /**
   * Shows a [ListPane] and a [DetailPane] side by side. Adds them only if [isFirstCreation].
   *
   * Both are in one container, because `FragmentManager` destroys the views of Fragments in
   * different containers in an arbitrary order, which can differ from the scenario's.
   */
  private fun showPanes(isFirstCreation: Boolean) {
    setContentView(
      LinearLayout(this).apply {
        id = R.id.fragment_container
        fitsSystemWindows = true
      },
    )

    if (isFirstCreation) {
      supportFragmentManager
        .beginTransaction()
        .setReorderingAllowed(true)
        .add(R.id.fragment_container, ListPane())
        .add(R.id.fragment_container, DetailPane())
        .commit()
    }
  }

  /**
   * Shows the Fragments of [content] under the [ControlButton] that takes the next step with them.
   * Adds the Fragments only if [isFirstCreation]: after a recreation, `FragmentManager` restores
   * them.
   */
  private fun showFragments(content: HomeContent, isFirstCreation: Boolean) {
    val controls =
      ComposeView(this).apply {
        setContent {
          when (content) {
            HomeContent.LIST_FRAGMENT ->
              ControlButton("Replace with DetailFragment") { replaceWithDetailFragment() }
            HomeContent.MAIN_FRAGMENT -> ControlButton("Show PickerDialog") { showPickerDialog() }
            HomeContent.LIST_FRAGMENT_WITH_HIDDEN_FRAGMENT,
            HomeContent.MAIN_FRAGMENT_WITH_DIALOG,
            HomeContent.NAV_EFFECT,
            HomeContent.SEVERAL_NAV_EFFECTS,
            HomeContent.CROSSFADE,
            HomeContent.NAV2_DESTINATIONS,
            HomeContent.PANES -> Unit
          }
        }
      }
    val container = FragmentContainerView(this).apply { id = R.id.fragment_container }
    setContentView(
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        fitsSystemWindows = true
        addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(container, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
      },
    )

    if (!isFirstCreation) {
      return
    }
    when (content) {
      HomeContent.LIST_FRAGMENT ->
        supportFragmentManager
          .beginTransaction()
          .setReorderingAllowed(true)
          .add(R.id.fragment_container, ListFragment())
          .commit()
      HomeContent.LIST_FRAGMENT_WITH_HIDDEN_FRAGMENT -> {
        val hidden = DetailFragment()
        supportFragmentManager
          .beginTransaction()
          .setReorderingAllowed(true)
          .add(R.id.fragment_container, ListFragment())
          .add(R.id.fragment_container, hidden)
          .hide(hidden)
          .setMaxLifecycle(hidden, Lifecycle.State.STARTED)
          .commit()
      }
      HomeContent.MAIN_FRAGMENT ->
        supportFragmentManager
          .beginTransaction()
          .setReorderingAllowed(true)
          .add(R.id.fragment_container, MainFragment())
          .commit()
      HomeContent.MAIN_FRAGMENT_WITH_DIALOG -> {
        supportFragmentManager
          .beginTransaction()
          .setReorderingAllowed(true)
          .add(R.id.fragment_container, MainFragment())
          .commitNow()
        showPickerDialog()
      }
      HomeContent.NAV_EFFECT,
      HomeContent.SEVERAL_NAV_EFFECTS,
      HomeContent.CROSSFADE,
      HomeContent.NAV2_DESTINATIONS,
      HomeContent.PANES -> Unit
    }
  }

  private fun replaceWithDetailFragment() {
    supportFragmentManager
      .beginTransaction()
      .setReorderingAllowed(true)
      .setCustomAnimations(
        android.R.anim.fade_in,
        android.R.anim.fade_out,
        android.R.anim.fade_in,
        android.R.anim.fade_out,
      )
      .replace(R.id.fragment_container, DetailFragment())
      .addToBackStack(null)
      .commit()
  }

  private fun showPickerDialog() {
    PickerDialog().show(supportFragmentManager, "picker")
  }

  private fun open(activity: Class<*>) {
    startActivity(Intent(this, activity))
  }
}

/** The content of a [HomeActivity], named by [extraValue] in the [EXTRA] intent extra. */
internal enum class HomeContent(private val extraValue: String) {
  /**
   * A nav effect in the Activity's own content, with buttons that open the other Activities, and
   * one that shows a Compose `Dialog` with a nav effect.
   */
  NAV_EFFECT("nav-effect"),

  /** The [NavEffects] that the intent names, in the Activity's own content. */
  SEVERAL_NAV_EFFECTS("several-nav-effects"),

  /** A login screen that fades into a home screen. Each has a manual nav effect. */
  CROSSFADE("crossfade"),

  /**
   * A Navigation 2 destination with the [NavEffects] that the intent names, and a button that opens
   * another destination with the same.
   */
  NAV2_DESTINATIONS("nav2-destinations"),

  /** A [ListPane] with the [NavEffects] that the intent names, and a [DetailPane] beside it. */
  PANES("panes"),

  /** A [ListFragment], with a button that replaces it with a [DetailFragment]. */
  LIST_FRAGMENT("list-fragment"),

  /**
   * A [ListFragment], and a hidden [DetailFragment], as an app may keep the Fragment of a tab that
   * isn't selected. The [DetailFragment] never resumes, because its lifecycle is capped at
   * `STARTED` with `setMaxLifecycle()`. Hiding it wouldn't be enough to keep it from resuming.
   */
  LIST_FRAGMENT_WITH_HIDDEN_FRAGMENT("list-fragment-with-hidden-fragment"),

  /** A [MainFragment], with a button that shows a [PickerDialog] over it. */
  MAIN_FRAGMENT("main-fragment"),

  /** A [MainFragment] with a [PickerDialog] shown over it as the Activity opens. */
  MAIN_FRAGMENT_WITH_DIALOG("main-fragment-with-dialog");

  companion object {
    const val EXTRA = "content"

    fun of(intent: Intent): HomeContent {
      val value = intent.getStringExtra(EXTRA) ?: return NAV_EFFECT
      return entries.firstOrNull { it.extraValue == value } ?: error("Unknown $EXTRA: $value")
    }
  }
}
