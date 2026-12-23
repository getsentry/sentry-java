# Verifying changes to the nav state pipeline

Our nav state pipeline is responsible for deciding which single `SentryNavEffect` may write to the globally shared `IScope` at any given
time. This document describes how to verify that a change to the pipeline works as intended. It covers the regression tests that guard the
pipeline's current behavior (the "golden tests"), how to check those tests' transcripts against actual device behavior ("device checks"),
best practices, and more.

The [README](README.md) describes the policy and its rationale in detail.

## Golden tests

The golden tests are regression tests for the whole nav state pipeline. They record what the pipeline decides after every event in a set
of scenarios, and fail if any of those decisions change.

`NavStatePublishingGoldenTest` runs whole scenarios (e.g., an Activity opening over another, ViewPager2 swipes, a dialog over a Fragment)
through a `BackStackInputRouter` and its `NavStatePipeline`. The scenarios are listed in `GoldenScenarios.kt`, and those in which one
Activity or Fragment has several nav effects in `SeveralNavEffectsScenarios.kt`. A scenario's transcript lists the scenario's steps, with
the [decision log](README.md#decision-log) lines that each step produced nested under the step.

The test checks each transcript against a golden file in `src/test/resources/nav-state-publishing-golden-transcripts`, so a change to the
policy will fail the test and produce a diff of the transcripts it changes. If the change is intended, regenerate the golden files and
review their diff as part of the change:

```
./gradlew :sentry-android-navigation3:testReleaseUnitTest --tests="*NavStatePublishingGoldenTest*" -Pnav3.updateGoldens
```

If you rename or delete a scenario, delete its golden file too. `NavStatePublishingGoldenFilesTest` fails if a golden file has no scenario.

Each scenario runs below API 29 and on API 29+ because the Activity callbacks differ for each (see `NavActivityWatcher`). A golden file will
contain one transcript if both API levels agree, or one transcript per API level otherwise.

A scenario may cover a setup that the [README](README.md#limitations) lists as unsupported, e.g., multi-resume with a nav effect in each
resumed Activity, to record what the policy does there. The scenario's description must say that the setup is unsupported, and name the API
levels that produce the scenario's event order if Android produces it only on some.

### Interpreting golden transcripts

In a transcript:

- `▶` marks a step the scenario takes.
- `saw` marks an event line or an input line, nested under the step that caused it.
- Change lines are nested under the event line they respond to.
- `=>` marks the nav effects that are published once the step is over, as recorded by the scenario from the pipeline's calls. A step without
  this line didn't change which nav effects are published.

```
▶ Android resumes HomeActivity
    saw HomeActivity#1 resumed; selected: HomeActivity#1 effect
      unpublishing DetailActivity#1 effect
      publishing HomeActivity#1 effect
    saw HomeActivity#1 effect resumed; selected: HomeActivity#1 effect
  => new published state: HomeActivity#1 effect
```

A `▶` line names an Activity or Fragment without a number, because it says what the scenario does. The event lines and change lines below
it number every Activity and Fragment, because they say what the pipeline saw. [Decision log](README.md#decision-log) in the README describes
the names and numbers.

When content composes, `HomeActivity#1 effect created` follows `HomeActivity#1 effect registered`. The nav effect isn't created twice: the
owner's `Lifecycle` replays its earlier events to the newly registered nav effect (see [Composition timing](#composition-timing)).

## Device checks

A device check verifies a golden transcript against actual device behavior, by comparing the transcript with the decision log a device
writes during the same flow. A golden test shows what the policy does with a scenario's event order, but only a device check shows whether
Android produces that order. Run one after adding or changing a scenario, after changing the policy, and after changing a decision log line.

### Running the script

`scripts/check-nav3-golden-transcripts-on-device.py` runs the device checks in the device check app,
[`nav3-device-check-app`](../../../../../../../../../../sentry-android-integration-tests/nav3-device-check-app/README.md). The app has an
Activity for each Activity that the scenarios name, e.g., `HomeActivity`, and a button for each step that a scenario takes inside the app.
To run the script:

1. Connect a device or emulator, and install the app on it. The app turns on the SDK's `debug` option, with its `diagnosticLevel` at
   `DEBUG`, so that the decision log reaches logcat.

   ```
   ./gradlew -p sentry-android-integration-tests :nav3-device-check-app:installDebug
   ```

2. Run the script. With no golden file names, it runs every check. If more than one device is connected, pass `--serial`.

   ```
   scripts/check-nav3-golden-transcripts-on-device.py [--serial SERIAL] [GOLDEN ...]
   ```

For each check, the script starts the scenario's first Activity in a new process of the app, takes the scenario's steps, and prints `ok`, or
a diff of the golden transcript against the device's decision log. The script's docstring describes how it compares the two. If a golden
file has a transcript for each API level, run the script on a device below API 29 and on one with API 29+. The script may run on two devices
at once.

The script also records each result (see [The device check record](#the-device-check-record)). Commit the record with the change that the
device check was run for.

To add a check for a scenario, follow "Adding a scenario" in the app's README.

### Checking a scenario by hand

To check a scenario that the script has no check for, e.g., with an app that isn't the device check app:

1. Install an app with the scenario's flow on a device or emulator, with the SDK's `debug` option on and its `diagnosticLevel` at `DEBUG`.

2. Start the app from a cold start, so that Activities and Fragments are numbered from `#1`, and capture the decision log:

   ```
   adb logcat -s Sentry | grep --line-buffered "Nav3 effect: "
   ```

3. Take the steps the scenario describes in the first line of its golden file, e.g., open an Activity over another and go back.

4. Compare the captured lines with the scenario's golden transcript. If the golden file has a transcript for each API level, use the one
   under `## Below API 29` or `## API 29+` that matches the device.

The two show the same lines in different forms:

- Logcat has no counterpart for a transcript's `▶` and `=>` lines. Skip them.
- An event line or input line starts with `saw ` in a transcript. In logcat, it follows `Nav3 effect: `, with no indentation.
- A change line is nested under its event line in a transcript. In logcat, it follows `Nav3 effect: `, indented by `CHANGE_LINE_PREFIX`.
- Scenarios name their Activities and Fragments, e.g., `HomeActivity`, which needn't match the app's class names. Map each name in the
  transcript to the app's class that plays its part. A device names each Fragment `Dialog` or `Fragment` rather than after its class
  (see [Decision log](README.md#decision-log) in the README), so map a Fragment by its kind and number, e.g., `PickerDialog#1` to `Dialog#1`.

For instance, logcat shows the transcript in [Interpreting golden transcripts](#interpreting-golden-transcripts) as:

```
Nav3 effect: HomeActivity#1 resumed; selected: HomeActivity#1 effect
Nav3 effect:   unpublishing DetailActivity#1 effect
Nav3 effect:   publishing HomeActivity#1 effect
Nav3 effect: HomeActivity#1 effect resumed; selected: HomeActivity#1 effect
```

The check passes if the event lines, input lines, and change lines match, in order.

### When a device check fails

If lines are missing from the device's decision log but all of its other lines match, logcat may have dropped them, which has happened on an
API 28 emulator. Android 9 removes the lines of the app that logs the most when logcat's buffer is full, and the SDK logs a lot while its
`debug` option is on. Run the check again. To confirm the cause, look for `chatty` lines with `expire` in the output of `adb logcat -d`.

Otherwise, either Android doesn't produce the scenario's event order, or a line is logged differently on the JVM and on a
device. If the event order is wrong, change the scenario's steps to the device's order, regenerate the golden file, and run the device check
again. If the device check found a new kind of error, add it under
[Event orders that scenarios must get right](#event-orders-that-scenarios-must-get-right).

### The device check record

`src/test/resources/nav-state-publishing-device-checks.tsv` records the device checks that have passed. Each line names a golden file and
the API level of a device, and holds the date of the pass and a hash of the event lines, input lines, and change lines of the transcript that
the device's decision log matched. Only the script writes the record:

- When a check passes, the script adds or replaces the line for the golden file and the device's API level.
- When the device's decision log differs from the golden transcript, the script removes that line.

Each `GoldenScenario` has a `DeviceCheck`, which is written to the `# Device check:` line of the scenario's golden file:

- A scenario that the script has a check for must pass `DeviceCheck.Recorded`.
- Every other scenario must pass `DeviceCheck.NotChecked` with the reason, e.g., that no app flow produces the scenario's event order. A
  check made by hand isn't recorded, so its scenario also passes `DeviceCheck.NotChecked`, and the reason must say which device the
  scenario's steps were taken from.

`NavStatePublishingDeviceChecksTest` fails in each of these cases:

- A golden file's event lines, input lines, or change lines have changed since a recorded device check of its transcript passed. Run the
  script for that golden file again, on a device with the recorded API level. If no such device is available, delete the line from the record.
- A scenario with `DeviceCheck.Recorded` has a transcript without a recorded device check. A golden file with a transcript for each API
  level needs one recorded on a device below API 29 and one on a device with API 29+.
- A scenario with `DeviceCheck.NotChecked` has a recorded device check.

The test only detects a transcript that has changed. A device can also start to log different lines while the transcript stays the same,
e.g., after a change to `NavEventSource` or `NavActivityWatcher`, so run the device checks after the changes that
[Device checks](#device-checks) lists even if the test passes.

## Event orders that scenarios must get right

Which nav effect is published depends on the policy and on the order of events it's fed. The policy is ordinary deterministic code in one
place (`NavEffectSelector.selectedEffect`), which `NavEffectSelectorTest` and the golden scenarios check well. The event order is where
mistakes happen: when the golden scenarios were first checked against a device, every error found was in a scenario's event order, not in
the policy.

A golden scenario's steps are an event order written by hand, so a scenario is only as accurate as its author's understanding of Android. If
Android never produces a scenario's order, its golden test passes while pinning behavior users don't actually see. That's worse than a
missing test because it looks verified. This section lists the event orders that scenarios have gotten wrong in the past, so that you know
what to check when you write or review a scenario. Add an error to the matching subsection when a [device check](#device-checks) finds a new
kind, or add a subsection if no existing one matches.

Each subsection covers one event order. It says what Android does, whether a Robolectric test with real Activities and Fragments would
reproduce that order, and which errors device checks have found in scenarios. A JVM scenario reproduces none of these orders, and only a
device reproduces all of them. Robolectric reproduces the order within each component, but the order *between* components, the riskiest
part, still has to be written by hand.

### Composition timing

Compose composes content once its view is attached to a window. `LifecycleRegistry` replays earlier events to a new observer only after the
current dispatch, so a nav effect registered during composition receives its earlier lifecycle events after its first back stack update.

Robolectric mostly reproduces this order.

Errors found:

- A scenario attached a nav effect after its lifecycle had replayed its earlier events. On a device, the nav effect's first back stack
  update comes first.
- A scenario attached the nav effect of a Compose `Dialog` directly. On a device, Compose composes the `Dialog`'s content while it adds its
  own lifecycle observer, so the nav effect receives its earlier lifecycle events after its first back stack update.
- A scenario composed a Fragment added to a running Activity after the Fragment started. On a device, the Fragment composes while its view
  is still `CREATED`.
- A scenario composed a Navigation 2 destination after the destination resumed. On a device, `NavHost` composes the destination while it's
  still `CREATED`, so its `SentryNavEffect` isn't published until the destination resumes.

### Fragment lifecycles

`FragmentManager` destroys a replaced Fragment's view, so popping back to the Fragment creates a new view lifecycle. `FragmentManager` also
moves an Activity's Fragments through their lifecycles in the order the Fragments were added.

Robolectric reproduces this order.

Errors found:

- A scenario restarted a replaced Fragment's nav effect on pop. On a device, popping back creates a new nav effect.
- A scenario paused and stopped an Activity's Fragments most recently added first. On a device, `FragmentManager` pauses, stops, starts, and
  resumes them in the order they were added, so a host Fragment pauses before a dialog shown over it.
- A scenario destroyed an Activity's Fragments most recently added first. On a device, `FragmentManager` destroys each `DialogFragment`
  first, then the Fragments in a container, in the order they were added. If the Fragments are in different containers, the order is
  arbitrary, so a scenario can only pin the order for Fragments in one container.

### Window composition order

A dialog's window can compose before the content of the Fragment beneath it. An Activity recreated in split screen keeps its window, so its
content composes before the Activity resumes.

Robolectric doesn't reproduce this order reliably, since it only approximates windows.

Errors found:

- A scenario showed a dialog over a running Fragment. On a device, a dialog shown at launch, or restored after a configuration change,
  composes before the Fragment beneath it, so the nav effect that arrives last isn't the one on top.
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

The golden tests and the device check both compare the lines in `NavDecisionLog`, so a change to what `NavEffectSelector` or
`NavStatePublisher` logs is a change in behavior, even if no nav state is published differently. The `NavDecisionLog` KDoc states
the rules that every line must follow, and the KDoc of `NavEffectSelector` and of `NavStatePublisher` states the rules for the lines
that each class writes. To change the lines:

1. Regenerate the golden files with the command in [Golden tests](#golden-tests).

2. Review the diff of the golden files as part of the change. Only the lines you meant to change may differ. If a `publishing`,
   `unpublishing`, or `retrying` line was added, removed, or moved, the policy changed too, and the change must be reviewed as a change to the policy.

3. Run a [device check](#device-checks) of each affected scenario, and check that each new or changed line appears in logcat as it does in
   the golden file. A line that appears only on the JVM, or that differs between the JVM and a device, makes the device check fail.

### Best practices

1. Take event orders from a device. When adding or changing a scenario, run a [device check](#device-checks) of the matching flow, and match
   the scenario's steps to the decision log the device writes. If no device check of the scenario can be recorded, e.g., because no app
   flow produces its order, say why in the scenario's `DeviceCheck.NotChecked`.

2. Review a change to a scenario's steps as carefully as a change to the policy.

3. Check golden files against a device after changing the policy or a scenario. A device check catches a scenario that has drifted from what
   Android does. A more realistic simulation only narrows that gap.

4. Test each part where it's simplest to. A rule of the policy belongs in `NavEffectSelectorTest`, which states facts without any Android
   types. The event that an Android signal is converted into belongs in `NavEventSourceTest`. Events no app flow produces, such as missing
   scopes, missing callbacks, and exceptions, belong in `NavStatePublisherTest` or `NavStatePipelineTest`, where a scenario's realism
   doesn't matter. `NavStatePipelineTest`'s fixture still fires an Activity's callbacks in the order Android does, as a test that skips one
   can pass for the wrong reason.
