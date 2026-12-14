#!/bin/sh
# Runs commands against droidsim (`android apksim`), the Android CLI's undocumented device that
# runs an app as a host process on the real AOSP framework (API 37), without an emulator or KVM.
# https://gist.github.com/tajchert/ccc05e87d94c3ab19b3e986afd504d0a describes what it supports.
#
# Usage:
#   droidsim.sh install     download the pinned Android CLI and its apksim pack, if missing
#   droidsim.sh run CMD...  start droidsim's adbd, run CMD with ANDROID_SERIAL and adb on PATH,
#                           stop adbd, and exit with CMD's status
#
# Linux x86_64 only, as in CI. The adbd log goes to $DROIDSIM_LOG.
set -eu

android_cli_version=1.1.17205650
android_cli_sha256=b212fd14721f4d8eb384da72901230546bc67277a211eb1f41ef32f964896981
# The official launcher installs the CLI to this path. Keep it in sync with the cache paths in
# .github/workflows/ui-tests-droidsim.yml.
android_cli="$HOME/.android/bin/android-cli"
# droidsim's adbd registers itself with the adb server as emulator-<port - 1>.
adbd_port=5555
serial=emulator-5554
log=${DROIDSIM_LOG:-build/droidsim-adbd.log}

export ANDROID_CLI_APKSIM=1

usage() {
  printf 'Usage: %s install | run CMD...\n' "$0" >&2
  exit 2
}

install_droidsim() {
  if [ -x "$android_cli" ] &&
    printf '%s  %s\n' "$android_cli_sha256" "$android_cli" | sha256sum --check --status; then
    printf 'Android CLI %s is already installed\n' "$android_cli_version"
  else
    url="https://dl.google.com/android/cli/$android_cli_version/linux_x86_64/android-cli"
    mkdir -p "$(dirname "$android_cli")"
    curl --fail --silent --show-error --location --retry 3 --max-time 600 \
      -o "$android_cli.download" "$url"
    printf '%s  %s\n' "$android_cli_sha256" "$android_cli.download" | sha256sum --check
    chmod +x "$android_cli.download"
    mv "$android_cli.download" "$android_cli"
  fi
  # Downloads the apksim pack to ~/.android/cli/packs/<version> on first use.
  timeout 600 "$android_cli" --no-metrics apksim -- version
}

stop_adbd() {
  # adbd, the apksim launcher and every engine it starts share adbd's process group.
  kill -TERM "-$adbd_pid" 2>/dev/null || true
}

run_on_droidsim() {
  sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?ANDROID_HOME is not set}}
  PATH="$sdk/platform-tools:$PATH"
  export PATH

  mkdir -p "$(dirname "$log")"
  # setsid gives adbd its own process group, so stop_adbd reaches the whole process tree.
  setsid "$android_cli" --no-metrics apksim -- \
    adbd --headless --instance uitest --port "$adbd_port" >"$log" 2>&1 </dev/null &
  adbd_pid=$!
  trap stop_adbd EXIT
  trap 'exit 1' INT TERM

  timeout 60 adb -s "$serial" wait-for-device

  status=0
  ANDROID_SERIAL=$serial "$@" || status=$?
  exit "$status"
}

[ "$#" -gt 0 ] || usage
command=$1
shift
case $command in
  install) install_droidsim ;;
  run)
    [ "$#" -gt 0 ] || usage
    run_on_droidsim "$@"
    ;;
  *) usage ;;
esac
