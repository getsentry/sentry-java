package io.sentry.compose

import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import io.sentry.ISpan
import io.sentry.ITransaction
import io.sentry.Instrumenter
import io.sentry.Sentry
import io.sentry.SentryDate
import io.sentry.SpanOptions
import io.sentry.compose.SentryModifier.sentryTag
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

private const val DESCRIPTION_COMPOSITION_BUCKET = "Jetpack Compose Initial Composition"
private const val OP_COMPOSITION_BUCKET = "ui.compose.composition"
private const val OP_COMPOSITION_SPAN = "ui.compose"

private const val DESCRIPTION_RENDER_BUCKET = "Jetpack Compose Initial Render"
private const val OP_RENDER_BUCKET = "ui.compose.rendering"
private const val OP_RENDER_SPAN = "ui.render"

private const val OP_TRACE_ORIGIN = "auto.ui.jetpack_compose"

/**
 * Creates a span for the initial composition of the wrapped [content], and a span for its initial
 * rendering, each of which lives under a shared "bucket" span (see "Span organization" below).
 *
 * Spans are approximate and include work performed by any composables [content] invokes. Abandoned
 * recompositions are ignored.
 *
 * **Navigation destinations**
 *
 * Unless [LocalSentrySpan] provides an owner span, the owner is the current transaction. A
 * navigation library may compose a destination before it becomes the current screen, while the
 * current transaction still belongs to the screen being left. For example, Navigation 3 shows the
 * destination of a predictive back gesture behind the screen being left. To keep such spans out of
 * the wrong transaction, a destination waits if its lifecycle isn't resumed yet when it first
 * composes, and either a back navigation is in progress (as reported by the composition's
 * `NavigationEventDispatcher`, from `androidx.navigationevent`) or no transaction is current. Once
 * the lifecycle reaches `RESUMED`, its spans are recorded with their original timings under the
 * transaction that's current then, if that transaction started by the time the destination first
 * composed (as Navigation 3's transaction for a back navigation does). Otherwise, they're recorded
 * under the transaction that was current when the destination first composed, as they would be
 * without waiting. A destination that leaves the composition before it's resumed (e.g., when the
 * user cancels the back gesture) records no spans.
 *
 * This applies when the destination's `LocalLifecycleOwner` is its own, i.e., not the lifecycle of
 * the View hosting the composition, as with destinations of Navigation 3's `NavDisplay`.
 *
 * **Span organization**
 *
 * All spans produced are rooted under an owner span defined by the environment `SentryTraced` runs
 * in. `SentryTraced` composables with the same owner share two common "bucket" spans
 * (`ui.compose.composition` and `ui.compose.rendering`). Each `SentryTraced` in the group emits at
 * most one `ui.compose` span to the composition bucket and one `ui.render` span to the render
 * bucket.
 *
 * The end result looks something like this:
 * ```
 * Owner span
 * │
 * ├─ ui.compose.composition  "Jetpack Compose Initial Composition"
 * │   ├─ ui.compose   "marketing_banner"
 * │   ├─ ui.compose   "product_info"
 * │   └─ ui.compose   "add_to_cart_button"
 * │
 * └─ ui.compose.rendering    "Jetpack Compose Initial Render"
 *     ├─ ui.render    "marketing_banner"
 *     ├─ ui.render    "product_info"
 *     └─ ui.render    "add_to_cart_button"
 * ```
 *
 * (Here, there were three `SentryTraced` composables in the owner group. One emitted
 * "marketing_banner" spans, another "product_info" spans, and another "add_to_cart_button" spans.)
 */
