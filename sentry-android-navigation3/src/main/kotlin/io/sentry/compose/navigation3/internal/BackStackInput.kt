package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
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

  /**
   * Whether the nav effect is in a window of its own, above the window of the owner's
   * [host Activity][NavEffectOwner.hostActivity], as the content of a Compose `Dialog` or a
   * `DialogFragment` is.
   *
   * Not part of the [owner], because the content of a Compose `Dialog` and the content beneath it
   * have the same owner.
   */
  val isInDialogWindow: Boolean

  /** A short name for the kind of input. Used by the [NavDecisionLog]. */
  val kind: String

  /** The input of a `SentryNavEffect` called by the host app. */
  class Manual(
    override val scopes: IScopes,
    override val owner: NavEffectOwner,
    override val isInDialogWindow: Boolean,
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
  class Auto(
    override val scopes: IScopes,
    override val owner: NavEffectOwner,
    override val isInDialogWindow: Boolean,
  ) : BackStackInput {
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
  get() = RecordingKey(scopes, owner.lifecycle, isInDialogWindow)

/**
 * Chooses which of the [inputs] to record. The result has at most one input for each
 * [RecordingKey].
 *
 * [inputs] must be in the order in which they were connected. The rules are:
 *
 * - The newest manual input for each [RecordingKey] is chosen, i.e., the one connected last.
 *
 * - Auto inputs are passed over if the Activity or Fragment that owns them hosts a manual input. A
 *   manual input in a Compose `Dialog` only affects auto inputs that are in a `Dialog` too, because
 *   the content beneath a `Dialog` keeps its own record.
 *
 * - The newest of the remaining auto inputs for each lifecycle is chosen.
 *
 * The newest input is chosen because an app may animate from one input's content to another's,
 * e.g., with `Crossfade`. Both inputs are connected until the animation ends, but the user is
 * already on the newer one's screen.
 */
internal fun inputsToRecord(inputs: List<BackStackInput>): List<BackStackInput> {
  val newestFirst = inputs.asReversed()
  val manualInputs = newestFirst.filterIsInstance<BackStackInput.Manual>()
  val autoInputs = newestFirst.filterIsInstance<BackStackInput.Auto>()

  return manualInputs.distinctBy { it.recordingKey } +
    autoInputs
      .filter { auto -> manualInputs.none { it.suppresses(auto) } }
      .distinctBy { it.scopes to it.owner.lifecycle }
}

private fun BackStackInput.Manual.suppresses(auto: BackStackInput.Auto): Boolean =
  scopes == auto.scopes &&
    (!isInDialogWindow || auto.isInDialogWindow) &&
    (owner.lifecycle == auto.owner.lifecycle || viewTreeLifecycle == auto.owner.lifecycle)
