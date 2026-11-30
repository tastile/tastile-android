# Architecture

## Runtime Layers

```text
Jetpack Compose UI
    -> ViewModels
        -> Repositories
            -> Better Auth (web login surface) and/or tastile-core HTTP API
```

## Key Source Areas

- `app/src/main/java/app/tastile/android/ui`
  UI screens, state holders, and presentation helpers.
- `app/src/main/java/app/tastile/android/data`
  Auth repository, data models, and repository interfaces.
- `app/src/main/java/app/tastile/android/core`
  Dead JNI native bridge (`TastileCoreBridge.kt`), runtime persistence, and DTO mapping for `tastile-core`.
- `app/src/main/java/app/tastile/android/sync`
  Session handoff and event synchronization into the core runtime.
- `app/src/main/java/app/tastile/android/notifications`
  Alarm scheduling, notification policy, and delivery orchestration.

## Boundaries

- Authentication goes through Better Auth on the web login surface: the system browser completes sign-in and the app mints an API token via `POST /api/mobile/api-token` on `WEB_BASE_URL` (hosted by `tastile-web`).
- Server-backed reads and commands go through the `tastile-core` HTTP API (`TASTILE_CORE_URL`, `/v1/*`).
- Command execution, replay, and projected execution state are moving behind `tastile-core`.
- Keep these boundaries explicit until the migration is complete. Avoid mixing UI logic directly with transport details.

## Build Assumptions

- This repository builds standalone; no sibling checkout is required.
- The JNI native bridge in `core/TastileCoreBridge.kt` is dead code; no native libraries are produced.
