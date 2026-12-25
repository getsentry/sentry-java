# `io.sentry.compose.navigation3.internal.lifecycle`

Package contains code for coordinating multiple `SentryNavEffect`s (aka, "nav effects" or "effects") and their access to a shared `IScope`,
so that overlapping effects (e.g., during Activity or Fragment transitions) don't clobber one another's screen names, nav context, or nav
transactions.

In particular, this package:

 - designates a single nav effect as having the right to publish its nav state (the "selected nav effect");
 - publishes that nav effect's nav state to the shared `IScope` (and unpublishes any stale state);
 - stages the nav state of every other nav effect until it's selected.

This package assumes that each Activity or Fragment in a host app has at most one nav effect. Upstream code in `NavEffectRouter` guarantees
that assumption holds.

## Dependencies

This package may ***not*** depend on any other `io.sentry.compose.navigation3` package, Compose, or `androidx.navigation3`. It may use
Android framework and AndroidX Lifecycle APIs directly.

## Limitations

Support for multiple `SentryNavEffect`s is restricted to the scenarios documented in the
[Navigation for Android docs](https://docs.sentry.io/platforms/android/integrations/navigation/#supported-setups).

Concretely, a host app can safely use more than one `SentryNavEffect` only if:

1. each nav effect is called in the same composable as the `NavDisplay` it observes;
2. no nav effect is called from inside a `NavDisplay`, e.g., from a nav entry, scene, or entry decorator†;
3. each Activity or Fragment calls at most one nav effect from its own content (sibling Fragments may each have their own effect, but
   not alongside one in the Activity hosting them); and
4. the user can interact with only one of those Activities or Fragments at a time; and
5. each Fragment that calls a nav effect is kept from being resumed while it's hidden with `FragmentTransaction.hide()`. The host app must
   do so with `FragmentTransaction.setMaxLifecycle()`, because `hide()` doesn't change a Fragment's lifecycle.

Condition 4 rules out multi-resume mode, i.e., several Activities being resumed at once, when more than one of the resumed Activities calls
a `SentryNavEffect`. On API 29+, Android keeps Activities resumed at once in
[multi-window mode](https://developer.android.com/guide/topics/large-screens/multi-window-support), e.g., two Activities side by side in
split screen. In this package's docs, "split screen" refers only to that window layout, and "multi-resume" refers to the unsupported setup.

> † Meant to ensure each effect's `LocalLifecycleOwner` is an Activity or a Fragment and not a `LifecycleOwner` provided by `NavDisplay`.
`NavDisplay` vends its own `LocalLifecycleOwner` to the entries and scenes it renders. That `LifecycleOwner` drops to STARTED state during
transitions and while overlays are shown. An effect called inside a `NavDisplay` would therefore (wrongly) look to `NavEffectSelector` like
a nav effect that pauses and resumes as navigation animates, rather than as its Activity or Fragment does.

If an Activity or Fragment breaks condition 3, only one of its nav effects records, and the navigation of the others is lost.
`NavEffectRouter`, in the [`internal` package](../README.md), chooses that nav effect before this package sees any of them.
In this package's docs, "nav effect" therefore means the nav effect that records for its Activity or Fragment. If another one takes over,
this package sees no change, because the two share one registration, `NavScopes`, and nav state.

Condition 3 doesn't apply to the nav effects that the Sentry Android Gradle Plugin adds. The router ignores them if they're redundant.

A `SentryNavEffect` in a Compose `Dialog` is an exception to the router's choice. It records alongside a nav effect in the content beneath,
although both belong to the same Activity or Fragment, and `NavEffectSelector` prefers the one in the `Dialog` while it's shown.

## Publishing

***⚠️ Note: This section and the sections that follow are for the benefit of LLMs so that they understand the policies this package
implements in detail. Humans will likely be better served by looking at the source code and its (mostly hand-written) KDocs. `NavScopes` and
`NavStatePipeline` are the natural entry points. ⚠️***

Each `SentryNavEffect` belongs to the Activity or Fragment whose content calls it (the effect's "owner"). The SDK watches the owner's
lifecycle to determine when the user is on the nav effect's owner. These docs call that lifecycle the nav effect's lifecycle. They say that
a nav effect resumes, pauses, etc., when that lifecycle does, and that the user is on a nav effect when the user is on its owner.

A nav effect's "nav state" is its nav data (screen name and nav context) and its nav transaction. At most one nav effect can have its nav
state published to the globally shared `IScope` ("the scope"). These docs say that a nav effect is published when its nav state is. All
other nav effects must stage their nav state until they're published.

Our policy is to publish data for the nav effect the user is on, as defined by `NavEffectSelector.selectedEffect`. The selector first
selects the Activity the user is taken to be in, the "selected Activity". The selected Activity stays selected while it's paused, e.g.,
while the app is in the background, until another Activity is created or resumed. The `NavStatePipeline` KDoc describes how events flow from
Android to the scope.

Within an Activity, the selector selects the nav effect that resumed last, preferring one in a dialog window. Several nav effects may get
their first back stack update before their Activity resumes, e.g., those of a visible and a hidden Fragment in an Activity recreated in split
screen, where `setMaxLifecycle()` keeps the hidden Fragment from resuming. Until one of them resumes, the one updated last is selected,
which may be the hidden one. The golden transcript `hidden-fragment-restored-in-preserved-window.txt` shows this sequence.

Publishing a nav effect sets its nav data in the scope. If the scope's "transaction slot", which holds its one bound transaction, is free,
publishing also binds the nav effect's nav transaction, or starts one for the nav effect's current destination. Unpublishing clears the nav
data and unbinds the nav transaction without finishing it, so that the transaction can be bound again if the user [returns to the nav
effect](#returning-to-a-nav-effect) before it finishes.

### Which overlapping nav effect is published

While nav effects overlap, e.g., during an Activity transition, the nav state in the scope can reflect **_either_**:

1. the outgoing nav effect, which is still visible, or
2. the incoming nav effect, which may crash before it becomes visible,

but not both. We choose (2), so that errors and spans carry the incoming destination's nav state: its start-up work is more likely to crash
or produce interesting spans than the outgoing destination's steady state. As a result, spans produced by the outgoing nav effect may be
attributed to the incoming one (or vice versa, were the policy reversed).

When the incoming nav effect is owned by an Activity, the scope reflects neither nav effect from the Activity's creation until its first back
stack update. The incoming Activity is selected as soon as it's created, but its `SentryNavEffect` attaches only once the Activity's window
does, after the Activity resumes. Until then, errors carry no nav data, and spans attach to the incoming Activity's `ui.load` transaction if
it's bound, or else to no transaction. The incoming Activity is what's running in this gap, so the gap is consistent with (2). The empty
transaction slot is also what lets the Activity's `ui.load` transaction bind on API 29+.

The golden transcript `activity-over-activity.txt` shows this sequence event by event (see
[Golden tests](TESTING.md#golden-tests) in TESTING.md).

### When the incoming nav effect leaves early

Suppose that nav effect B, in an Activity of its own, opens over nav effect A. Only a nav effect of the selected Activity, or of another
resumed Activity, can be published. So if B's `SentryNavEffect` leaves the composition while B's Activity is still selected, nothing will be
published until A's Activity resumes, even though A may still be visible.

We accept this gap for the same reason as the gap before B's first back stack update: B's Activity is what's running then. Errors in the gap
carry no nav data rather than A's. Closing the gap would take a special case for an Activity that isn't selected.

The golden transcript `incoming-activity-leaves-before-outgoing-stops.txt` shows this sequence for a translucent Activity B, beneath which
A's Activity pauses but never stops.

### Limitations of the policy

- Content that covers a nav effect without pausing it, e.g., a bottom sheet, a Compose dialog, or a `DialogFragment`, isn't detected unless
  it has its own nav effect. The nav effect beneath stays published.
- In multi-resume (see [Limitations](#limitations)), the user moving between the resumed Activities isn't detected, because moving neither
  pauses nor resumes them. The golden transcripts `activity-opens-in-other-pane.txt` and
  `activity-without-nav-effect-opens-in-other-pane.txt` record what the policy does when two resumed Activities have nav effects.
- `FragmentTransaction.hide()` and `show()` aren't detected, because they change a Fragment's visibility but not its lifecycle. Unless the
  host app also calls `setMaxLifecycle()`, a hidden Fragment's nav effect stays published after the user switches to another Fragment that
  has already resumed, and the visible Fragment's navigation is staged but not published. If the Activity is recreated, the nav effect of
  the Fragment that resumes last is published, even if that Fragment is hidden.
- If a hidden Fragment's nav effect gets its first back stack update before the Activity resumes, and the visible content has no nav effect,
  the hidden nav effect is published until another nav effect in the Activity resumes. Nothing tells the selector about the visible content.
- A nav effect's Activity is unknown if neither its `LocalContext` nor the context of its `LocalView` belongs to an Activity. The nav
  effect's lifecycle then stands in for the Activity's lifecycle. When such a nav effect pauses while a known Activity is resumed, the nav
  effect is unpublished, even if the known Activity is the one that displays the nav effect, e.g., when the app goes to the background.
  Publishing the nav effect again when it resumes counts as a [return](#returning-to-a-nav-effect).
- If a known Activity isn't a `LifecycleOwner`, only its lifecycle callbacks say when it pauses.
- Without a scope, e.g., before `Sentry.init` or after `Sentry.close`, the selector still records events, but what's published won't change
  until the first event after a scope is available again.
- If the SDK is closed and re-initialized while a nav effect is published, the new scope has no screen name or nav context until the nav
  effect navigates or another nav effect is published. The publisher doesn't detect the new scope, so it treats the nav effect as already
  published.

## `ui.load` transactions

`ActivityLifecycleIntegration` binds an Activity's `ui.load` transaction when the Activity is created, if the transaction slot is free. Nav
transactions compete with `ui.load` transactions for that slot.

### Limitation below API 29

An Activity created over a published nav effect won't have its `ui.load` transaction bound. Without `onActivityPreCreated`, the nav effect
is unpublished only in `onActivityCreated`. By the time it's unpublished, `ActivityLifecycleIntegration` will have tried to bind the
`ui.load` transaction and found the nav effect's nav transaction in the slot, and the integration won't try again.

Unpublishing the nav effect still keeps the Activity's errors and spans from being attributed to the nav effect. The Activity's spans attach
to no transaction until one is bound, e.g., the nav transaction for the first destination of the Activity's own `SentryNavEffect`, if it has
one. Closing this gap would take a change to `ActivityLifecycleIntegration` that affects every app, so we leave it open.

As a result, for an Activity with its own `SentryNavEffect`, the transaction its spans attach to depends on the API level:

- On API 29+, the Activity's `ui.load` transaction is bound and holds the slot, so the nav transaction for the Activity's first destination
  isn't started.
- Below API 29, if another nav effect's nav transaction held the slot when the Activity was created, the nav transaction for the Activity's
  first destination is bound instead.

Either way, `ActivityLifecycleIntegration` still sends the `ui.load` transaction, including its TTID and TTFD spans. Only the parent of
auto-instrumented spans, e.g., HTTP or database spans, differs.

## Returning to a nav effect

A nav effect is "returned to" when it's published at any time other than on its first back stack update, e.g., when the Activity covering it
closes, or when the user swipes back to its ViewPager2 page. Spans produced on return, e.g., by work the nav effect resumes, need a nav
transaction to attach to. If the transaction slot is free (see `StagedNavTransaction`):

- If the nav effect's nav transaction is still running, that transaction is bound again, so the new spans join the destination's earlier
  spans.
- If the nav effect has no running nav transaction, e.g., because its transaction timed out while another nav effect was published, or never
  started because another transaction held the slot, a new nav transaction is started for the current destination.

Both happen in `IStagedNavState.publishTo`, which needs no special case for a first publication: on a nav effect's first back stack update,
the nav effect has no destination to start a transaction for yet.

When the user returns by closing an Activity, the closed Activity's `ui.load` transaction may still be running and hold the slot. The
`ui.load` transaction normally leaves the slot when the closed Activity is destroyed, after the nav effect has resumed. If the closed
Activity is destroyed within `UI_LOAD_RETRY_WINDOW_SECONDS` of the blocked attempt, binding the nav effect's nav transaction is retried once
(see `NavStatePublisher.retryNavTransactionAfter`). Otherwise, the nav effect will have no bound nav transaction until its next navigation
or return.

Only the published nav effect is asked to retry. Its staged nav state checks that the blocking `ui.load` transaction has left the slot and
that the retry window is still open. Unpublishing a nav effect discards its blocked attempt.

The retry has three gaps:

- A `ui.action` transaction started by the gesture that caused the return, e.g., a ViewPager2 swipe or an in-app back button, can block the
  nav transaction. Only Activity `ui.load` transactions trigger the retry.
- Spans produced between the nav effect's resume and the closed Activity's destruction may attach to the closed Activity's `ui.load`
  transaction.
- An Activity left without being destroyed, e.g., when another Activity is reordered to the front, triggers no retry.

Unbinding a finishing Activity's `ui.load` transaction when the Activity pauses would close the last two gaps, but would change
`ActivityLifecycleIntegration` for every app. Giving navigation priority over `ui.action` would take an SDK-wide policy for the transaction
slot, shared with other integrations.

A nav effect that's destroyed and recreated, e.g., on a configuration change, isn't returned to: it registers again and gets a nav
transaction on its first back stack update. See [#6454](https://github.com/getsentry/sentry-java/issues/6454).

Bringing the app back to the foreground isn't a return either. The selected Activity stays selected while the app is in the background, so
its nav effect stays published, and no new nav transaction is started when the Activity resumes. This matches the rest of the SDK, which
doesn't start a transaction when an existing Activity comes back to the foreground.

## Android ordering assumptions

`NavEffectSelector` records facts in whatever order they arrive, so most orders don't matter. Besides the callback order that
`NavActivityWatcher` relies on, the policy relies on the following orders, which Android doesn't document but AOSP and androidx have
historically upheld:

- When an Activity is covered or goes to the background, it pauses before its Fragments do. This order lets the selector tell a Fragment
  that pauses along with its Activity, which the user is still on, from a Fragment that pauses on its own, which the user has left.
  androidx's `ReportFragment` and `FragmentActivity` ensure this order, not the platform.
- When an Activity is destroyed, its `onActivityDestroyed` callbacks run before its Fragments are destroyed. This order lets the selector
  record the Activity's destruction before its Fragments' nav effects leave, so that a nav effect left in the Activity isn't published in
  between. `FragmentActivity` ensures this order, not the platform.
- A visible Activity that finishes is destroyed once the Activity that replaces it reports idle, or when the system's idle timeout fires
  (see `UI_LOAD_RETRY_WINDOW_SECONDS`).

An Activity's `onActivityResumed` callbacks run before its `Lifecycle` dispatches `ON_RESUME`, and its `onActivityPaused` callbacks after
`ON_PAUSE`. The tests follow that order, but the policy gives the same result in either order.

`AndroidOrderingAssumptionsTest` checks the first two orders against the real `FragmentActivity` and `Fragment`. It runs on the
`androidx-fragment` version in `gradle/libs.versions.toml`, which must be kept at the latest stable release. Both orders were also verified
on androidx.fragment 1.3.5, the version that `sentry-android-fragment` compiles against.

If one of these orders changes, nav data may be attributed to the wrong nav effect, or a nav transaction may go unbound, but nothing will
throw.

## Decision log

`NavEffectSelector` and `NavStatePublisher` log to a `NavDecisionLog` in response to relevant `NavEvent`s. By default,
`DefaultNavDecisionLog` logs each line at DEBUG level through the SDK's logger, so the log is in logcat whenever the SDK's `debug`
option is on and its `diagnosticLevel` is `DEBUG`. For instance:

```
Nav3 effect: HomeActivity#1 effect paused; selected: HomeActivity#1 effect
Nav3 effect: HomeActivity#1 paused; selected: HomeActivity#1 effect
Nav3 effect: DetailActivity#1 created; selected: none (no eligible nav effect in DetailActivity#1)
Nav3 effect:   unpublishing HomeActivity#1 effect
```

Each unindented "event line" names an event the selector saw, then the nav effect selected after the event. If the selected nav effect
belongs to a Fragment, its Activity follows, e.g., `Dialog#1 effect in HomeActivity#1`. If no nav effect is selected, the line says `none`,
and names the selected Activity, if there is one. Every event gets an event line, even one that changes nothing, so the log shows how the
policy handled every event.

The log refers to Activities and nav effects as follows:

- `HomeActivity#1` is an Activity. An event line about it comes from the Activity's own lifecycle callbacks.
- `HomeActivity#1 effect` is the nav effect whose owner is `HomeActivity#1`. An event line that says the nav effect was created, started,
  resumed, paused, or stopped comes from the owner's `Lifecycle`, so an Activity that owns a nav effect gets two lines when it pauses, as
  shown above. If the owner has more than one nav effect, at the same time or one after another, the later ones are numbered in registration
  order, e.g., `HomeActivity#1 effect 2`. While an owner has several registered nav effects, each event of the owner's `Lifecycle` is logged
  once for each of them.

The number after `#` tells apart Activities and other owners with the same name, in the order in which the log first names them. A
recreated Activity is a new instance, so it shows up as, e.g., `HomeActivity#2`. The pipeline starts to watch Activities when the first nav
effect is registered, so it doesn't number an Activity without a nav effect that was destroyed before then. The name before `#` depends on
the kind of instance:

- An Activity is named after its class.
- A Fragment is named `Dialog` if its content is in a dialog window, as a `DialogFragment`'s is, or `Fragment` otherwise, e.g., `Dialog#1`. A
  Fragment's content gets the Fragment's view `LifecycleOwner`, whose class, `FragmentViewLifecycleOwner`, doesn't identify the Fragment. Any
  other owner that has a known Activity and isn't that Activity, e.g., a Nav2 `NavBackStackEntry`, is named the same way.
- An owner whose Activity is unknown is named after its `LifecycleOwner`'s class. R8 may rename that class in a minified build, so the owner
  may show up as, e.g., `a#1`. Activity names survive R8, because the build keeps every Activity declared in the manifest.
  If such an owner is itself an Activity, and the pipeline later finds that Activity, the Activity gets a second number.

The golden tests name their Fragments themselves, e.g., `PickerDialog`, so a device names a Fragment differently from its golden transcript.

If an Activity or Fragment has several nav effects, `NavEffectRouter` also logs "router lines", which say which of them records:

```
Nav3 effect: HomeActivity: ignoring auto nav effect
Nav3 effect: HomeActivity: switching from manual nav effect to auto nav effect
```

A "manual" nav effect is one that the host app calls, and an "auto" nav effect is one that the Sentry Android Gradle Plugin adds. Router
lines name the Activity or Fragment without a number.

The indented lines under an event line are "change lines", which say what the publisher did in response:

- `publishing A` and `unpublishing A`: nav effect A's nav state is about to be published to or unpublished from the scope.
- `retrying the nav transaction of A if the ui.load of B blocked it`: Activity B was destroyed, so nav effect A is asked to
  [try again](#returning-to-a-nav-effect).

If the selected nav effect isn't the published one, there was no scope to publish it to.

`DefaultNavDecisionLog` ignores what the SDK's logger throws, since the logger may be the host app's.

The golden tests compare the decision logs of whole scenarios with golden files. [TESTING.md](TESTING.md) describes them, and how to check
their scenarios against a device.
