# Verifying changes to the nav state publishing system

Our nav state publishing system is responsible for deciding which (single) `SentryNavEffect` may write to the globally shared `IScope` at
any given time. This document describes how to verify that a change to that system. It covers the regressions tests that guard the system's
current behavior (the "golden tests"), why a passing golden test might still be wrong following a policy change, and how to check a change
against a device.

The [README](README.md) describes the policy and its rationale in detail.

## Golden tests

The golden tests are regression tests for the whole nav state publishing system. They record what the system decides after every event
in a set of scenarios, and fail if any of those decisions change.

`NavStatePublishingGoldenTest` runs whole scenarios (e.g., an Activity opening over another, ViewPager2 swipes, a dialog over a Fragment)
through a `NavEventSource`. A scenario's transcript lists the scenario's steps, with the [decision log](README.md#decision-log) lines that
each step produced nested under the step. 

The test checks each transcript against a golden file in `src/test/resources/nav-state-publishing-golden-transcripts`, so a change to the
policy will fail the test and produce a diff of the transcripts it changes. If the change is intended, regenerate the golden files and\
review their diff as part of the change:

```
./gradlew :sentry-android-navigation3:testReleaseUnitTest --tests="*NavStatePublishingGoldenTest*" -Pnav3.updateGoldens
```

If you rename or delete a scenario, delete its golden file too. `NavStatePublishingGoldenFilesTest` fails if a golden file has no scenario.

Each scenario runs below API 29 and on API 29+ because the Activity callbacks differ for each (see `NavActivityWatcher`). A golden file will
contain one transcript if both API levels agree, or one transcript per API level otherwise.

### Interpreting golden transcripts

In a transcript:

- `▶` marks a step the scenario takes.
- `saw` marks an event line, nested under the step that caused the event.
- Change lines are nested under the event line they respond to.
- `=` marks the published nav root, after each step that changes it.

```
▶ Android resumes HomeActivity
    saw HomeActivity resumed; selected: HomeActivity#1 in HomeActivity
      unpublish DetailActivity#1
      publish HomeActivity#1
    saw HomeActivity#1 resumed; selected: HomeActivity#1 in HomeActivity
    = published: HomeActivity#1
```

## Two things can be wrong

Which nav root is published depends on two things:

- **The policy:** given a sequence of events (lifecycle changes, Activity callbacks, back stack updates), which nav root the user is taken
  to be on. The policy is ordinary deterministic code in one place (`NavRootSelector.selectedRoot`), and `NavRootSelectorTest` and the
  golden scenarios check it well.
- **The order of events Android produces.** The policy is only as good as the sequence it's fed, and Android doesn't document that
  sequence. It differs by API level, by component (Activity, Fragment, dialog window, Compose composition), and by gesture.

In practice, the second is where mistakes happen. When the golden scenarios were first checked against a device, every error found was
in a scenario's event order, not in the policy.

## Why a passing golden test can still be wrong

A golden scenario is a sequence of events written by hand, from someone's understanding of Android. The golden file then pins what the
policy does with that sequence. If the sequence is one Android never produces, the test passes while pinning behavior no user sees, and
it says nothing about the sequence users actually hit.

That's worse than a missing test, because it looks verified. So a scenario's event order is a claim that needs checking, separately from
the policy's output.

## What each way of testing makes real

| Ordering fact                                                                                                                                                                                                         | Scenario on the JVM (`NavStatePublishingGoldenTest`) | Robolectric with real Activities and Fragments    | Device               |
|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------|---------------------------------------------------|----------------------|
| When a composition's effects run relative to lifecycle events. Compose composes once a view is attached to a window, and `LifecycleRegistry` replays earlier events to a new observer only after the current dispatch | Written by hand                                      | Mostly real                                       | Real                 |
| What `FragmentManager` does to views. A replaced Fragment's view is destroyed, so popping back creates a new view lifecycle                                                                                           | Written by hand                                      | Real                                              | Real                 |
| The order in which windows compose. A dialog's window can compose before the content of the Fragment beneath it                                                                                                       | Written by hand                                      | Unreliable: Robolectric only approximates windows | Real                 |
| How callbacks differ by API level. API 29 added pre- and post- callbacks, and reports an Activity's destruction after its Fragments are destroyed                                                                     | Written by hand, per API level                       | Real for the configured SDK level                 | Real for that device |
| System-driven transitions between Activities: the order in which A pauses, B is created, and A stops, or a predictive back gesture starting the Activity beneath without resuming it                                  | Written by hand                                      | Written by hand: you drive each Activity yourself | Real                 |

Robolectric makes more of each component real, but the order *between* components, the riskiest part, still has to be written by hand.
Only a device makes every row real.

## Practices

1. **Treat golden scenarios as the policy's spec, and their event orders as claims.** Review a change to a scenario's steps as carefully
   as a change to the policy.
2. **Take event orders from a device.** When adding or changing a scenario, run the matching flow in the sample app with the SDK's debug
   log on and match the scenario to the device's decision log. Say in the scenario's description where its order comes from when it isn't
   from a device, e.g., because no app flow produces it.
3. **Check golden files against a device after changing the policy or a scenario.** A device check catches a scenario that has drifted from
   what Android does. A more realistic simulation only narrows that gap.
4. **Run scenarios at every API level whose callbacks differ.** `NavStatePublishingGoldenTest` runs each scenario below API 29 and on
   API 29+.
5. **Log what's selected after every event, including one that changes nothing.** Otherwise, different paths produce the same transcript,
   and a golden file can't show that the policy took an event differently until something is published because of it.
6. **Test each part where it's simplest to.** A rule of the policy belongs in `NavRootSelectorTest`, which states facts without any
   Android types. Events no app flow produces, such as missing scopes, missing callbacks, and exceptions, belong in `NavRootPublisherTest`,
   where a scenario's realism doesn't matter. Its fixture still fires an Activity's callbacks in the order Android does, as a test that
   skips one can pass for the wrong reason.

## Changing the decision log's lines

The golden tests and the device check both compare the lines in `NavRootDecisionLog`, so a change to what `NavRootSelector` or
`NavRootPublisher` logs is a change in behavior, even if no nav state is published differently. The `NavRootDecisionLog` KDoc states which
lines are permitted. To change them:

1. Regenerate the golden files with the command in [Golden tests](#golden-tests).
2. Review the diff of the golden files as part of the change. Only the lines you meant to change may differ. If a `publish`, `unpublish`,
   or `retry` line changed, the policy changed too, and the change must be reviewed as a change to the policy.
3. Run the affected flows in the sample app with the SDK's debug option on, and check that each new or changed line appears in logcat as
   it does in the golden file. A line that appears only on the JVM, or that differs between the JVM and a device, makes the device check
   fail.

## Errors found so far

These show the kinds of errors to expect. Add to the list when a device check finds a new kind.

- **Composition timing:** a scenario attached an effect after its lifecycle had replayed its events to the publisher. On a device, the
  first back stack update comes first. Fragments added to a running Activity compose while their view is still `CREATED`, not after
  they start.
- **Fragment views:** a scenario restarted a replaced Fragment's nav root on pop. On a device, the replaced Fragment's view is
  destroyed, and popping back creates a new nav root.
- **Window order:** a scenario showed a dialog over a running Fragment. On a device, a dialog shown at launch, or restored after a
  configuration change, composes before the Fragment beneath it, so the nav root that arrives last isn't the one on top.
- **Preserved windows:** every scenario that recreated an Activity composed its content after it resumed. On a device, entering split
  screen recreates the Activity in the same window, so its content composes while it's still `CREATED`, and before a dialog over it.
- **Fragment order:** a scenario paused and stopped an Activity's Fragments most recently added first. On a device, `FragmentManager`
  pauses, stops, starts, and resumes them in the order they were added, so a host Fragment pauses before a dialog shown over it.
- **API levels:** scenarios ran only as below API 29. On API 29+, an Activity's destruction reaches the publisher after its
  Fragments' destruction, not before.
- **Gestures:** a predictive back gesture between Activities starts the Activity beneath without resuming it, and stops it again if the
  gesture is cancelled.
