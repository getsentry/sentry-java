package io.sentry.samples.android.navigation.nav3

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import io.sentry.DataCategory
import io.sentry.Sentry
import io.sentry.SentryOptions
import io.sentry.clientreport.DiscardReason
import io.sentry.protocol.SentryTransaction
import io.sentry.samples.android.SampleBeforeSendTransactionHook
import io.sentry.samples.android.navigation.common.NavigationSampleConfig
import io.sentry.time.EpochClock
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Records what happened during a Nav3 sample session (Activities, Fragments, screens, back presses,
 * and taps and scrolls) and every transaction the SDK sent, so they can be printed as one timeline.
 *
 * Events are recorded from what the sample itself observes, not from SDK breadcrumbs, so a gap in
 * the SDK's output shows up as an event without a transaction, whatever the SDK's options are.
 */
internal object NavigationSessionLog {

  private val lock = Any()
  private val events = ArrayList<SessionEvent>()
  private val transactions = ArrayList<NavigationTransactionTrace>()
  private val notes = ArrayList<SessionNote>()
  private val leaseDecisions = ArrayList<LeaseDecision>()
  private var droppedEvents = 0
  private var droppedTransactions = 0
  private var sessionStartMillis: Long? = null
  private var sessionConfig: SessionConfig? = null
  private var installed = false
  @Volatile private var epochClock: EpochClock? = null

  private val transactionListener: (SentryTransaction, String?) -> Unit = { transaction, dsn ->
    if (isRecording()) {
      addTransaction(transaction.toNavigationTransactionTrace(dsn))
    }
  }

  /**
   * Clears the log and starts recording. Call when the user launches the sample, after
   * [configuration] is applied to the SDK's options.
   */
  fun startSession(application: Application, configuration: NavigationSampleConfig) {
    install(application)
    val now = nowMillis()
    val config = SessionConfig.from(Sentry.getCurrentScopes().options, configuration)
    synchronized(lock) {
      events.clear()
      transactions.clear()
      notes.clear()
      leaseDecisions.clear()
      droppedEvents = 0
      droppedTransactions = 0
      sessionStartMillis = now
      sessionConfig = config
    }
  }

  /**
   * Records that [route] was shown on [host]. [shownBefore] is true if the same screen composition
   * was shown before, so this is a resume rather than a navigation or a new host.
   */
  fun recordScreenShown(route: Nav3Route, host: String, shownBefore: Boolean) {
    val arguments = route.arguments.filterValues { it != null }
    val detail =
      if (arguments.isEmpty()) {
        host
      } else {
        "$host, ${arguments.entries.joinToString { (key, value) -> "$key=$value" }}"
      }
    // A screen also resumes without a navigation: when its Activity returns to the foreground, or
    // after it was paused in place, e.g., by a cancelled back gesture or a ViewPager2 page change.
    val returningActivity = ActivityRecorder.returningActivityName
    if (returningActivity != null) {
      record(
        SessionEventKind.SCREEN_RESUMED,
        subject = route.routeName,
        text = "${route.routeName} ($detail) shown again as $returningActivity returned",
      )
    } else if (shownBefore) {
      record(
        SessionEventKind.SCREEN_RESUMED,
        subject = route.routeName,
        text =
          "${route.routeName} ($detail) shown again without a navigation, e.g., after a " +
            "cancelled back gesture or a page change",
      )
    } else {
      record(
        SessionEventKind.SCREEN,
        subject = route.routeName,
        text = "${route.routeName} ($detail)",
      )
    }
  }

  fun recordBack(host: String, topRoute: Nav3Route?) {
    val from = topRoute?.routeName?.let { "from $it " }.orEmpty()
    record(SessionEventKind.BACK, subject = host, text = "Back pressed ${from}($host)")
  }

