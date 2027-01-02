#!/usr/bin/env python3
"""Runs device checks of the Nav3 golden transcripts.

Each golden file in sentry-android-navigation3/src/test/resources/nav-state-publishing-golden-transcripts
records what the nav state pipeline decides for a hand-written order of Android events. This script
runs the matching flow in the device check app, sentry-android-integration-tests/nav3-device-check-app, on a
device or emulator; collects the decision log from logcat; and diffs it against the golden transcript. A
scenario whose events Android doesn't produce in that order then shows up as a difference. See "Device
checks" in TESTING.md in the lifecycle package for more details.

Requirements:

- Exactly one device or emulator must be connected, or --serial must name one. The device check app must be
  installed on it:
    ./gradlew -p sentry-android-integration-tests :nav3-device-check-app:installDebug
  The app turns on the SDK's `debug` option, with its `diagnosticLevel` at `DEBUG`, so that the decision log
  reaches logcat.

- The device must have the Settings app, which the checks of dialog-fragment-restored-in-preserved-window
  and hidden-fragment-restored-in-preserved-window put in the other pane of a split screen. The script stops
  Settings before and after each of those checks.

Usage:

    scripts/check-nav3-golden-transcripts-on-device.py [--serial SERIAL] [GOLDEN ...]

With no GOLDEN, runs every check in CHECKS. Exits with 1 if any check fails.

A check starts its scenario's first Activity in a new process of the app, takes the scenario's steps, and
compares these lines:

- From the golden file: the event lines, filter lines, and change lines of the transcript for the
  device's API level.

- From the device: the `Nav3 effect: ` lines that the app's process has logged.

The app's Activities have the names that the scenarios give them, e.g., HomeActivity, so a check compares
their names as they are. A device names a Fragment `Fragment` or `Dialog` rather than after its class. Before
comparing, the check therefore renames each Fragment in the golden transcript to its name on a device (see
FRAGMENT_NAMES), and numbers the renamed Fragments by first appearance, which is the order in which a device
numbers them. An input line names a Fragment without a number, so it's only renamed.

The script records each result in RECORD, which NavStatePublishingDeviceChecksTest checks against the golden
files:

- When a check passes, the script adds or replaces the line for the golden file and the device's API level.
  The line contains the date and the SHA-256 hash of the event lines, filter lines, and change lines of the
  golden file's transcript for that API level, as the golden file has them, each followed by a line feed, in
  UTF-8.

- When the device's lines differ from the golden transcript, the script removes that line.

- When a check can't be completed, e.g., because a button isn't on screen, the script leaves the record as
  it is.
"""

import argparse
import datetime
import difflib
import fcntl
import hashlib
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GOLDEN_DIRECTORY = os.path.join(
    REPO,
    "sentry-android-navigation3",
    "src",
    "test",
    "resources",
    "nav-state-publishing-golden-transcripts",
)
RECORD = os.path.join(
    REPO, "sentry-android-navigation3", "src", "test", "resources", "nav-state-publishing-device-checks.tsv"
)
PACKAGE = "io.sentry.tests.nav3.devicecheck"
# The app that fills the other pane of a split screen, and the intent action that starts it.
SETTINGS = "com.android.settings"
SETTINGS_ACTION = "android.settings.SETTINGS"
LOG_PREFIX = "Nav3 effect: "
# A line of `logcat -v threadtime` with the SDK's tag: the process id, then the message.
LOG_LINE = re.compile(r"^\S+\s+\S+\s+(\d+)\s+\d+\s+\w\s+Sentry\s*: (.*)$")
EVENT_LINE_PREFIX = "    saw "
CHANGE_LINE_PREFIX = "      "
API_HEADING = re.compile(r"^## (Below API 29|API 29\+)$")

# The names that the scenarios give their Fragments, each with the name that a device gives the Fragment.
# See "Decision log" in the lifecycle package's README for how a device names a nav effect's owner.
FRAGMENT_NAMES = {
    "ListFragment": "Fragment",
    "DetailFragment": "Fragment",
    "MainFragment": "Fragment",
    "PickerDialog": "Dialog",
    "FirstPage": "Fragment",
    "SecondPage": "Fragment",
    "ThirdPage": "Fragment",
    "ListPane": "Fragment",
    "DetailPane": "Fragment",
}

