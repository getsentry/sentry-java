# nav3-built-in-mappers-r8-app

Checks that `BackStackEntryMapper.SerialName` and `BackStackEntryMapper.SerialNameAndProperties` work after R8 obfuscation:

- The names, `unknown_entry_reason`s, and arguments that `SentryNavEffect` records in the `android_navigation` context match expectations.
- The mappers' kotlinx.serialization compatibility checks pass.
- R8 actually obfuscates a representative class, and the fields of a class whose properties are recorded.

The app uses kotlinx.serialization's consumer rules and its own `proguard-rules.pro`; the SDK supplies no keep rules for app serialization
classes.

The tests are in `nav3-built-in-mappers-r8-tests`. They run in their own app and process because tests inside this app would need extra keep
rules, and those could hide problems that R8 causes in real apps.

## Run

Boot an emulator or device, then run:

```bash
./gradlew -p sentry-android-integration-tests :nav3-built-in-mappers-r8-tests:connectedCheck
```

This installs the app on every connected device. To pick one, set `ANDROID_SERIAL`.

Keep the device awake and unlocked. The tests read the report from the screen, so they can time out otherwise.

| Property                      | Values                                                                                                                  |
|-------------------------------|-------------------------------------------------------------------------------------------------------------------------|
| `-Pandroid.enableR8.fullMode` | `true` (default) or `false`, for compat mode                                                                            |
| `-Pnav3CheckKotlinx`          | `floor` (default) or `latestStable`, the first and last stable versions in `gradle/kotlinx-serialization-versions.json` |

CI runs both the floor and latestStable in R8 full mode – and also the floor in compat mode – in order to cover older named-companion rules.
Each test launches the app with one mapper and fails unless the report it shows ends in `RESULT=PASS`.

CI also runs `sentry-android-navigation3`'s unit tests against every version in that file, including the latest release candidate. This check
doesn't run against the release candidate.

## Handle a failing update

`gradle/kotlinx-serialization-versions.json` lists the floor, the latest stable release, and the latest release candidate, if there's one
newer than the latest stable release. Jr. updates the last two via a periodic task.

**Compilation failure:** if the release requires newer Kotlin, leave the PR open, file a linked Kotlin upgrade issue, and merge after the
upgrade and passing checks. The release remains untested here; apps with newer compilers may still work.

**Test failure:** investigate changes to serializer lookup, serial descriptors, or R8 rules. Fix incorrect names or unexpected `/unknown`
results or arguments, then merge the fix with the update.

Preserve support for the floor in either case; see "Version floor" in the `kotlinx` package README.
