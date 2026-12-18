# `io.sentry.compose.navigation3.internal.lifecycle`

Package contains code for coordinating multiple `SentryNavEffect`s and their access to a shared `IScope`, so that overlapping effects (e.g.,
during Activity or Fragment transitions) don't clobber one another's screen names, nav context, or nav transactions.

This package is meant to encapsulate knowledge about the possibility of multiple `SentryNavEffect`s and the shared mutable state issues it
raises. Addressing those concerns is complicated. Confining them here makes them easier to reason about and easier to swap for alternative
implementations should we someday need to.

## Dependencies

This package may ***not*** depend on any other `io.sentry.compose.navigation3` package, Compose, or
`androidx.navigation3`. It may use Android framework and AndroidX Lifecycle APIs directly.

## Limitations

Support for multiple `SentryNavEffect`s is restricted to the scenarios documented in the
[Navigation for Android docs](https://docs.sentry.io/platforms/android/integrations/navigation/#supported-setups).

Concretely, a host app can safely use more than one `SentryNavEffect` only if:

1. each `SentryNavEffect` is called in the same composable as the `NavDisplay` it observes;
2. no `SentryNavEffect` is called from inside a `NavDisplay`, e.g., from a nav entry, scene, or entry decorator†;
3. each Activity or Fragment calls at most one `SentryNavEffect` from its own content (sibling Fragments may each have their own effect, but
   not alongside one in the Activity hosting them); and
4. the user can interact with only one of those Activities or Fragments at a time.

> † Meant to ensure each effect's `LocalLifecycleOwner` is an Activity or a Fragment and not a `NavDisplay`-provided owner. `NavDisplay`
provides its own `LocalLifecycleOwner` to the entries and scenes it renders. That owner drops to STARTED state during transitions and while
overlays are shown. An effect called inside a `NavDisplay` would therefore (wrongly) look to
`NavRootPublisher` like a nav root that pauses and resumes as navigation animates, rather than as its Activity or Fragment does.

## Policy: whose nav state is published

A nav root's "nav state" is its screen name, nav context, and nav transaction. At most one nav root's nav state is in the shared `IScope` at
a time, i.e., is "published". The others keep theirs to themselves until it's their turn (see `StagedNavState`). See the `NavRootInfo` KDoc for a
definition of "nav root".

The policy is to publish the nav root the user is on. Three classes implement it:

- `NavEventSource` turns Activity callbacks, nav root lifecycle events, and what `NavScopes` reports into plain `NavEvent`s, filling in
  callbacks Android didn't send, and hands each one to `NavRootSelector`.
- `NavRootSelector` interprets each event into facts about the host app's Activities and nav roots (what's resumed, and in which order the
  user got there), and selects the nav root the user is on from them: `selectedRoot`. It has no Android types, and recording decides
  nothing, so `selectedRoot` is the only place to look for the policy. It passes each event on to `NavRootPublisher` with `selectedRoot`.
- `NavRootPublisher` makes the scope hold the nav state of `selectedRoot`: it unpublishes the old nav root's and publishes the new one's.
- `NavActivityWatcher` hides how Activity callbacks differ by API level.

The user is taken to be on:

1. **the selected Activity**, i.e., the one resumed last, or one created since if none is resumed anymore. It stays selected while it's
   paused, e.g., while the app is in the background, until another one is created or resumed; and
2. **in that Activity, the nav root they arrived at last**, where one in a dialog window outranks the others. They arrive at a nav root on
   its first back stack update, or when it resumes if it isn't resumed while its Activity is, e.g., a preloaded ViewPager2 page. They leave
   it when it pauses while its Activity stays resumed, e.g., when they swipe to another page.

If the selected Activity has no such nav root, nothing is published. Content without a `SentryNavEffect` needs no handling of its own: an
Activity without one that opens over a nav root is simply the selected Activity, and a nav root that pauses as the user swipes to a page
without one was left. Unpublishing a nav root leaves its nav transaction unbound but running until the user returns to it.