@ExperimentalComposeUiApi
@Composable
public fun SentryTraced(
  tag: String,
  modifier: Modifier = Modifier,
  enableUserInteractionTracing: Boolean = true,
  content: @Composable BoxScope.() -> Unit,
) {
  val baseModifier = if (enableUserInteractionTracing) modifier.sentryTag(tag) else modifier
  val scopes = Sentry.getCurrentScopes()
  val dateProvider = scopes.options.dateProvider
  val providedSpan = LocalSentrySpan.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val view = LocalView.current
  val recorder = remember { TracedSpanRecorder() }

  // The availability check never changes, so the composable call it guards is stable.
  val isBackInProgress = isNavigationEventAvailable && isBackNavigationInProgress()

  val waitForResume =
    recorder.isWaitingForResume ||
      (recorder.canWaitForResume &&
        providedSpan.isUnset() &&
        lifecycleOwner.isNavigationDestinationBeforeResume(view) &&
        (isBackInProgress || Sentry.getCurrentScopes().transaction == null))

  val ownerSpan = if (waitForResume) null else providedSpan.orBootstrapCurrentTransaction()

  val compositionStart = if (recorder.wantsComposition(ownerSpan)) dateProvider.now() else null

  Box(
    modifier =
      baseModifier.drawWithContent {
        if (!recorder.wantsRender(ownerSpan)) {
          drawContent()
          return@drawWithContent
        }

        val renderStart = dateProvider.now()
        drawContent()
        val renderEnd = dateProvider.now()

        recorder.onRendered(ownerSpan, tag, renderStart, renderEnd)
      },
    propagateMinConstraints = true,
  ) {
    content()
  }

  if (compositionStart != null) {
    val compositionEnd = dateProvider.now()
    val lifecycle = lifecycleOwner.lifecycle

    SideEffect {
      if (ownerSpan == null) {
        recorder.onComposedBeforeResume(lifecycle, tag, compositionStart, compositionEnd)
      } else {
        recorder.onComposed(ownerSpan, tag, compositionStart, compositionEnd)
      }
    }
  }
}

/**
 * Whether the receiver is a lifecycle that a navigation library gave a destination (i.e., one that
 * isn't the lifecycle of the [view] hosting the composition), and that hasn't reached
 * [RESUMED][Lifecycle.State.RESUMED] yet.
 *
 * Navigation libraries hold a destination below `RESUMED` until it becomes the current screen. For
 * example, Navigation 3 holds every screen in a transition at [STARTED][Lifecycle.State.STARTED],
 * including the screen shown behind a predictive back gesture before the user commits to going
 * back.
 */
private fun LifecycleOwner.isNavigationDestinationBeforeResume(view: View): Boolean {
  if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
    return false
  }
  val viewLifecycleOwner = view.findViewTreeLifecycleOwner()
  return viewLifecycleOwner != null && this !== viewLifecycleOwner
}

/**
 * Records the spans of one [SentryTraced] composable: at most one composition span and one render
 * span per owner span.
 *
 * **Waiting for the destination to resume**
 *
 * When no owner span is provided via [LocalSentrySpan], `SentryTraced` parents its spans under the
 * current transaction. That's wrong for a navigation destination that composes before it becomes
 * the current screen, e.g., the screen shown behind a predictive back gesture: the current
 * transaction then still belongs to the screen being left. So if such a destination composes before
 * its lifecycle is resumed, this class keeps the first composition and render timings instead of
 * recording them. Once the lifecycle reaches [RESUMED][Lifecycle.State.RESUMED], it records them
 * under the transaction that's current at that point if that transaction started by the first
 * composition, as a back navigation's transaction does. Otherwise, it records them under the
 * transaction that was current at the first composition, as if it hadn't waited, so that waiting
 * never attributes spans worse than not waiting would.
 *
 * `SentryTraced` waits only when the first composition happens during a back navigation, or while
 * no transaction is current. Every Navigation 3 destination composes below `RESUMED`, including the
 * destination of a forward navigation, whose transaction is already current. Waiting there would
 * gain nothing and would lose the spans if the user left the destination before it resumed: its
 * transaction would finish without them.
 *
 * Timings that start before the chosen transaction did are dropped rather than recorded. If the
 * composable leaves the composition before its lifecycle resumes (e.g., when the user cancels the
 * back gesture), the timings are dropped as well.
 *
 * **Not thread-safe:** Access must be confined to the main thread.
 */
