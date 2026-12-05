# Robolectric pilot

**Audit reference:** 2026-10-18 P2.4.2. **Status:** working pilot (real Room DAO test on the
JVM), not yet a broad convention.

## What landed

- `org.robolectric:robolectric:4.16` as an `app` test dependency (version catalog entry).
- `app/build.gradle.kts`: `testOptions.unitTests.isIncludeAndroidResources = true`.
- `app/src/test/java/me/rerere/rikkahub/data/db/MessageNodeDaoRobolectricTest.kt`:
  `@RunWith(RobolectricTestRunner::class)`, `@Config(sdk = [34], application = Application::class)`,
  in-memory `Room.inMemoryDatabaseBuilder(...)` around the real `AppDatabase`. It asserts the
  round-46 batched contract that was previously only pinned at source level:
  `getNodesOfConversations(ids)` returns exactly the requested conversations, grouped and
  ordered by `node_index`; an empty id list returns empty rather than issuing invalid SQL.

## Gotchas (learned the hard way)

1. **compileSdk 37 vs supported SDKs.** Robolectric 4.16 tops out below 37, so the test pins
   `sdk = [34]`. The DAO under test uses no newer API. Bump the pinned SDK when Robolectric
   supports a higher one; the rest of the test does not change.
2. **The app's `Application` starts Koin.** The default manifest application is
   `RikkaHubApp`, whose `onCreate` calls `startKoin`; the second Robolectric test in the same
   JVM then fails with `KoinApplicationAlreadyStartedException`. Passing
   `application = Application::class` in `@Config` avoids booting the app graph for a DAO
   test. Tests that need the real graph must reset the global Koin context between tests
   instead.
3. **First run downloads `android-all`.** The first execution is slow (minutes); subsequent
   runs reuse the Gradle/Robolectric cache. CI should keep the Gradle cache warm.

## Compose UI tests

- `testImplementation(platform(compose-bom))` + `testImplementation(ui-test-junit4)`; the host
  activity comes from `ui-test-manifest` (already `debugImplementation`, so the `fullDebug`
  unit-test variant has it).
- Use `createComposeRule()` with the same `@Config(sdk = [34], application = Application::class)`
  and assert on the semantics tree (`onNodeWithText`, `performClick`). Example:
  `app/src/test/java/me/rerere/rikkahub/ui/ComposeRobolectricSmokeTest.kt`.
- Prefer these over source pins for UI wiring: they exercise the real composable.

## Limits

- `kotlinx-coroutines-test` scheduling remains outside this pilot.
- `:app:testFullDebugUnitTest` now includes the Robolectric class, so the fast lane pays the
  warm-up cost once per build; the test itself is milliseconds.
- The migration chain does run on the JVM: `MigrationChainRobolectricTest` builds a v31 (and a
  v51) database from the exported schema, fills it with real rows and lets Room's own builder,
  with `MANUAL_MIGRATIONS`, walk it to the current version and validate every table. Room's
  `MigrationTestHelper` is not usable here: it loads schemas from test APK assets, and AGP
  packages no test-source-set assets for local unit tests, so the schemas ride on the test
  classpath (`sourceSets.test.resources`). `MigrationChainTest` (v1 -> latest, emulator) stays
  in the instrumented lane.
