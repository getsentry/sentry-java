package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import io.sentry.SentryOptions
import org.junit.Test

class NavEffectGateTest {

  private val navRoot = Any()
  private val otherNavRoot = Any()

  // region registerAuto()

  @Test
  fun `registerAuto() - activates the first auto effect in a nav root`() {
    val fixture = Fixture.create()

    val auto = fixture.registerAuto("auto", navRoot)

    assertThat(auto.isActive).isTrue()
    assertThat(fixture.events).containsExactly("auto activated")
  }

  @Test
  fun `the first auto effect in a nav root wins`() {
    val fixture = Fixture.create()
    val outer = fixture.registerAuto("outer", navRoot)

    val inner = fixture.registerAuto("inner", navRoot)

    assertThat(outer.isActive).isTrue()
    assertThat(inner.isActive).isFalse()
    assertThat(fixture.events).containsExactly("outer activated")
  }

  @Test
  fun `auto effects in different nav roots are all active`() {
    val fixture = Fixture.create()
    val first = fixture.registerAuto("first", navRoot)

    val second = fixture.registerAuto("second", otherNavRoot)

    assertThat(first.isActive).isTrue()
    assertThat(second.isActive).isTrue()
  }

  @Test
  fun `nav roots are compared by identity`() {
    val fixture = Fixture.create()
    val first = fixture.registerAuto("first", listOf("root"))
    fixture.registerManual(listOf("root"))

    val second = fixture.registerAuto("second", listOf("root"))

    assertThat(first.isActive).isTrue()
    assertThat(second.isActive).isTrue()
  }

  @Test
  fun `winners are activated in registration order`() {
    val fixture = Fixture.create()

    fixture.registerAuto("first", navRoot)
    fixture.registerAuto("second", otherNavRoot)

    assertThat(fixture.events).containsExactly("first activated", "second activated").inOrder()
  }

  // endregion

  // region registerManual()

  @Test
  fun `a manual effect keeps a later auto effect in its nav root dormant`() {
    val fixture = Fixture.create()
    fixture.registerManual(navRoot)

    val auto = fixture.registerAuto("auto", navRoot)

    assertThat(auto.isActive).isFalse()
    assertThat(fixture.events).isEmpty()
  }

  @Test
  fun `a manual effect deactivates an active auto effect in its nav root`() {
    val fixture = Fixture.create()
    val auto = fixture.registerAuto("auto", navRoot)

    fixture.registerManual(navRoot)

    assertThat(auto.isActive).isFalse()
    assertThat(fixture.events).containsExactly("auto activated", "auto deactivated").inOrder()
  }

  @Test
  fun `a manual effect suppresses only auto effects in its own nav root`() {
    val fixture = Fixture.create()
    val other = fixture.registerAuto("other", otherNavRoot)
    fixture.registerManual(navRoot)

    val auto = fixture.registerAuto("auto", navRoot)

    assertThat(auto.isActive).isFalse()
    assertThat(other.isActive).isTrue()
    assertThat(fixture.events).containsExactly("other activated")
  }

  // endregion

  // region dispose()

  @Test
  fun `disposing the active auto effect hands over to the next auto effect in its nav root`() {
    val fixture = Fixture.create()
    val outer = fixture.registerAuto("outer", navRoot)
    val inner = fixture.registerAuto("inner", navRoot)

    outer.registration.dispose()

    assertThat(outer.isActive).isFalse()
    assertThat(inner.isActive).isTrue()
  }

  @Test
  fun `disposing the active auto effect deactivates it before activating the next one`() {
    val fixture = Fixture.create()
    val outer = fixture.registerAuto("outer", navRoot)
    fixture.registerAuto("inner", navRoot)
    fixture.events.clear()

    outer.registration.dispose()

    assertThat(fixture.events).containsExactly("outer deactivated", "inner activated").inOrder()
  }

  @Test
  fun `disposing a dormant auto effect doesn't notify it or change the active effect`() {
    val fixture = Fixture.create()
    val outer = fixture.registerAuto("outer", navRoot)
    val inner = fixture.registerAuto("inner", navRoot)
    fixture.events.clear()

    inner.registration.dispose()

    assertThat(outer.isActive).isTrue()
    assertThat(fixture.events).isEmpty()
  }

  @Test
  fun `an auto effect reactivates when the last manual effect in its nav root leaves`() {
    val fixture = Fixture.create()
    val first = fixture.registerManual(navRoot)
    val second = fixture.registerManual(navRoot)
    val auto = fixture.registerAuto("auto", navRoot)

    first.dispose()
    val activeWithOneManual = auto.isActive
    second.dispose()

    assertThat(activeWithOneManual).isFalse()
    assertThat(auto.isActive).isTrue()
    assertThat(fixture.events).containsExactly("auto activated")
  }