Several Activities can be resumed at once, e.g., in split screen on recent Android versions. Then the selected one is the last to have
resumed or to have shown the user a new nav root. If it has no nav root to publish, that of another resumed Activity is published instead,
since the user may still be on that one.

### A fundamental tradeoff

While nav roots overlap (e.g., during an Activity transition), the nav transaction and scoped nav data can reflect **_either_**:

1. the outgoing nav root that's still visible, or
2. the incoming nav root that may crash before it becomes visible,

but not both. We opt for (2) so that the incoming destination populates crash context and any work performed is associated with it – the idea
being that start-up logic is more likely to cause a crash or produce interesting spans than an outgoing destination's steady state. As a
consequence, spans produced by the outgoing nav root may appear as if they were produced by the incoming nav root (or vice versa, were our
policy reversed).

When the incoming nav root is an Activity, there's a gap before (2) as well: from the incoming Activity's creation until its first back
stack update, the scope reflects neither nav root. The incoming Activity is selected from the moment it's created, but its effect only
attaches once its window does, after it resumes. Meanwhile, errors carry no nav data, and spans attach to the incoming Activity's `ui.load`
transaction if it's bound, or to no transaction. The incoming Activity is what's running in that gap, so this is consistent with (2), and
it's what lets the Activity's `ui.load` transaction bind on API 29+.

### Example: an Activity opens over another, then closes

Both Activities have a `SentryNavEffect`.