private class TracedSpanRecorder : RememberObserver {

  // Weakly held, so that recording under a transaction doesn't keep it from being collected.
  private val composedFor: MutableSet<ISpan> = Collections.newSetFromMap(WeakHashMap())
  private val renderedFor: MutableSet<ISpan> = Collections.newSetFromMap(WeakHashMap())

  /** Timings kept while waiting for the lifecycle to resume, or `null` if not waiting. */
  private var waiting: WaitingForResume? = null

  /** Whether this composable has waited, or recorded under an owner span, before. */
  private var hasRecordedOrWaited = false

  val isWaitingForResume: Boolean
    get() = waiting != null

  /** Only the first composition of a composable waits for its lifecycle to resume. */
  val canWaitForResume: Boolean
    get() = !hasRecordedOrWaited

  /** Whether a composition under [ownerSpan] (or `null` while waiting) should be timed. */
  fun wantsComposition(ownerSpan: ISpan?): Boolean =
    if (ownerSpan == null) {
      waiting?.composition == null
    } else {
      !ownerSpan.dropsChildSpans && ownerSpan !in composedFor
    }

  /** Whether a draw under [ownerSpan] (or `null` while waiting) should be timed. */
  fun wantsRender(ownerSpan: ISpan?): Boolean {
    if (ownerSpan != null) {
      return !ownerSpan.dropsChildSpans && ownerSpan !in renderedFor
    }
    val waiting = waiting
    if (waiting != null) {
      return waiting.render == null
    }
    // Drawn for the first time only after the wait ended.
    val owner = ownerOfUnrenderedWait?.get() ?: return false
    return !owner.dropsChildSpans && owner !in renderedFor
  }

  /** The transaction a wait ended with, if the composable wasn't drawn before the wait ended. */
  private var ownerOfUnrenderedWait: WeakReference<ISpan>? = null

  fun onComposed(ownerSpan: ISpan, tag: String, start: SentryDate, end: SentryDate) {
    hasRecordedOrWaited = true
    if (composedFor.add(ownerSpan)) {
      recordCompositionSpan(ownerSpan, tag, start, end)
    }
  }

  fun onComposedBeforeResume(
    lifecycle: Lifecycle,
    tag: String,
    start: SentryDate,
    end: SentryDate,
  ) {
    if (hasRecordedOrWaited && waiting == null) {
      return
    }
    hasRecordedOrWaited = true
    val waiting =
      waiting
        ?: WaitingForResume(lifecycle, composedUnder = Sentry.getCurrentScopes().transaction).also {
          this.waiting = it
        }
    if (waiting.composition == null) {
      waiting.composition = Timing(tag, start, end)
    }
    waiting.start()
  }

  fun onRendered(ownerSpan: ISpan?, tag: String, start: SentryDate, end: SentryDate) {
    val owner = ownerSpan ?: ownerOfUnrenderedWait?.get()
    if (owner == null) {
      waiting?.let { if (it.render == null) it.render = Timing(tag, start, end) }
      return
    }
    ownerOfUnrenderedWait = null
    if (renderedFor.add(owner)) {
      recordRenderSpan(owner, tag, start, end)
    }
  }

  override fun onRemembered() = Unit

  override fun onForgotten() {
    stopWaiting()
  }

  override fun onAbandoned() {
    stopWaiting()
  }

  /** Drops the timings kept while waiting. */
  private fun stopWaiting() {
    waiting?.stop()
    waiting = null
  }

  /** Records the kept timings under the [owner chosen][ownerFor] for them, if there is one. */
  private fun endWait(waiting: WaitingForResume) {
    if (this.waiting !== waiting) {
      return
    }
    this.waiting = null

    val owner = ownerFor(waiting) ?: return

    // Mark the owner as recorded even if a timing is dropped, so that a later recomposition under
    // the same owner isn't recorded as its initial composition.
    composedFor.add(owner)
    waiting.composition?.let { timing ->
      if (!timing.start.isBefore(owner.startDate)) {
        recordCompositionSpan(owner, timing.tag, timing.start, timing.end)
      }
    }

    val render = waiting.render
    if (render == null) {
      ownerOfUnrenderedWait = WeakReference(owner)
    } else {
      renderedFor.add(owner)
      if (!render.start.isBefore(owner.startDate)) {
        recordRenderSpan(owner, render.tag, render.start, render.end)
      }
    }
  }