  fun render(): String {
    val start: Long
    val eventsSnapshot: List<SessionEvent>
    val transactionsSnapshot: List<NavigationTransactionTrace>
    val notesSnapshot: List<SessionNote>
    val leaseSnapshot: List<LeaseDecision>
    val config: SessionConfig?
    val dropped: Pair<Int, Int>
    synchronized(lock) {
      start = sessionStartMillis ?: return NO_SESSION_MESSAGE
      eventsSnapshot = events.toList()
      transactionsSnapshot = transactions.toList()
      notesSnapshot = notes.toList()
      leaseSnapshot = leaseDecisions.toList()
      config = sessionConfig
      dropped = droppedEvents to droppedTransactions
    }
    return SessionLogRenderer(
        start,
        nowMillis(),
        config,
        eventsSnapshot,
        transactionsSnapshot,
        notesSnapshot,
        leaseSnapshot,
        dropped,
      )
      .render()
  }

  fun copyToClipboard(context: Context) {
    val text = render()
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    try {
      clipboard.setPrimaryClip(ClipData.newPlainText("Nav3 session log", text))
      Toast.makeText(context, "Copied session log to clipboard.", Toast.LENGTH_SHORT).show()
    } catch (e: RuntimeException) {
      // The clipboard is a binder call, which throws when the clip is too large to send.
      dumpToLogcat(text)
      Toast.makeText(
          context,
          "Session log is too large for the clipboard. Dumped it to logcat instead.",
          Toast.LENGTH_LONG,
        )
        .show()
    }
  }

  fun dumpToLogcat(context: Context) {
    dumpToLogcat(render())
    Toast.makeText(context, "Dumped session log to logcat ($LOG_TAG).", Toast.LENGTH_SHORT).show()
  }

  private fun dumpToLogcat(text: String) {
    // Logcat truncates long entries, so log each line separately.
    text.lineSequence().forEach { line -> Log.i(LOG_TAG, line) }
  }

  private fun install(application: Application) {
    synchronized(lock) {
      if (installed) return
      installed = true
    }
    val options = Sentry.getCurrentScopes().options
    epochClock = options.epochClock
    SampleBeforeSendTransactionHook.installIfNeeded(options)
    SampleBeforeSendTransactionHook.addListener(transactionListener)
    options.setLogger(SessionNoteLogger(options.logger))
    val previousOnDiscard = options.onDiscard
    options.onDiscard = SentryOptions.OnDiscardCallback { reason, category, count ->
      // Other reasons, like cache_overflow, are about envelopes after they're sent.
      if (category == DataCategory.Transaction && reason in DISCARD_REASONS_BEFORE_SENDING) {
        recordNote(SessionNoteKind.TRANSACTION_DISCARDED, reason.reason)
      }
      previousOnDiscard?.execute(reason, category, count)
    }
    application.registerActivityLifecycleCallbacks(ActivityRecorder)
  }

  /**
   * Records why a transaction may be missing. Safe to call from any thread, even under SDK locks.
   */
  fun recordNote(kind: SessionNoteKind, subject: String) {
    val now = nowMillis()
    synchronized(lock) {
      if (sessionStartMillis == null) return
      notes.add(SessionNote(now, kind, subject))
      if (notes.size > EVENT_LIMIT) notes.removeAt(0)
    }
  }

  /**
   * Records a line of the SDK's Nav3 lease trace: an event, or, when indented, an outcome of the
   * event before it. Safe to call from any thread, even under SDK locks.
   */
  fun recordLeaseTrace(line: String) {
    val now = nowMillis()
    synchronized(lock) {
      if (sessionStartMillis == null) return
      val last = leaseDecisions.lastOrNull()
      if (line.startsWith(" ") && last != null) {
        leaseDecisions[leaseDecisions.lastIndex] = last.withOutcome(line.trim())
      } else {
        leaseDecisions.add(LeaseDecision(now, line.trim(), emptyList()))
        if (leaseDecisions.size > EVENT_LIMIT) leaseDecisions.removeAt(0)
      }
    }
  }

  internal fun record(
    kind: SessionEventKind,
    subject: String,
    text: String,
    epochMillis: Long = nowMillis(),
  ) {
    synchronized(lock) {
      if (sessionStartMillis == null) return
      events.add(SessionEvent(epochMillis, kind, subject, text))
      if (events.size > EVENT_LIMIT) {
        events.removeAt(0)
        droppedEvents++
      }
    }
  }

