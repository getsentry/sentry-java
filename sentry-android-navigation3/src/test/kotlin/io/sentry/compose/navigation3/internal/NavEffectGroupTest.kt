package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.DESTROYED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.backstack.BackStackObserver
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.backstack.ForwardingBackStackEntryMapper
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions

/**
 * Covers the choice between the nav effects in a group, and what reaches the group's
 * [BackStackObserver]. `NavEffectFilterTest` covers what's recorded as a result.
 */
class NavEffectGroupTest {

  private val auto = NavEffectId(NavEffectType.AUTO)
  private val newerAuto = NavEffectId(NavEffectType.AUTO)
  private val manual = NavEffectId(NavEffectType.MANUAL)
  private val newerManual = NavEffectId(NavEffectType.MANUAL)

  private val home = snapshot("Home")
  private val detail = snapshot("Detail")
  private val settings = snapshot("Settings")

  // region the observed nav effect

  @Test
  fun `passes each back stack change of a group's only nav effect to the observer`() {
    val fixture = Fixture.create(auto)

    fixture.navEffectGroup.onBackStackChanged(auto, home)
    fixture.navEffectGroup.onBackStackChanged(auto, detail)

    inOrder(fixture.observer) {
      verify(fixture.observer).onBackStackChanged(home)
      verify(fixture.observer).onBackStackChanged(detail)
    }
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `observes the newer of two manual nav effects`() {
    val fixture = Fixture.create(manual, newerManual)

    fixture.navEffectGroup.onBackStackChanged(manual, home)
    fixture.navEffectGroup.onBackStackChanged(newerManual, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `observes the newer of two auto nav effects`() {
    val fixture = Fixture.create(auto, newerAuto)

    fixture.navEffectGroup.onBackStackChanged(auto, home)
    fixture.navEffectGroup.onBackStackChanged(newerAuto, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `observes a manual nav effect that is newer than an auto one`() {
    val fixture = Fixture.create(auto, manual)

    fixture.navEffectGroup.onBackStackChanged(auto, home)
    fixture.navEffectGroup.onBackStackChanged(manual, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `observes a manual nav effect that is older than an auto one`() {
    val fixture = Fixture.create(manual, auto)

    fixture.navEffectGroup.onBackStackChanged(auto, home)
    fixture.navEffectGroup.onBackStackChanged(manual, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `a back stack change of a nav effect that was never added passes nothing to the observer`() {
    val fixture = Fixture.create(auto)

    fixture.navEffectGroup.onBackStackChanged(manual, home)
    fixture.navEffectGroup.onBackStackChanged(auto, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  // endregion

  // region adding a nav effect

  @Test
  fun `adding a nav effect that is observed passes nothing to the observer until its back stack is reported`() {
    val fixture = Fixture.create(manual)
    fixture.navEffectGroup.onBackStackChanged(manual, home)

    fixture.navEffectGroup.add(newerManual)
    fixture.navEffectGroup.onBackStackChanged(manual, detail)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  // endregion

  // region removing a nav effect

  @Test
  fun `removing the observed nav effect passes the latest back stack of the newly observed one to the observer`() {
    val fixture = Fixture.create(auto, manual)
    fixture.navEffectGroup.onBackStackChanged(manual, home)
    fixture.navEffectGroup.onBackStackChanged(auto, settings)
    fixture.navEffectGroup.onBackStackChanged(auto, detail)

    fixture.navEffectGroup.remove(manual)

    inOrder(fixture.observer) {
      verify(fixture.observer).onBackStackChanged(home)
      verify(fixture.observer).onBackStackChanged(detail)
    }
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing the observed nav effect passes a back stack that was recorded before to the observer again`() {
    val fixture = Fixture.create(manual)
    fixture.navEffectGroup.onBackStackChanged(manual, home)
    fixture.navEffectGroup.add(newerManual)
    fixture.navEffectGroup.onBackStackChanged(newerManual, detail)

    fixture.navEffectGroup.remove(newerManual)

    inOrder(fixture.observer) {
      verify(fixture.observer).onBackStackChanged(home)
      verify(fixture.observer).onBackStackChanged(detail)
      verify(fixture.observer).onBackStackChanged(home)
    }
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `once the observed nav effect is removed, passes back stack changes of the newly observed one to the observer`() {
    val fixture = Fixture.create(auto, manual)

    fixture.navEffectGroup.remove(manual)
    fixture.navEffectGroup.onBackStackChanged(auto, home)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing the observed nav effect passes nothing to the observer if the others have reported no back stack`() {
    val fixture = Fixture.create(auto, manual)
    fixture.navEffectGroup.onBackStackChanged(manual, home)

    fixture.navEffectGroup.remove(manual)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing the observed nav effect switches to an older manual one rather than a newer auto one`() {
    val fixture = Fixture.create(manual, auto, newerManual)
    fixture.navEffectGroup.onBackStackChanged(manual, home)
    fixture.navEffectGroup.onBackStackChanged(auto, detail)

    fixture.navEffectGroup.remove(newerManual)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing a nav effect that is ignored passes nothing to the observer`() {
    val fixture = Fixture.create(manual, auto)
    fixture.navEffectGroup.onBackStackChanged(manual, home)
    fixture.navEffectGroup.onBackStackChanged(auto, detail)

    fixture.navEffectGroup.remove(auto)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing the last nav effect disposes the observer`() {
    val fixture = Fixture.create(manual, auto)

    fixture.navEffectGroup.remove(manual)
    verify(fixture.observer, never()).dispose()
    fixture.navEffectGroup.remove(auto)

    verify(fixture.observer).dispose()
  }

  @Test
  fun `removing a nav effect that was never added doesn't dispose the observer`() {
    val fixture = Fixture.create()

    fixture.navEffectGroup.remove(manual)

    verify(fixture.observer, never()).dispose()
  }

  @Test
  fun `a back stack change of a removed nav effect doesn't add it to the group again`() {
    val fixture = Fixture.create(manual, auto)
    fixture.navEffectGroup.remove(auto)

    fixture.navEffectGroup.onBackStackChanged(auto, home)
    fixture.navEffectGroup.remove(manual)

    assertThat(fixture.navEffectGroup.isEmpty).isTrue()
    verify(fixture.observer, never()).onBackStackChanged(any())
  }

  // endregion

  // region stopped and destroyed owners

  @Test
  fun `removing the observed nav effect of a stopped owner passes the newly observed one's back stack on`() {
    val fixture = Fixture.create(auto, manual)
    fixture.navEffectGroup.onBackStackChanged(auto, home)
    fixture.lifecycle.currentState = CREATED

    fixture.navEffectGroup.remove(manual)

    verify(fixture.observer).onBackStackChanged(home)
  }

  @Test
  fun `removing the observed nav effect of a destroyed owner passes nothing to the observer`() {
    val fixture = Fixture.create(auto, manual)
    fixture.navEffectGroup.onBackStackChanged(auto, home)
    fixture.lifecycle.currentState = DESTROYED

    fixture.navEffectGroup.remove(manual)

    verifyNoInteractions(fixture.observer)
  }

  @Test
  fun `removing the last nav effect of a destroyed owner disposes the observer`() {
    val fixture = Fixture.create(auto, manual)
    fixture.lifecycle.currentState = DESTROYED

    fixture.navEffectGroup.remove(manual)
    fixture.navEffectGroup.remove(auto)

    verify(fixture.observer).dispose()
    verify(fixture.observer, never()).onBackStackChanged(any())
  }

  // endregion

  // region isEmpty

  @Test
  fun `is empty until a nav effect is added`() {
    val navEffectGroup = Fixture.create().navEffectGroup
    val wasEmpty = navEffectGroup.isEmpty

    navEffectGroup.add(manual)

    assertThat(wasEmpty).isTrue()
    assertThat(navEffectGroup.isEmpty).isFalse()
  }

  @Test
  fun `is empty once every nav effect is removed`() {
    val navEffectGroup = Fixture.create(manual, auto).navEffectGroup

    navEffectGroup.remove(manual)
    val wasEmptyWithOneLeft = navEffectGroup.isEmpty
    navEffectGroup.remove(auto)

    assertThat(wasEmptyWithOneLeft).isFalse()
    assertThat(navEffectGroup.isEmpty).isTrue()
  }

  // endregion

  // region decision log

  @Test
  fun `logs nothing about a group's only nav effect`() {
    val fixture = Fixture.create()

    fixture.navEffectGroup.add(manual)
    fixture.navEffectGroup.onBackStackChanged(manual, home)
    fixture.navEffectGroup.remove(manual)

    assertThat(fixture.log).isEmpty()
  }

  @Test
  fun `logs that an added nav effect is ignored`() {
    val fixture = Fixture.create(manual)

    fixture.navEffectGroup.add(auto)

    assertThat(fixture.log).containsExactly("HomeActivity: ignoring auto nav effect")
  }

  @Test
  fun `logs the switch to an added nav effect that is observed`() {
    val fixture = Fixture.create(auto)

    fixture.navEffectGroup.add(manual)

    assertThat(fixture.log)
      .containsExactly("HomeActivity: switching from auto nav effect to manual nav effect")
  }

  @Test
  fun `logs the switch to a newer nav effect of the same type`() {
    val fixture = Fixture.create(manual)

    fixture.navEffectGroup.add(newerManual)

    assertThat(fixture.log)
      .containsExactly("HomeActivity: switching from manual nav effect to manual nav effect")
  }

  @Test
  fun `logs the switch to the newly observed nav effect when the observed one is removed`() {
    val fixture = Fixture.create(auto, manual)
    fixture.log.clear()

    fixture.navEffectGroup.remove(manual)

    assertThat(fixture.log)
      .containsExactly("HomeActivity: switching from manual nav effect to auto nav effect")
  }

  @Test
  fun `logs nothing when a nav effect that is ignored is removed`() {
    val fixture = Fixture.create(manual, auto)
    fixture.log.clear()

    fixture.navEffectGroup.remove(auto)

    assertThat(fixture.log).isEmpty()
  }

  // endregion

  private fun snapshot(entry: String): BackStackSnapshot<String> =
    BackStackSnapshot(
      entries = listOf(entry),
      entryMapper =
        ForwardingBackStackEntryMapper { BackStackEntryMapper { SentryBackStackEntry(it) } },
      options = SentryNavOptions(),
    )

  private class Fixture private constructor() {

    /** Held here because `LifecycleRegistry` only holds its owner weakly. */
    private val lifecycleOwner =
      object : LifecycleOwner {
        override val lifecycle =
          LifecycleRegistry.createUnsafe(this).apply { currentState = RESUMED }
      }

    val lifecycle: LifecycleRegistry = lifecycleOwner.lifecycle
    val observer = mock<BackStackObserver>()
    val log = mutableListOf<String>()

    val navEffectGroup =
      NavEffectGroup(
        owner = NavEffectOwner("HomeActivity", lifecycle, hostActivity = null),
        observer = observer,
        decisionLog = { log += it() },
      )

    companion object {
      /** Creates a group whose owner is resumed, with [effects] added from oldest to newest. */
      fun create(vararg effects: NavEffectId): Fixture =
        Fixture().apply { effects.forEach(navEffectGroup::add) }
    }
  }
}
