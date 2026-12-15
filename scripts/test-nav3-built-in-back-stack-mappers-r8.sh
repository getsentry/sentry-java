#!/bin/sh
# Verifies BackStackEntryMapper.SerialName and SerialNameAndProperties in R8-minified builds on a
# booted emulator or device. Each APK is launched once per mapper.
# See sentry-android-integration-tests/nav3-built-in-back-stack-mappers-r8-check/README.md.
#
# Usage:
#   test-nav3-built-in-back-stack-mappers-r8.sh             Build all APKs, then run them.
#   test-nav3-built-in-back-stack-mappers-r8.sh build DIR   Build all APKs into DIR.
#   test-nav3-built-in-back-stack-mappers-r8.sh run DIR     Install and run every APK built into DIR.
set -eu

module="nav3-built-in-back-stack-mappers-r8-check"
moduleDir="sentry-android-integration-tests/nav3-built-in-back-stack-mappers-r8-check"
appId="io.sentry.tests.nav3.r8"
tag="NAV3_R8_CHECK"
mappers="SerialName SerialNameAndProperties"
# A launch reports in about 2s. The Activity reports at most 5s after its first composition, even
# if SentryNavEffect never records the back stack.
resultTimeoutSeconds=30
# An install or launch that ends without a check result is retried: a real failure logs RESULT=FAIL
# or crashes.
attempts=2

copyApk() {
  cp "${moduleDir}/build/outputs/apk/release/nav3-built-in-back-stack-mappers-r8-check-release.apk" "$1"
}

# Prints the subdirectory of DIR $1 that holds this script's APKs.
apkDirIn() {
  echo "$1/${module}"
}

