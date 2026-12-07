#!/usr/bin/env python3
"""Checks the Nav3 lease golden transcripts against a device.

Each golden in sentry-android-navigation3/src/test/resources/nav-lease-goldens pins what the nav lease
coordinator decides for a hand-written sequence of Android events. This script runs the matching flow in
the Android sample app on a device or emulator, collects the coordinator's trace from logcat, and diffs it
against the golden, so that a scenario whose events Android doesn't produce in that order shows up. See
TESTING.md in the lifecycle package for why that matters.

Requirements:
- One device or emulator connected (or pass --serial), with the sample app's debug build installed, e.g.:
    ./gradlew -p sentry-android-integration-tests :sentry-samples-android:installDebug
- The sample's SDK debug log on (the default in its debug build), so the trace reaches logcat.
- The Fragment flows need Fragment nav roots named after their Fragment's class, which
  feat(nav3): Name Fragment nav roots after their Fragment in lease traces adds.

Usage:
    scripts/check-nav3-lease-goldens-on-device.py [--serial SERIAL] [--sagp] [GOLDEN ...]

Pass --sagp for a sample built with -PuseSagp, whose nav roots are auto-instrumented instead of calling
SentryNavEffect. A check then compares against the golden's SAGP section, where it has one.

With no GOLDEN, checks every golden listed in CHECKS. Exits with 1 if any check fails.

How a check compares:
- From the golden, it takes the lines the coordinator traced (`saw` lines and the decisions under them),
  from the section for the device's API level, optionally starting at a given step.
- From the device, it takes the `Nav3 lease:` lines logged since the flow's mark, drops any event whose
  lines mention a name the check ignores (e.g., the sample's own launcher nav root), and optionally starts
  at the first line matching a pattern.
- It renames the golden's names to the sample's (e.g., HomeActivity to Nav3Activity), and numbers nav
  roots on both sides in order of first appearance, so that a device's earlier registrations don't matter.
"""

import argparse
import difflib
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GOLDEN_DIRECTORY = os.path.join(
    REPO, "sentry-android-navigation3", "src", "test", "resources", "nav-lease-goldens"
)
PACKAGE = "io.sentry.samples.android.debug"
MAIN_ACTIVITY = PACKAGE + "/io.sentry.samples.android.MainActivity"
TRACE_PREFIX = "Nav3 lease: "
LABEL = re.compile(r"\b([A-Z][A-Za-z0-9_]*)(#\d+)?\b")

serial = None
sagp = False
# The per-root gate's label for an auto-instrumented effect, which it numbers per nav root name.
GATE_EFFECT = re.compile(r"\b([A-Z][A-Za-z0-9_]*)'s auto-instrumented effect #(\d+)")
API_HEADING = re.compile(r"^#{2,3} (Below API 29|API 29\+)$")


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


def ui_nodes():
    """The visible nodes of the current screen, as (text, center x, center y)."""
    for attempt in range(3):
        shell("uiautomator", "dump", "/sdcard/nav3-lease-check.xml")
        try:
            root = ET.fromstring(shell("cat", "/sdcard/nav3-lease-check.xml"))
            break
        except ET.ParseError:
            # uiautomator sometimes writes an empty dump, e.g., while the screen is changing.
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
    """Waits until no new trace line has been logged for [quiet] seconds."""
    deadline = time.time() + timeout
    count = -1
    while time.time() < deadline:
        current = len(device_trace())
        if current == count:
            return
        count = current
        time.sleep(quiet)


MARK = "nav3-lease-check mark"
marks = 0


def mark():
    """Starts collecting the trace from now on, by logging a mark that the trace starts after.

    Logs a mark rather than clearing logcat, because `logcat -c` doesn't reliably clear every device's log.
    """
    global marks
    marks += 1
    shell("log", "-t", "Sentry", "-p", "d", "'%s %d'" % (MARK, marks))


