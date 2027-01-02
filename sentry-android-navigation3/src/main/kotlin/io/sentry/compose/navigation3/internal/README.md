# `io.sentry.compose.navigation3.internal`

// TODO ADAM: Consider removing this README.

This package contains the code that connects each nav effect to the back stack observer that records for it. Its subpackages contain the
parts that this code combines.

An Activity or Fragment can have several nav effects, e.g., a `SentryNavEffect` that the host app calls (a "manual" nav effect) and one that
the Sentry Android Gradle Plugin adds (an "auto" nav effect). This package makes sure that only one of those in the same window, i.e., with
the same `NavEffectPlacement`, records at a time. `NavEffectFilter` is the entry point for that, and `NavEffectGroup` decides which one
records. Choosing between nav effects with *different* placements, e.g., those of different Activities and Fragments, is the job of the
[`lifecycle` package](lifecycle/README.md).

## Limitations of several nav effects

The newest manual nav effect of an Activity or Fragment records or, if it has no manual ones, its newest auto nav effect. If nav effects of
one type show different back stacks at the same time, e.g., those of two `NavDisplay`s side by side, this has the following consequences:

- If they enter the composition in one frame, each may record its first screen, although only the newest one records from then on.
- If they leave the composition in one frame, an older one may record its screen again just before it leaves.
- If one takes over from another while the top entries of their back stacks are the same instance, its screen isn't recorded, because it
  looks like the screen that was recorded last. This can happen, e.g., if a Navigation 2 destination opens over another, and both show a
  `NavDisplay` that starts with the same `data object`.
- If a `Crossfade` between two of them is reversed before it ends, the screen that the user returns to is recorded only once the animation
  ends.
- If each page of a `HorizontalPager` has a nav effect, the recorded screen may be that of a neighboring page, which the pager has composed
  but isn't showing.

If a nav effect takes over from one that has a different mapper, and the top entry is unchanged, the screen name and nav transaction keep
the old mapper's name until the next navigation. The back stack context uses the new mapper's names immediately.

Nav effects in a Compose `Dialog` have the same owner as the content beneath but a different placement, so a nav effect in the `Dialog`
records alongside one in the content beneath.

If two Navigation 2 destinations each have a nav effect, a predictive back gesture from one to the other composes the destination beneath,
whose nav effect takes over while that destination is previewed. If the user cancels the gesture, the current destination's nav effect takes
over again. The canceled gesture therefore records each of the two screens once more, and starts a nav transaction for each.
