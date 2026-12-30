package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle.State.DESTROYED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavOptions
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
 * Covers the choice between the nav effects of one owner, and what reaches the owner's
 * [CoordinatedBackStackObserver]. `NavEffectRegistryTest` covers what's recorded as a result.
 */
class OwnerNavEffectsTest {

  private val auto = NavEffectId(NavEffectKind.AUTO)
  private val newerAuto = NavEffectId(NavEffectKind.AUTO)
  private val manual = NavEffectId(NavEffectKind.MANUAL)
  private val newerManual = NavEffectId(NavEffectKind.MANUAL)

  private val home = snapshot("Home")
  private val detail = snapshot("Detail")
  private val settings = snapshot("Settings")

  // region the observed nav effect

  @Test
  fun `passes each back stack change of an owner's only nav effect to the observer`() {
    val fixture = Fixture.create(auto)

    fixture.ownerNavEffects.onBackStackChanged(auto, home)
    fixture.ownerNavEffects.onBackStackChanged(auto, detail)

    inOrder(fixture.observer) {
      verify(fixture.observer).onBackStackChanged(home)
      verify(fixture.observer).onBackStackChanged(detail)
    }
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `observes the newer of two manual nav effects`() {
    val fixture = Fixture.create(manual, newerManual)

    fixture.ownerNavEffects.onBackStackChanged(manual, home)
    fixture.ownerNavEffects.onBackStackChanged(newerManual, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `observes the newer of two auto nav effects`() {
    val fixture = Fixture.create(auto, newerAuto)

    fixture.ownerNavEffects.onBackStackChanged(auto, home)
    fixture.ownerNavEffects.onBackStackChanged(newerAuto, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `observes a manual nav effect that is newer than an auto one`() {
    val fixture = Fixture.create(auto, manual)

    fixture.ownerNavEffects.onBackStackChanged(auto, home)
    fixture.ownerNavEffects.onBackStackChanged(manual, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `observes a manual nav effect that is older than an auto one`() {
    val fixture = Fixture.create(manual, auto)

    fixture.ownerNavEffects.onBackStackChanged(auto, home)
    fixture.ownerNavEffects.onBackStackChanged(manual, detail)

    verify(fixture.observer).onBackStackChanged(detail)
    verifyNoMoreInteractions(fixture.observer)
  }

  // endregion

  // region adding a nav effect

  @Test
  fun `adding a nav effect that is observed passes nothing to the observer until its back stack is reported`() {
    val fixture = Fixture.create(manual)
    fixture.ownerNavEffects.onBackStackChanged(manual, home)

    fixture.ownerNavEffects.add(newerManual)
    fixture.ownerNavEffects.onBackStackChanged(manual, detail)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  // endregion

  // region removing a nav effect

  @Test
  fun `removing the observed nav effect passes the latest back stack of the next one to the observer`() {
    val fixture = Fixture.create(auto, manual)
    fixture.ownerNavEffects.onBackStackChanged(manual, home)
    fixture.ownerNavEffects.onBackStackChanged(auto, settings)
    fixture.ownerNavEffects.onBackStackChanged(auto, detail)

    fixture.ownerNavEffects.remove(manual)

    inOrder(fixture.observer) {
      verify(fixture.observer).onBackStackChanged(home)
      verify(fixture.observer).onBackStackChanged(detail)
    }
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `passes later back stack changes of the next nav effect to the observer once the observed one is removed`() {
    val fixture = Fixture.create(auto, manual)

    fixture.ownerNavEffects.remove(manual)
    fixture.ownerNavEffects.onBackStackChanged(auto, home)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing the observed nav effect passes nothing to the observer if the next one has reported no back stack`() {
    val fixture = Fixture.create(auto, manual)
    fixture.ownerNavEffects.onBackStackChanged(manual, home)

    fixture.ownerNavEffects.remove(manual)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing the observed nav effect switches to an older manual one rather than a newer auto one`() {
    val fixture = Fixture.create(manual, auto, newerManual)
    fixture.ownerNavEffects.onBackStackChanged(manual, home)
    fixture.ownerNavEffects.onBackStackChanged(auto, detail)

    fixture.ownerNavEffects.remove(newerManual)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing a nav effect that is ignored passes nothing to the observer`() {
    val fixture = Fixture.create(manual, auto)
    fixture.ownerNavEffects.onBackStackChanged(manual, home)
    fixture.ownerNavEffects.onBackStackChanged(auto, detail)

    fixture.ownerNavEffects.remove(auto)

    verify(fixture.observer).onBackStackChanged(home)
    verifyNoMoreInteractions(fixture.observer)
  }

  @Test
  fun `removing the last nav effect disposes the observer`() {
    val fixture = Fixture.create(manual, auto)

    fixture.ownerNavEffects.remove(manual)
    verify(fixture.observer, never()).dispose()
    fixture.ownerNavEffects.remove(auto)

    verify(fixture.observer).dispose()
  }

  // endregion

  // region destroyed owners

  @Test
  fun `removing the observed nav effect of a destroyed owner passes nothing to the observer`() {
    val fixture = Fixture.create(auto, manual)
    fixture.ownerNavEffects.onBackStackChanged(auto, home)
    fixture.lifecycle.currentState = DESTROYED

    fixture.ownerNavEffects.remove(manual)

    verifyNoInteractions(fixture.observer)
  }

  @Test
  fun `removing the last nav effect of a destroyed owner disposes the observer`() {
    val fixture = Fixture.create(auto, manual)
    fixture.lifecycle.currentState = DESTROYED

    fixture.ownerNavEffects.remove(manual)
    fixture.ownerNavEffects.remove(auto)

    verify(fixture.observer).dispose()
    verify(fixture.observer, never()).onBackStackChanged(any())
  }

  // endregion

  // region isEmpty

  @Test
  fun `is empty until a nav effect is added`() {
    val ownerNavEffects = Fixture.create().ownerNavEffects
    val wasEmpty = ownerNavEffects.isEmpty

    ownerNavEffects.add(manual)

    assertThat(wasEmpty).isTrue()
    assertThat(ownerNavEffects.isEmpty).isFalse()
  }

  @Test
  fun `is empty once every nav effect is removed`() {
    val ownerNavEffects = Fixture.create(manual, auto).ownerNavEffects

    ownerNavEffects.remove(manual)
    val wasEmptyWithOneLeft = ownerNavEffects.isEmpty
    ownerNavEffects.remove(auto)

    assertThat(wasEmptyWithOneLeft).isFalse()
    assertThat(ownerNavEffects.isEmpty).isTrue()
  }

  // endregion

  // region decision log

  @Test
  fun `logs nothing about an owner's only nav effect`() {
    val fixture = Fixture.create()

    fixture.ownerNavEffects.add(manual)
    fixture.ownerNavEffects.onBackStackChanged(manual, home)
    fixture.ownerNavEffects.remove(manual)

    assertThat(fixture.log).isEmpty()
  }

  @Test
  fun `logs that an added nav effect is ignored`() {
    val fixture = Fixture.create(manual)

    fixture.ownerNavEffects.add(auto)

    assertThat(fixture.log).containsExactly("HomeActivity: ignoring auto nav effect")
  }

  @Test
  fun `logs the switch to an added nav effect that is observed`() {
    val fixture = Fixture.create(auto)

    fixture.ownerNavEffects.add(manual)

    assertThat(fixture.log)
      .containsExactly("HomeActivity: switching from auto nav effect to manual nav effect")
  }

  @Test
  fun `logs the switch to a newer nav effect of the same kind`() {
    val fixture = Fixture.create(manual)

    fixture.ownerNavEffects.add(newerManual)

    assertThat(fixture.log)
      .containsExactly("HomeActivity: switching from manual nav effect to manual nav effect")
  }

  @Test
  fun `logs the switch to the next nav effect when the observed one is removed`() {
    val fixture = Fixture.create(auto, manual)
    fixture.log.clear()

    fixture.ownerNavEffects.remove(manual)

    assertThat(fixture.log)
      .containsExactly("HomeActivity: switching from manual nav effect to auto nav effect")
  }

  @Test
  fun `logs nothing when a nav effect that is ignored is removed`() {
    val fixture = Fixture.create(manual, auto)
    fixture.log.clear()

    fixture.ownerNavEffects.remove(auto)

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
    val observer = mock<CoordinatedBackStackObserver>()
    val log = mutableListOf<String>()

    val ownerNavEffects =
      OwnerNavEffects(
        owner = NavEffectOwner("HomeActivity", lifecycle, hostActivity = null),
        observer = observer,
        decisionLog = { log += it() },
      )

    companion object {
      /** Creates the nav effects of a resumed owner, with [effects] added from oldest to newest. */
      fun create(vararg effects: NavEffectId): Fixture =
        Fixture().apply { effects.forEach(ownerNavEffects::add) }
    }
  }
}
