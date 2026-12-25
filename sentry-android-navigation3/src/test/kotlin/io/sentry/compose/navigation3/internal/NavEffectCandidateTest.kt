package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import org.junit.Test
import org.mockito.kotlin.mock

class NavEffectCandidateTest {

  private val scopes = mock<IScopes>()
  private val otherScopes = mock<IScopes>()

  private val activityLifecycle = mock<Lifecycle>()
  private val fragmentLifecycle = mock<Lifecycle>()

  @Test
  fun `candidatesToRecord() - chooses nothing without candidates`() {
    assertThat(candidatesToRecord(emptyList())).isEmpty()
  }

  @Test
  fun `candidatesToRecord() - chooses the only candidate of an owner if it's manual`() {
    val manual = manualCandidate()

    assertThat(candidatesToRecord(listOf(manual))).containsExactly(manual)
  }

  @Test
  fun `candidatesToRecord() - chooses the only candidate of an owner if it's auto`() {
    val auto = autoCandidate()

    assertThat(candidatesToRecord(listOf(auto))).containsExactly(auto)
  }

  @Test
  fun `candidatesToRecord() - chooses a manual candidate over an auto candidate connected after it`() {
    val manual = manualCandidate()

    assertThat(candidatesToRecord(listOf(manual, autoCandidate()))).containsExactly(manual)
  }

  @Test
  fun `candidatesToRecord() - chooses a manual candidate over an auto candidate connected before it`() {
    val manual = manualCandidate()

    assertThat(candidatesToRecord(listOf(autoCandidate(), manual))).containsExactly(manual)
  }

  @Test
  fun `candidatesToRecord() - chooses the newest of an owner's manual candidates`() {
    val newest = manualCandidate()

    assertThat(candidatesToRecord(listOf(manualCandidate(), newest))).containsExactly(newest)
  }

  @Test
  fun `candidatesToRecord() - chooses the newest of an owner's auto candidates`() {
    val newest = autoCandidate()

    assertThat(candidatesToRecord(listOf(autoCandidate(), newest))).containsExactly(newest)
  }

  @Test
  fun `candidatesToRecord() - chooses a candidate for each owner`() {
    val activityCandidate = manualCandidate(activityLifecycle)
    val fragmentCandidate = autoCandidate(fragmentLifecycle)

    assertThat(candidatesToRecord(listOf(activityCandidate, fragmentCandidate)))
      .containsExactly(activityCandidate, fragmentCandidate)
  }

  @Test
  fun `candidatesToRecord() - chooses a manual candidate in a Dialog as well as the one beneath it`() {
    val beneath = manualCandidate()
    val inDialog = manualCandidate(isInDialogWindow = true)

    assertThat(candidatesToRecord(listOf(beneath, inDialog))).containsExactly(beneath, inDialog)
  }

  @Test
  fun `candidatesToRecord() - chooses only the auto candidate in a Dialog if it's newer than the one beneath`() {
    val beneath = autoCandidate()
    val inDialog = autoCandidate(isInDialogWindow = true)

    assertThat(candidatesToRecord(listOf(beneath, inDialog))).containsExactly(inDialog)
  }

  @Test
  fun `candidatesToRecord() - chooses only the auto candidate beneath a Dialog if it's newer than the one in it`() {
    val inDialog = autoCandidate(isInDialogWindow = true)
    val beneath = autoCandidate()

    assertThat(candidatesToRecord(listOf(inDialog, beneath))).containsExactly(beneath)
  }

  @Test
  fun `candidatesToRecord() - passes over an auto candidate in a Dialog if a manual candidate is beneath it`() {
    val beneath = manualCandidate()
    val inDialog = autoCandidate(isInDialogWindow = true)

    assertThat(candidatesToRecord(listOf(beneath, inDialog))).containsExactly(beneath)
  }

  @Test
  fun `candidatesToRecord() - chooses a manual candidate in a Dialog as well as an auto candidate beneath it`() {
    val beneath = autoCandidate()
    val inDialog = manualCandidate(isInDialogWindow = true)

    assertThat(candidatesToRecord(listOf(beneath, inDialog))).containsExactly(beneath, inDialog)
  }

  @Test
  fun `candidatesToRecord() - passes over an auto candidate in a Dialog if a manual candidate is in a Dialog too`() {
    val auto = autoCandidate(isInDialogWindow = true)
    val manual = manualCandidate(isInDialogWindow = true)

    assertThat(candidatesToRecord(listOf(auto, manual))).containsExactly(manual)
  }

  @Test
  fun `candidatesToRecord() - chooses an auto candidate beneath a Dialog if a newer one in it is passed over`() {
    val autoBeneath = autoCandidate()
    val autoInDialog = autoCandidate(isInDialogWindow = true)
    val manualInDialog = manualCandidate(isInDialogWindow = true)

    assertThat(candidatesToRecord(listOf(autoBeneath, autoInDialog, manualInDialog)))
      .containsExactly(autoBeneath, manualInDialog)
  }

  @Test
  fun `candidatesToRecord() - passes over an auto candidate if its owner hosts a manual one with another owner`() {
    val inNav2Destination =
      manualCandidate(lifecycle = mock<Lifecycle>(), viewTreeLifecycle = activityLifecycle)

    assertThat(candidatesToRecord(listOf(autoCandidate(activityLifecycle), inNav2Destination)))
      .containsExactly(inNav2Destination)
  }

  @Test
  fun `candidatesToRecord() - chooses an auto candidate beside another owner's manual one whose host is unknown`() {
    val auto = autoCandidate(activityLifecycle)
    val manual = manualCandidate(lifecycle = fragmentLifecycle, viewTreeLifecycle = null)

    assertThat(candidatesToRecord(listOf(manual, auto))).containsExactly(manual, auto)
  }

  @Test
  fun `candidatesToRecord() - chooses one candidate for each owner and scopes`() {
    val manual = manualCandidate(scopes = scopes)
    val auto = autoCandidate(scopes = otherScopes)

    assertThat(candidatesToRecord(listOf(manual, auto))).containsExactly(manual, auto)
  }

  private fun manualCandidate(
    lifecycle: Lifecycle = activityLifecycle,
    viewTreeLifecycle: Lifecycle? = lifecycle,
    isInDialogWindow: Boolean = false,
    scopes: IScopes = this.scopes,
  ) = NavEffectCandidate.Manual(scopes, owner(lifecycle), isInDialogWindow, viewTreeLifecycle)

  private fun autoCandidate(
    lifecycle: Lifecycle = activityLifecycle,
    isInDialogWindow: Boolean = false,
    scopes: IScopes = this.scopes,
  ) = NavEffectCandidate.Auto(scopes, owner(lifecycle), isInDialogWindow)

  private fun owner(lifecycle: Lifecycle) = NavEffectOwner("Owner", lifecycle, hostActivity = null)
}
