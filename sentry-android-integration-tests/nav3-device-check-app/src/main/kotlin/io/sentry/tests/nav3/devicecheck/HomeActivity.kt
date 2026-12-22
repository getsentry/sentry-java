package io.sentry.tests.nav3.devicecheck

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.Lifecycle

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
      HomeContent.LIST_FRAGMENT,
      HomeContent.LIST_FRAGMENT_WITH_HIDDEN_FRAGMENT,
      HomeContent.MAIN_FRAGMENT,
      HomeContent.MAIN_FRAGMENT_WITH_DIALOG -> showFragments(content, savedInstanceState == null)
    }
  }

  private fun showObservedNavDisplay() {
    setContent {
      Column(Modifier.safeDrawingPadding()) {
        ControlButton("Open DetailActivity") { open(DetailActivity::class.java) }
        ControlButton("Open TranslucentDetailActivity") {
          open(TranslucentDetailActivity::class.java)
        }
        ControlButton("Open SettingsActivity") { open(SettingsActivity::class.java) }
        ObservedNavDisplay("Home", navigatesTo = "Detail")
      }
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
            HomeContent.NAV_EFFECT -> Unit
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
      HomeContent.NAV_EFFECT -> Unit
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
  /** A nav effect in the Activity's own content, with buttons that open the other Activities. */
  NAV_EFFECT("nav-effect"),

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
