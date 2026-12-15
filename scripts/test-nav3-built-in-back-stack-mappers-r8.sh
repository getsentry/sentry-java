#!/usr/bin/env bash
# Verifies BackStackEntryMapper.SerialName and SerialNameAndProperties in R8-minified builds on a
# booted emulator or device. Each APK is launched once per mapper.
# See sentry-android-integration-tests/nav3-built-in-back-stack-mappers-r8-check/README.md.
#
# Usage:
#   test-nav3-built-in-back-stack-mappers-r8.sh             Build all APKs, then run them.
#   test-nav3-built-in-back-stack-mappers-r8.sh build DIR   Build all APKs into DIR.
#   test-nav3-built-in-back-stack-mappers-r8.sh run DIR     Install and run every APK built into DIR.
set -euo pipefail

module="nav3-built-in-back-stack-mappers-r8-check"
moduleDir="sentry-android-integration-tests/nav3-built-in-back-stack-mappers-r8-check"
appId="io.sentry.tests.nav3.r8"
tag="NAV3_R8_CHECK"
mappers=(SerialName SerialNameAndProperties)
adbTimeout=60

# Keeps timeouts visible where a caller discards adb's own output.
exec 3>&2

# Runs adb with a time limit, as a stalled emulator can otherwise block a command forever.
adb() {
  local status=0
  # macOS has no timeout command.
  perl -e 'alarm shift; exec @ARGV or die "$ARGV[0]: $!\n"' "$adbTimeout" adb "$@" 3>&- || status=$?
  # 128 + SIGALRM
  if [[ $status -eq 142 ]]; then
    echo "Timed out after ${adbTimeout}s: adb $*" >&3
  fi
  return "$status"
}

copyApk() {
  cp "${moduleDir}/build/outputs/apk/release/nav3-built-in-back-stack-mappers-r8-check-release.apk" "$1"
}

# Prints the subdirectory of DIR $1 that holds this script's APKs.
apkDirIn() {
  echo "$1/${module}"
}

