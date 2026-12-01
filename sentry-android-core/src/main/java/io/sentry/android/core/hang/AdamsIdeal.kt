package io.sentry.android.core.hang

import io.sentry.time.Timestamp


/**
 * This file contains a proposed example architecture for sentry-java integrations. It's
 * only a sketch, but it gives a good enough sense of how we might evolve our approach
 * to writing sentry-java features.
 *
 * Note that there are two types of "integration" in sentry-java:
 *
 *  1. detector integrations (e.g., AnrIntegration, SessionReplayIntegration, etc.)
 *  2. instrumentation integrations (e.g, SQlite, OkHttp, Nav3)
 *
 * This example deals with (1), and only does so in Kotlin. But a lot of the principles
 * covered can be applied to both types.
 *
 * Two major design emphases:
 *
 *   A) domain components that are reusable because they're (reasonably) configurable
 *   and have a timeless API; and
 *
 *   B) combining those components in ways that make the "algorithm" of what we're
 *   doing obvious.
 *
 * Goals:
 *
 * Design an SDK / integration architecture that:
 *
 *  - is easy for humans to follow and hard for clankers to mess up. Think color-by-number
 *    with obvious slots for LLMs to fill in.
 *
 *  - leaves reusable components in its wake. Our last feature should make our next feature
 *    easier, faster, and closer to "right" on the first prompt.
 *
 *  - is extensible. Seams should be available where we need them (on average).
 *
 *  - believes in information hiding. There are no greater virtues in the age of clanker code
 *    than encapsulation, narrow / timeless API boundaries, and low-coupling architectures.
 *    Info hiding ftw!
 *
 *  - uses the type system. Types are awesome – let's use them! State smeared across classes
 *    and managed via `if` statements doesn't have to be the way.
 *
 *  - preserves local reasoning at all (feasible) costs. There is no greater gift to future us
 *    than local reasoning. We shouldn't trade it away unless we absolutely have to. (IScopes,
 *    locks that can only be used correctly if their holders know about each other, references
 *    to an abstraction's context of use, and other cardinal sins should hard to commit.)
 *
 *  - makes our day-to-day feature development easy by sequestering our hard problems and
 *    solving them once. (React-esque coding disciplines for the win!) In general, the harder
 *    a problem is to get right, the more we should be willing to pay to sequester it...and
 *    free the rest of our development from having to care. Global state and other
 *    destroyers of local reasoning are exactly these sorts of problems.
 *
 * Rules of thumb:
 *
 *  - Making components reusable (while avoiding overdoing it) is often a matter of slightly
 *    generalizing a component's API past what its first context of use immediately requires
 *    so that it becomes a clearer version of itself. E.g., a HangDetector in the
 *    implementation below with configurable parameters that represent concepts natural to it,
 *    rather than a bunch of ad hoc logic woven into an AnrIntegration (or an extracted class
 *    whose API reflects all the quirks of where it was first used).
 *
 *  - The paradox of component reuse: Making components reusable is ***not*** about trying to
 *    guess how the next user will use a component, or about eagerly creating extension points
 *    to account for those possible uses. It's mostly the opposite in fact, ie, it's a matter of
 *    slimming components down by narrowing their API and simplifying what remains.
 *    The narrower and more timeless/essential/parsimonious a component's API is, the less it
 *    cares about how it's used...and so the more available it is for unexpected future use.
 *    Hooray!
 *
 *  - We'll probably only reuse top-level components, where "top-level" is relative to the
 *    Integration or API that originally motivated their creation. Eg, we have a relatively
 *    good chance of reusing HangReporter from the example below, but a less good chance of
 *    reusing abstractions inside HangReporter. (Exceptions exist of course, eg, common
 *    utilities, etc.)
 *
 *  - Designing for components + the "obvious algorithms" that compose them is a recursive
 *    practice. It bottoms out at the point where the component is small enough and/or
 *    clanker code is good enough that we don't care about the choices our clanker makes.
 */
// In general, integrations should have their shared dependencies injected in
// the narrowest form possible. In particular, they should be ignorant of our
// god classes, including SentryOptions, SentryAndroidOptions, and (if possible!)
// IScopes.
class MyIntegration(private val sink: EventSink) {

  // Note: anything that needs to be shared among integrations can be hoisted +
  // injected into each integration's constructor.

  // The basic pattern: i) separate gathering data from interpreting that data; and
  // ii) keep both clear of infra concerns like, persistence, transport, and threading.
  // Item (i) makes it easier to release MVPs and improve them over time b/c
  // interpretation can be improved by adding new data sources. Item (ii) lets us
  // isolate most of sentry-java's hardest problems and solve them once, rather than
  // requiring every integration / component / etc. to re-solve them piecemeal.

  // Data sources. New sources can be added going forward to improve the performance
  // of the data interpreter (see below).
  val mainThreadHangReporter = HangReporter(
    // Sane config options (ie, not overly focused on the current integration's needs
    // and not over-engineered) help keep our components reusable.
    config = HangReporterConfig(
      forThread = Main,
      duration = ...,
      interval = ...,
      // etc.
      )
  )
  val anrWarningReporter = AnrWarningReporter()

  val recorderConfig = AppHangRecorderConfig(
    dataSources = listOf(mainThreadHangReporter, anrWarningReporter),
    // etc.
  )

