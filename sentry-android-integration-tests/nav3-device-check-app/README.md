# nav3-device-check-app

The app that `scripts/check-nav3-golden-transcripts-on-device.py` drives to run device checks of the Nav3 golden transcripts.

A golden transcript records what the nav state pipeline of `sentry-android-navigation3` decides for a scenario, i.e., a
hand-written order of Android events. A device check runs the scenario's steps in this app on a device, and compares the transcript with the
decision log that the device writes to logcat. It validates the golden transcripts by showing whether Android produces each scenario's order
of events. See [TESTING.md](../../sentry-android-navigation3/src/main/kotlin/io/sentry/compose/navigation3/internal/lifecycle/TESTING.md)
for more info about golden tests and device checks.

## Contents

The scenarios live in `GoldenScenarios.kt` and `SeveralNavEffectsScenarios.kt`. The test app has a matching Activity or
Fragment for each of the scenario's Activities and Fragments:

| Class                                            | Content                                                                               |
|--------------------------------------------------|---------------------------------------------------------------------------------------|
| `HomeActivity`                                   | The content that its `content` intent extra names (see `HomeContent`).                |
| `DetailActivity`                                 | A nav effect, which is auto if an intent extra says so.                               |
| `TranslucentDetailActivity`                      | A nav effect in a see-through window, and a button that removes the nav effect.       |
| `SettingsActivity`                               | No nav effect, and a button that opens `HomeActivity`.                                |
| `PagerActivity`                                  | A `ViewPager2` with the pages that its `pages` intent extra names (see `PagerPages`). |
| `ListFragment`, `DetailFragment`, `MainFragment` | A nav effect each, hosted by `HomeActivity`.                                          |
| `PickerDialog`                                   | A `DialogFragment` with a nav effect, shown over `MainFragment`.                      |
| `ListPane`, `DetailPane`                         | Several nav effects, and an auto one, in Fragments side by side in `HomeActivity`.    |
| `FirstPage`, `SecondPage`, `ThirdPage`           | A nav effect each, as pages of `PagerActivity`.                                       |
| `PlainPage`                                      | No nav effect, as a page of `PagerActivity`.                                          |

An Activity or Fragment gets a nav effect by calling the test app's `ObservedNavDisplay` composable, which holds a back stack, the
`SentryNavEffect` that observes it, and the `NavDisplay` that shows it. See `NavEffectOwner` in `sentry-android-navigation3` for the
definition of a nav effect.

For the scenarios in which one Activity or Fragment has several nav effects, the `SeveralNavEffects` composable shows the nav effects that the
`nav-effects` intent extra names (see `NavEffects`), and a button for each way to add, remove, or navigate them. Some of them are auto nav
effects, i.e., those that the Sentry Android Gradle Plugin adds to a `NavDisplay`. The app isn't built with the plugin, so its
`InstrumentedNavDisplay` composable calls the plugin's entry point in `sentry-android-navigation3` itself.

The decision log names an Activity after its class and numbers it, so a device logs the Activities' names as listed in the transcripts. A device names a
Fragment `Fragment` or `Dialog`, so the script renames the Fragments in a transcript before comparing them.

## Run

Connect a device or emulator, then install the test app and run the following script from the repository root:

```bash
./gradlew -p sentry-android-integration-tests :nav3-device-check-app:installDebug
scripts/check-nav3-golden-transcripts-on-device.py [--serial SERIAL] [GOLDEN ...]
```

To record a scenario's steps manually, start its first Activity with the same extras passed by its flow in the script, e.g.:

```bash
adb shell am start -n io.sentry.tests.nav3.devicecheck/.HomeActivity --es content list-fragment
adb logcat -s Sentry | grep "Nav3 effect: "
```

Note that the test app doesn't send anything to Sentry's backend, as its DSN names a non-existent host.

## Adding a scenario

1. Add the scenario to `goldenScenarios` in `GoldenScenarios.kt`, or to `severalNavEffectsScenarios` in `SeveralNavEffectsScenarios.kt`,
   with `DeviceCheck.Recorded`, and generate its golden file.
2. Add to the app the Activities, Fragments, and buttons that the scenario's steps need. Follow the requirements below.
3. Add a flow and a `Check` to the script. If the scenario names a new Fragment, add the name to `FRAGMENT_NAMES`.
4. Run the script for the golden file on a device below API 29 and on one with API 29+, and commit the device check record.

## Requirements

A check compares every decision log line that the app's process writes with the scenario's transcript, so the app must do only what the
scenario describes:

- Give each Activity the class name that the scenario uses for it, e.g., `HomeActivity`.

- Set up each manual nav effect the way a real app would: call `SentryNavEffect` in the same composable as the `NavDisplay`, from an
  Activity's content or a Fragment's view. Don't change the timing of composition (e.g., by adding a delay) to make the device's log match a
  transcript. If the two differ, fix the scenario's steps instead (see "When a device check fails" in TESTING.md).

- Add a `ControlButton` for each step that the user takes inside the test app, and place it outside every `NavDisplay`. Keep every button
  reachable without navigating first, as an extra back stack update would show up as a difference from the transcript.

- Export each Activity that a scenario starts with and have it choose its content from intent extras. The script can then start each
  scenario in a new process.
