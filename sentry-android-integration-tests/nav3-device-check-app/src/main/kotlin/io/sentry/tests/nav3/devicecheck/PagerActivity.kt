package io.sentry.tests.nav3.devicecheck

import android.content.Intent
import android.os.Bundle
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2

/**
 * The golden scenarios' `PagerActivity`.
 *
 * A `ViewPager2` whose pages are the Fragments of the [PagerPages] that the [PagerPages.EXTRA]
 * intent extra names, or of [PagerPages.NAV_EFFECTS] without the extra.
 */
class PagerActivity : FragmentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val pages = PagerPages.of(intent).pages
    val pager =
      ViewPager2(this).apply {
        id = R.id.pager
        // Keeps one page on each side of the current page created and STARTED.
        offscreenPageLimit = 1
        adapter =
          object : FragmentStateAdapter(this@PagerActivity) {
            override fun getItemCount(): Int = pages.size

            override fun createFragment(position: Int): Fragment = pages[position]()
          }
      }
    setContentView(
      FrameLayout(this).apply {
        fitsSystemWindows = true
        addView(pager)
      },
    )
  }
}

/** The pages of a [PagerActivity], in order, named by [extraValue] in the [EXTRA] intent extra. */
internal enum class PagerPages(private val extraValue: String, val pages: List<() -> Fragment>) {
  /** Three pages with a nav effect each. */
  NAV_EFFECTS("nav-effects", listOf(::FirstPage, ::SecondPage, ::ThirdPage)),

  /** A page with a nav effect, then a page without one. */
  NAV_EFFECT_AND_PLAIN("nav-effect-and-plain", listOf(::FirstPage, ::PlainPage));

  companion object {
    const val EXTRA = "pages"

    fun of(intent: Intent): PagerPages {
      val value = intent.getStringExtra(EXTRA) ?: return NAV_EFFECTS
      return entries.firstOrNull { it.extraValue == value } ?: error("Unknown $EXTRA: $value")
    }
  }
}
