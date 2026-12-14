Ui tests for Android
===========
Here will be put all ui tests for Android, running through Google's Espresso.
By default the envelopes sent to relay are caught by a mock server which allows us to check the envelopes sent.

# How to use

Simply run `./gradlew -p sentry-android-integration-tests :sentry-uitest-android:connectedCheck` to run all ui tests (requires a connected device, either physical or an emulator).

# CI
CI runs these tests on a GitHub Actions emulator in the AGP matrix workflow (`.github/workflows/agp-matrix.yml`).
The emulator must not be an ATD image: PixelCopy returns no data there, and the replay tests need it.
Before the emulator runs, `.github/workflows/ui-tests-droidsim.yml` runs the tests on droidsim (API 37), which needs no emulator. `scripts/droidsim.sh` installs it and runs commands against it.

# Troubleshooting

There is an issue with Android 11+ (Xiaomi only?).
In order to start an activity from the background (which the test orchestrator does internally), the app needs a special permission, which cannot be granted without user interaction.
To allow it on the device go in Settings -> apps -> manage apps -> Select the app, like `Sentry End2End Tests` -> Other permissions -> `Display pop-up windows while running in the background`.
The path may be different on other devices.
On older versions of Android there is no problem.

For this reason we cannot use the `testInstrumentationRunnerArguments["clearPackageData"] = "true"` in the build.gradle file, as clearing package data resets permissions.
This flag is used to run each test in its own instance of Instrumentation. This way they are isolated from one another and get their own Application instance.
More on https://developer.android.com/training/testing/instrumented-tests/androidx-test-libraries/runner#enable-gradle 