  private fun addTransaction(transaction: NavigationTransactionTrace) {
    synchronized(lock) {
      val start = sessionStartMillis ?: return
      // Started before the user launched the sample, e.g., the setup screen's own ui.load.
      if (transaction.startEpochMillis < start) return
      transactions.add(transaction)
      if (transactions.size > TRANSACTION_LIMIT) {
        transactions.removeAt(0)
        droppedTransactions++
      }
    }
  }

  private fun isRecording(): Boolean = synchronized(lock) { sessionStartMillis != null }

  // These instants are compared with the SDK's breadcrumb and transaction timestamps, so they come
  // from the SDK's own wall clock.
  // The clock is read once, so recordNote doesn't call into the SDK from the SDK's logger.
  private fun nowMillis(): Long =
    (epochClock ?: Sentry.getCurrentScopes().options.epochClock).now().epochMillis()
}

internal enum class SessionEventKind(val label: String) {
  ACTIVITY("ACTIVITY"),
  FRAGMENT("FRAGMENT"),
  SCREEN("SCREEN"),
  SCREEN_RESUMED("SCREEN"),
  BACK("BACK"),
  INTERACTION("UI"),
}

// Not a data class: two identical events must stay distinct when transactions are matched to them.
internal class SessionEvent(
  val epochMillis: Long,
  val kind: SessionEventKind,
  /** What a transaction's name is matched against: a class name, route name, or view id. */
  val subject: String,
  val text: String,
)

private object ActivityRecorder : Application.ActivityLifecycleCallbacks {
  private val resumed = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())
  private val mainHandler = Handler(Looper.getMainLooper())

  /**
   * The Activity returning to the foreground, while its resume is dispatched to its screens. Main
   * thread only.
   */
  var returningActivityName: String? = null
    private set

  override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
    val name = activity.javaClass.simpleName
    val restored = if (savedInstanceState != null) " (restored)" else ""
    recordActivity(name, "created", "$name created$restored")
    (activity as? FragmentActivity)
      ?.supportFragmentManager
      ?.registerFragmentLifecycleCallbacks(FragmentRecorder, true)
    // Wrapped here, before the SDK wraps the callback on resume, so the SDK's wrapping and
    // unwrapping on each resume and pause is unaffected.
    activity.window?.let { window ->
      val callback = window.callback
      if (callback != null && callback !is GestureRecordingWindowCallback) {
        window.callback = GestureRecordingWindowCallback(activity, callback)
      }
    }
  }

  override fun onActivityResumed(activity: Activity) {
    // The first resume follows creation, which is already recorded.
    if (!resumed.add(activity)) {
      val name = activity.javaClass.simpleName
      recordActivity(name, "resumed", "$name returned to")
      // Screens resume while this resume is dispatched, before the posted message runs.
      returningActivityName = name
      mainHandler.post { returningActivityName = null }
    }
  }

  override fun onActivityDestroyed(activity: Activity) {
    val name = activity.javaClass.simpleName
    val reason = if (activity.isChangingConfigurations) " (configuration change)" else ""
    recordActivity(name, "destroyed", "$name destroyed$reason")
  }

  private fun recordActivity(name: String, action: String, text: String) {
    NavigationSessionLog.record(SessionEventKind.ACTIVITY, subject = "$name#$action", text = text)
  }

  override fun onActivityStarted(activity: Activity) {}

  override fun onActivityPaused(activity: Activity) {}

  override fun onActivityStopped(activity: Activity) {}

  override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
}

private object FragmentRecorder : FragmentManager.FragmentLifecycleCallbacks() {
  private val resumed = Collections.newSetFromMap(WeakHashMap<Fragment, Boolean>())

  override fun onFragmentCreated(
    fragmentManager: FragmentManager,
    fragment: Fragment,
    savedInstanceState: Bundle?,
  ) {
    record(fragment, "created")
  }

