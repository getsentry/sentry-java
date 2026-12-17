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

## Publishing

***⚠️ Note: This section and the sections that follow are for the benefit of LLMs so that they understand the policies this package
implements in detail. Humans will likely be better served by looking at the source code and its (helpful) KDocs. `NavScopes` and
`NavEventSource` are the natural entry points. ⚠️***

A nav root is an Activity or Fragment whose content calls a `SentryNavEffect` (see `NavRootInfo`). A nav root's "nav state" is its nav data
(screen name and nav context) and its nav transaction. At most one nav root can have its nav state published to the globally shared `IScope`
("the scope"). All other roots must stage their nav state until they're published.

Our policy is to publish data for the nav root the user is on, as defined by `NavRootSelector.selectedRoot`. The selector first selects the
Activity the user is taken to be in, the "selected Activity". The selected Activity stays selected while it's paused, e.g., while the app is
in the background, until another Activity is created or resumed. The `NavEventSource` KDoc describes how events flow from Android to the
scope.

Publishing a nav root sets its nav data in the scope. If the scope's "transaction slot", which holds its one bound transaction, is free,
publishing also binds the nav root's nav transaction, or starts one for the nav root's current destination. Unpublishing clears the nav data
and unbinds the nav transaction without finishing it, so that the transaction can be bound again if the user
[returns to the nav root](#returning-to-a-nav-root) before it finishes.

### Which overlapping nav root is published

While nav roots overlap, e.g., during an Activity transition, the nav state in the scope can reflect **_either_**:

1. the outgoing nav root, which is still visible, or
2. the incoming nav root, which may crash before it becomes visible,

but not both. We choose (2), so that errors and spans carry the incoming destination's nav state: its start-up work is more likely to crash
or produce interesting spans than the outgoing destination's steady state. As a result, spans produced by the outgoing nav root may be
attributed to the incoming one (or vice versa, were the policy reversed).

When the incoming nav root is an Activity, the scope reflects neither nav root from the Activity's creation until its first back stack
update. The incoming Activity is selected as soon as it's created, but its `SentryNavEffect` attaches only once the Activity's window does,
after the Activity resumes. Until then, errors carry no nav data, and spans attach to the incoming Activity's `ui.load` transaction if it's
bound, or else to no transaction. The incoming Activity is what's running in this gap, so the gap is consistent with (2). The empty
transaction slot is also what lets the Activity's `ui.load` transaction bind on API 29+.

The golden transcript `activity-over-activity.txt` shows this sequence event by event (see
[Golden tests](TESTING.md#golden-tests) in TESTING.md).

### When the incoming nav root leaves early

Suppose that nav root B, in an Activity of its own, opens over nav root A. Only a nav root of the selected Activity, or of another resumed
Activity, can be published. So if B's `SentryNavEffect` leaves the composition while B's Activity is still selected, nothing will be
published until A's Activity resumes, even though A may still be visible.

We accept this gap for the same reason as the gap before B's first back stack update: B's Activity is what's running then. Errors in the gap
carry no nav data rather than A's. Closing the gap would take a special case for an Activity that isn't selected.

The golden transcript `incoming-activity-leaves-before-outgoing-stops.txt` shows this sequence.

### Limitations of the policy

- Content that covers a nav root without pausing it, e.g., a bottom sheet, a Compose dialog, or a `DialogFragment`, isn't detected unless it
  has its own `SentryNavEffect`. The nav root beneath stays published.
- When several Activities are resumed at once, e.g., in split screen, the user moving between them isn't detected, because moving neither
  pauses nor resumes them.
- If a nav root's Activity is unknown, the nav root's lifecycle stands in for the Activity's lifecycle. If a known Activity isn't a
  `LifecycleOwner`, only its lifecycle callbacks say when it pauses.
- Without a scope, e.g., before `Sentry.init` or after `Sentry.close`, the selector still records events, but what's published won't change
  until the first event after a scope is available again.

## `ui.load` transactions

`ActivityLifecycleIntegration` binds an Activity's `ui.load` transaction when the Activity is created, if the transaction slot is free. Nav
transactions compete with `ui.load` transactions for that slot.

### Limitation below API 29

An Activity created over a published nav root won't have its `ui.load` transaction bound. Without `onActivityPreCreated`, the nav root is
unpublished only in `onActivityCreated`. By the time it's unpublished, `ActivityLifecycleIntegration` will have tried to bind the `ui.load`
transaction and found the nav root's nav transaction in the slot, and the integration won't try again.

Unpublishing the nav root still keeps the Activity's errors and spans from being attributed to the nav root. The Activity's spans attach to
no transaction until one is bound, e.g., the nav transaction for the first destination of the Activity's own `SentryNavEffect`, if it has
one. Closing this gap would take a change to `ActivityLifecycleIntegration` that affects every app, so we leave it open.

As a result, for an Activity with its own `SentryNavEffect`, the transaction its spans attach to depends on the API level:

- On API 29+, the Activity's `ui.load` transaction is bound and holds the slot, so the nav transaction for the Activity's first destination
  isn't started.
- Below API 29, if another nav root's nav transaction held the slot when the Activity was created, the nav transaction for the Activity's
  first destination is bound instead.

Either way, `ActivityLifecycleIntegration` still sends the `ui.load` transaction, including its TTID and TTFD spans. Only the parent of
auto-instrumented spans, e.g., HTTP or database spans, differs.

## Returning to a nav root

A nav root is "returned to" when it's published at any time other than on its first back stack update, e.g., when the Activity covering it
closes, or when the user swipes back to its ViewPager2 page. Spans produced on return, e.g., by work the nav root resumes, need a nav
transaction to attach to. If the transaction slot is free (see `StagedNavTransaction`):

- If the nav root's nav transaction is still running, that transaction is bound again, so the new spans join the destination's earlier
  spans.
- If the nav root has no running nav transaction, e.g., because its transaction timed out while another nav root was published, or never
  started because another transaction held the slot, a new nav transaction is started for the current destination.

Both happen in `IStagedNavState.publishTo`, which needs no special case for a first publication: on a nav root's first back stack update,
the nav root has no destination to start a transaction for yet.

When the user returns by closing an Activity, the closed Activity's `ui.load` transaction may still be running and hold the slot. The
`ui.load` transaction normally leaves the slot when the closed Activity is destroyed, after the nav root has resumed. If the closed Activity
is destroyed within `UI_LOAD_RETRY_WINDOW_SECONDS` of the blocked attempt, binding the nav root's nav transaction is retried once (see
`NavRootPublisher.retryNavTransactionAfter`). Otherwise, the nav root will have no bound nav transaction until its next navigation or
return.

Only the published nav root is asked to retry. Its staged nav state checks that the blocking `ui.load` transaction has left the slot and
that the retry window is still open. Unpublishing a nav root discards its blocked attempt.

The retry has three gaps:

- A `ui.action` transaction started by the gesture that caused the return, e.g., a ViewPager2 swipe or an in-app back button, can block the
  nav transaction. Only Activity `ui.load` transactions trigger the retry.
- Spans produced between the nav root's resume and the closed Activity's destruction may attach to the closed Activity's `ui.load`
  transaction.
- An Activity left without being destroyed, e.g., when another Activity is reordered to the front, triggers no retry.

Unbinding a finishing Activity's `ui.load` transaction when the Activity pauses would close the last two gaps, but would change
`ActivityLifecycleIntegration` for every app. Giving navigation priority over `ui.action` would take an SDK-wide policy for the transaction
slot, shared with other integrations.

A nav root that's destroyed and recreated, e.g., on a configuration change, isn't returned to: it registers again and gets a nav transaction
on its first back stack update. See [#6454](https://github.com/getsentry/sentry-java/issues/6454).

Bringing the app back to the foreground isn't a return either. The selected Activity stays selected while the app is in the background, so
its nav root stays published, and no new nav transaction is started when the Activity resumes. This matches the rest of the SDK, which
doesn't start a transaction when an existing Activity comes back to the foreground.

## Android ordering assumptions

`NavRootSelector` records facts in whatever order they arrive, so most orders don't matter. Besides the callback order that
`NavActivityWatcher` relies on, the policy relies on the following orders, which Android doesn't document but AOSP and androidx have
historically upheld:

- When an Activity is covered or goes to the background, it pauses before its Fragments do. This order lets the selector tell a Fragment
  that pauses along with its Activity, which the user is still on, from a Fragment that pauses on its own, which the user has left.
  androidx's `ReportFragment` and `FragmentActivity` ensure this order, not the platform.
- When an Activity is destroyed, its `onActivityDestroyed` callbacks run before its Fragments are destroyed. This order lets the selector
  record the Activity's destruction before its Fragments' nav roots leave, so that a nav root left in the Activity isn't published in
  between. `FragmentActivity` ensures this order, not the platform.
- A visible Activity that finishes is destroyed once the Activity that replaces it reports idle, or when the system's idle timeout fires
  (see `UI_LOAD_RETRY_WINDOW_SECONDS`).

An Activity's `onActivityResumed` callbacks run before its `Lifecycle` dispatches `ON_RESUME`, and its `onActivityPaused` callbacks after
`ON_PAUSE`. The tests follow that order, but the policy gives the same result in either order.

`AndroidOrderingAssumptionsTest` checks the first two orders against the real `FragmentActivity` and `Fragment`, at each androidx.fragment
version in `gradle/androidx-fragment-versions.json`.

If one of these orders changes, nav data may be attributed to the wrong nav root, or a nav transaction may go unbound, but nothing will
throw.

## Decision log

`NavRootSelector` and `NavRootPublisher` log to a `NavRootDecisionLog` in response to relevant `NavEvent`s. By default,
`DefaultNavRootDecisionLog` logs each line at DEBUG level through the SDK's logger, so the log is in logcat whenever the SDK's `debug`
option is on and its `diagnosticLevel` is `DEBUG`. For instance:

```
Nav3 root: HomeActivity#1 paused; selected: HomeActivity#1 in HomeActivity
Nav3 root: HomeActivity paused; selected: HomeActivity#1 in HomeActivity
Nav3 root: DetailActivity created; selected: no nav root in DetailActivity
Nav3 root:   unpublish HomeActivity#1
```

Each unindented "event line" names an event the selector saw, then the nav root selected after the event and that nav root's Activity. Every
event gets an event line, even one that changes nothing, so the log shows how the policy handled every event. A name without `#n` is an
Activity. A name with `#n` is a nav root, numbered in registration order among the nav roots with the same name:

- A nav root that is its Activity is named after the Activity's class, so a recreated Activity's nav root shows up as, e.g.,
  `HomeActivity#2`.
- A Fragment's nav root is named `Dialog` if its content is in a dialog window, as a `DialogFragment`'s is, or `Fragment` otherwise, e.g.,
  `Dialog#1 in HomeActivity`. A Fragment's content gets the Fragment's view `LifecycleOwner`, whose class, `FragmentViewLifecycleOwner`,
  doesn't identify the Fragment.
- A nav root whose Activity is unknown is named after its `LifecycleOwner`'s class. R8 may rename that class in a minified build, so the
  nav root may show up as, e.g., `a#1`. Activity names survive R8, because the build keeps every Activity declared in the manifest.

The golden tests name their nav roots themselves, e.g., `PickerDialog#1`, so a device names a Fragment's nav root differently from its
golden transcript.

The indented lines under an event line are "change lines", which say what the publisher did in response:

- `publish A` and `unpublish A`: nav root A's nav state is published to or unpublished from the scope.
- `retry the nav transaction of A if the ui.load of B blocked it`: Activity B was destroyed, so nav root A is asked to
  [try again](#returning-to-a-nav-root).

If the selected nav root isn't the published one, there was no scope to publish it to.

`DefaultNavRootDecisionLog` ignores what the SDK's logger throws, since the logger may be the host app's.

The golden tests compare the decision logs of whole scenarios with golden files. [TESTING.md](TESTING.md) describes them, and how to check
their scenarios against a device.