build() {
  outDir="$(apkDirIn "$1")"
  mkdir -p "$outDir"
  # Otherwise run() would also run APKs for versions no longer tested.
  rm -f "$outDir"/*.apk
  for mode in full compat; do
    fullMode=true
    [ "$mode" = "compat" ] && fullMode=false
    echo "Building R8 $mode mode APK (kotlinx floor)..."
    ./gradlew -p sentry-android-integration-tests ":${module}:assembleRelease" "-Pandroid.enableR8.fullMode=${fullMode}"
    copyApk "${outDir}/${mode}.apk"

    # Compat mode keeps more than full mode, so it's only tested with the floor, where it changes
    # the outcome for named companion objects (kotlinx.serialization's own R8 rules only cover them
    # from 1.10.0 on).
    [ "$mode" = "compat" ] && continue

    echo "Building R8 $mode mode APK (kotlinx latestStable)..."
    ./gradlew -p sentry-android-integration-tests ":${module}:assembleRelease" \
      "-Pandroid.enableR8.fullMode=${fullMode}" "-Pnav3CheckKotlinx=latestStable"
    copyApk "${outDir}/${mode}-kotlinx-latestStable.apk"
  done
}

# Prints what the device was doing since the last log clear, to tell a launch that never started
# from an app that hung or was killed.
printDeviceState() {
  if windows="$(adb shell dumpsys window windows)"; then
    printf '%s\n' "$windows" | grep -E 'mCurrentFocus|mFocusedApp' || true
  fi
  echo "Log since the launch (ActivityManager, PackageManager, and errors from any tag):"
  if launchLog="$(adb logcat -d -b main -b system -b crash -v time 'ActivityManager:I' 'PackageManager:I' '*:E')"; then
    printf '%s\n' "$launchLog" | tail -n 150
  fi
}

# Installs APK $1. Returns 2 if the package manager doesn't have it afterwards.
installApk() {
  adb uninstall "$appId" > /dev/null 2>&1 || true
  # On API 23, adb install can exit 0 without installing the APK, so the package manager is asked.
  if installOutput="$(adb install "$1" 2>&1)" && installedPath="$(adb shell pm path "$appId")"; then
    case "$installedPath" in *package:*) return 0 ;; esac
  fi
  printf 'The APK is not installed. adb install printed:\n%s\n' "$installOutput"
  return 2
}

# Launches the installed app to check mapper $1 and prints its check's output. Returns 0 if the
# check passed, 1 if it failed or crashed, and 2 if the Activity didn't start or reported nothing in
# time.
launch() {
  launchMapper="$1"
  # Leaves only this launch's lines in the log, so the previous launch's RESULT=PASS or crash can't
  # be read as this one's.
  adb logcat -b main -b system -b crash -c || return 1
  if ! startOutput="$(adb shell am start -W -n "${appId}/.BuiltInBackStackMappersActivity" --es mapper "$launchMapper")"; then
    printf '%s\n' "$startOutput"
    return 1
  fi
  # am start -W prints a Status line once the Activity starts, and an error or nothing otherwise.
  case "$startOutput" in
    *Status:*) ;;
    *)
      printf 'am start -W did not start the Activity. It printed:\n%s\n' "$startOutput"
      printDeviceState
      return 2
      ;;
  esac

  output=""
  crashLog=""
  elapsed=0
  while [ "$elapsed" -lt "$resultTimeoutSeconds" ]; do
    tagLog="$(adb logcat -d -s "${tag}:I")" || return 1
    output="$(printf '%s\n' "$tagLog" | tr -d '\r' | sed -n "s/^.*${tag}: //p")"
    case "$output" in *RESULT=*) break ;; esac
    crashLog="$(adb logcat -d -b crash)" || return 1
    case "$crashLog" in *"$appId"*) break ;; esac
    crashLog=""
    sleep 1
    elapsed=$((elapsed + 1))
  done

  if [ -n "$output" ]; then
    printf '%s\n' "$output"
  fi
  case "$output" in
    *RESULT=PASS*) ;;
    *RESULT=*) return 1 ;;
    *)
      if [ -n "$crashLog" ]; then
        printf '%s\n' "$crashLog"
        return 1
      fi
      printf 'No RESULT within %ss. am start -W printed:\n%s\n' "$resultTimeoutSeconds" "$startOutput"
      printDeviceState
      return 2
      ;;
  esac
  # The Activity checks SerialName if the extra is missing, so a launch that passed for the wrong
  # mapper would otherwise go unnoticed.
  if ! printf '%s\n' "$output" | grep -qx "MAPPER=${launchMapper}"; then
    echo "Expected MAPPER=${launchMapper}, but the Activity checked another mapper."
    return 1
  fi
}

# Installs APK $1 and launches it to check mapper $2, and fails unless the check passed.
runApk() {
  attempt=1
  while :; do
    status=0
    installApk "$1" || status=$?
    if [ "$status" -eq 0 ]; then
      launch "$2" || status=$?
    fi
    if [ "$status" -ne 2 ] || [ "$attempt" -ge "$attempts" ]; then
      return "$status"
    fi
    attempt=$((attempt + 1))
    echo "Reinstalling and retrying (attempt $attempt of $attempts)..."
  done
}

run() {
  apkDir="$(apkDirIn "$1")"
  failed=0
  found=0
  for apk in "$apkDir"/*.apk; do
    [ -e "$apk" ] || continue
    found=1
    name="$(basename "$apk" .apk)"
    for mapper in $mappers; do
      echo "=== $name ($mapper)"
      if ! runApk "$apk" "$mapper"; then
        echo "FAILED: $name ($mapper)"
        failed=1
      fi
    done
  done
  if [ "$found" -eq 0 ]; then
    echo "No APKs found in $apkDir"
    exit 1
  fi

  if [ "$failed" -ne 0 ]; then
    echo "Nav3 Built-in Back Stack Mappers R8 check failed."
    exit 1
  fi
  echo "Nav3 Built-in Back Stack Mappers R8 check passed."
}

case "${1:-}" in
  build) build "${2:?Usage: $0 build DIR}" ;;
  run) run "${2:?Usage: $0 run DIR}" ;;
  "")
    apkDir="${moduleDir}/build/r8-check-apks"
    build "$apkDir"
    run "$apkDir"
    ;;
  *)
    echo "Usage: $0 [build DIR | run DIR]"
    exit 1
    ;;
esac
