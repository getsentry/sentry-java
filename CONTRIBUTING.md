<p align="center">
  <a href="https://sentry.io" target="_blank" align="center">
    <picture>
      <source srcset="https://sentry-brand.storage.googleapis.com/sentry-logo-white.png" media="(prefers-color-scheme: dark)" />
      <source srcset="https://sentry-brand.storage.googleapis.com/sentry-wordmark-dark-280x84.png" media="(prefers-color-scheme: light), (prefers-color-scheme: no-preference)" />
      <img src="https://sentry-brand.storage.googleapis.com/sentry-wordmark-dark-280x84.png" alt="Sentry" width="280">
    </picture>
  </a>
  <br />
</p>

# Contributing

Thanks for your interest in contributing to `sentry-java`! This guide explains how we work with external contributions and how to get your environment set up. If you have questions, reach out on [Discord](https://discord.com/invite/sentry).

# Submitting Changes

**TL;DR: Discuss your change in a GitHub issue before opening a pull request. We may close PRs that weren't discussed with a maintainer first.**

Every line we merge is code we maintain long-term for hundreds of thousands of apps, so we want to agree on the problem and the approach before anyone writes code. This saves time for you and for us.

## Before You Start

1. **Find or create an issue.** Search the [issue tracker](https://github.com/getsentry/sentry-java/issues) first. If nothing fits, open a new issue describing the problem or feature.
2. **Discuss your approach with a maintainer.** Comment on the issue with what you plan to change and wait for a maintainer to respond before you start working.
3. **Check the assignee.** If the issue is already assigned to someone else, coordinate with them in the issue before starting work.

## Making Your Contribution

- Fork the repo and make your changes on a branch.
- Add tests. Non-trivial PRs won't be accepted without them.
- Don't bump version numbers. We do that when we release.
- Open a PR that links the issue (e.g. `Fixes #123`)
- Name your PR according to our [commit message format](https://develop.sentry.dev/commit-messages/#commit-message-format).
- Keep PRs focused: one change per PR, no unrelated refactors.

## AI Use

You are welcome to use whatever tools you prefer for making a contribution. However, any changes you propose have to be understood, reviewed and tested by you, a human, first, before you submit a pull request with them for the Sentry team to review. If we feel like that didn't happen, we will close the PR outright. For example, we won't review visibly AI-generated PRs from an agent instructed to look for and "fix" open issues in the repo. This aligns with our SDK principle: [every line has an owner](https://develop.sentry.dev/sdk/getting-started/principles/#every-line-has-an-owner).

## AI Review Findings

AI reviewers, such as Warden and Junior, leave findings as review threads. Before you resolve one,
reply in the thread with whether the finding is real, a false positive, or partially correct, and a
short reason. We re-read these replies to improve our review skills, so don't resolve an AI finding
without one.

# Requirements

The project requires JDK 21. Gradle finds it through
[toolchain auto-detection](https://docs.gradle.org/current/userguide/toolchains.html#sec:auto_detection)
(SDKMAN!, asdf, IntelliJ, ...) and uses it for the build, compilation and tests, whatever JDK
`JAVA_HOME` points to.

## Android

This repository is a monorepo which includes Java and Android libraries.
If you'd like to contribute to Java and don't have an Android SDK with NDK installed,
you can remove the Android libraries from `settings.gradle.kts` to make sure you can build the project.

# Git commit hook:

Optionally, you can install spotlessCheck pre-commit hook:

```shell
git config core.hooksPath hooks/
```

To run the build and tests:

```shell
make compile
```

# Format

To format the changed code and make CI happy you can run:

```shell
make format
```

`./gradlew spotlessApply` alone formats only the SDK build, not the separate builds it doesn't include, such as the Android sample.

# Binary compatibility validation

To prevent breaking ABI changes and exposing things we should not, we make use of https://kotlinlang.org/docs/gradle-binary-compatibility-validation.html. If your change intended to introduce a new public method/property or modify the existing one you can overwrite the API declarations to make CI happy as follows (overwrites them from scratch):

```shell
make api
```

or 

```shell
./gradlew updateKotlinAbi
```

However, if your change did not intend to modify the public API, consider changing the method/property visibility or removing the change altogether.

# Changelog

If your change is user-facing, add an entry under the `## Unreleased` section of
[CHANGELOG.md](CHANGELOG.md). Start the entry with the product or integration it affects, so users
can find the changes relevant to them:

```markdown
- Session Replay: Fix first recording segment missing for replays in `buffer` mode ([#5753](https://github.com/getsentry/sentry-java/pull/5753))
```

Pick the prefix from the lists below. Reuse an existing prefix instead of inventing a variant. The
prefix names a product, not the type of change: the subsection already says whether it is a fix or a
feature, so don't use prefixes like `Fix:` or `Ref:`.

Products, for changes to a feature that can span several modules:

| Prefix           | Covers                                                                      |
|------------------|-----------------------------------------------------------------------------|
| `Crons`          | Check-ins and monitors                                                      |
| `Distribution`   | `sentry-android-distribution`                                               |
| `Feature Flags`  | `addFeatureFlag` and the feature flag buffer                                |
| `Logs`           | `Sentry.logger()` and log forwarding                                        |
| `Metrics`        | `Sentry.metrics()`                                                          |
| `NDK`            | `sentry-android-ndk` and `sentry-android-ndk-outproc`                       |
| `Profiling`      | Android and JVM profiling, including `sentry-async-profiler`                |
| `Session Replay` | Session Replay, including masking                                           |
| `Tracing`        | Transactions, spans, trace propagation and Android app start, TTID and TTFD |
| `User Feedback`  | The feedback API, widget and shake-to-report                                |

Integrations, for changes to one integration module:

| Prefix               | Modules                                                                  |
|----------------------|--------------------------------------------------------------------------|
| `Apache HTTP Client` | `sentry-apache-http-client-5`                                            |
| `Apollo`             | `sentry-apollo`, `sentry-apollo-3`, `sentry-apollo-4`, `sentry-apollo-5` |
| `Compose`            | `sentry-compose`                                                         |
| `Fragment`           | `sentry-android-fragment`                                                |
| `GraphQL`            | `sentry-graphql`, `sentry-graphql-22`, `sentry-graphql-core`             |
| `JCache`             | `sentry-jcache`                                                          |
| `JDBC`               | `sentry-jdbc`                                                            |
| `JUL`                | `sentry-jul`                                                             |
| `Kafka`              | `sentry-kafka`                                                           |
| `Kotlin Extensions`  | `sentry-kotlin-extensions`                                               |
| `Ktor Client`        | `sentry-ktor-client`                                                     |
| `LaunchDarkly`       | `sentry-launchdarkly-android`, `sentry-launchdarkly-server`              |
| `Log4j2`             | `sentry-log4j2`                                                          |
| `Logback`            | `sentry-logback`                                                         |
| `Nav2`               | `sentry-android-navigation`                                              |
| `Nav3`               | `sentry-android-navigation3`                                             |
| `OkHttp`             | `sentry-okhttp`                                                          |
| `OpenFeature`        | `sentry-openfeature`                                                     |
| `OpenFeign`          | `sentry-openfeign`                                                       |
| `OpenTelemetry`      | `sentry-opentelemetry-*`                                                 |
| `Quartz`             | `sentry-quartz`                                                          |
| `Reactor`            | `sentry-reactor`                                                         |
| `Servlet`            | `sentry-servlet`, `sentry-servlet-jakarta`                               |
| `Spring`             | `sentry-spring`, `sentry-spring-jakarta`, `sentry-spring-7`              |
| `Spring Boot`        | `sentry-spring-boot*`                                                    |
| `SQLite`             | `sentry-android-sqlite`                                                  |
| `Timber`             | `sentry-android-timber`                                                  |

When none of these fits, use:

- `Android` for a change that only affects Android apps
- `Backend` for a change that only affects JVM backend apps
- `Core` for a change to the core workings of the SDK that affects every platform

If your change needs no entry, add `#skip-changelog` to the PR description.

# Linking issues

If a PR should notify a linked issue after release, use a GitHub closing keyword in the PR
description, such as `Fixes #123`, `Closes #123`, or `Resolves #123`. Release notification
automation only comments on issues GitHub recognizes as closed by the released PR; mentioning an
issue without a closing keyword is not enough.

# CI

Build and tests are automatically run against branches and pull requests
via GH Actions.