  // A domain-specific data source aggregator (usually specific to an integration, though
  // some will be shared; a given integration can use any number of data source aggregators,
  // including none, depending on what level of granularity makes sense w/r/t reuse and
  // coherence):
  // AppHangRecorder knows about our app hang data sources. It coordinates the retrieval
  // of their data, bundles that data up, and exposes it to clients (eg, integrations) for
  // immediate consumption, persistence to disk, or both. Data source aggregator APIs can
  // be synchronous or async, depending on the characteristics of the data they provide.
  val recorder = AppHangRecorder(recorderConfig)

  // AppHangRepository knows about the subset of AppHangRecorder outputs we keep in memory
  // and/or save to disk ("info bundles"). It also knows whether a given info bundle has
  // been processed or not. An important role of repositories is to be an integration-specific
  // projection of broader data sets collected and used throughout the SDK.
  val repository = AppHangRepository()

  // The AppHangInterpreter consumes an info bundle and returns an interpretation of its
  // significance (eg, recovered app hang, non-fatal ANR, fatal ANR, etc.). Like data source
  // aggregators, interpreters will usually be integration-specific.
  val interpreter = AppHangInterpreter()


    fun onStart() {
        // Integrations are responsible for their threading policy (though perhaps they delegate the
        // implementation to another component that solves it once??). That frees data aggregators, data sources,
        // and interpreters from having to worry about locking, thread confinement, etc. Threading policies
        // are a pain to get right and are even more painful to coordinate over time, which can make component
        // reuse harder than it has to be. (TBD how feasible this is, performance-wise.)
        confineToThread {

            // 1. Listen for and respond to hangs in the current process.
            recorder.start() { (record: HangRecord) ->
                when (record.status) {
                    Ongoing -> repository.save(record)
                    Recovered -> {
                        // (Note that this event type is inconsistent with (2) below, but it gives us a
                        // sense of the "obvious algorithmic" approach.)
                        val event = record.toSentryEvent(type = RecoveredHang)
                        sink.send(event)

                        // Whether this actually deletes data or just unregisters this integration's
                        // interest in (and ability to access) it depends on whether other integrations
                        // care about the underlying info. Individual integrations should be blissfully
                        // ignorant of those concerns.
                        repository.delete(record)
                    }
                }
            }

            // 2. Report any app hangs encountered by the previous process.
            for (val unprocessed: HangInfo in repository.unprocessedHangInfo()) {
                val result = interpreter.interpret(unprocessed)

                when (result) {
                    is AppHang -> sink.send(result.toSentryEvent(type = AppHang))
                    is NonTerminalAnr -> sink.send(result.toSentryEvent(type = NonTerminalAnr))
                    is TerminalAnr -> sink.send(result.toSentryEvent(type = TerminalAnr))
                    is None -> logNonEvent(result)
                }

                repository.delete(unprocessed)
            }
        }
    }

  fun onStop() {
    confineToThread { recorder.stop() }
  }
}

data class HangRecord(
  val start: Timestamp,
  val end: Timestamp?,
  // etc.
)

// Note that HangInfo is more than just a HangRecord. The AppHangRecorder
// produces HangRecords, but HangInfo combines data from all of our data
// sources, including potentially data sources requested / populated by
// other integrations.
data class HangInfo(
  val record: HangRecord,
  val anrWarning: AnrWarning,
  val exitInfo: ApplicationExitInfo?
  // etc.
)

/**
 * Pro and contra
 *
 * PROS
 *
 * I think the architecture above does a number of things well:
 *
 *  - Lets LLMs largely color-by-number by providing them with a strongly patterned approach
 *    to writing features.
 *
 *  - Greatly increases the odds that our feature development will create reusable components
 *    as a side effect...which should speed up future feature development!
 *
 *  - Supports releasing features early and evolving them incrementally.
 *
 *  - Makes it easy for humans to understand what's going on (and later change things) by
 *    encouraging LLMs to generate code that makes each component's "algorithm" obvious.
 *
 *  - Creates a programming model that lets us isolate and solve hard problems once – and
 *    then ignore them during our day-to-day feature work!
 *
 * CONS
 *
 * Three big challenges raised by my approach (but only when integrations need to share
 * component instances):
 *
 *   1) reconciling integrations' different config preferences for a shared component
 *   instance;
 *
 *   2) providing each integration with just the output it needs from that component; and
 *
 *   3) preventing integrations from clobbering one another's requested data when a given
 *   integration no longer needs it but others still do (there are both correctness and
 *   efficiency concerns at play here).
 *
 * Rough draft solutions (just to give us a sense of the sort of work required):
 *
 *   Item (1) could presumably be handled by allowing integrations to inject their configs
 *   via an `init(config)`-  or `subscribe(config)`-esque method on the shared component.
 *   The configs would need to be additive / non-conflicting, or else we'd have to have
 *   predictable rules for conflict resolution. Under the hood, the component could
 *   implement the superset of all configs.
 *
 *   Item (2) could be handled by, eg, using a sealed class for the provided configs + having
 *   the component map sealed classes to output types. Or by having the component return a
 *   map or other keyed object, where integrations know their own keys. Etc.
 *
 *   We could address item (3) via a sort of "version control" system that's hidden from
 *   integrations' / components' view. Components register their interest in data, as well as
 *   their lack of continued interest (whether explicitly or implicitly), and the API responds
 *   accordingly.
 *
 *   Note: (1) - (3) are irrelevant in situations where integrations can create their own
 *   instance of a component, but that won't always be the case.
 *
 *   Also note: (1) - (3) wouldn't have to be tackled right away, and everything about the
 *   approach here could be adopted gradually and provide immediate wins.
 */
