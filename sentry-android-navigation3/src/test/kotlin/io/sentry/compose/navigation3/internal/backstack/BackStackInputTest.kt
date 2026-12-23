package io.sentry.compose.navigation3.internal.backstack

import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import org.junit.Test
import org.mockito.kotlin.mock

class BackStackInputTest {

  private val scopes = mock<IScopes>()
  private val otherScopes = mock<IScopes>()

  private val activityLifecycle = mock<Lifecycle>()
  private val fragmentLifecycle = mock<Lifecycle>()

  @Test
  fun `inputsToRecord() - chooses nothing without inputs`() {
    assertThat(inputsToRecord(emptyList())).isEmpty()
  }

  @Test
  fun `inputsToRecord() - chooses the only input of an owner if it's manual`() {
    val manual = manualInput()

    assertThat(inputsToRecord(listOf(manual))).containsExactly(manual)
  }

  @Test
  fun `inputsToRecord() - chooses the only input of an owner if it's auto`() {
    val auto = autoInput()

    assertThat(inputsToRecord(listOf(auto))).containsExactly(auto)
  }

  @Test
  fun `inputsToRecord() - chooses a manual input over an auto input connected after it`() {
    val manual = manualInput()

    assertThat(inputsToRecord(listOf(manual, autoInput()))).containsExactly(manual)
  }

  @Test
  fun `inputsToRecord() - chooses a manual input over an auto input connected before it`() {
    val manual = manualInput()

    assertThat(inputsToRecord(listOf(autoInput(), manual))).containsExactly(manual)
  }

  @Test
  fun `inputsToRecord() - chooses the newest of an owner's manual inputs`() {
    val newest = manualInput()

    assertThat(inputsToRecord(listOf(manualInput(), newest))).containsExactly(newest)
  }

  @Test
  fun `inputsToRecord() - chooses the newest of an owner's auto inputs`() {
    val newest = autoInput()

    assertThat(inputsToRecord(listOf(autoInput(), newest))).containsExactly(newest)
  }

  @Test
  fun `inputsToRecord() - chooses an input for each owner`() {
    val activityInput = manualInput(activityLifecycle)
    val fragmentInput = autoInput(fragmentLifecycle)

    assertThat(inputsToRecord(listOf(activityInput, fragmentInput)))
      .containsExactly(activityInput, fragmentInput)
  }

  @Test
  fun `inputsToRecord() - chooses a manual input in a Dialog as well as the one beneath it`() {
    val beneath = manualInput()
    val inDialog = manualInput(isInDialogWindow = true)

    assertThat(inputsToRecord(listOf(beneath, inDialog))).containsExactly(beneath, inDialog)
  }

  @Test
  fun `inputsToRecord() - chooses only the auto input in a Dialog if it's newer than the one beneath`() {
    val beneath = autoInput()
    val inDialog = autoInput(isInDialogWindow = true)

    assertThat(inputsToRecord(listOf(beneath, inDialog))).containsExactly(inDialog)
  }

  @Test
  fun `inputsToRecord() - chooses only the auto input beneath a Dialog if it's newer than the one in the Dialog`() {
    val inDialog = autoInput(isInDialogWindow = true)
    val beneath = autoInput()

    assertThat(inputsToRecord(listOf(inDialog, beneath))).containsExactly(beneath)
  }

  @Test
  fun `inputsToRecord() - passes over an auto input in a Dialog if a manual input is beneath it`() {
    val beneath = manualInput()
    val inDialog = autoInput(isInDialogWindow = true)

    assertThat(inputsToRecord(listOf(beneath, inDialog))).containsExactly(beneath)
  }

  @Test
  fun `inputsToRecord() - chooses a manual input in a Dialog as well as an auto input beneath it`() {
    val beneath = autoInput()
    val inDialog = manualInput(isInDialogWindow = true)

    assertThat(inputsToRecord(listOf(beneath, inDialog))).containsExactly(beneath, inDialog)
  }

  @Test
  fun `inputsToRecord() - passes over an auto input in a Dialog if a manual input is in a Dialog too`() {
    val auto = autoInput(isInDialogWindow = true)
    val manual = manualInput(isInDialogWindow = true)

    assertThat(inputsToRecord(listOf(auto, manual))).containsExactly(manual)
  }

  @Test
  fun `inputsToRecord() - chooses an auto input beneath a Dialog if a newer one in the Dialog is passed over`() {
    val autoBeneath = autoInput()
    val autoInDialog = autoInput(isInDialogWindow = true)
    val manualInDialog = manualInput(isInDialogWindow = true)

    assertThat(inputsToRecord(listOf(autoBeneath, autoInDialog, manualInDialog)))
      .containsExactly(autoBeneath, manualInDialog)
  }

  @Test
  fun `inputsToRecord() - passes over an auto input if its owner hosts a manual input with another owner`() {
    val inNav2Destination =
      manualInput(lifecycle = mock<Lifecycle>(), viewTreeLifecycle = activityLifecycle)

    assertThat(inputsToRecord(listOf(autoInput(activityLifecycle), inNav2Destination)))
      .containsExactly(inNav2Destination)
  }

  @Test
  fun `inputsToRecord() - chooses an auto input beside another owner's manual input whose host is unknown`() {
    val auto = autoInput(activityLifecycle)
    val manual = manualInput(lifecycle = fragmentLifecycle, viewTreeLifecycle = null)

    assertThat(inputsToRecord(listOf(manual, auto))).containsExactly(manual, auto)
  }

  @Test
  fun `inputsToRecord() - chooses one input for each owner and scopes`() {
    val manual = manualInput(scopes = scopes)
    val auto = autoInput(scopes = otherScopes)

    assertThat(inputsToRecord(listOf(manual, auto))).containsExactly(manual, auto)
  }

  private fun manualInput(
    lifecycle: Lifecycle = activityLifecycle,
    viewTreeLifecycle: Lifecycle? = lifecycle,
    isInDialogWindow: Boolean = false,
    scopes: IScopes = this.scopes,
  ) = BackStackInput.Manual(scopes, owner(lifecycle, isInDialogWindow), viewTreeLifecycle)

  private fun autoInput(
    lifecycle: Lifecycle = activityLifecycle,
    isInDialogWindow: Boolean = false,
    scopes: IScopes = this.scopes,
  ) = BackStackInput.Auto(scopes, owner(lifecycle, isInDialogWindow))

  private fun owner(lifecycle: Lifecycle, isInDialogWindow: Boolean) =
    NavEffectOwner("Owner", lifecycle, hostActivity = null, isInDialogWindow)
}