serial = None


# region device


def adb(*args, check=True):
    command = ["adb"] + (["-s", serial] if serial else []) + list(args)
    result = subprocess.run(command, capture_output=True, text=True)
    if check and result.returncode != 0:
        raise RuntimeError("adb %s failed: %s" % (" ".join(args), result.stderr.strip()))
    return result.stdout


def shell(*args):
    return adb("shell", *args)


def api_level():
    return int(shell("getprop", "ro.build.version.sdk").strip())


def screen_size():
    match = re.search(r"(\d+)x(\d+)", shell("wm", "size"))
    return int(match.group(1)), int(match.group(2))


def app_task():
    """The id of the app's task and the task's (width, height), or None if the app has no task."""
    task = re.compile(r"\s*taskId=(\d+): %s/\S+ bounds=\[(\d+),(\d+)\]\[(\d+),(\d+)\]" % re.escape(PACKAGE))
    for line in shell("am", "stack", "list").splitlines():
        match = task.match(line)
        if match:
            left, top, right, bottom = map(int, match.groups()[1:])
            return match.group(1), (right - left, bottom - top)
    return None


def ui_nodes():
    """The visible nodes of the current screen, as (text, center x, center y)."""
    path = "/sdcard/nav3-device-check.xml"
    for attempt in range(3):
        adb("shell", "rm", "-f", path, check=False)
        adb("shell", "uiautomator", "dump", path, check=False)
        try:
            root = ET.fromstring(adb("shell", "cat", path, check=False))
            break
        except ET.ParseError:
            # While the screen is changing, uiautomator sometimes writes an empty dump or none.
            if attempt == 2:
                return []
            time.sleep(0.5)
    nodes = []
    for node in root.iter("node"):
        text = node.get("text") or node.get("content-desc") or ""
        bounds = re.findall(r"\d+", node.get("bounds", ""))
        if text and len(bounds) == 4:
            left, top, right, bottom = map(int, bounds)
            nodes.append((text, (left + right) // 2, (top + bottom) // 2))
    return nodes


def find(text, timeout=8.0):
    """The center of the first node whose text is [text], waiting up to [timeout] seconds."""
    deadline = time.time() + timeout
    while True:
        for node_text, x, y in ui_nodes():
            if node_text == text:
                return x, y
        if time.time() > deadline:
            return None
        time.sleep(0.5)


def tap(text, timeout=8.0):
    position = find(text, timeout)
    if position is None:
        raise RuntimeError("Couldn't find %r on screen" % text)
    shell("input", "tap", str(position[0]), str(position[1]))


def key(name):
    shell("input", "keyevent", name)


def settle(quiet=1.5, timeout=15.0):
    """Waits until no decision log line has been logged for [quiet] seconds."""
    deadline = time.time() + timeout
    count = -1
    while time.time() < deadline:
        current = len(device_log())
        if current == count:
            return
        count = current
        time.sleep(quiet)


MARK = "nav3-device-check mark"
marks = 0


def mark():
    """Logs a mark. device_log() returns only lines logged after the latest mark.

    The script logs a mark rather than clearing logcat, because `logcat -c` doesn't reliably clear every
    device's log.
    """
    global marks
    marks += 1
    shell("log", "-t", "Sentry", "-p", "d", "'%s %d'" % (MARK, marks))


def device_log():
    """The decision log lines that the app's process has logged since the latest mark, without their prefix.

    Other apps that use the SDK log to the same tag, so the lines of other processes are left out. Empty if
    the app isn't running.
    """
    pid = shell("pidof", PACKAGE).strip()
    output = adb("logcat", "-d", "-s", "Sentry:D", "-v", "threadtime").splitlines()
    logged = [(match.group(1), match.group(2)) for match in map(LOG_LINE.match, output) if match]
    current = "%s %d" % (MARK, marks)
    start = max((i for i, (_, message) in enumerate(logged) if message.strip() == current), default=None)
    if start is None:
        raise RuntimeError("couldn't find the mark in logcat")
    return [
        message[len(LOG_PREFIX) :]
        for line_pid, message in logged[start + 1 :]
        if line_pid == pid and message.startswith(LOG_PREFIX)
    ]


# endregion

# region steps


def start(activity, **extras):
    """Starts the app's [activity], or brings its task to the front, with [extras] as string intent extras."""
    arguments = [argument for name, value in extras.items() for argument in ("--es", name, value)]
    shell("am", "start", "-n", "%s/.%s" % (PACKAGE, activity), *arguments)


def launch(activity, shows, **extras):
    """Starts [activity] in a new process of the app, logs a mark first, and waits for the text [shows]."""
    shell("am", "force-stop", PACKAGE)
    mark()
    start(activity, **extras)
    wait_for(shows, timeout=20)


def reset_device():
    """Undoes what the steps of a check have changed outside the app: night mode and split screen."""
    shell("cmd", "uimode", "night", "no")
    leave_split_screen()


def wait_for(text, timeout=8.0):
    """Waits until [text] is on screen and the decision log is quiet."""
    if find(text, timeout) is None:
        raise RuntimeError("Couldn't find %r on screen" % text)
    settle()


def recreate_with_night_mode():
    """Recreates the top Activity by switching to night mode. Collect the log before switching back."""
    shell("cmd", "uimode", "night", "yes")
    time.sleep(2)
    settle()


starts_settings = False


def has_wm_shell_split_screen():
    """Whether the device has the `wm shell splitscreen` commands.

    A device without them has the split-screen windowing mode that `am start --windowingMode 3` names. The
    script has used the commands on API 37 and the windowing mode on API 28, and no other API level.
    """
    return "moveToSideStage" in adb("shell", "wm", "shell", "help", check=False)


def start_settings(in_split_screen):
    """Starts Settings in a new process, as the app for the other pane of a split screen.

    If [in_split_screen], starts Settings in one pane of a split screen, so that an app started afterwards
    opens in the other pane. Otherwise starts Settings in the full screen, so that enter_split_screen()
    finds its task behind the app's task.
    """
    global starts_settings
    starts_settings = True
    shell("am", "force-stop", SETTINGS)
    windowing_mode = ["--windowingMode", "3"] if in_split_screen else []
    shell("am", "start", *windowing_mode, "-a", SETTINGS_ACTION)
    time.sleep(3)


def enter_split_screen():
    """Puts the app's task in one pane of a split screen, with `wm shell splitscreen`.

    The device fills the other pane with the task that was in front before the app's task. Collect the log
    before leaving split screen, which recreates the app's Activity again.
    """
    task = app_task()
    if task is None:
        raise RuntimeError("the app has no task to put in split screen")
    # The last argument is the pane: 0 is the top or left one.
    shell("wm", "shell", "splitscreen", "moveToSideStage", task[0], "0")
    if not wait_for_app_task(lambda current: current is not None and current[1] != screen_size()):
        raise RuntimeError("the app's task didn't enter split screen")
    time.sleep(2)
    settle()


def resize_split_screen():
    """Resizes the panes of the split screen that start_settings(in_split_screen=True) has started."""
    width, height = screen_size()
    before = app_task()
    if before is None or before[1] == (width, height):
        raise RuntimeError("the app's task isn't in split screen")
    # The command takes the bounds of the pane that holds Settings, then the bounds of the task in that pane.
    bounds = ["0", "0", str(width), str(height // 3)]
    shell("am", "stack", "resize-docked-stack", *bounds, *bounds)
    if not wait_for_app_task(lambda task: task is not None and task[1] != before[1]):
        raise RuntimeError("the app's task didn't change size")
    time.sleep(2)
    settle()


def leave_split_screen():
    """Stops Settings if start_settings() has started it, which returns the app's task to the full screen."""
    global starts_settings
    if not starts_settings:
        return
    shell("am", "force-stop", SETTINGS)
    if not wait_for_app_task(lambda task: task is None or task[1] == screen_size()):
        raise RuntimeError("the app's task didn't leave split screen")
    starts_settings = False


def wait_for_app_task(condition, timeout=10.0):
    """Waits up to [timeout] seconds until [condition] holds for app_task(). Returns whether it does."""
    deadline = time.time() + timeout
    while not condition(app_task()):
        if time.time() > deadline:
            return False
        time.sleep(0.5)
    return True


def swipe_pager(direction):
    width, height = screen_size()
    left, right = width // 6, width * 5 // 6
    start, end = (right, left) if direction == "next" else (left, right)
    shell("input", "swipe", str(start), str(height * 3 // 5), str(end), str(height * 3 // 5), "250")
    time.sleep(1)
    settle()


def back_gesture(commit):
    """A held predictive back gesture from the left edge, committed or cancelled."""
    width, height = screen_size()
    y = str(height // 2)
    shell("input", "motionevent", "DOWN", "2", y)
    for x in (width // 18, width // 7, width // 4, width // 3):
        shell("input", "motionevent", "MOVE", str(x), y)
    time.sleep(1.5)
    if commit:
        shell("input", "motionevent", "MOVE", str(width * 2 // 3), y)
        shell("input", "motionevent", "UP", str(width * 2 // 3), y)
    else:
        for x in (width // 4, width // 9, 20, 2):
            shell("input", "motionevent", "MOVE", str(x), y)
        shell("input", "motionevent", "UP", "2", y)
    time.sleep(1.5)
    settle()


# endregion

# region flows


def flow_single_activity():
    launch("HomeActivity", shows="Home")
    tap("Navigate to Detail")
    wait_for("Detail")
    key("HOME")
    time.sleep(1.5)
    settle()
    start("HomeActivity")
    wait_for("Detail")


def flow_open_from_home(button, shows):
    """Opens another Activity from HomeActivity with [button], waits for the text [shows], and goes back."""

    def flow():
        launch("HomeActivity", shows="Home")
        tap(button)
        wait_for(shows)
        key("BACK")
        wait_for("Home")

    return flow


def flow_incoming_activity_leaves():
    launch("HomeActivity", shows="Home")
    tap("Open TranslucentDetailActivity")
    wait_for("Detail")
    tap("Remove nav effect")
    settle()
    key("BACK")
    wait_for("Home")


def flow_back_to_activity_without_nav_effect():
    launch("SettingsActivity", shows="Open HomeActivity")
    tap("Open HomeActivity")
    wait_for("Home")
    key("BACK")
    wait_for("Open HomeActivity")


def flow_activity_recreated():
    launch("HomeActivity", shows="Home")
    recreate_with_night_mode()


def flow_predictive_back():
    launch("HomeActivity", shows="Home")
    tap("Open DetailActivity")
    wait_for("Detail")
    back_gesture(commit=False)
    back_gesture(commit=True)


def flow_fragment_replaced():
    launch("HomeActivity", shows="List", content="list-fragment")
    tap("Replace with DetailFragment")
    wait_for("Detail")
    key("BACK")
    wait_for("List")


def flow_fragment_host_recreated():
    launch("HomeActivity", shows="List", content="list-fragment")
    recreate_with_night_mode()


def flow_dialog_over_fragment():
    launch("HomeActivity", shows="Main", content="main-fragment")
    tap("Show PickerDialog")
    wait_for("Picker")
    key("BACK")
    wait_for("Main")


def flow_dialog_at_launch():
    launch("HomeActivity", shows="Picker", content="main-fragment-with-dialog")
    key("BACK")
    wait_for("Main")


def flow_dialog_restored():
    launch("HomeActivity", shows="Main", content="main-fragment")
    tap("Show PickerDialog")
    wait_for("Picker")
    recreate_with_night_mode()


def flow_dialog_restored_in_preserved_window():
    """Changes the size of HomeActivity's window in split screen, which recreates it in the same window.

    A device with the `wm shell splitscreen` commands puts the app's task into split screen. Another device
    starts the app in split screen and resizes the panes. Entering split screen there makes Settings the
    resumed app, so Android pauses HomeActivity, sometimes before the dialog composes and sometimes after.
    """
    enters_split_screen = has_wm_shell_split_screen()
    start_settings(in_split_screen=not enters_split_screen)
    launch("HomeActivity", shows="Main", content="main-fragment")
    tap("Show PickerDialog")
    wait_for("Picker")
    if enters_split_screen:
        enter_split_screen()
    else:
        resize_split_screen()


def flow_hidden_fragment_restored_in_preserved_window():
    """Changes the size of HomeActivity's window as flow_dialog_restored_in_preserved_window does."""
    enters_split_screen = has_wm_shell_split_screen()
    start_settings(in_split_screen=not enters_split_screen)
    launch("HomeActivity", shows="List", content="list-fragment-with-hidden-fragment")
    if enters_split_screen:
        enter_split_screen()
    else:
        resize_split_screen()


def flow_view_pager(pages):
    """Swipes from the first page of a PagerActivity with [pages] to the second page and back."""

    def flow():
        launch("PagerActivity", shows="First", pages=pages)
        swipe_pager("next")
        swipe_pager("previous")

    return flow


def flow_several_nav_effects(nav_effects, *buttons, content="several-nav-effects"):
    """Shows [content] in HomeActivity with [nav_effects] (see NavEffects in the app), then taps [buttons]."""

    def flow():
        launch("HomeActivity", shows="First 1", **{"content": content, "nav-effects": nav_effects})
        for button in buttons:
            tap(button)
            settle()

    return flow


def flow_auto_effect_alone():
    flow_several_nav_effects("auto", "Navigate first")()
    key("HOME")
    time.sleep(1.5)
    settle()
    start("HomeActivity")
    wait_for("First 2")


def flow_pane_host_recreated():
    flow_several_nav_effects("manual-then-two-auto", content="panes")()
    recreate_with_night_mode()


def flow_compose_dialog():
    launch("HomeActivity", shows="Home")
    tap("Show Compose Dialog")
    wait_for("Picker")
    tap("Navigate to Picked")
    wait_for("Picked")
    tap("Close Dialog")
    wait_for("Home")


def flow_compose_dialog_restored():
    launch("HomeActivity", shows="Home")
    tap("Show Compose Dialog")
    wait_for("Picker")
    recreate_with_night_mode()


def flow_crossfade():
    launch("HomeActivity", shows="Login", content="crossfade")
    tap("Log in")
    wait_for("Home")
    tap("Navigate to Detail")
    wait_for("Detail")


def flow_nav2_destination_opens(nav_effects):
    """Opens a second Navigation 2 destination and goes back. Each destination has [nav_effects]."""

    def flow():
        flow_several_nav_effects(nav_effects, "Open cart", content="nav2-destinations")()
        key("BACK")
        settle()

    return flow


def flow_nav2_back_gesture():
    """Opens a second Navigation 2 destination, cancels a back gesture from it, then goes back with another."""
    flow_several_nav_effects("manual-then-auto", "Open cart", content="nav2-destinations")()
    back_gesture(commit=False)
    back_gesture(commit=True)


# endregion

# region checks


class Check:
    def __init__(self, golden, flow, min_api=1):
        self.golden = golden
        self.flow = flow
        # The lowest API level whose devices can run the flow.
        self.min_api = min_api


CHECKS = [
    Check("single-activity", flow_single_activity),
    Check("activity-over-activity", flow_open_from_home("Open DetailActivity", shows="Detail")),
    Check(
        "translucent-activity-over-activity",
        flow_open_from_home("Open TranslucentDetailActivity", shows="Detail"),
    ),
    Check("incoming-activity-leaves-before-outgoing-stops", flow_incoming_activity_leaves),
    Check(
        "activity-without-nav-effect-over-activity",
        flow_open_from_home("Open SettingsActivity", shows="Open HomeActivity"),
    ),
    Check("back-to-activity-without-nav-effect", flow_back_to_activity_without_nav_effect),
    Check("activity-recreated", flow_activity_recreated),
    # Predictive back gestures need API 33+.
    Check("predictive-back-between-activities", flow_predictive_back, min_api=33),
    Check("fragment-replaced", flow_fragment_replaced),
    Check("fragment-host-recreated", flow_fragment_host_recreated),
    Check("dialog-fragment-over-fragment", flow_dialog_over_fragment),
    Check("dialog-fragment-shown-at-launch", flow_dialog_at_launch),
    Check("dialog-fragment-restored-after-recreation", flow_dialog_restored),
    Check("dialog-fragment-restored-in-preserved-window", flow_dialog_restored_in_preserved_window),
    Check("hidden-fragment-restored-in-preserved-window", flow_hidden_fragment_restored_in_preserved_window),
    Check("view-pager-pages-with-nav-effects", flow_view_pager("nav-effects")),
    Check("view-pager-page-without-nav-effect", flow_view_pager("nav-effect-and-plain")),
    Check("crossfade-between-nav-effects", flow_crossfade),
    Check("compose-dialog-over-activity", flow_compose_dialog),
    Check("compose-dialog-restored-after-recreation", flow_compose_dialog_restored),
    Check("sagp-auto-effect-alone", flow_auto_effect_alone),
    Check("sagp-manual-then-auto", flow_several_nav_effects("manual-then-auto", "Navigate first")),
    Check("sagp-auto-then-manual", flow_several_nav_effects("auto-then-manual", "Navigate first")),
    Check(
        "sagp-manual-leaves",
        flow_several_nav_effects(
            "manual-then-auto", "Navigate first", "Toggle SentryNavEffect", "Navigate first"
        ),
    ),
    Check(
        "sagp-manual-effect-joins-and-leaves",
        flow_several_nav_effects(
            "auto", "Toggle SentryNavEffect", "Navigate first", "Toggle SentryNavEffect", "Navigate first"
        ),
    ),
    Check(
        "sagp-first-nav-display-leaves",
        flow_several_nav_effects(
            "auto", "Show second", "Navigate second", "Remove first", "Navigate second"
        ),
    ),
    Check(
        "sagp-nav-display-in-compose-dialog",
        flow_several_nav_effects("auto", "Show Dialog", "Navigate Dialog", "Close Dialog", "Navigate first"),
    ),
    Check("sagp-nav2-destination-opens", flow_nav2_destination_opens("auto")),
    Check(
        "sagp-nav2-destination-with-manual-effect-opens",
        flow_nav2_destination_opens("manual-then-auto"),
    ),
    # NavHost previews the destination beneath only on API 34+, which reports a back gesture's progress.
    Check("sagp-nav2-back-gesture", flow_nav2_back_gesture, min_api=34),
    Check("sagp-sibling-nav-displays-leave-together", flow_several_nav_effects("two-auto", "Remove both")),
    Check(
        "sagp-manual-effect-in-pane-beside-published-pane",
        flow_several_nav_effects(
            "auto",
            "Toggle SentryNavEffect",
            "Navigate first",
            "Toggle SentryNavEffect",
            "Navigate first",
            content="panes",
        ),
    ),
    Check(
        "sagp-sibling-nav-display-in-pane-beside-published-pane",
        flow_several_nav_effects(
            "auto", "Show second", "Navigate second", "Remove first", "Navigate second", content="panes"
        ),
    ),
    Check("sagp-pane-host-recreated-with-several-effects", flow_pane_host_recreated),
    Check(
        "sagp-auto-activity-over-manual-activity",
        flow_open_from_home("Open auto-instrumented DetailActivity", shows="Detail"),
    ),
    Check(
        "sagp-manual-effect-in-nav2-destination",
        flow_several_nav_effects(
            "manual-then-auto",
            "Navigate first",
            "Toggle SentryNavEffect",
            "Navigate first",
            content="nav2-destinations",
        ),
    ),
]

# endregion

# region comparison


def transcript(golden, api):
    """The lines of the transcript for [api] in the golden file named [golden]."""
    with open(os.path.join(GOLDEN_DIRECTORY, golden + ".txt"), encoding="utf-8") as file:
        lines = file.read().splitlines()

    sections = [i for i, line in enumerate(lines) if API_HEADING.match(line)]
    if sections:
        wanted = "API 29+" if api >= 29 else "Below API 29"
        start = next(i for i in sections if API_HEADING.match(lines[i]).group(1) == wanted)
        end = next((i for i in sections if i > start), len(lines))
        lines = lines[start + 1 : end]
    return lines


def transcript_hash(lines):
    """The hash that RECORD holds for a transcript with [lines]. The module docstring defines it."""
    digest = hashlib.sha256()
    for line in lines:
        if line.startswith(EVENT_LINE_PREFIX) or line.startswith(CHANGE_LINE_PREFIX):
            digest.update((line + "\n").encode("utf-8"))
    return digest.hexdigest()


def golden_lines(golden, api):
    """The event, filter, and change lines of the transcript for [api] in [golden], as a device logs them."""
    logged = []
    for line in transcript(golden, api):
        if line.startswith(EVENT_LINE_PREFIX):
            logged.append(line[len(EVENT_LINE_PREFIX) :])
        elif line.startswith(CHANGE_LINE_PREFIX):
            logged.append("  " + line[len(CHANGE_LINE_PREFIX) :])
    return logged


def with_device_names(lines):
    """The golden transcript's [lines], with each Fragment renamed to its name on a device."""
    fragment = re.compile(r"\b(%s)(?:#\d+)?\b" % "|".join(map(re.escape, FRAGMENT_NAMES)))
    numbers, counts = {}, {}

    def replace(match):
        device_name = FRAGMENT_NAMES[match.group(1)]
        if match.group(0) == match.group(1):
            return device_name
        if match.group(0) not in numbers:
            counts[device_name] = counts.get(device_name, 0) + 1
            numbers[match.group(0)] = counts[device_name]
        return "%s#%d" % (device_name, numbers[match.group(0)])

    return [fragment.sub(replace, line) for line in lines]


def run(check, api):
    reset_device()
    check.flow()
    device = device_log()
    if not device:
        raise RuntimeError("the app logged no decision log lines; is it installed, and still running?")
    expected = with_device_names(golden_lines(check.golden, api))
    return list(
        difflib.unified_diff(expected, device, "golden (with device names)", "device", lineterm="", n=2)
    )


# endregion

# region record

RECORD_HEADER = """\
# The device checks that have passed. scripts/check-nav3-golden-transcripts-on-device.py writes this file, and
# NavStatePublishingDeviceChecksTest checks it against the golden files. See "Device checks" in TESTING.md.
# Don't edit a line by hand. A line may be deleted.
#
# Columns, separated by tabs: golden file, API level of the device, date of the pass, and SHA-256 hash of the
# transcript's event lines, filter lines, and change lines.
"""


def update_record(key, recorded_pass):
    """Sets the line of RECORD for [key], a (golden, API level), to [recorded_pass], or removes it if None.

    [recorded_pass] is a (date, transcript hash). Returns whether RECORD held a line for [key] before.

    Holds a lock on RECORD meanwhile, so that runs of the script on two devices at once don't overwrite each
    other's lines.
    """
    with open(RECORD, "a+", encoding="utf-8") as file:
        fcntl.flock(file, fcntl.LOCK_EX)
        file.seek(0)
        passes = {}
        for line in file.read().splitlines():
            if line and not line.startswith("#"):
                golden, api, date, digest = line.split("\t")[:4]
                passes[(golden, int(api))] = (date, digest)

        existed = key in passes
        if recorded_pass is None:
            passes.pop(key, None)
        else:
            passes[key] = recorded_pass

        file.seek(0)
        file.truncate()
        file.write(RECORD_HEADER)
        for (golden, api), (date, digest) in sorted(passes.items()):
            file.write("\t".join([golden, str(api), date, digest]) + "\n")
    return existed


# endregion


def main():
    global serial
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", help="the device to use, as adb devices lists it")
    parser.add_argument("goldens", nargs="*", help="the golden files to check, without .txt (default: all)")
    args = parser.parse_args()
    serial = args.serial

    checks = CHECKS
    if args.goldens:
        unknown = set(args.goldens) - {check.golden for check in CHECKS}
        if unknown:
            parser.error("no check for: %s" % ", ".join(sorted(unknown)))
        checks = [check for check in CHECKS if check.golden in args.goldens]

    api = api_level()
    print("Checking %d golden file(s) on API %d\n" % (len(checks), api))
    today = datetime.date.today().isoformat()
    failures = 0
    try:
        for check in checks:
            if api < check.min_api:
                print("%-48s skipped (needs API %d+)" % (check.golden, check.min_api))
                continue
            removed = False
            try:
                diff = run(check, api)
                if diff:
                    removed = update_record((check.golden, api), None)
                else:
                    digest = transcript_hash(transcript(check.golden, api))
                    update_record((check.golden, api), (today, digest))
            except RuntimeError as error:
                diff = ["error: %s" % error]
            status = "ok" if not diff else "DIFFERS"
            print("%-48s %s" % (check.golden, status))
            if diff:
                failures += 1
                print("\n".join("    " + line for line in diff) + "\n")
            if removed:
                print("    Removed the pass recorded for API %d.\n" % api)
    finally:
        reset_device()

    run_checks = [check for check in checks if api >= check.min_api]
    print("\n%d of %d golden file(s) match the device." % (len(run_checks) - failures, len(run_checks)))
    print("The results are recorded in %s." % os.path.relpath(RECORD))
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
