# Verifying changes to the nav state publishing system

Our nav state publishing system is responsible for deciding which (single) `SentryNavEffect` may write to the globally shared `IScope` at
any given time. This document describes how to verify that a change to that system works as intended. It covers the regressions tests that
guard the system's current behavior (the "golden tests"), how to check gold transcripts against actual device behavior, best practices, 
and more. 

The [README](README.md) describes the policy and its rationale in detail.

## Golden tests

The golden tests are regression tests for the whole nav state publishing system. They record what the system decides after every event
in a set of scenarios, and fail if any of those decisions change.

`NavStatePublishingGoldenTest` runs whole scenarios (e.g., an Activity opening over another, ViewPager2 swipes, a dialog over a Fragment)
through a `NavEventSource`. A scenario's transcript lists the scenario's steps, with the [decision log](README.md#decision-log) lines that
each step produced nested under the step. 

The test checks each transcript against a golden file in `src/test/resources/nav-state-publishing-golden-transcripts`, so a change to the
policy will fail the test and produce a diff of the transcripts it changes. If the change is intended, regenerate the golden files and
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

## Device checks: Verifying golden transcripts against actual device behavior

A golden test shows what the policy does with a scenario's event order, but not whether Android produces that order. A device check shows
the latter: it compares a scenario's golden transcript with the decision log a device writes during the same flow. Run one after adding or
changing a scenario, after changing the policy, and after changing a decision log line.

To check a scenario:

1. Install an app with the scenario's flow on a device or emulator, with the SDK's `debug` option on and its `diagnosticLevel` at `DEBUG`.
   The Nav3 screens of `sentry-samples-android` (`io.sentry.samples.android.navigation.nav3`) are one such app.

2. Start the app from a cold start, so that nav roots are numbered from `#1`, and capture the decision log:

   ```
   adb logcat -s Sentry | grep --line-buffered "Nav3 root: "
   ```

3. Take the steps the scenario describes in the first line of its golden file, e.g., open an Activity over another and go back.

4. Compare the captured lines with the scenario's golden transcript. If the golden file has a transcript for each API level, use the one
   under `## Below API 29` or `## API 29+` that matches the device.

The two show the same lines in different forms:

- Logcat has no counterpart for a transcript's `▶` and `=` lines. Skip them.
- An event line starts with `saw ` in a transcript. In logcat, it follows `Nav3 root: `, with no indentation.
- A change line is nested under its event line in a transcript. In logcat, it follows `Nav3 root: `, indented by `CHANGE_LINE_PREFIX`.
- Scenarios name their Activities and Fragments, e.g., `HomeActivity`, which needn't match the app's class names. Map each name in the
  transcript to the app's class that plays its part.

For instance, logcat shows the transcript in [Interpreting golden transcripts](#interpreting-golden-transcripts) as:

```
Nav3 root: HomeActivity resumed; selected: HomeActivity#1 in HomeActivity
Nav3 root:   unpublish DetailActivity#1
Nav3 root:   publish HomeActivity#1
Nav3 root: HomeActivity#1 resumed; selected: HomeActivity#1 in HomeActivity
```

The check passes if the event lines and change lines match, in order. If they don't, either Android doesn't produce the scenario's event
order, or a line is logged differently on the JVM and on a device. If the event order is wrong, change the scenario's steps to the device's
order, say in the scenario's description which API level the order was recorded on (e.g., "Recorded on API 37."), and regenerate the golden
file. If the device check found a new kind of error, add it under
[Event orders that scenarios must get right](#event-orders-that-scenarios-must-get-right).

## Event orders that scenarios must get right

A golden scenario's steps are an event order written by hand, so a scenario is only as accurate as its author's understanding of Android.
This section lists the event orders that scenarios have gotten wrong, so that you know what to check when you write or review a scenario.
Add an error to the matching subsection when a [device check](#device-check) finds a new kind, or add a subsection if no existing one
matches.

Each subsection covers one event order. It says what Android does, whether a Robolectric test with real Activities and Fragments would
reproduce that order, and which errors device checks have found in scenarios. A JVM scenario reproduces none of these orders, and only a
device reproduces all of them. Robolectric reproduces the order within each component, but the order *between* components, the riskiest
part, still has to be written by hand.

### Composition timing

Compose composes content once its view is attached to a window. `LifecycleRegistry` replays earlier events to a new observer only after the
current dispatch, so a nav root registered during composition receives its earlier lifecycle events after its first back stack update.

Robolectric mostly reproduces this order.

Errors found:

- A scenario attached an effect after the nav root's lifecycle had replayed its earlier events. On a device, the effect's first back stack
  update comes first.
- A scenario composed a Fragment added to a running Activity after the Fragment started. On a device, the Fragment composes while its view
  is still `CREATED`.

### Fragment lifecycles

`FragmentManager` destroys a replaced Fragment's view, so popping back to the Fragment creates a new view lifecycle. `FragmentManager` also
moves an Activity's Fragments through their lifecycles in the order the Fragments were added.

Robolectric reproduces this order.

Errors found:

- A scenario restarted a replaced Fragment's nav root on pop. On a device, popping back creates a new nav root.
- A scenario paused and stopped an Activity's Fragments most recently added first. On a device, `FragmentManager` pauses, stops, starts, and
  resumes them in the order they were added, so a host Fragment pauses before a dialog shown over it.

### Window composition order

A dialog's window can compose before the content of the Fragment beneath it. An Activity recreated in split screen keeps its window, so its
content composes before the Activity resumes.

Robolectric doesn't reproduce this order reliably, since it only approximates windows.

Errors found:

- A scenario showed a dialog over a running Fragment. On a device, a dialog shown at launch, or restored after a configuration change,
  composes before the Fragment beneath it, so the nav root that arrives last isn't the one on top.
- Every scenario that recreated an Activity composed its content after the Activity resumed. On a device, entering split screen recreates
  the Activity in the same window, so its content composes while the Activity is still `CREATED`, and before a dialog over it.

### Callbacks by API level

API 29 added pre- and post- Activity lifecycle callbacks, and reports an Activity's destruction after its Fragments are destroyed.

Robolectric reproduces the callbacks of its configured SDK level only.

Errors found:

- Scenarios ran only with the callbacks of API levels below 29. On API 29+, an Activity's destruction reaches the publisher after its
  Fragments' destruction, not before.

### Transitions between Activities

The system decides the order in which Activity A pauses, Activity B is created, and A stops. A predictive back gesture starts the Activity
beneath without resuming it.

Robolectric doesn't reproduce this order: a Robolectric test drives each Activity itself, so it writes the order by hand.

Errors found:

- A device check found that a predictive back gesture between Activities starts the Activity beneath without resuming it, and stops it again
  if the gesture is cancelled.

## Making changes

### Changing the decision log's lines

The golden tests and the device check both compare the lines in `NavRootDecisionLog`, so a change to what `NavRootSelector` or
`NavRootPublisher` logs is a change in behavior, even if no nav state is published differently. The `NavRootDecisionLog` KDoc states which
lines are permitted. To change them:

1. Regenerate the golden files with the command in [Golden tests](#golden-tests).

2. Review the diff of the golden files as part of the change. Only the lines you meant to change may differ. If a `publish`, `unpublish`,
   or `retry` line changed, the policy changed too, and the change must be reviewed as a change to the policy.

3. Run a [device check](#device-check) of each affected scenario, and check that each new or changed line appears in logcat as it does in
   the golden file. A line that appears only on the JVM, or that differs between the JVM and a device, makes the device check fail.

### Best Practices

1. Take event orders from a device. When adding or changing a scenario, run a [device check](#device-check) of the matching flow, and match
   the scenario's steps to the decision log the device writes. Say in the scenario's description where its order comes from when it isn't
   from a device, e.g., because no app flow produces it.

2. Check golden files against a device after changing the policy or a scenario. A device check catches a scenario that has drifted from what
   Android does. A more realistic simulation only narrows that gap.

3. Test each part where it's simplest to. A rule of the policy belongs in `NavRootSelectorTest`, which states facts without any Android
   types. Events no app flow produces, such as missing scopes, missing callbacks, and exceptions, belong in `NavRootPublisherTest`, where a
   scenario's realism doesn't matter. Its fixture still fires an Activity's callbacks in the order Android does, as a test that skips one
   can pass for the wrong reason.

## Limitations

Which nav root is published depends on two things:

- The policy, which takes a sequence of events (lifecycle changes, Activity callbacks, back stack updates) and selects the nav root the user
  is taken to be on. The policy is ordinary deterministic code in one place (`NavRootSelector.selectedRoot`), and `NavRootSelectorTest` and
  the golden scenarios check it well.
- The order of events Android produces. The policy is only as good as the sequence it's fed, and Android doesn't document that sequence. It
  differs by API level, by component (Activity, Fragment, dialog window, Compose composition), and by gesture.

In practice, the second is where mistakes happen. When the golden scenarios were first checked against a device, every error found was in a
scenario's event order, not in the policy.

A golden scenario is a sequence of events written by hand, from someone's understanding of Android, and its golden file pins what the policy
does with that sequence. If Android never produces the sequence, the test passes while pinning behavior no user sees. That's worse than a
missing test, because it looks verified. So a scenario's event order is a claim that must be checked separately from the policy's output,
and a change to a scenario's steps must be reviewed as carefully as a change to the policy.
