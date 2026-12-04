# Verifying changes to the nav lease

This note is about how to tell whether a change to this package is right, and why some ways of checking are more trustworthy than
others. The [README](README.md) describes the lease policy itself and how its trace and golden tests work.

## Two things can be wrong

A lease decision depends on two things:

- **The policy:** given a sequence of events (lifecycle changes, Activity callbacks, back stack updates), which nav root gets the lease.
  The policy is ordinary deterministic code, and the golden scenarios and `NavLeaseCoordinatorTest` check it well.
- **The order of events Android produces.** The policy is only as good as the sequence it's fed, and Android doesn't document that
  sequence. It differs by API level, by component (Activity, Fragment, dialog window, Compose composition), and by gesture.

In practice, the second is where mistakes happen. When the golden scenarios were first checked against a device, every error found was
in a scenario's event order, not in the policy.

## Why a passing golden test can still be wrong

A golden scenario is a sequence of events written by hand, from someone's understanding of Android. The golden file then pins what the
policy does with that sequence. If the sequence is one Android never produces, the test passes while pinning behavior no user sees, and
it says nothing about the sequence users actually hit.

That's worse than a missing test, because it looks verified. So a scenario's event order is a claim that needs checking, separately from
the policy's output.

## What each way of testing makes real

| Ordering fact | Scenario on the JVM (`NavLeaseGoldenTest`) | Robolectric with real Activities and Fragments | Device |
|---|---|---|---|
| When a composition's effects run relative to lifecycle events. Compose composes once a view is attached to a window, and `LifecycleRegistry` replays earlier events to a new observer only after the current dispatch | Written by hand | Mostly real | Real |
| What `FragmentManager` does to views. A replaced Fragment's view is destroyed, so popping back creates a new view lifecycle | Written by hand | Real | Real |
| The order in which windows compose. A dialog's window can compose before the content of the Fragment beneath it | Written by hand | Unreliable: Robolectric only approximates windows | Real |
| How callbacks differ by API level. API 29 added pre- and post- callbacks, and reports an Activity's destruction after its Fragments are destroyed | Written by hand, per API level | Real for the configured SDK level | Real for that device |
| System-driven transitions between Activities: the order in which A pauses, B is created, and A stops, or a predictive back gesture starting the Activity beneath without resuming it | Written by hand | Written by hand: you drive each Activity yourself | Real |

Robolectric makes more of each component real, but the order *between* components, the riskiest part, still has to be written by hand.
Only a device makes every row real.

## Practices

1. **Treat golden scenarios as the policy's spec, and their event orders as claims.** Review a change to a scenario's steps as carefully
   as a change to the policy.
2. **Take event orders from a device.** When adding or changing a scenario, run the matching flow in the sample app with the SDK's debug
   log on and match the scenario to the device's trace. Say in the scenario's description where its order comes from when it isn't
   from a device, e.g., because no app flow produces it.
3. **Check goldens against a device after changing the policy or a scenario.** A device check catches a scenario that has drifted from
   what Android does. A more realistic simulation only narrows that gap. `scripts/check-nav3-lease-goldens-on-device.py` runs the
   sample app's flow for each golden it knows, and diffs the device's trace against the golden's section for the device's API level.
   When you add a golden that an app flow can reproduce, add a check for it there.
4. **Run scenarios in every configuration whose events differ.** Each scenario runs below API 29 and on API 29+, and as a SAGP build.
   Check a SAGP build on a device with the script's `--sagp` flag.
5. **Trace every decision, including decisions to do nothing.** A silent decision makes different paths produce the same transcript, so
   a golden can't show which path ran or that one changed.
6. **Leave events no app flow produces to unit tests.** Missing scopes, races, and defensive checks belong in `NavLeaseCoordinatorTest`,
   where a scenario's realism doesn't matter.

## Errors found so far

These show the kinds of errors to expect. Add to the list when a device check finds a new kind.

- **Composition timing:** a scenario attached an effect after its lifecycle had replayed its events to the coordinator. On a device, the
  first back stack update comes first. Fragments added to a running Activity compose while their view is still `CREATED`, not after
  they start.
- **Fragment views:** a scenario restarted a replaced Fragment's nav root on pop. On a device, the replaced Fragment's view is
  destroyed, and popping back creates a new nav root.
- **Window order:** a scenario showed a dialog over a running Fragment. On a device, a dialog shown at launch, or restored after a
  configuration change, composes before the Fragment beneath it, which changes who gets the lease.
- **API levels:** scenarios ran only as below API 29. On API 29+, an Activity's destruction reaches the coordinator after its
  Fragments' destruction, not before.
- **Gestures:** a predictive back gesture between Activities starts the Activity beneath without resuming it, and stops it again if the
  gesture is cancelled.
- **Composition placement:** scenarios attached an auto-instrumented effect as its host's content composes. On a device, a `NavDisplay`
  in a subcomposition, e.g., a `Scaffold`'s content, composes its entries later, after its host's lifecycle settles, so its nav root
  applies its first back stack update after its lifecycle events. The first fix modeled every auto-instrumented effect that way, which
  the next screen checked, whose `NavDisplay`s sit in a `Column`, contradicted. Where an effect sits in the composition matters, not
  how it got there. Likewise, an effect added by a later recomposition attaches outside any lifecycle dispatch.
