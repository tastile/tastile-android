# Development Guide

## Local Setup

1. Clone `tastile-android`. No sibling checkout is required; this repository builds standalone.
2. Set `JAVA_HOME` to JDK 17 or 21.
3. Ensure the Android SDK is installed.
4. Authenticate with the `tastile-android` Infisical project and run tasks through `pwsh -NoProfile -File .\scripts\gradle-with-infisical.ps1 -Task <task>` (or `infisical run`).

## Daily Commands

```bash
pwsh -NoProfile -File .\scripts\gradle-with-infisical.ps1 -Task verify
pwsh -NoProfile -File .\scripts\gradle-with-infisical.ps1 -Task testDebugUnitTest
pwsh -NoProfile -File .\scripts\gradle-with-infisical.ps1 -Task assembleDebug
```

## Release Signing

Release signing values and the keystore are stored in the dedicated Infisical project. GitHub Actions fetches them with OIDC for releases; do not copy them to local Gradle properties. Release tasks fail fast when the required Infisical environment variables are missing.

## Authentication And Backend Configuration

Authentication uses Better Auth hosted by `tastile-web`: the app opens the
system browser for sign-in, then mints an API token via
`POST /api/mobile/api-token` on `WEB_BASE_URL`. Server-backed reads and
commands go through the `tastile-core` HTTP API on `TASTILE_CORE_URL`.

These values, plus the Google/Android OAuth client ids, are BuildConfig
fields populated from the `tastile-android` Infisical project at the
`/tastile/android` path. Keep them aligned with the shared backend/web
configuration; do not copy them into local Gradle properties.

## Clean Re-Clone Workflow

When local state becomes questionable:

1. Delete the working directory.
2. Re-clone `tastile-android`.
3. Restore only local-only files such as `local.properties` and user-level Gradle secrets.
4. Run `./gradlew verify`.
