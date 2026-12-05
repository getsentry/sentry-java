# `io.sentry.compose.navigation3.internal.lifecycle`

Package contains code for coordinating multiple `SentryNavEffect`s and their access to a shared `IScope`, so that overlapping effects (e.g.,
during Activity or Fragment transitions) don't clobber one another's screen names, nav context, or nav transactions.

This package is meant to encapsulate knowledge about the possibility of multiple `SentryNavEffect`s and the shared mutable state issues it
raises. Addressing those concerns is complicated. Confining them here makes them easier to reason about and easier to swap for alternative
logic should we someday need to.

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

> † Meant to ensure that an effect falling back to its `LocalLifecycleOwner` (see
[Two levels](#two-levels-nav-roots-and-their-contributors)) gets an Activity or a Fragment and not a `NavDisplay`-provided owner. `NavDisplay`
provides its own `LocalLifecycleOwner` to the entries and scenes it renders. That owner drops to STARTED state during transitions and while
overlays are shown. An effect called inside a `NavDisplay` would therefore (wrongly) gain and lose the nav lease `NavLeaseCoordinator`
manages as navigation animates, rather than as its Activity or Fragment comes and goes.

## Lease policy

`NavLeaseCoordinator` implements the lease policy that supports the scenarios from the Navigation for Android docs. The policy assumes that,
at any moment, the user is interacting with at most one nav root in the host app, and that the nav root being interacted with is the one
that was most recently resumed. (See the `NavRootInfo` KDoc for a definition of "nav root".)

### Two levels: nav roots and their contributors

The lease has two levels:

1. **Nav roots are the lease candidates.** There's one candidate (`RootCandidate`) per nav root, keyed by the identity of its `Lifecycle`.
   A `SentryNavEffect` takes that `Lifecycle` from its View tree's `LifecycleOwner` (`findViewTreeLifecycleOwner`), so the effects of one
   Activity or Fragment join the same nav root whatever `LocalLifecycleOwner` is provided above them. Without a View tree owner, a `MANUAL`
   effect falls back to its `LocalLifecycleOwner`, and an `AUTO` effect never joins. The candidate owns the nav root's single lifecycle
   observer, and the rest of this section's policy applies to it. The nav root's `NavRootInfo` is the one its first contributor joined with.
2. **The effects of a nav root are its ranked contributors.** Each `NavScopes` instance joins its nav root (`NavLeaseCoordinator.join`) as
   a `MANUAL` (the host app's own `SentryNavEffect`) or `AUTO` (Sentry Android Gradle Plugin auto-instrumentation) contributor. `MANUAL`
   outranks `AUTO`, then the earliest join wins. The best-ranked contributor is the active one, which speaks for its nav root: it publishes
   the nav root's nav state while the nav root holds the lease. The others are shadowed: they keep staging their nav state, as a nav root
   without the lease does, and drop their breadcrumbs.

A contributor joining a nav root that's already a candidate inherits its state as it is: its resume order, lease, and whether its first
back stack update was handled.

**First update.** The nav root, not each contributor, gets the one chance to take the lease on its first back stack update (see
[below](#lease-handoff-policy)). Only the active contributor's updates count, so a shadowed contributor never spends the chance. A
contributor promoted after an update it had while shadowed uses the chance on promotion if the nav root hasn't used it yet. A contributor
promoted after the chance was spent publishes when its nav root next gets the lease, e.g., when it resumes.

**Reelection.** A joining contributor that outranks the active one takes over at once, so it publishes before its destination's own
effects run. When a contributor leaves, its nav transaction is finished and its published nav state removed at once, but the next active
contributor is chosen later, in a reelection posted to the main thread (`NavReelectScheduler`). That way, contributors leaving the
composition together (e.g., an effect and another in its subcomposition) never promote one another, and the nav root unregisters when its
last contributor leaves. While a reelection is pending, the nav root has no active contributor and publishes nothing. Its contributors
hold their breadcrumbs rather than dropping them, and only the elected contributor records what it held, so a navigation applied in the
same frame its predecessor left isn't lost. Holding defers the decision to the election, by which time a contributor leaving in the same
frame has already left, so it still never records a visit to its disappearing display. A contributor joining before the reelection runs
takes over at once, and the others discard what they held.

**Demotion.** When a nav root changes its active contributor, the demoted contributor's nav transaction is finished and its nav data
unpublished, but it keeps the transaction's request. If it's promoted again, it starts a new nav transaction for its current destination,
with a new sampling decision. Demotion happens even while another nav root's state is published (e.g., when that nav root covers this
one), since a demoted contributor's unpublished nav transaction is still running and no later cleanup reaches a shadowed contributor. It
only removes scope state the demoted contributor still owns. The new active contributor publishes only if the nav root's state is
published.

**Destruction.** When a nav root is destroyed, it unregisters first, which finishes the active contributor's nav transaction, and then its
contributors are detached. Contributors leaving later, and pending reelections, do nothing.

Known consequences:

- A `MANUAL` contributor joining after an `AUTO` one (e.g., a `SentryNavEffect` placed after or inside its `NavDisplay`, or in a
  subcomposition) records the first screen twice: two nav transactions and two breadcrumbs.
- Of nested auto-instrumented `NavDisplay`s, only the outer one's back stack is recorded.
- Of several `SentryNavEffect`s in one Activity or Fragment, the first one composed records.

### A fundamental tradeoff

While nav roots overlap (e.g., during an Activity transition), the nav transaction and scoped nav data can reflect **_either_**:

1. the outgoing nav root that's still visible, or
2. the incoming nav root that may crash before it becomes visible,

but not both. `NavLeaseCoordinator` opts for (2) so that the incoming destination populates crash context and any work performed is
associated with it – the idea being that start-up logic is more likely to cause a crash or produce interesting spans than an outgoing
destination's steady state. As a consequence, spans produced by the outgoing nav root may appear as if they were produced by the incoming
nav root (or vice versa, were our policy reversed).

When the incoming nav root is an Activity, there's a gap before (2) as well: from the incoming Activity's creation until its first back
stack update, the scope reflects neither nav root, since the outgoing nav root's lease is withdrawn before the incoming nav root registers
(see the [handoff diagram](#lease-handoff-policy)). Meanwhile, errors carry no nav data, and spans attach to the incoming Activity's
`ui.load` transaction if it's bound, or to no transaction. The incoming Activity is what's running in that gap, so this is consistent with
(2), and it's what lets the Activity's `ui.load` transaction bind on API 29+.

### Lease handoff policy

The lease is acquired preemptively by an incoming nav root's `NavScopes` instance when it applies its first back stack update
(`onBackStackUpdate`)†.

A displaced nav root remains eligible for lease restoration until it stops (`ON_STOP`). It gets the lease back when it resumes
(`ON_RESUME`), or sooner if the new nav root leaves or pauses while the displaced nav root is still visible. If restored, the displaced nav
root's nav data is reinstated, and so is its nav transaction if unfinished. Otherwise, the nav root gets a new nav transaction (see
[below](#returning-to-a-nav-root)).

> † The exception is an incoming nav root that isn't resumed while the leaseholder or the incoming
nav root's host Activity is, e.g., a preloaded ViewPager2 Fragment page next to the current one,
whether or not the current page has a `SentryNavEffect`. The user isn't interacting with such a
nav root yet, so it acquires the lease when it resumes instead.

The following diagram illustrates how handoff works when nav root B is an Activity that opens over nav root A's Activity. B's effect
attaches only once B's window is attached, after B resumes, so when B is created, the coordinator can't tell it from an Activity without a
nav root: it withdraws A's lease (see [below](#non-candidate-roots-and-lease-withdrawal)), and B then acquires the lease from no one. Until
B's first back stack update, no nav state is published. When B is a Fragment instead, e.g., a dialog over A, there's no withdrawal, and B
takes the lease directly from A.

```
 Time
   │
   ▼

Nav root A                    Shared IScope state                    Nav root B
──────────                    ───────────────────                    ──────────

attach()                      Navigation lease: none
  │
Initial back stack update
  │
  ├── acquire lease ────────► Navigation lease: A
  ├── create & bind txA ────► Scope transaction: txA
  ├── publish nav data ─────► Published data: A
  │
ON_RESUME                    A is eligible for restoration
  │
ON_PAUSE
  │
  ├────────────────────────► Navigation lease: A (no other resumed nav root)
  │                          A remains eligible for restoration
  │
  │                                                         B's Activity created
  │                                                                   │
  │                          Withdraw lease from A ◄──────────────────┤
  │                          Suspend & unbind txA                     │
  │                          Unpublish A's nav data                   │
  │                          Navigation lease: none                   │
  │                          (B's Activity ui.load may bind, API 29+) │
  │                                                                   │
  │                                                              ON_RESUME
  │                                                                   │
  │                                                                attach()
  │                                                                   │
  │                          B registered, awaiting initial back ◄────┤
  │                            stack update                           │
  │                                                                   │
  │                                                   Initial back stack update
  │                                                                   │
  │                          Navigation lease: B ◄────────────────────┤
  │                          Published data: B                        │
  │                          Scope transaction: txB, unless B's       │
  │                            ui.load holds the slot                 │
  │                          B eligible for restoration               │
  │                          (rollback point)                         │
  │                                                                   │
ON_STOP                                                               │
  │                                                                   │
  ├── retain txA; timers continue                                     │
  ├────────────────────────► A no longer eligible for restoration     │
  │                                                                   │
ON_DESTROY                                                            │
  │                                                                   │
  ├── finish retained txA if unfinished                               │
  └────────────────────────► A no longer tracked                      │
                                                                  ON_PAUSE
                                                                      │
                             Navigation lease: B (no other resumed  ◄─┤
                               nav root)                              │
                                                                      │
                                                                  ON_STOP
                                                                      │
                             Navigation lease: B (no other resumed  ◄─┤
                               nav root); B keeps recording           │
                               navigation                             │
                             B no longer eligible for restoration     │
                                                                      │
                                                                ON_DESTROY
                                                                      │
                             Finish txB if unfinished; ◄──────────────┤
                                unbind if still bound                 │
                             Clear B's remaining screen/back stack    │
                             Retain recorded nav events               │
                             Navigation lease: none                   │
                                                                      ▼

Alternative at rollback point: B disposes before A stops
                             Unbind txB ◄─────────────── dispose B ───┤
                             Navigation lease: A                      │
                             Republish A's staged data                │
                             Restore txA if unfinished, else start a  │
                               new txA; bind it if the scope is free  │
                             Finish txB if unfinished                 │
```

### Non-candidate roots and lease withdrawal

An Activity or Fragment without a `SentryNavEffect` (aka, a "non-candidate root") can't acquire the lease. When one replaces the
leaseholder, the coordinator "withdraws" the lease instead, i.e., it unpublishes the leaseholder's nav state without handing off the lease,
leaving the transaction unbound but running until the leaseholder resumes.

Non-candidate roots never register, so the coordinator infers their presence from either of two signals:

- another Activity is created or resumed while the leaseholder isn't resumed, unless the resumed
  Activity is itself a nav root, which takes the lease when it resumes; or

- the leaseholder pauses while its host Activity stays resumed (e.g., a ViewPager2 swipe). (Note
  that an Activity pauses before its Fragments do when the Activity is backgrounded or covered.)

**Limitations**: Leaseholders whose host Activity is unknown are never withdrawn. Fragments that cover the leaseholder without pausing it
(e.g., dialogs) go undetected. These two signals are deliberately the only ones: other surfaces that cover a leaseholder without pausing it
(e.g., bottom sheets or Compose dialogs) aren't detected, and shouldn't be by adding signals here.

**Limitation (below API 29)**: An Activity created over the leaseholder doesn't get its `ui.load` transaction bound to the scope. There's no
`onActivityPreCreated` below API 29, so the lease is withdrawn only after `ActivityLifecycleIntegration` has tried to bind the Activity's
`ui.load` transaction and found the leaseholder's nav transaction in the scope's transaction slot. The integration doesn't try again, so its
`ui.load` transaction stays unbound, as it did before withdrawal existed. Withdrawal still keeps the Activity's errors and spans from being
attributed to the leaseholder: spans the Activity produces attach to no transaction until one is bound (e.g., the nav transaction for the
first destination of the Activity's own `SentryNavEffect`, if it has one). Closing this gap would take a change to
`ActivityLifecycleIntegration` that affects every app, so it's deliberately left open.

As a result, an Activity with its own `SentryNavEffect` gets a different transaction bound for its spans depending on the API level. On
API 29+, its `ui.load` transaction is bound, and its first destination's nav transaction isn't started because the slot is taken. Below
API 29, when the leaseholder's nav transaction held the slot as the Activity was created, its first destination's nav transaction is bound
instead. Either way, `ActivityLifecycleIntegration` still sends the `ui.load` transaction, including its TTID and TTFD spans. Only the
parent of auto-instrumented spans (e.g., HTTP or database spans) differs.

### Returning to a nav root

A nav root is "returned to" when its candidate acquires the lease at any time other than on its first back stack update, e.g., when the
Activity covering it closes, or when the user swipes back to its ViewPager2 page. Spans produced on return (e.g., by work the nav root
resumes) need a nav transaction to attach to:

- if the candidate's nav transaction is still active, that transaction is bound again, which
  keeps the spans with the transaction that already holds the destination's earlier spans; and

- if the candidate's nav transaction is finished (e.g., the transaction timed out while another
  nav root held the lease, or it never started because another transaction held the scope's
  transaction slot), a new nav transaction is started for the current destination.

Either way, the transaction is bound only if the scope's transaction slot is free (see `StagedNavTransaction`). Rebinding and starting both
happen when the candidate publishes (`INavStatePublisher.publishTo`) its nav state, so the coordinator needn't tell a return from a first
acquisition: on its first back stack update, a candidate has no destination to start a transaction for yet.

When the user returns by closing an Activity, that Activity's `ui.load` transaction may still be running and hold the slot. It normally
leaves the slot when the closed Activity is destroyed, which happens after the nav root has resumed. If the Activity is destroyed within
`UI_LOAD_RETRY_WINDOW_SECONDS` of the blocked attempt, binding the nav root's transaction is retried once (see `onAnyActivityDestroyed`).
Otherwise, the nav root goes without a bound nav transaction until its next navigation or return.

Only the current leaseholder is asked to retry when an Activity is destroyed. Its publisher checks whether the blocked `ui.load` has left
the slot and whether the retry window is still open. A leaseholder that loses or withdraws its lease forgets the blocked publication.

The retry has three gaps:

- A `ui.action` transaction started by the gesture that caused the return (e.g., a ViewPager2 swipe or an in-app back button) can block the
  nav transaction. Only Activity `ui.load` transactions trigger this retry.
- Spans produced between the nav root's resume and the closed Activity's destruction may attach to the closed Activity's `ui.load`.
- An Activity left without being destroyed (e.g., when another Activity is reordered to the front) triggers no retry.

Unbinding a finishing Activity's `ui.load` when it pauses would close the last two gaps, but would change `ActivityLifecycleIntegration`
for every app. Giving navigation priority over `ui.action` is an SDK-wide scope-slot policy decision shared with other integrations.

A nav root that's destroyed and recreated after losing the lease (e.g., on a configuration change) isn't returned to: it registers anew and
gets a transaction on its first back stack update. See [#6454](https://github.com/getsentry/sentry-java/issues/6454).

Bringing the app back to the foreground isn't a return either: the leaseholder keeps the lease while the app is in the background (see
`stopCandidate`), so it starts no new nav transaction when it resumes. This matches the rest of the SDK, which starts no transaction when an
existing Activity comes back to the foreground.

### Android ordering assumptions

Besides the callback ordering `NavActivityWatcher` relies on, `NavLeaseCoordinator` relies on the following sequences, which Android doesn't
document but AOSP and androidx have historically upheld:

- An Activity's `onActivityResumed` callbacks run before its `Lifecycle` dispatches
  `ON_RESUME` (see `isActivityNavRoot`).

- An Activity's `Lifecycle` dispatches `ON_PAUSE` before its Fragments'
  lifecycles do. androidx's `ReportFragment` and `FragmentActivity` ensure this, not the
  platform.

- A visible Activity that finishes is destroyed once the Activity that replaces it reports idle,
  or when the system's idle timeout fires (see `UI_LOAD_RETRY_WINDOW_SECONDS`).

Going forward, if an order changes, nav data may be attributed to the wrong nav root, or a nav transaction may go unbound, but nothing would
throw.

## Tracing lease decisions

`NavLeaseCoordinator` traces each event it handles and the lease decisions that follow, including decisions to leave the lease where it
is, through a `NavLeaseTracer`. By default, `LoggerNavLeaseTracer` logs each line at DEBUG level through the SDK's logger, so the trace is
in logcat whenever the SDK's `debug` option is on:

```
Nav3 lease: HomeActivity#1 paused
Nav3 lease:   lease kept: HomeActivity#1 (no other nav root is resumed)
Nav3 lease: DetailActivity created
Nav3 lease:   lease: HomeActivity#1 → none (HomeActivity#1 isn't resumed, and DetailActivity is taken to cover it)
Nav3 lease:   unpublish HomeActivity#1
```

An unindented line is an event the coordinator saw, as `<subject> <what happened>`. The indented lines below it are what the coordinator
decided. A name with `#n` is a nav root, named after its `LifecycleOwner`'s class and numbered in registration order, so a recreated
Activity's nav root shows up as, e.g., `HomeActivity#2`. A name without `#n` is an Activity.

Each decision takes one of these forms:

- `lease: A → B (reason)`: the lease moves. The reason is left out when the event's subject takes the lease for itself, i.e., on its
  first back stack update or when it resumes.
- `lease kept: A (reason)`: something could have moved the lease from A, and didn't. Not traced when the leaseholder itself resumes.
- `no lease for B (reason)`: the event's subject could have taken the lease, and didn't.
- `publish A` and `unpublish A`: a nav root's nav state is published to or unpublished from the scope.
- `unpublish skipped: A (reason)`: a nav root's nav state stays published, e.g., without a scope.
- `A may retry its nav transaction, …` and `A doesn't retry its nav transaction (reason)`: when another Activity is destroyed, whether
  the leaseholder may retry a nav transaction that Activity's `ui.load` transaction blocked.

A reason names its subject rather than saying "it", so a line reads correctly on its own.

When changing the lease policy, keep a decision traced where it's made, with the reason it was made, so that the trace explains a missing
nav transaction or nav state without reading the code. The coordinator ignores what tracing throws, since the trace calls the host app's
logger, so a trace call can sit anywhere in a decision.

`NavLeaseGoldenTest` runs whole scenarios (an Activity opening over another, ViewPager2 swipes, a dialog over a Fragment, and others)
against the coordinator and checks their traces against golden transcripts in `src/test/resources/nav-lease-goldens`. A change to the lease
policy fails these tests with a diff of the decisions it changes. If the change is intended, regenerate the transcripts and review their
diff as part of the change:

```
./gradlew :sentry-android-navigation3:testReleaseUnitTest --tests="*NavLeaseGoldenTest*" -Pnav3.updateGoldens
```

When renaming or deleting a scenario, delete its golden file too: `NavLeaseGoldenFilesTest` fails on a golden file without a scenario.

A transcript nests each step's results under it: `▶` marks a step the scenario takes, `saw` marks what the coordinator saw in
response, the coordinator's decisions are nested under that, and `=` marks the leaseholder and published nav state whenever they change:

```
▶ Android resumes HomeActivity
    saw HomeActivity resumed
      lease kept: DetailActivity#1 (HomeActivity hosts a nav root, which takes the lease when it resumes)
    saw HomeActivity#1 resumed
      lease: DetailActivity#1 → HomeActivity#1
      unpublish DetailActivity#1
      publish HomeActivity#1
    = lease: HomeActivity#1; published: HomeActivity#1
```

Each scenario runs below API 29 and on API 29+, whose Activity callbacks differ (see `NavActivityWatcher`). A golden file holds one
transcript when both agree, or one per API level when they don't.

Each scenario also runs as a build with the Sentry Android Gradle Plugin's auto-instrumentation, with an auto-instrumented effect
wherever it composes content. When those transcripts differ from the scenario's own, the golden file adds them under `## SAGP`. An
auto-instrumented effect attaches when its `NavDisplay` composes its entries. These runs put the `NavDisplay` in a subcomposition, e.g.,
a `Scaffold`'s content, as the sample's screens do, which composes after its host's lifecycle settles, so its nav root's earlier
lifecycle events come before its first back stack update. The `sagp-*` scenarios set where each `NavDisplay` is.

A golden scenario's event order is written by hand, so a passing golden test only shows that the policy handles that order. See
[TESTING.md](TESTING.md) for why that order needs checking against a device, and how.

Each scenario spells out the order of its lifecycle events, which follows the assumptions in
[Android ordering assumptions](#android-ordering-assumptions). When one of those assumptions changes, update the scenarios that rely on it.