def device_trace():
    output = adb("logcat", "-d", "-s", "Sentry:D", "-v", "raw").splitlines()
    current = "%s %d" % (MARK, marks)
    start = max((i for i, line in enumerate(output) if line.strip() == current), default=None)
    if start is None:
        raise RuntimeError("couldn't find the trace's start mark in logcat")
    return [line[len(TRACE_PREFIX):] for line in output[start + 1 :] if line.startswith(TRACE_PREFIX)]


# endregion

# region sample app flows

TABS = [
    "Single Stack",
    "Deep Link",
    "Multi-Activity",
    "Multi-Fragment",
    "Fragment: Overlay",
    "ViewPager2",
    "Multi-NavDisplay",
    "Custom",
    "Performance",
]


def launch_sample():
    """Opens the Nav3 sample from a stopped app, with the default setup, and marks the trace."""
    shell("am", "force-stop", PACKAGE)
    shell("cmd", "uimode", "night", "no")
    mark()
    shell("am", "start", "-n", MAIN_ACTIVITY)
    tap("Integrations", timeout=15)
    tap("Open Nav3 Activity")
    width, height = screen_size()
    for _ in range(5):
        if find("Launch Nav3 Sample", timeout=1):
            break
        shell("input", "swipe", str(width // 2), str(height * 4 // 5), str(width // 2), str(height // 3), "300")
    tap("Launch Nav3 Sample")
    find("Navigation 3", timeout=15)
    settle()


def open_tab(name):
    """Selects the Nav3 sample's tab [name], scrolling the tab row toward it."""
    width, _ = screen_size()
    for _ in range(6):
        position = find(name, timeout=1)
        if position:
            shell("input", "tap", str(position[0]), str(position[1]))
            settle()
            return
        visible = [(text, y) for text, _, y in ui_nodes() if text in TABS]
        if not visible:
            raise RuntimeError("Couldn't find the Nav3 sample's tabs")
        row_y = visible[0][1]
        target_index = TABS.index(name)
        visible_index = TABS.index(visible[0][0])
        start, end = (width * 4 // 5, width // 5) if target_index > visible_index else (width // 5, width * 4 // 5)
        shell("input", "swipe", str(start), str(row_y), str(end), str(row_y), "300")
    raise RuntimeError("Couldn't find the tab %r" % name)


def recreate_with_night_mode():
    """Recreates the top Activity by switching to night mode. Collect the trace before switching back."""
    shell("cmd", "uimode", "night", "yes")
    time.sleep(2)
    settle()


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


def flow_activity_over_activity():
    launch_sample()
    open_tab("Multi-Activity")
    tap("Open products Activity")
    settle()
    key("BACK")
    settle()


def flow_products_then(button):
    def flow():
        launch_sample()
        open_tab("Multi-Activity")
        tap("Open products Activity")
        settle()
        tap("Open Product 42")
        settle()
        tap(button)
        settle()
        key("BACK")
        settle()

    return flow


RECREATE = object()


def flow_panes(*taps):
    """Opens the Multi-NavDisplay panes, then taps each of [taps] in turn, or recreates for RECREATE."""

    def flow():
        launch_sample()
        open_tab("Multi-NavDisplay")
        tap("Open panes")
        settle()
        for text in taps:
            if text is RECREATE:
                recreate_with_night_mode()
            else:
                tap(text)
                settle()

    return flow


def flow_single_activity():
    launch_sample()
    open_tab("Single Stack")
    key("HOME")
    time.sleep(1.5)
    settle()
    shell("am", "start", "-n", MAIN_ACTIVITY)
    settle()


def flow_activity_recreated():
    launch_sample()
    recreate_with_night_mode()


def flow_fragment_replaced():
    launch_sample()
    open_tab("Multi-Fragment")
    tap("Open Products Fragment")
    settle()
    tap("Open Product 42")
    settle()
    tap("Go to Checkout")
    settle()
    key("BACK")
    settle()


def flow_view_pager_pages():
    launch_sample()
    open_tab("ViewPager2")
    tap("Open ViewPager2")
    settle()
    swipe_pager("next")
    swipe_pager("previous")


def flow_view_pager_plain_page():
    launch_sample()
    open_tab("ViewPager2")
    tap("Open ViewPager2")
    settle()
    swipe_pager("next")
    swipe_pager("next")
    mark()
    swipe_pager("next")
    swipe_pager("previous")


def flow_dialog_at_launch():
    launch_sample()
    open_tab("Fragment: Overlay")
    tap("Open Checkout dialog")
    settle()
    key("BACK")
    settle()


def flow_fragment_host_recreated():
    launch_sample()
    open_tab("Multi-Fragment")
    tap("Open Products Fragment")
    settle()
    recreate_with_night_mode()


def flow_dialog_restored():
    launch_sample()
    open_tab("Fragment: Overlay")
    tap("Open Checkout dialog")
    settle()
    mark()
    recreate_with_night_mode()


def flow_predictive_back():
    launch_sample()
    open_tab("Multi-Activity")
    tap("Open products Activity")
    settle()
    back_gesture(commit=False)
    back_gesture(commit=True)


# endregion

# region checks


class Check:
    def __init__(
        self,
        golden,
        flow,
        renames,
        ignore=(),
        golden_from=None,
        device_from=None,
        note=None,
        min_api=1,
        sagp_only=False,
        destruction_order_varies=False,
    ):
        self.golden = golden
        # The lowest API level whose devices can run the flow.
        self.min_api = min_api
        # Only a SAGP build shows the sample screen the check needs.
        self.sagp_only = sagp_only
        self.destruction_order_varies = destruction_order_varies
        self.flow = flow
        # Golden name -> sample name.
        self.renames = renames
        # Sample names whose events aren't part of the scenario, e.g., the nav root that opened it.
        self.ignore = ignore
        # (step, occurrence): compare the golden from its [occurrence]th step line equal to [step].
        self.golden_from = golden_from
        # Compare the device's trace from its first line matching this pattern.
        self.device_from = device_from
        self.note = note


ACTIVITY_FLOWS = {"HomeActivity": "Nav3Activity", "DetailActivity": "Nav3ProductsActivity"}
FROM_PRODUCTS = {"HomeActivity": "Nav3ProductsActivity"}
FRAGMENTS = {"HomeActivity": "Nav3FragmentsActivity"}
PANES = dict(FRAGMENTS, ListPane="Nav3ListPaneFragment", DetailPane="Nav3DetailPaneFragment")

CHECKS = [
    Check("single-activity", flow_single_activity, {"HomeActivity": "Nav3Activity"}),
    Check("activity-over-activity", flow_activity_over_activity, ACTIVITY_FLOWS),
    Check(
        "translucent-activity-over-leaseholder",
        flow_products_then("Go to Translucent Checkout"),
        dict(FROM_PRODUCTS, DetailActivity="Nav3TranslucentCheckoutActivity"),
        ignore=["Nav3Activity"],
    ),
    Check(
        "activity-without-nav-root-covers-leaseholder",
        flow_products_then("Plain Activity"),
        dict(FROM_PRODUCTS, SettingsActivity="Nav3PlainActivity"),
        ignore=["Nav3Activity"],
    ),
    Check("activity-recreated", flow_activity_recreated, {"HomeActivity": "Nav3Activity"}),
    Check(
        "fragment-replaced",
        flow_fragment_replaced,
        dict(FRAGMENTS, ListFragment="Nav3RootFragment", DetailFragment="Nav3RootFragment"),
        ignore=["Nav3Activity"],
    ),
    Check(
        "view-pager-pages-with-nav-roots",
        flow_view_pager_pages,
        {
            "PagerActivity": "Nav3FragmentsActivity",
            "FirstPage": "Nav3RootFragment",
            "SecondPage": "Nav3RootFragment",
            "ThirdPage": "Nav3RootFragment",
        },
        ignore=["Nav3Activity"],
    ),
    Check(
        "view-pager-page-without-nav-root",
        flow_view_pager_plain_page,
        {"PagerActivity": "Nav3FragmentsActivity", "FirstPage": "Nav3RootFragment"},
        golden_from=("▶ Android pauses FirstPage", 1),
        note="Compares the swipe to the plain page and back, from the sample's third nav root page.",
    ),
    Check(
        "dialog-fragment-shown-at-launch",
        flow_dialog_at_launch,
        dict(FRAGMENTS, MainFragment="Nav3RootFragment", PickerDialog="Nav3CheckoutSheetFragment"),
        ignore=["Nav3Activity"],
    ),
    Check(
        "fragment-host-recreated",
        flow_fragment_host_recreated,
        dict(FRAGMENTS, ListFragment="Nav3RootFragment"),
        ignore=["Nav3Activity"],
    ),
    Check(
        "dialog-fragment-restored-after-recreation",
        flow_dialog_restored,
        dict(FRAGMENTS, MainFragment="Nav3RootFragment", PickerDialog="Nav3CheckoutSheetFragment"),
        golden_from=("▶ Android creates HomeActivity", 2),
        device_from=r"^Nav3CheckoutSheetFragment#\d+ registered",
        note="Compares the restore only: the sample can only show the dialog at launch, not after its host.",
    ),
    Check(
        "sagp-manual-effect-in-pane-beside-leaseholder",
        flow_panes("App calls SentryNavEffect", "Navigate list 1", "App calls SentryNavEffect", "Navigate list 1"),
        PANES,
        ignore=["Nav3Activity"],
        device_from=r"^Nav3ListPaneFragment#\d+ registered",
        sagp_only=True,
    ),
    Check(
        "sagp-sibling-nav-display-in-pane-beside-leaseholder",
        flow_panes("NavDisplay 2", "Navigate list 2", "NavDisplay 1", "Navigate list 2"),
        PANES,
        ignore=["Nav3Activity"],
        device_from=r"^Nav3ListPaneFragment#\d+ registered",
        sagp_only=True,
    ),
    Check(
        "sagp-leaseholder-manual-effect-joins-and-leaves",
        flow_panes(
            "Detail pane",
            "App calls SentryNavEffect",
            "Navigate list 1",
            "App calls SentryNavEffect",
            "Navigate list 1",
        ),
        PANES,
        ignore=["Nav3Activity"],
        device_from=r"^Nav3ListPaneFragment#\d+ registered",
        sagp_only=True,
    ),
    Check(
        "sagp-leaseholder-first-nav-display-leaves",
        flow_panes("Detail pane", "NavDisplay 2", "Navigate list 2", "NavDisplay 1", "Navigate list 2"),
        PANES,
        ignore=["Nav3Activity"],
        device_from=r"^Nav3ListPaneFragment#\d+ registered",
        sagp_only=True,
    ),
    Check(
        "sagp-nested-nav-display-in-leaseholder",
        flow_panes("Detail pane", "Open nested NavDisplay", "Navigate nested", "Back list 1"),
        PANES,
        ignore=["Nav3Activity"],
        device_from=r"^Nav3ListPaneFragment#\d+ registered",
        sagp_only=True,
    ),
    Check(
        "sagp-nested-nav-display-leaves-with-its-outer",
        flow_panes("Detail pane", "Open nested NavDisplay", "Navigate nested", "NavDisplay 1"),
        PANES,
        ignore=["Nav3Activity"],
        device_from=r"^Nav3ListPaneFragment#\d+ registered",
        sagp_only=True,
    ),
    Check(
        "sagp-sibling-nav-displays-leave-together",
        flow_panes("Detail pane", "NavDisplay 2", "Both NavDisplays"),
        PANES,
        ignore=["Nav3Activity"],
        device_from=r"^Nav3ListPaneFragment#\d+ registered",
        sagp_only=True,
    ),
    Check(
        "sagp-pane-host-recreated-with-several-effects",
        flow_panes("App calls SentryNavEffect", "NavDisplay 2", RECREATE),
        PANES,
        ignore=["Nav3Activity"],
        device_from=r"^Nav3ListPaneFragment#\d+ registered",
        note="Compares the panes' destruction without its order, which varies between runs.",
        sagp_only=True,
        destruction_order_varies=True,
    ),
    # Predictive back gestures need API 33+.
    Check("predictive-back-between-activities", flow_predictive_back, ACTIVITY_FLOWS, min_api=33),
]

# endregion

# region comparison


def golden_lines(check, api):
    """The lines the coordinator traced in the golden, for [api], as the device logs them."""
    with open(os.path.join(GOLDEN_DIRECTORY, check.golden + ".txt"), encoding="utf-8") as file:
        lines = file.read().splitlines()

    # The golden's manual transcripts come first; transcripts of its SAGP run, if they differ, follow
    # under "## SAGP".
    sagp_start = next((i for i, line in enumerate(lines) if line.startswith("## SAGP")), None)
    if sagp_start is not None:
        lines = lines[sagp_start + 1 :] if sagp else lines[:sagp_start]

    sections = [i for i, line in enumerate(lines) if API_HEADING.match(line)]
    if sections:
        wanted = "API 29+" if api >= 29 else "Below API 29"
        start = next(i for i in sections if API_HEADING.match(lines[i]).group(1) == wanted)
        end = next((i for i in sections if i > start), len(lines))
        lines = lines[start + 1 : end]

    if check.golden_from:
        step, occurrence = check.golden_from
        matches = [i for i, line in enumerate(lines) if line == step]
        if len(matches) < occurrence:
            raise RuntimeError("%s has no step %r (occurrence %d)" % (check.golden, step, occurrence))
        lines = lines[matches[occurrence - 1] :]

    traced = []
    for line in lines:
        if line == "    saw the main thread run a posted reelection":
            # The harness marks when it runs a posted reelection; the SDK doesn't log it.
            continue
        if line.startswith("    saw "):
            traced.append(line[len("    saw ") :])
        elif line.startswith("      "):
            traced.append("  " + line[len("      ") :])
    return traced


def without_ignored(lines, ignore):
    """[lines] without the events, and the decisions under them, that mention a name in [ignore]."""
    if not ignore:
        return lines
    pattern = re.compile(r"\b(%s)(#\d+)?\b" % "|".join(map(re.escape, ignore)))
    events, kept = [], []
    for line in lines:
        if line.startswith(" ") and events:
            events[-1].append(line)
        else:
            events.append([line])
    for event in events:
        if not any(pattern.search(line) for line in event):
            kept.extend(event)
    return kept


def renamed(lines, renames):
    """The golden's [lines], with names renamed to the sample's and nav roots numbered by appearance."""
    numbers, counts = {}, {}

    def replace(match):
        name, number = match.group(1), match.group(2)
        if name not in renames:
            return match.group(0)
        target = renames[name]
        if not number:
            return target
        key = (name, number)
        if key not in numbers:
            counts[target] = counts.get(target, 0) + 1
            numbers[key] = counts[target]
        return "%s#%d" % (target, numbers[key])

    return [LABEL.sub(replace, line) for line in lines]


def gate_effects_renumbered(lines, renames=None):
    """
    [lines] with the gate's auto-instrumented effects numbered by appearance, per name after [renames].

    A golden can give each of several nav roots its own name, numbering each one's effect #1, where the
    sample's nav roots share a name, and the gate numbers their effects #1, #2, and so on.
    """
    renames = renames or {}
    numbers, counts = {}, {}

    def replace(match):
        name = renames.get(match.group(1), match.group(1))
        key = (match.group(1), match.group(2))
        if key not in numbers:
            counts[name] = counts.get(name, 0) + 1
            numbers[key] = counts[name]
        return "%s's auto-instrumented effect #%d" % (match.group(1), numbers[key])

    return [GATE_EFFECT.sub(replace, line) for line in lines]


DESTRUCTION = re.compile(r"^([A-Z][A-Za-z0-9_]*)(#\d+ destroyed$|'s .* left the gate)")


def destruction_order_normalized(lines):
    """
    [lines] with each run of nav root destructions ordered by nav root name.

    Each destruction is an event and the decisions under it. Android destroys the Fragments of a
    destroyed Activity in an order that varies between runs, so a check of such a destruction compares
    its decisions without its order.
    """
    groups = []
    for line in lines:
        if line.startswith(" ") and groups:
            groups[-1].append(line)
        else:
            groups.append([line])
    result, run = [], []

    def flush():
        run.sort(key=lambda group: DESTRUCTION.match(group[0]).group(1))
        for group in run:
            result.extend(group)
        run.clear()

    for group in groups:
        if DESTRUCTION.match(group[0]):
            run.append(group)
        else:
            flush()
            result.extend(group)
    flush()
    return result


def renumbered(lines):
    """The device's [lines], with nav roots numbered by appearance."""
    numbers, counts = {}, {}

    def replace(match):
        name, number = match.group(1), match.group(2)
        if not number:
            return match.group(0)
        key = (name, number)
        if key not in numbers:
            counts[name] = counts.get(name, 0) + 1
            numbers[key] = counts[name]
        return "%s#%d" % (name, numbers[key])

    return [LABEL.sub(replace, line) for line in lines]


def run(check, api):
    check.flow()
    device = without_ignored(device_trace(), check.ignore)
    if any("FragmentViewLifecycleOwner" in line for line in device):
        raise RuntimeError(
            "Fragment nav roots are named FragmentViewLifecycleOwner: this build doesn't name them after "
            "their Fragment, which this check needs"
        )
    if check.device_from:
        pattern = re.compile(check.device_from)
        start = next((i for i, line in enumerate(device) if pattern.search(line)), None)
        # Keep the gate's lines about the nav root's effect, which come just before the nav root registers.
        if start:
            name = LABEL.match(device[start]).group(1)
            while start and (
                device[start - 1].startswith("  gate ")
                or device[start - 1].startswith("%s's auto-instrumented effect #" % name)
                and device[start - 1].endswith("registered with the gate")
            ):
                start -= 1
        device = device[start:] if start is not None else []
    if not device:
        raise RuntimeError("the device logged no lease trace; is the sample's SDK debug log on?")
    expected = renamed(gate_effects_renumbered(golden_lines(check, api), check.renames), check.renames)
    actual = renumbered(gate_effects_renumbered(device))
    if check.destruction_order_varies:
        expected = destruction_order_normalized(expected)
        actual = destruction_order_normalized(actual)
    return list(difflib.unified_diff(expected, actual, "golden (renamed)", "device", lineterm="", n=2))


# endregion


def main():
    global serial, sagp
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", help="the device to use, as adb devices lists it")
    parser.add_argument("--sagp", action="store_true", help="the sample was built with -PuseSagp")
    parser.add_argument("goldens", nargs="*", help="the goldens to check (default: all)")
    args = parser.parse_args()
    serial = args.serial
    sagp = args.sagp

    checks = CHECKS
    if args.goldens:
        unknown = set(args.goldens) - {check.golden for check in CHECKS}
        if unknown:
            parser.error("no check for: %s" % ", ".join(sorted(unknown)))
        checks = [check for check in CHECKS if check.golden in args.goldens]

    api = api_level()
    print("Checking %d golden(s) on API %d%s\n" % (len(checks), api, ", SAGP build" if sagp else ""))
    failures = 0
    try:
        for check in checks:
            if api < check.min_api:
                print("%-48s skipped (needs API %d+)" % (check.golden, check.min_api))
                continue
            if check.sagp_only and not sagp:
                print("%-48s skipped (needs a SAGP build)" % check.golden)
                continue
            try:
                diff = run(check, api)
            except RuntimeError as error:
                diff = ["error: %s" % error]
            status = "ok" if not diff else "DIFFERS"
            print("%-48s %s" % (check.golden, status))
            if check.note:
                print("    (%s)" % check.note)
            if diff:
                failures += 1
                print("\n".join("    " + line for line in diff) + "\n")
    finally:
        shell("cmd", "uimode", "night", "no")

    run_checks = [check for check in checks if api >= check.min_api and (sagp or not check.sagp_only)]
    print("\n%d of %d golden(s) match the device." % (len(run_checks) - failures, len(run_checks)))
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