build() {
  local outDir
  outDir="$(apkDirIn "$1")"
  mkdir -p "$outDir"
  # Otherwise run() would also run APKs for versions no longer tested.
  rm -f "$outDir"/*.apk
  for mode in full compat; do
    local fullMode=true
    [[ "$mode" == "compat" ]] && fullMode=false
    echo "Building R8 $mode mode APK (kotlinx floor)..."
    ./gradlew -p sentry-android-integration-tests ":${module}:assembleRelease" "-Pandroid.enableR8.fullMode=${fullMode}"
    copyApk "${outDir}/${mode}.apk"

    # Compat mode keeps more than full mode, so it's only tested with the floor, where it changes
    # the outcome for named companion objects (kotlinx.serialization's own R8 rules only cover them
    # from 1.10.0 on).
    [[ "$mode" == "compat" ]] && continue

    echo "Building R8 $mode mode APK (kotlinx latestStable)..."
    ./gradlew -p sentry-android-integration-tests ":${module}:assembleRelease" \
      "-Pandroid.enableR8.fullMode=${fullMode}" "-Pnav3CheckKotlinx=latestStable"
    copyApk "${outDir}/${mode}-kotlinx-latestStable.apk"
  done
}

# Saves what the device and the app were doing to DIR $1, for a launch that printed no result, and
# prints the parts that tell a hung app from a stalled device.
diagnose() {
  local dir="$1"
  local adbTimeout=20
  mkdir -p "$dir"
  echo "No result. Saving diagnostics to $dir"

  echo "--- Host load and busiest processes"
  uptime
  ps -Ao pcpu,etime,comm | sort -rn | head -5 || true

  adb logcat -b all -v threadtime -d > "$dir/logcat.txt" 2>&1 || true
  adb shell "cat /proc/loadavg; ps" > "$dir/processes.txt" 2>&1 || true
  adb shell dumpsys activity > "$dir/activity.txt" 2>&1 || true
  adb shell dumpsys window > "$dir/window.txt" 2>&1 || true
  adb shell cat /data/anr/traces.txt > "$dir/anr-traces.txt" 2>&1 || true

  # SIGQUIT makes ART append a process's stacks to traces.txt, if SELinux lets it write there. It
  # needs root, which emulator images without Google Play allow. pidof isn't an option, as API 23's
  # ignores the process name.
  local pids
  pids="$(tr -d '\r' < "$dir/processes.txt" |
    awk -v app="$appId" '$NF == app || $NF == "system_server" { printf "%s ", $2 }')"
  adb root > /dev/null 2>&1 || true
  adb wait-for-device || true
  adb shell "mkdir -p /data/anr; chmod 775 /data/anr; echo > /data/anr/traces.txt; \
    chmod 666 /data/anr/traces.txt; chown -R system:system /data/anr; restorecon -R /data/anr; \
    kill -3 $pids" > /dev/null 2>&1 || true
  sleep 3
  adb shell cat /data/anr/traces.txt > "$dir/stacks.txt" 2>&1 || true

  echo "--- Device load average: $(head -1 "$dir/processes.txt")"
  echo "--- Log lines about the app, crashes, ANRs, and restarts of Android"
  grep -aE "${appId}|ANR |Watchdog|am_(anr|crash)|init +: Service .* killed|boot_progress_start" \
    "$dir/logcat.txt" |
    grep -av "$tag" | tail -40 || true
  echo "--- Main threads of system_server and, if it's running, the app"
  tr -d '\r' < "$dir/stacks.txt" | awk '/^Cmd line:/; /^"main"/ { p = 1 } /^$/ { p = 0 } p'
}

# Installs and launches APK $1 to check mapper $2, prints its check's output, and fails unless the
# check passed. Saves diagnostics to DIR $3 if the check printed no result.
runApk() {
  local apk="$1"
  local mapper="$2"
  local diagnosticsDir="$3"
  adb uninstall "$appId" > /dev/null 2>&1 || true
  adb install "$apk" > /dev/null || { diagnose "$diagnosticsDir"; return 1; }
  # Leaves only this launch's lines in the log, so the previous launch's RESULT=PASS or crash can't
  # be read as this one's.
  adb logcat -b main -b crash -c || { diagnose "$diagnosticsDir"; return 1; }
  local launchOutput
  local launchStart=$SECONDS
  launchOutput="$(adb shell am start -W -n "${appId}/.BuiltInBackStackMappersActivity" \
    --es mapper "$mapper" 2>&1)" || true
  local launchSeconds=$((SECONDS - launchStart))
  # am prints no status if it couldn't launch the Activity, so there's no result to wait for.
  if ! grep -q "^Status:" <<< "$launchOutput"; then
    echo "am start -W didn't launch the app: ${launchOutput:-no output}"
    diagnose "$diagnosticsDir"
    return 1
  fi

  local output=""
  local pollEnd=$((SECONDS + 90))
  while ((SECONDS < pollEnd)); do
    output="$(adb logcat -d -s "${tag}:I" | grep "${tag}" || true)"
    if grep -q "RESULT=" <<< "$output"; then
      break
    fi
    if adb logcat -d -b crash | grep -q "$appId"; then
      break
    fi
    sleep 1
  done

  if [[ -n "$output" ]]; then
    sed -E "s/^.*${tag}: //" <<< "$output"
  fi
  if ! grep -q "RESULT=PASS" <<< "$output"; then
    adb logcat -d -b crash | grep -A 20 "$appId" || true
    if ! grep -q "RESULT=" <<< "$output"; then
      echo "am start -W returned after ${launchSeconds}s:"
      echo "$launchOutput"
      diagnose "$diagnosticsDir"
    fi
    return 1
  fi
  # The Activity checks SerialName if the extra is missing, so a launch that passed for the wrong
  # mapper would otherwise go unnoticed.
  if ! sed -E "s/^.*${tag}: //" <<< "$output" | tr -d '\r' | grep -qx "MAPPER=${mapper}"; then
    echo "Expected MAPPER=${mapper}, but the Activity checked another mapper."
    return 1
  fi
}

run() {
  local apkDir
  apkDir="$(apkDirIn "$1")"
  local failed=0
  shopt -s nullglob
  local apks=("$apkDir"/*.apk)
  if [[ ${#apks[@]} -eq 0 ]]; then
    echo "No APKs found in $apkDir"
    exit 1
  fi

  # Corrupted memory can crash any process, so a passing run needs to show whether there was any.
  adb logcat -b kernel -d |
    awk '/Bad page state/ { bad++ } END { printf "Kernel log: %d bad memory pages in %d lines\n", bad, NR }' || true

  for apk in "${apks[@]}"; do
    local name
    name="$(basename "$apk" .apk)"
    for mapper in "${mappers[@]}"; do
      echo "=== $name ($mapper)"
      if ! runApk "$apk" "$mapper" "$apkDir/diagnostics/$name-$mapper"; then
        echo "FAILED: $name ($mapper)"
        failed=1
        # Otherwise every remaining launch would wait for all of its timeouts.
        if ! adbTimeout=20 adb shell true; then
          echo "The device doesn't respond to adb, so the remaining launches were skipped."
          break 2
        fi
      fi
    done
  done

  if [[ $failed -ne 0 ]]; then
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