  /**
   * Chooses the transaction to record the timings kept by [waiting] under, once the lifecycle
   * resumed: the current transaction if it already covers the first composition, otherwise the one
   * that was current at the first composition (i.e., the owner chosen without waiting), as long as
   * it's still live.
   *
   * The current transaction covers the composition when the navigation that made this destination
   * current started its transaction early enough, e.g., at the start of the back navigation during
   * which the destination was first shown. If it doesn't, it most likely belongs to something else
   * that happened meanwhile (e.g., another nav host bound its own transaction), so the transaction
   * current at the first composition is the better owner.
   */
  private fun ownerFor(waiting: WaitingForResume): ISpan? {
    val firstComposition = waiting.composition?.start ?: return null
    return listOfNotNull(Sentry.getCurrentScopes().transaction, waiting.composedUnder.get())
      .firstOrNull { !it.dropsChildSpans && !firstComposition.isBefore(it.startDate) }
  }

  /** Timings kept until [lifecycle] reaches [RESUMED][Lifecycle.State.RESUMED]. */
  private inner class WaitingForResume(
    private val lifecycle: Lifecycle,
    composedUnder: ITransaction?,
  ) : LifecycleEventObserver, Runnable {

    /** The transaction that was current at the first composition. */
    val composedUnder: WeakReference<ITransaction?> = WeakReference(composedUnder)

    var composition: Timing? = null
    var render: Timing? = null
    private var isObserving = false

    fun start() {
      if (!isObserving) {
        isObserving = true
        lifecycle.addObserver(this)
      }
    }

    fun stop() {
      mainHandler.removeCallbacks(this)
      if (isObserving) {
        isObserving = false
        lifecycle.removeObserver(this)
      }
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
      if (event == Lifecycle.Event.ON_RESUME) {
        isObserving = false
        lifecycle.removeObserver(this)
        // Record once the main thread is done with the work that resumed the lifecycle, so that
        // the navigation that made this destination current has bound its transaction.
        mainHandler.post(this)
      }
    }

    override fun run() {
      endWait(this)
    }
  }

  private class Timing(val tag: String, val start: SentryDate, val end: SentryDate)

  private companion object {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
  }
}

/**
 * Creates a [OP_COMPOSITION_SPAN] under the [ownerSpan]'s composition bucket.
 *
 * If the owner doesn't yet have a composition bucket, this method creates one for its own use and
 * for use by other `SentryTraced` composables in the same owner group.
 */
private fun recordCompositionSpan(
  ownerSpan: ISpan,
  tag: String,
  startTimestamp: SentryDate,
  endTimestamp: SentryDate,
) {
  val bucketSpan = BucketSpans.getOrCreateCompositionSpan(ownerSpan, startTimestamp) ?: return

  bucketSpan
    .startChild(
      OP_COMPOSITION_SPAN,
      tag,
      startTimestamp,
      Instrumenter.SENTRY,
      SpanOptions().apply { origin = OP_TRACE_ORIGIN },
    )
    .run { finish(null, endTimestamp) }
}

/**
 * Creates a [OP_RENDER_SPAN] under the [ownerSpan]'s render bucket.
 *
 * If the owner doesn't yet have a render bucket, this method creates one for its own use and for
 * use by other `SentryTraced` composables in the same owner group.
 */
private fun recordRenderSpan(
  ownerSpan: ISpan,
  tag: String,
  startTimestamp: SentryDate,
  endTimestamp: SentryDate,
) {
  val bucketSpan = BucketSpans.getOrCreateRenderSpan(ownerSpan, startTimestamp) ?: return

  bucketSpan
    .startChild(
      OP_RENDER_SPAN,
      tag,
      startTimestamp,
      Instrumenter.SENTRY,
      SpanOptions().apply { origin = OP_TRACE_ORIGIN },
    )
    .run { finish(null, endTimestamp) }
}