| Event                                             | Selected Activity | Published | What happens to the scope                                                                                                                                              |
|---------------------------------------------------|-------------------|-----------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| A resumes and applies its first back stack update | A                 | A         | A's nav data is set, and A's nav transaction is started and bound                                                                                                      |
| A pauses                                          | A                 | A         | Nothing                                                                                                                                                                |
| B is created                                      | B                 | –         | A's nav data is cleared, and its nav transaction is unbound but keeps running. B's `ui.load` transaction can bind (API 29+)                                            |
| B resumes and applies its first back stack update | B                 | B         | B's nav data is set. B's nav transaction is started and bound, unless B's `ui.load` transaction holds the slot                                                         |
| A stops                                           | B                 | B         | Nothing                                                                                                                                                                |
| B pauses                                          | B                 | B         | Nothing                                                                                                                                                                |
| A resumes                                         | A                 | A         | B's nav data is cleared, and its nav transaction is unbound. A's nav data is set again, and [its nav transaction is bound again or replaced](#returning-to-a-nav-root) |
| B is destroyed                                    | A                 | A         | B's nav transaction is finished if it's still running. If B's `ui.load` transaction kept A's from being bound, A tries once more                                       |

When B is a Fragment in A's Activity instead, e.g., a dialog over A, the selected Activity stays the same, so there's no gap: B is
published in place of A on its first back stack update, and A in place of B as soon as B pauses or leaves.

### When the incoming nav root leaves early

Only a nav root of the selected Activity is published, or of another Activity that's still resumed. So if B's effect leaves while B's
Activity is still selected, nothing is published until A's Activity resumes, even though A may still be visible.

We accept that gap because B's Activity is what's running in it, as in the gap before B's first back stack update. Errors in the gap carry
no nav data, rather than A's, and closing it would take a special case for an Activity that isn't selected.

### Limitations

- Content that covers a nav root without pausing it isn't detected unless it has a `SentryNavEffect` itself, e.g., a bottom sheet, a Compose
  dialog, or a `DialogFragment` without one. The nav root beneath stays published.
- When several Activities are resumed at once, the user moving between them isn't noticed, since that neither pauses nor resumes them.
- If a nav root's Activity is unknown, the nav root's own lifecycle stands in for its Activity's. If its Activity isn't a `LifecycleOwner`,
  only the Activity's callbacks say when it pauses.
- Without a scope (e.g., while the SDK is closed), events are still recorded, but what's published stays as it is. The next event with a
  scope catches up.

## `ui.load` transactions

`ActivityLifecycleIntegration` binds an Activity's `ui.load` transaction when the Activity is created, if the scope's transaction slot is
free, and nav transactions compete with it for that slot.

**Limitation (below API 29)**: An Activity created over a published nav root doesn't get its `ui.load` transaction bound to the scope.
There's no `onActivityPreCreated` below API 29, so the nav root is unpublished only after `ActivityLifecycleIntegration` has tried to bind
the Activity's `ui.load` transaction and found the nav root's nav transaction in the slot. The integration doesn't try again, so its
`ui.load` transaction stays unbound. Unpublishing the nav root still keeps the Activity's errors and spans from being attributed to it:
spans the Activity produces attach to no transaction until one is bound (e.g., the nav transaction for the first destination of the
Activity's own `SentryNavEffect`, if it has one). Closing this gap would take a change to `ActivityLifecycleIntegration` that affects every
app, so it's deliberately left open.

As a result, an Activity with its own `SentryNavEffect` gets a different transaction bound for its spans depending on the API level. On
API 29+, its `ui.load` transaction is bound, and its first destination's nav transaction isn't started because the slot is taken. Below
API 29, when another nav root's nav transaction held the slot as the Activity was created, its first destination's nav transaction is bound
instead. Either way, `ActivityLifecycleIntegration` still sends the `ui.load` transaction, including its TTID and TTFD spans. Only the
parent of auto-instrumented spans (e.g., HTTP or database spans) differs.

## Returning to a nav root

A nav root is "returned to" when it's published at any time other than on its first back stack update, e.g., when the Activity covering it
closes, or when the user swipes back to its ViewPager2 page. Spans produced on return (e.g., by work the nav root resumes) need a nav
transaction to attach to:

- if the nav root's nav transaction is still active, that transaction is bound again, which keeps the spans with the transaction that
  already holds the destination's earlier spans; and

- if the nav root's nav transaction is finished (e.g., it timed out while another nav root was published, or it never started because another
  transaction held the scope's transaction slot), a new nav transaction is started for the current destination.

Either way, the transaction is bound only if the scope's transaction slot is free (see `StagedNavTransaction`). Rebinding and starting both
happen when the nav root publishes its nav state (`IStagedNavState.publishTo`), so the publisher needn't tell a return from a first
publication: on its first back stack update, a nav root has no destination to start a transaction for yet.

When the user returns by closing an Activity, that Activity's `ui.load` transaction may still be running and hold the slot. It normally
leaves the slot when the closed Activity is destroyed, which happens after the nav root has resumed. If the Activity is destroyed within
`UI_LOAD_RETRY_WINDOW_SECONDS` of the blocked attempt, binding the nav root's transaction is retried once (see
`NavRootPublisher.retryNavTransactionAfter`). Otherwise, the nav root goes without a bound nav transaction until its next navigation
or return.

Only the published nav root is asked to retry when an Activity is destroyed. Its staged nav state checks whether the blocked `ui.load` has
left the slot and whether the retry window is still open. A nav root that's unpublished forgets the blocked attempt.

The retry has three gaps:

- A `ui.action` transaction started by the gesture that caused the return (e.g., a ViewPager2 swipe or an in-app back button) can block the
  nav transaction. Only Activity `ui.load` transactions trigger this retry.
- Spans produced between the nav root's resume and the closed Activity's destruction may attach to the closed Activity's `ui.load`.
- An Activity left without being destroyed (e.g., when another Activity is reordered to the front) triggers no retry.

Unbinding a finishing Activity's `ui.load` when it pauses would close the last two gaps, but would change `ActivityLifecycleIntegration`
for every app. Giving navigation priority over `ui.action` is an SDK-wide scope-slot policy decision shared with other integrations.

A nav root that's destroyed and recreated (e.g., on a configuration change) isn't returned to: it registers anew and gets a transaction on
its first back stack update. See [#6454](https://github.com/getsentry/sentry-java/issues/6454).

Bringing the app back to the foreground isn't a return either: the selected Activity stays selected while the app is in the background, so
its nav root stays published and starts no new nav transaction when it resumes. This matches the rest of the SDK, which starts no transaction
when an existing Activity comes back to the foreground.

## Android ordering assumptions

`NavRootSelector` records facts in whatever order they arrive, so most orders don't matter. Besides the callback ordering
`NavActivityWatcher` relies on, we rely on the following, which Android doesn't document but AOSP and androidx have historically upheld:

- An Activity pauses before its Fragments do when it's covered or goes to the background. That's how a Fragment that pauses along with its
  Activity, which the user is still on, is told from one the user has left. androidx's `ReportFragment` and `FragmentActivity` ensure this,
  not the platform.

- A visible Activity that finishes is destroyed once the Activity that replaces it reports idle, or when the system's idle timeout fires
  (see `UI_LOAD_RETRY_WINDOW_SECONDS`).

An Activity's `onActivityResumed` callbacks run before its `Lifecycle` dispatches `ON_RESUME`, and its `onActivityPaused` callbacks after
`ON_PAUSE`. The tests follow that order too, but the policy gives the same result either way.

Going forward, if an order changes, nav data may be attributed to the wrong nav root, or a nav transaction may go unbound, but nothing would
throw.

## Decision log

`NavRootSelector` and `NavRootPublisher` log each event in a `NavRootDecisionLog`. By default, `DefaultNavRootDecisionLog` logs each line at
DEBUG level through the SDK's logger, so the log is in logcat whenever the SDK's `debug` option is on. The `NavRootDecisionLog` KDoc says
what may be logged in it:

```
Nav3 root: HomeActivity#1 paused; selected: HomeActivity#1 in HomeActivity
Nav3 root: HomeActivity paused; selected: HomeActivity#1 in HomeActivity
Nav3 root: DetailActivity created; selected: no nav root in DetailActivity
Nav3 root:   unpublish HomeActivity#1
```

An unindented line is an event the selector saw, followed by the nav root the user is taken to be on after it and that nav root's
Activity. An event that changes nothing has one too, so the log shows what the policy made of every event. A name with `#n` is a nav root,
named after its `LifecycleOwner`'s class and numbered in registration order, so a recreated Activity's nav root shows up as, e.g.,
`HomeActivity#2`. A name without `#n` is an Activity.

The indented lines below it are what the publisher did about it:

- `publish A` and `unpublish A`: a nav root's nav state is published to or unpublished from the scope.
- `retry the nav transaction of A if the ui.load of B blocked it`: Activity B was destroyed, so A is asked to
  [try again](#returning-to-a-nav-root).

If the selected nav root isn't the published one, there was no scope to publish it to.

`NavEventSource` ignores what logging throws, since the log calls the host app's logger.

### Golden tests

`NavRootPublisherGoldenTest` runs whole scenarios (an Activity opening over another, ViewPager2 swipes, a dialog over a Fragment, and
others) against the publisher and checks their transcripts against the golden files in
`src/test/resources/nav-root-publisher-golden-transcripts`. A change to the policy fails these tests with a diff of what it changes. If the
change is intended, regenerate the golden files and review their diff as part of the change:

```
./gradlew :sentry-android-navigation3:testReleaseUnitTest --tests="*NavRootPublisherGoldenTest*" -Pnav3.updateGoldens
```

When renaming or deleting a scenario, delete its golden file too: `NavRootPublisherGoldenFilesTest` fails on a golden file without a
scenario.

A transcript nests each step's results under it: `▶` marks a step the scenario takes, `saw` marks what the publisher saw in response, what
it did is nested under that, and `=` marks whose nav state is published whenever that changes:

```
▶ Android resumes HomeActivity
    saw HomeActivity resumed; selected: HomeActivity#1 in HomeActivity
      unpublish DetailActivity#1
      publish HomeActivity#1
    saw HomeActivity#1 resumed; selected: HomeActivity#1 in HomeActivity
    = published: HomeActivity#1
```

Each scenario runs below API 29 and on API 29+, whose Activity callbacks differ (see `NavActivityWatcher`). A golden file holds one
transcript when both agree, or one per API level when they don't.

Each scenario spells out the order of its lifecycle events by hand, so a passing golden test only shows that the policy handles that order.
See [TESTING.md](TESTING.md) for why that order needs checking against a device, and how.
