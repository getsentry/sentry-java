package io.sentry.compose.navigation3.internal.backstack

import androidx.lifecycle.Lifecycle
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner

/**
 * A source of [BackStackSnapshot]s that belongs to an Activity or Fragment, i.e., its [owner].
 *
 * Several inputs may have the same owner. [inputsToRecord] chooses between them.
 */
internal sealed interface BackStackInput {

  /** The scopes to record to. Inputs with different scopes don't affect each other. */
  val scopes: IScopes

  val owner: NavEffectOwner

  /** A short name for the kind of input. Used by the [NavDecisionLog]. */
  val kind: String

  /** The input of a `SentryNavEffect` called by the host app. */
  class Manual(
    override val scopes: IScopes,
    override val owner: NavEffectOwner,
    /**
     * The lifecycle of the Activity or Fragment that hosts the composition, or `null` if it's
     * unknown.
     *
     * Usually the same as the [owner]'s lifecycle. The two differ if the host app or a library
     * provides another `LocalLifecycleOwner`, as Navigation 2 does for each of its destinations.
     */
    val viewTreeLifecycle: Lifecycle?,
  ) : BackStackInput {
    override val kind: String
      get() = "manual"
  }

  /**
   * The input of a nav effect added by auto-instrumentation.
   *
   * The [owner]'s lifecycle must be that of the Activity or Fragment that hosts the composition.
   */
  class Auto(override val scopes: IScopes, override val owner: NavEffectOwner) : BackStackInput {
    override val kind: String
      get() = "auto"
  }
}

/**
 * Identifies the inputs that can take over from one another without ending the current screen's
 * record, because they belong to the same content.
 *
 * [isInDialogWindow] sets the content of a Compose `Dialog` apart from the content beneath it. The
 * two have the same [lifecycle], but the user can only be on one of them.
 */
internal data class RecordingKey(
  private val scopes: IScopes,
  private val lifecycle: Lifecycle,
  private val isInDialogWindow: Boolean,
)

internal val BackStackInput.recordingKey: RecordingKey
  get() = RecordingKey(scopes, owner.lifecycle, owner.isInDialogWindow)

/**
 * Chooses which of the [inputs] to record. The result has at most one input for each
 * [RecordingKey].
 *
 * [inputs] must be in the order in which they were connected. The rules are:
 *
 * - The first manual input for each [RecordingKey] is chosen.
 *
 * - Auto inputs are passed over if the Activity or Fragment that owns them hosts a manual input. A
 *   manual input in a Compose `Dialog` only affects auto inputs that are in a `Dialog` too, because
 *   the content beneath a `Dialog` keeps its own record.
 *
 * - The first of the remaining auto inputs for each lifecycle is chosen.
 */
internal fun inputsToRecord(inputs: List<BackStackInput>): List<BackStackInput> {
  val manualInputs = inputs.filterIsInstance<BackStackInput.Manual>()
  val autoInputs = inputs.filterIsInstance<BackStackInput.Auto>()

  return manualInputs.distinctBy { it.recordingKey } +
    autoInputs
      .filter { auto -> manualInputs.none { it.suppresses(auto) } }
      .distinctBy { it.scopes to it.owner.lifecycle }
}

private fun BackStackInput.Manual.suppresses(auto: BackStackInput.Auto): Boolean =
  scopes == auto.scopes &&
    (!owner.isInDialogWindow || auto.owner.isInDialogWindow) &&
    (owner.lifecycle == auto.owner.lifecycle || viewTreeLifecycle == auto.owner.lifecycle)