  override fun onFragmentResumed(fragmentManager: FragmentManager, fragment: Fragment) {
    if (!resumed.add(fragment)) {
      record(fragment, "returned to")
    }
  }

  override fun onFragmentDestroyed(fragmentManager: FragmentManager, fragment: Fragment) {
    record(fragment, "destroyed")
  }

  private fun record(fragment: Fragment, action: String) {
    val name = fragment.javaClass.simpleName
    val tag = fragment.tag?.let { " [$it]" }.orEmpty()
    val host = fragment.activity?.javaClass?.simpleName?.let { " in $it" }.orEmpty()
    NavigationSessionLog.record(
      SessionEventKind.FRAGMENT,
      subject = name,
      text = "$name$tag $action$host",
    )
  }
}

/**
 * Prints a session as a timeline, nesting each transaction under the event it was matched to.
 *
 * A transaction is matched by name to the nearest event within [MATCH_WINDOW_MILLIS] of its start,
 * or up to [NAV_RETRY_MATCH_WINDOW_MILLIS] after a screen is shown:
 * - `ui.load` named after an Activity to that Activity's creation;
 * - a transaction named `/Route` to the screen `Route` being shown;
 * - `ui.action.*` named `Activity.view` to an interaction with `view`.
 *
 * Any other transaction is printed at its own start time, flagged as not matched.
 */