/**
 * Returns true if spans parented under the receiver will be dropped (and therefore aren't worth
 * creating in the first place).
 */
private val ISpan.dropsChildSpans: Boolean
  // NoOp spans return false for isFinished, so we check for no-op status directly.
  get() = this.isFinished || this.isNoOp

/**
 * Manages the creation of [OP_COMPOSITION_BUCKET] and [OP_RENDER_BUCKET] spans as owner spans
 * rotate over time. It does so for all [SentryTraced] instances throughout the app process.
 * (Process-wide logic and state lives in the companion object; per-`SentryTraced` state is
 * implemented by the instance properties.)
 *
 * Under the hood this class tracks which bucket spans have been created for which owner span, so it
 * knows when new bucket spans need to be created. But it doesn't own the lifecycle of either and
 * holds only weak references.
 *
 * **Not threadsafe:** Access must be confined to Compose UI-thread callbacks.
 */
private class BucketSpans {

  // Bucket spans must be weakly held because spans keep a reference to their owning transaction. If
  // the owning transaction is the owner span or an ancestor of it, a strong reference here would
  // interfere with cleanup of the corresponding ownerSpanToBucketSpans entry.
  private var compositionBucketSpan: WeakReference<ISpan>? = null
  private var renderBucketSpan: WeakReference<ISpan>? = null

  companion object {

    private val ownerSpanToBucketSpans = WeakHashMap<ISpan, BucketSpans>()

    fun getOrCreateCompositionSpan(ownerSpan: ISpan, startTimestamp: SentryDate): ISpan? =
      getFor(ownerSpan).getOrCreateCompositionSpan(ownerSpan, startTimestamp)

    fun getOrCreateRenderSpan(ownerSpan: ISpan, startTimestamp: SentryDate): ISpan? =
      getFor(ownerSpan).getOrCreateRenderSpan(ownerSpan, startTimestamp)

    private fun getFor(ownerSpan: ISpan): BucketSpans =
      ownerSpanToBucketSpans.getOrPut(ownerSpan) { BucketSpans() }
  }

  private fun getOrCreateCompositionSpan(ownerSpan: ISpan, startTimestamp: SentryDate): ISpan? =
    getOrCreate(
      ownerSpan = ownerSpan,
      startTimestamp = startTimestamp,
      cached = compositionBucketSpan,
      operation = OP_COMPOSITION_BUCKET,
      description = DESCRIPTION_COMPOSITION_BUCKET,
    ) {
      compositionBucketSpan = it
    }

  private fun getOrCreateRenderSpan(ownerSpan: ISpan, startTimestamp: SentryDate): ISpan? =
    getOrCreate(
      ownerSpan = ownerSpan,
      startTimestamp = startTimestamp,
      cached = renderBucketSpan,
      operation = OP_RENDER_BUCKET,
      description = DESCRIPTION_RENDER_BUCKET,
    ) {
      renderBucketSpan = it
    }

  private fun getOrCreate(
    ownerSpan: ISpan,
    startTimestamp: SentryDate,
    cached: WeakReference<ISpan>?,
    operation: String,
    description: String,
    setCached: (WeakReference<ISpan>) -> Unit,
  ): ISpan? {
    cached
      ?.get()
      ?.takeUnless { it.dropsChildSpans }
      ?.let {
        return it
      }

    val bucketSpan =
      ownerSpan.startChild(
        operation,
        description,
        startTimestamp,
        Instrumenter.SENTRY,
        SpanOptions().apply {
          origin = OP_TRACE_ORIGIN
          isTrimStart = true
          isTrimEnd = true
          isIdle = true
        },
      )

    if (bucketSpan.dropsChildSpans) {
      return null
    }
    setCached(WeakReference(bucketSpan))
    return bucketSpan
  }
}
