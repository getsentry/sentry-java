package io.sentry.tests.nav3.devicecheck

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment

/** A Fragment whose view has a nav effect that first shows [firstDestination]. */
abstract class NavEffectFragment(private val firstDestination: String) : Fragment() {

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View = composeView { ObservedNavDisplay(firstDestination) }
}

/** The golden scenarios' `ListFragment`, which [DetailFragment] replaces. */
class ListFragment : NavEffectFragment("List")

/** The golden scenarios' `DetailFragment`. */
class DetailFragment : NavEffectFragment("Detail")

/** The golden scenarios' `MainFragment`, over which [PickerDialog] is shown. */
class MainFragment : NavEffectFragment("Main")

/** The golden scenarios' `FirstPage` of a `ViewPager2`. */
class FirstPage : NavEffectFragment("First")

/** The golden scenarios' `SecondPage` of a `ViewPager2`. */
class SecondPage : NavEffectFragment("Second")

/** The golden scenarios' `ThirdPage` of a `ViewPager2`. */
class ThirdPage : NavEffectFragment("Third")

/**
 * The golden scenarios' `PlainPage`
 *
 * A page of a `ViewPager2` without a nav effect.
 */
class PlainPage : Fragment() {

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View =
    TextView(requireContext()).apply {
      text = "Plain page"
      layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
    }
}

/**
 * The golden scenarios' `PickerDialog`.
 *
 * A full-screen `DialogFragment` whose view has a nav effect, in an overlay window above its
 * Activity's window.
 */
class PickerDialog : DialogFragment() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setStyle(STYLE_NO_TITLE, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
  }

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View = composeView { ObservedNavDisplay("Picker") }

  override fun onStart() {
    super.onStart()
    dialog?.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
  }
}

/**
 * The golden scenarios' `ListPane`, which has the [NavEffects] that its Activity's intent names.
 */
class ListPane : Fragment() {

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View {
    val navEffects = NavEffects.of(requireActivity().intent)
    return composeView { SeveralNavEffects(navEffects) }
  }
}

/** The golden scenarios' `DetailPane`, which has an auto nav effect. */
class DetailPane : Fragment() {

  override fun onCreateView(
    inflater: LayoutInflater,
    container: ViewGroup?,
    savedInstanceState: Bundle?,
  ): View = composeView { InstrumentedNavDisplay(remember { mutableStateListOf("Detail") }) }
}

private fun Fragment.composeView(content: @Composable () -> Unit): View =
  ComposeView(requireContext()).apply {
    // Disposes the composition with the Fragment's view, so that the nav effect leaves when the
    // view is destroyed, e.g., when the Fragment is replaced.
    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
    setContent(content)
  }