private class SessionLogRenderer(
  private val sessionStartMillis: Long,
  private val renderedAtMillis: Long,
  private val config: SessionConfig?,
  private val events: List<SessionEvent>,
  sentTransactions: List<NavigationTransactionTrace>,
  private val notes: List<SessionNote>,
  private val leaseDecisions: List<LeaseDecision>,
  private val dropped: Pair<Int, Int>,
) {

  /** How many times each event id was sent. More than once means the SDK captured it again. */
  private val sendCounts = sentTransactions.groupingBy { it.eventId }.eachCount()
  private val transactions = sentTransactions.distinctBy { it.eventId.ifEmpty { it } }

  fun render(): String {
    val matches = matchTransactions()
    val unmatched = transactions.filter { it !in matches.values.flatten() }
    val missing = explainMissingTransactions(matches)
    val usedNotes = missing.values.flatMap { it.notes }.toSet()
    val unusedNotes = notes.filter { it !in usedNotes }
    val timeline =
      (events.map { TimelineItem(it.epochMillis.toDouble(), event = it) } +
          unmatched.map { TimelineItem(it.startEpochMillis, transaction = it) } +
          unusedNotes.map { TimelineItem(it.epochMillis.toDouble(), note = it) } +
          leaseDecisions.map { TimelineItem(it.epochMillis.toDouble(), lease = it) })
        .sortedBy { it.epochMillis }
    val eventsWithTransactions = matches.keys.size

    return buildString {
      appendLine("Nav3 sample session log")
      appendLine("Started ${formatClock(sessionStartMillis.toDouble())} (device local time)")
      config?.let { appendLine("Launched with ${it.describe()}") }
      appendLine(
        "${events.size} events, $eventsWithTransactions with a transaction · " +
          "${transactions.size} transactions, ${unmatched.size} not matched to an event",
      )
      val duplicates = sendCounts.count { (eventId, count) -> eventId.isNotEmpty() && count > 1 }
      if (duplicates > 0) {
        appendLine("$duplicates transactions were sent more than once with the same event id.")
      }
      if (dropped.first > 0 || dropped.second > 0) {
        appendLine(
          "Dropped the oldest ${dropped.first} events and ${dropped.second} transactions " +
            "to stay within the log's limits.",
        )
      }
      appendLine(
        "Transactions are listed under the event they were matched to by name, within " +
          "${MATCH_WINDOW_MILLIS / 1000}s (a screen's up to ${NAV_RETRY_MATCH_WINDOW_MILLIS / 1000}s " +
          "later, as Nav3 retries a blocked one). Transactions are sent when they finish, so the last " +
          "ones may still be missing.",
      )
      appendLine(
        "Each (no transaction) gives a reason when the setup, the SDK's debug log, or a client " +
          "report explains it, and what was in flight at the time.",
      )
      if (config?.debugLogging == false) {
        appendLine(
          "The SDK's debug log was off, so the log has no Nav3 lease decisions (LEASE). Turn it " +
            "on to see which screen held the lease, and why, around a missing transaction.",
        )
      } else {
        appendLine(
          "LEASE lines are the SDK's Nav3 lease decisions: what the SDK observed, then which " +
            "screen it let publish its screen and nav transaction, and why. A name with #n " +
            "(e.g., Nav3Activity#1) is a nav root; a name without it is an Activity.",
        )
      }
      appendLine()
      timeline.forEachIndexed { index, item ->
        if (index > 0) appendLine()
        val event = item.event
        if (event != null) {
          appendLine(
            "${offset(item.epochMillis)}  ${event.kind.label.padEnd(KIND_WIDTH)}  ${event.text}",
          )
          missing[event]?.let { explanation -> appendMissingTransaction(explanation) }
          matches[event].orEmpty().forEach { appendTransaction(it) }
        } else if (item.transaction != null) {
          appendLine(
            "${offset(item.epochMillis)}  ${"NOT MATCHED".padEnd(KIND_WIDTH)}  " +
              "transaction with no matching event",
          )
          appendTransaction(item.transaction)
        } else if (item.note != null) {
          appendLine(
            "${offset(item.epochMillis)}  ${"SDK".padEnd(KIND_WIDTH)}  ${item.note.describe()}",
          )
        } else if (item.lease != null) {
          appendLine(
            "${offset(item.epochMillis)}  ${"LEASE".padEnd(KIND_WIDTH)}  ${item.lease.event}",
          )
          item.lease.outcomes.forEach { appendLine("$CHILD_INDENT  $it") }
        }
      }
    }
  }

  private fun matchTransactions(): Map<SessionEvent, List<NavigationTransactionTrace>> {
    val matches = LinkedHashMap<SessionEvent, MutableList<NavigationTransactionTrace>>()
    transactions.forEach { transaction ->
      val event =
        events
          .filter { it.matches(transaction) }
          .filter { it.canMatchStartAt(transaction.startEpochMillis) }
          .minByOrNull { abs(it.epochMillis - transaction.startEpochMillis) }
      if (event != null) {
        matches.getOrPut(event) { mutableListOf() }.add(transaction)
      }
    }
    matches.values.forEach { list -> list.sortBy { it.startEpochMillis } }
    return matches
  }

  /**
   * Explains each event that expected a transaction but has none. Events are explained in time
   * order, and each note explains at most one event.
   */
  private fun explainMissingTransactions(
    matches: Map<SessionEvent, List<NavigationTransactionTrace>>,
  ): Map<SessionEvent, MissingTransaction> {
    val used = mutableSetOf<SessionNote>()
    val explanations = LinkedHashMap<SessionEvent, MissingTransaction>()
    events
      .filter { it.mayHaveTransaction() && matches[it].isNullOrEmpty() }
      .sortedBy { it.epochMillis }
      .forEach { event ->
        val reasons = mutableListOf<String>()
        val explainingNotes = mutableListOf<SessionNote>()
        event.configReason()?.let { reasons += it }
        val note = event.nearestNote(used) { it.explains(event) }
        if (note != null) {
          reasons += note.kind.reason
          explainingNotes += note
          if (note.kind == SessionNoteKind.UI_LOAD_CANCELLED_BY_SAMPLE) {
            // The sample's event processor drops the cancelled ui.load, which is reported too.
            event
              .nearestNote(used) { it.isDiscard(DiscardReason.EVENT_PROCESSOR) }
              ?.let { explainingNotes += it }
          }
        } else if (reasons.isEmpty()) {
          event
            .nearestNote(used) { it.kind == SessionNoteKind.TRANSACTION_DISCARDED }
            ?.let {
              reasons += "${it.kind.reason}: ${it.subject} (client report, matched by time only)"
              explainingNotes += it
            }
        }
        // A screen shown again as its Activity returned isn't expected to have one.
        if (reasons.isEmpty() && !event.expectsTransaction()) return@forEach
        used += explainingNotes
        if (reasons.isEmpty()) {
          reasons +=
            if (renderedAtMillis - event.epochMillis < STILL_RUNNING_WINDOW_MILLIS) {
              "reason unknown; it may still be running, as transactions are sent when they finish"
            } else {
              "reason unknown"
            }
        }
        // A blocked transaction was blocked when it was requested, before the event.
        val blockedAt =
          note
            ?.takeIf {
              it.kind == SessionNoteKind.NAV_TRANSACTION_BLOCKED ||
                it.kind == SessionNoteKind.INTERACTION_TRANSACTION_BLOCKED
            }
            ?.epochMillis
        val inFlightAt = blockedAt ?: event.epochMillis
        explanations[event] =
          MissingTransaction(reasons, explainingNotes, inFlightAt(inFlightAt.toDouble()))
      }
    return explanations
  }

  private fun SessionEvent.configReason(): String? {
    val config = config ?: return null
    if (!expectsTransaction()) return null
    if (!config.tracingEnabled) return "tracing is off"
    return when (kind) {
      SessionEventKind.INTERACTION ->
        "user interaction transactions are off (setup screen)"
          .takeUnless {
            config.userInteractionTracing
          }
      SessionEventKind.SCREEN ->
        "navigation transactions are off (setup screen)"
          .takeUnless {
            config.navigationTransactions
          }
      SessionEventKind.ACTIVITY -> "Activity tracing is off".takeUnless { config.activityTracing }
      else -> null
    }
  }

  private fun SessionEvent.nearestNote(
    used: Set<SessionNote>,
    predicate: (SessionNote) -> Boolean,
  ): SessionNote? =
    notes
      .filter { it !in used && it.isNear(this) && predicate(it) }
      .minByOrNull { abs(it.epochMillis - epochMillis) }

  private fun SessionNote.isNear(event: SessionEvent): Boolean {
    val delay = epochMillis - event.epochMillis
    return if (kind == SessionNoteKind.IDLE_TRANSACTION_DROPPED) {
      delay in -MATCH_WINDOW_MILLIS..IDLE_DROP_WINDOW_MILLIS
    } else {
      abs(delay) <= MATCH_WINDOW_MILLIS
    }
  }

  private fun SessionNote.isDiscard(reason: DiscardReason): Boolean =
    kind == SessionNoteKind.TRANSACTION_DISCARDED && subject == reason.reason

  private fun SessionNote.explains(event: SessionEvent): Boolean =
    when (kind) {
      SessionNoteKind.NAV_TRANSACTION_BLOCKED ->
        event.isScreen() && subject.removePrefix("/") == event.subject
      SessionNoteKind.INTERACTION_TRANSACTION_BLOCKED ->
        event.kind == SessionEventKind.INTERACTION && subject == event.subject
      SessionNoteKind.IDLE_TRANSACTION_DROPPED ->
        when (event.kind) {
          SessionEventKind.SCREEN,
          SessionEventKind.SCREEN_RESUMED -> subject == "/${event.subject}"
          SessionEventKind.INTERACTION -> subject.endsWith(".${event.subject}")
          SessionEventKind.ACTIVITY -> "$subject#created" == event.subject
          else -> false
        }
      SessionNoteKind.UI_LOAD_CANCELLED_BY_SAMPLE ->
        event.kind == SessionEventKind.ACTIVITY && "$subject#created" == event.subject
      SessionNoteKind.TRANSACTION_DISCARDED -> false
    }

  /**
   * The sent transactions running at [epochMillis]. An idle transaction's end is trimmed to its
   * last span, so one that stayed bound while idle may not show.
   */
  private fun inFlightAt(epochMillis: Double): List<NavigationTransactionTrace> =
    transactions.filter {
      epochMillis >= it.startEpochMillis && epochMillis <= it.startEpochMillis + it.durationMillis
    }

  private fun StringBuilder.appendMissingTransaction(missing: MissingTransaction) {
    appendLine("$CHILD_INDENT(no transaction)")
    appendLine("$CHILD_INDENT  why: ${missing.reasons.joinToString("; ")}")
    val wasBlocked =
      missing.notes.any {
        it.kind == SessionNoteKind.NAV_TRANSACTION_BLOCKED ||
          it.kind == SessionNoteKind.INTERACTION_TRANSACTION_BLOCKED
      }
    if (wasBlocked && missing.inFlight.isEmpty()) {
      appendLine(
        "$CHILD_INDENT  in flight: no sent transaction; the blocker may be an idle transaction, " +
          "whose end is trimmed to its last span",
      )
    }
    missing.inFlight.forEach { transaction ->
      appendLine(
        "$CHILD_INDENT  in flight: ${transaction.operation} \"${transaction.name}\" · " +
          "${offset(transaction.startEpochMillis).trim()} → " +
          offset(transaction.startEpochMillis + transaction.durationMillis).trim(),
      )
    }
  }

  private fun SessionNote.describe(): String =
    when (kind) {
      SessionNoteKind.NAV_TRANSACTION_BLOCKED ->
        "Nav3 transaction for $subject blocked by another active transaction"
      SessionNoteKind.INTERACTION_TRANSACTION_BLOCKED ->
        "No ui.action transaction for view $subject: another transaction was bound"
      SessionNoteKind.IDLE_TRANSACTION_DROPPED ->
        "Dropped idle transaction $subject: it had no child spans"
      SessionNoteKind.UI_LOAD_CANCELLED_BY_SAMPLE -> "The sample cancelled $subject's ui.load"
      SessionNoteKind.TRANSACTION_DISCARDED -> "Discarded a transaction: $subject (client report)"
    }

  private fun SessionEvent.matches(transaction: NavigationTransactionTrace): Boolean =
    when (kind) {
      SessionEventKind.ACTIVITY ->
        transaction.operation == ACTIVITY_UI_LOAD_OP && subject == "${transaction.name}#created"
      SessionEventKind.SCREEN,
      SessionEventKind.SCREEN_RESUMED -> transaction.name == "/$subject"
      SessionEventKind.INTERACTION ->
        transaction.operation.startsWith(UI_ACTION_OP_PREFIX) &&
          transaction.name.endsWith(".$subject")
      SessionEventKind.FRAGMENT,
      SessionEventKind.BACK -> false
    }

  /**
   * Whether a transaction starting at [startEpochMillis] is close enough to this event. A screen's
   * nav transaction can start late, when Nav3 retries one that an Activity's `ui.load` blocked.
   */
  private fun SessionEvent.canMatchStartAt(startEpochMillis: Double): Boolean {
    val delay = startEpochMillis - epochMillis
    val latest = if (isScreen()) NAV_RETRY_MATCH_WINDOW_MILLIS else MATCH_WINDOW_MILLIS
    return delay >= -MATCH_WINDOW_MILLIS && delay <= latest
  }

  private fun SessionEvent.isScreen(): Boolean =
    kind == SessionEventKind.SCREEN || kind == SessionEventKind.SCREEN_RESUMED

  /** Whether this event can start a transaction, even if it isn't expected to. */
  private fun SessionEvent.mayHaveTransaction(): Boolean =
    expectsTransaction() || kind == SessionEventKind.SCREEN_RESUMED

  /** Whether the absence of a transaction for this event is worth pointing out. */
  private fun SessionEvent.expectsTransaction(): Boolean =
    when (kind) {
      SessionEventKind.ACTIVITY -> subject.endsWith("#created")
      SessionEventKind.SCREEN,
      SessionEventKind.INTERACTION -> true
      SessionEventKind.SCREEN_RESUMED,
      SessionEventKind.FRAGMENT,
      SessionEventKind.BACK -> false
    }

  private fun StringBuilder.appendTransaction(transaction: NavigationTransactionTrace) {
    appendLine(
      "$CHILD_INDENT└ ${transaction.operation} \"${transaction.name}\" · " +
        "${transaction.status ?: "no status"} · ${transaction.durationMillis.formatMillis()} · " +
        "starts ${offset(transaction.startEpochMillis)}" +
        duplicateWarning(transaction),
    )
    val details = "$CHILD_INDENT  "
    appendLine("${details}tab ${transaction.tab} · host ${transaction.activity}")
    appendLine("${details}event ${transaction.eventId} · trace ${transaction.traceId}")
    transaction.sentryUrl?.let { appendLine("$details$it") }
    appendSpans(transaction.spans, "$details  ")
  }

  private fun duplicateWarning(transaction: NavigationTransactionTrace): String {
    val count = sendCounts[transaction.eventId] ?: 1
    return if (transaction.eventId.isNotEmpty() && count > 1) {
      " · SENT $count TIMES WITH THE SAME EVENT ID"
    } else {
      ""
    }
  }

  private fun StringBuilder.appendSpans(spans: List<NavigationTraceSpan>, indent: String) {
    spans.forEachIndexed { index, span ->
      val isLast = index == spans.lastIndex
      val status = span.status?.let { " · $it" }.orEmpty()
      appendLine(
        "$indent${if (isLast) "└─ " else "├─ "}${span.operation} — " +
          "${span.description ?: "(no description)"} · " +
          "+${span.startOffsetMillis.formatMillis()} · ${span.durationMillis.formatMillis()}$status",
      )
      appendSpans(span.children, indent + if (isLast) "   " else "│  ")
    }
  }

  private fun offset(epochMillis: Double): String =
    String.format(Locale.ROOT, "%+.3fs", (epochMillis - sessionStartMillis) / 1_000.0)
      .padStart(OFFSET_WIDTH)

  private fun formatClock(epochMillis: Double): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date(epochMillis.toLong()))

  private fun Double.formatMillis(): String = String.format(Locale.ROOT, "%.1fms", this)

  private class TimelineItem(
    val epochMillis: Double,
    val event: SessionEvent? = null,
    val transaction: NavigationTransactionTrace? = null,
    val note: SessionNote? = null,
    val lease: LeaseDecision? = null,
  )

  private class MissingTransaction(
    val reasons: List<String>,
    /** The notes behind the reasons, so they aren't printed again on their own. */
    val notes: List<SessionNote>,
    val inFlight: List<NavigationTransactionTrace>,
  )

  private companion object {
    const val OFFSET_WIDTH = 10
    const val KIND_WIDTH = 11
    val CHILD_INDENT = " ".repeat(OFFSET_WIDTH + 2 + KIND_WIDTH + 2)
  }
}

private val DISCARD_REASONS_BEFORE_SENDING =
  setOf(
    DiscardReason.SAMPLE_RATE,
    DiscardReason.BEFORE_SEND,
    DiscardReason.EVENT_PROCESSOR,
    DiscardReason.BACKPRESSURE,
    DiscardReason.CALLBACK_ERROR,
  )

/** How long after a navigation its idle transaction can be dropped: up to the 30s deadline. */
private const val IDLE_DROP_WINDOW_MILLIS = 35_000L

/** How long an event's transaction can still be running: up to the 30s deadline. */
private const val STILL_RUNNING_WINDOW_MILLIS = 30_000L
private const val LOG_TAG = "Nav3SessionLog"
private const val EVENT_LIMIT = 5_000
private const val TRANSACTION_LIMIT = 1_000
private const val MATCH_WINDOW_MILLIS = 5_000L

/** Nav3 retries a nav transaction blocked by `ui.load` for up to 10s, plus a margin. */
private const val NAV_RETRY_MATCH_WINDOW_MILLIS = 12_000L
private const val UI_ACTION_OP_PREFIX = "ui.action"
private const val NO_SESSION_MESSAGE =
  "No Nav3 session has been recorded. Launch the sample from the Nav3 setup screen to start one."
