package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner

/**
 * A nav effect that [NavEffectRouter] may choose to record.
 *
 * Several candidates may have the same [owner]. [candidatesToRecord] chooses between them. A chosen
 * candidate is still a candidate, because the choice is made again whenever one connects or
 * disconnects.
 *
 * **Policy**
 *
 * [NavEffectOwner] should hold the info that's true for every nav effect it has; this class should
 * contain the info that's true for one nav effect.
 */
internal sealed interface NavEffectCandidate {

  /** The scopes to record to. Candidates with different scopes don't affect each other. */
  val scopes: IScopes

  val owner: NavEffectOwner

  /**
   * Whether the nav effect is in a window of its own, above the window of the owner's
   * [host Activity][NavEffectOwner.hostActivity], as is the case for the content of a Compose
   * `Dialog` or a `DialogFragment`.
   */
  val isInDialogWindow: Boolean

  /** A short name for the kind of nav effect. Used by the [NavDecisionLog]. */
  val kind: String

  /** A `SentryNavEffect` called by the host app. */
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
  ) : NavEffectCandidate {
    override val kind: String
      get() = "manual"
  }

  /**
   * A nav effect added by auto-instrumentation.
   *
   * The [owner]'s lifecycle must be that of the Activity or Fragment that hosts the composition.
   */
  class Auto(
    override val scopes: IScopes,
    override val owner: NavEffectOwner,
    override val isInDialogWindow: Boolean,
  ) : NavEffectCandidate {
    override val kind: String
      get() = "auto"
  }
}

/**
 * Identifies the candidates that can take over from one another without ending the current screen's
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

internal val NavEffectCandidate.recordingKey: RecordingKey
  get() = RecordingKey(scopes, owner.lifecycle, isInDialogWindow)

/**
 * Chooses which of the [candidates] to record. The result has at most one candidate for each
 * [RecordingKey].
 *
 * [candidates] must be in the order in which they were connected. The rules are:
 *
 * - The newest manual candidate for each [RecordingKey] is chosen, i.e., the one connected last.
 *
 * - Auto candidates are passed over if the Activity or Fragment that owns them hosts a manual
 *   candidate. A manual candidate in a Compose `Dialog` only affects auto candidates that are in a
 *   `Dialog` too, because the content beneath a `Dialog` keeps its own record.
 *
 * - The newest of the remaining auto candidates for each lifecycle is chosen.
 *
 * The newest candidate is chosen because an app may animate from one candidate's content to
 * another's, e.g., with `Crossfade`. Both candidates are connected until the animation ends, but
 * the user is already on the newer one's screen.
 */
internal fun candidatesToRecord(candidates: List<NavEffectCandidate>): List<NavEffectCandidate> {
  val newestFirst = candidates.asReversed()
  val manualCandidates = newestFirst.filterIsInstance<NavEffectCandidate.Manual>()
  val autoCandidates = newestFirst.filterIsInstance<NavEffectCandidate.Auto>()

  return manualCandidates.distinctBy { it.recordingKey } +
    autoCandidates
      .filter { auto -> manualCandidates.none { it.suppresses(auto) } }
      .distinctBy { it.scopes to it.owner.lifecycle }
}

private fun NavEffectCandidate.Manual.suppresses(auto: NavEffectCandidate.Auto): Boolean =
  scopes == auto.scopes &&
    (!isInDialogWindow || auto.isInDialogWindow) &&
    (owner.lifecycle == auto.owner.lifecycle || viewTreeLifecycle == auto.owner.lifecycle)