  @Test
  fun `registerNested() - a nested effect never takes over when the active effect leaves first`() {
    val fixture = Fixture.create()
    val outer = fixture.registerAuto("outer", navRoot)
    val nested = fixture.gate.registerNested(navRoot, rootName = "Home")

    outer.registration.dispose()
    nested.dispose()

    assertThat(fixture.events).containsExactly("outer activated", "outer deactivated").inOrder()
  }

  @Test
  fun `registerNested() - a nested effect doesn't keep a later auto effect dormant`() {
    val fixture = Fixture.create()
    fixture.gate.registerNested(navRoot, rootName = "Home")

    val auto = fixture.registerAuto("auto", navRoot)

    assertThat(auto.isActive).isTrue()
  }

  @Test
  fun `registerNested() - traces the effect as ignored, and its departure once`() {
    val fixture = Fixture.create()
    val nested = fixture.gate.registerNested(navRoot, rootName = "Home")
    nested.dispose()
    nested.dispose()

    assertThat(fixture.trace)
      .containsExactly(
        "Home's auto-instrumented effect #1 registered with the gate",
        "  gate ignores Home's auto-instrumented effect #1 (an ancestor NavDisplay is " +
          "auto-instrumented), so the lease doesn't see it",
        "Home's auto-instrumented effect #1 left the gate (it was ignored)",
      )
      .inOrder()
  }

  @Test
  fun `dispose() - does nothing once disposed`() {
    val fixture = Fixture.create()
    val outer = fixture.registerAuto("outer", navRoot)
    val inner = fixture.registerAuto("inner", navRoot)
    val manual = fixture.registerManual(otherNavRoot)
    val other = fixture.registerAuto("other", otherNavRoot)
    outer.registration.dispose()
    manual.dispose()
    fixture.events.clear()

    outer.registration.dispose()
    manual.dispose()

    assertThat(inner.isActive).isTrue()
    assertThat(other.isActive).isTrue()
    assertThat(fixture.events).isEmpty()
  }

  // endregion

  // region logging

  @Test
  fun `traces registrations, departures, and the gate's decisions`() {
    val fixture = Fixture.create()
    val first = fixture.registerAuto("first", navRoot)
    fixture.registerAuto("second", navRoot)
    val manual = fixture.registerManual(navRoot)
    manual.dispose()
    first.registration.dispose()

    assertThat(fixture.trace)
      .containsExactly(
        "Home's auto-instrumented effect #1 registered with the gate",
        "  gate activates Home's auto-instrumented effect #1 (no manual effect or earlier " +
          "auto-instrumented effect is in its nav root), which registers it with the lease as a " +
          "new nav root",
        "Home's auto-instrumented effect #2 registered with the gate",
        "  gate keeps Home's auto-instrumented effect #2 dormant (Home's auto-instrumented " +
          "effect #1 registered first), so the lease doesn't see it",
        "Home's manual effect registered with the gate",
        "  gate deactivates Home's auto-instrumented effect #1 (a manual effect is present in " +
          "its nav root), which unregisters it from the lease",
        "Home's manual effect left the gate",
        "  gate activates Home's auto-instrumented effect #1 (no manual effect or earlier " +
          "auto-instrumented effect is in its nav root), which registers it with the lease as a " +
          "new nav root",
        "Home's auto-instrumented effect #1 left the gate (it was active)",
        "  gate activates Home's auto-instrumented effect #2 (no manual effect or earlier " +
          "auto-instrumented effect is in its nav root), which registers it with the lease as a " +
          "new nav root",
      )
      .inOrder()
  }

  @Test
  fun `decides even if tracing throws`() {
    val fixture = Fixture.create()
    fixture.traceThrows = true

    val auto = fixture.registerAuto("auto", navRoot)

    assertThat(auto.isActive).isTrue()
  }

  // endregion

  private class Fixture private constructor() {

    /** Lines the gate traced, in order. */
    val trace = mutableListOf<String>()

    /** Whether tracing throws, as a host app's logger can, instead of recording to [trace]. */
    var traceThrows = false

    val gate =
      NavEffectGate(
        tracer = { _, line ->
          check(!traceThrows) { "The host app's logger failed" }
          trace += line()
        },
        options = { SentryOptions() },
      )

    /** Activations and deactivations of all registered auto effects, in the order they happened. */
    val events = mutableListOf<String>()

    fun registerAuto(name: String, navRoot: Any): AutoEffect {
      val effect = AutoEffect(name, events)
      effect.registration = gate.registerAuto(navRoot, effect, rootName = "Home")
      return effect
    }

    fun registerManual(navRoot: Any): NavEffectGateRegistration =
      gate.registerManual(navRoot, rootName = "Home")

    companion object {
      fun create(): Fixture = Fixture()
    }
  }

  private class AutoEffect(private val name: String, private val events: MutableList<String>) :
    NavEffectGateListener {

    lateinit var registration: NavEffectGateRegistration

    var isActive: Boolean = false
      private set

    override fun onActivated() {
      isActive = true
      events += "$name activated"
    }

    override fun onDeactivated() {
      isActive = false
      events += "$name deactivated"
    }
  }
}
