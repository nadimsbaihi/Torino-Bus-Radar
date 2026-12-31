# AGENTS.md

Guide for coding agents working in **Torino Bus Radar** (`MATO-live-bus`).

## Overview & Flavors

- Single Android module `:androidApp` (`applicationId = "it.torinobusradar.app"`, `namespace = "it.mato.livebus"`, SDK 26–35, Java/Kotlin 17, Kotlin 2.1.0, AGP 8.7.3, ViewBinding, Material 3 DayNight, osmdroid + Mapsforge, EN/IT).
- Standard-library-only Python data builders live in `tools/`.
- Two `feed` product flavors share the same `applicationId` so APKs install over each other:
  - `gtt` (default): `BuildConfig.MATO_LIVE_DEFAULT = false` (GTT GTFS-RT feeds only).
  - `mato`: `versionNameSuffix = "-mato"`, `BuildConfig.MATO_LIVE_DEFAULT = true` (merges the unofficial MATO/5T MQTT-over-WebSocket feed with GTT's feeds).

## Build, Test & Lint Commands

Standard verification (matches CI):
```sh
./gradlew :androidApp:testGttDebugUnitTest :androidApp:lintGttDebug :androidApp:assembleGttDebug --no-daemon
python3 tools/test_builders.py
```

MATO flavor build:
```sh
./gradlew :androidApp:assembleMatoDebug --no-daemon
```

Unit-test notes:
- Android tests run with `-Dtorinobusradar.offline=true` and `forkEvery = 10` (62 test files / 531 tests); open the app's screen through the `Screens` rule, which closes it again, or the worker's memory fills.
- CI runs `testGttDebugUnitTest` and `lintGttDebug` only. `GttRepositoryTest` explicitly resets `DataSource.save(..., matoLive = false)` in `@Before`, so `testMatoDebugUnitTest` passes as well.

Data & offline asset builders (stdlib Python 3):
```sh
# Offline city map, places.sqlite, walk_graph.bin, manifest.json, NOTICE.txt
python3 tools/build_offline_city.py build/offline-source androidApp/src/main/assets/offline \
  androidApp/src/main/assets/transit_index.json \
  androidApp/src/main/assets/trenitalia_rail_index.json

# Swap only Trenitalia stations in places.sqlite without rebuilding from OSM
python3 tools/build_offline_city.py --stations androidApp/src/main/assets/offline \
  androidApp/src/main/assets/trenitalia_rail_index.json

# GTFS-derived timetable indexes
python3 tools/build_transit_index.py gtt_gtfs.zip androidApp/src/main/assets/transit_index.json \
  androidApp/src/main/assets/bus_times.json
python3 tools/build_train_index.py gtfs-trenitalia.zip \
  androidApp/src/main/assets/trenitalia_rail_index.json 44.92,7.41,45.23,7.95
python3 tools/build_train_index.py --metro gtt_gtfs.zip androidApp/src/main/assets/gtt_metro_index.json
```
`tools/build_data_release.py` packs and checksums those four indexes into gzipped assets for the `data` GitHub prerelease; `tools/use_published_data.py` swaps the published ones into the assets when `release.yml` builds an APK (after the tests, which rely on the dates in the committed copies).

## Repository Structure

```
androidApp/src/main/
  java/it/mato/livebus/   # 66 flat Kotlin files (no subpackages)
  res/                    # Layouts, drawables, values/ and values-it/ (EN/IT)
  assets/
    transit_index.json          # OTA-updatable bus/tram GTFS index (schema v6)
    bus_times.json              # OTA-updatable bus/tram departure times for later journeys (schema v1)
    gtt_metro_index.json        # OTA-updatable M1 metro timetable (schema v2)
    trenitalia_rail_index.json  # OTA-updatable regional/SFM timetable (schema v1)
    offline/                    # APK-only extract (torino.map, places.sqlite, walk_graph.bin, manifest.json, map-theme*.xml, NOTICE.txt)
    licenses/                   # Bundled dependency license texts
androidApp/src/mato/res/        # MATO flavor app_name overrides (EN/IT)
androidApp/src/test/java/it/mato/livebus/  # JUnit + Robolectric tests
tools/                          # build_offline_city.py, build_transit_index.py, build_train_index.py, build_data_release.py, use_published_data.py, test_builders.py
.github/workflows/
  data.yml        # Nightly timetable rebuild -> GitHub prerelease `data`
  release.yml     # Tag (`v*`) or manual dispatch -> test, lint, bundle newest timetables, sign, publish both APKs
  test-build.yml  # `claude/**` push or manual dispatch -> debug `gtt` APK artifact + tests
```

Untracked `app/`, `dist/`, and `node_modules/` directories at the repo root are unused historical leftovers.

### Kotlin Files (`androidApp/src/main/java/it/mato/livebus/`)

**App Shell & `MainActivity` Slices**
- `MatoApplication.kt` — App bootstrap, lazy `OfflineCity`, thread-safe timetable cache with atomic `reloadTimetables()`, osmdroid/Mapsforge setup.
- `MainActivity.kt` — Single-activity shell holding shared `internal` state, activity result launchers, lifecycle, back stack, drawer menu, hints, and snackbars.
- `MainMapOverlays.kt` — Map setup, zoom controls, layer switching, async `OfflinePlaceOverlay` attachment, `BusMarker`, vehicle/course/stop-arrivals/journey overlays, and framing.
- `MainJourney.kt` — Multi-modal planning, display of one trip or walk, keeping its times current, and external walking handoff.
- `MainRide.kt` — While the reminder has the rider on board, the panel and the pill show that ride instead of new ways there.
- `MainTrips.kt` — The panel's Routes and Radar tabs (`PanelView`): the list of trips, opening one and going back, and the radar's buses. The first trip listed stays "displayed" underneath the list.
- `MainPlanLater.kt` — "Leave at" / "Arrive by" menu and dialog, and showing what `LaterPlanner` finds for that time; also the timetable rides that stand in for live ones on "Leave now".
- `MainJourneySheet.kt` — Journey bottom sheet lifecycle/insets, route card, start picker menu, swap action, and leave-reminder controls.
- `MainSearchPlaces.kt` — Search autocomplete adapter (lines, stops, places), Enter handling, saved/recent place pickers, long-press map spot pin, and train-inclusion preset.
- `MainLocationAndLive.kt` — 15s live polling, freshness labels, out-of-date warning, automatic replanning, location/geocoding coroutines, and incoming intents (`SEND`, shortcut, `geo:`).
- `MainStopsAndLines.kt` — Opening a stop, stop bubble actions, the live list of incoming buses, "only this line" mode and its filter pill.
- `MainDialogs.kt` — Dialogs for map layer, data source, appearance, map colors, line filter, spare time, save/edit place, and custom start picker.
- `AppUpdateController.kt` — APK release checks/download/install (`FileProvider`) and OTA timetable update prompts + hot reload.
- `JourneyGuideRenderer.kt` — Inflates step rows, transit rails, and icon-prefixed notes inside the journey sheet.
- `MapMarkers.kt` — `BusIconCache` and Canvas factories (`MapMarkers`) for bus teardrops, oriented trams, rider dot, swatches, and stop/start dots.

**Map, UI & Places Helpers**
- `OfflinePlaceOverlay.kt` — Zoom-gated (`>= 19`) overlay drawing searchable OSM places from `places.sqlite` with collision culling.
- `StopDirectory.kt` — Stop lookup by number, place and distance. Stops are not drawn on the map except along a bus's course.
- `Radar.kt` — The catchable live buses that leave the rider less to walk to the destination.
- `IncomingBuses.kt` — The next bus of every line and direction the rider can still catch nearby.
- `BusBubble.kt` — Bus info bubble with its "Only line X" action.
- `SharedText.kt` — Reads coordinates, a line number or an address out of text shared from other apps (short links are handed to `ShortLinks`).
- `ShortLinks.kt` — Looks up shortened Google Maps/OpenStreetMap links after the rider agrees; reads the redirect, never opens the page.
- `MapLayer.kt` — `STREETS` (offline Mapsforge), `SATELLITE`, and `HYBRID` (Esri tiles with `{z}/{y}/{x}` order).
- `MapTheme.kt` — Day/night render theme selection and separate tile cache keys.
- `MapBubble.kt` — Material rounded card styling with pointer for map info windows.
- `SpotInfoWindow.kt` — Long-press confirmation bubble ("Go here").
- `Trip.kt` — One row of the list of trips (`Trip`): its legs, times, and whether it is still possible; `Trips` puts the walk and the tags in.
- `StopArrivals.kt` — Upcoming stop arrivals computation and `StopArrivalsWindow`.
- `Appearance.kt` — `SYSTEM` / `LIGHT` / `DARK` night-mode preference.
- `MarkerColor.kt` — Day/night marker palettes and non-clashing `MapColors` validation.
- `BusFilter.kt` — Hidden-line preference, natural line sorting, and search filtering.
- `BusLabel.kt` — `BusLook`, 2-line label splitting, and marker sizing geometry.
- `Credits.kt` — Data source attribution dialog and bundled license viewer.
- `PlaceSuggestion.kt` — Suggestion icon/detail formatting and nearby duplicate collapsing.
- `PlaceShortcuts.kt` — Dynamic launcher shortcuts for saved places.
- `SavedPlaces.kt` — `SavedPlaces`, `MapPin`, `RecentDestinations`, and `GeoUri` parsing/formatting.
- `StartSwap.kt` — Reversible start/destination swap logic.

**Live Feeds, Data & OTA Updates**
- `DataSource.kt` — Custom GTFS-RT URL overrides and `mato_live` toggle.
- `DataFiles.kt` — Loads timetables from `filesDir/data/` with asset fallback on failure.
- `DataUpdates.kt` — Downloads, SHA-256 verifies, validates, and atomically stores OTA timetable updates.
- `AppUpdates.kt` — GitHub Releases checker, APK downloader, and SHA-256 verification.
- `GttRepository.kt` — Polls GTT GTFS-RT positions/trip updates/alerts, merges with `MatoLiveFeed`, and synthesizes estimated trip-update-only vehicles.
- `MatoLiveFeed.kt` — Minimal MQTT-over-WebSocket client for `wss://mapi.5t.torino.it/scre` (ignores retained messages).
- `TramFleet.kt` — Fleet-number-based tram vs bus classification (before falling back to GTFS route type).

**Transit Index, Tracking & Analytics**
- `TransitModels.kt` — `TransitStop`, `TransitPattern`, `PatternSuccessor`, `Layover`, `Turnaround`, `BusCourse`, `JourneyChoice`, `JourneyLeg`, `TrackedVehicle`, `BackupBus`.
- `TransitIndex.kt` — Core index lookups, `inService` / depot filtering, `trackVehicles`, speed learning hook, layovers/turnarounds, `planLiveJourney`, `withBackup`, and 1-line delegates to `VehicleTracker`.
- `TransitIndexParsing.kt` — JSON index parser (`parseTransitIndex`), stop-name casing/cleanup, and geometry helpers.
- `TransitVehicleTracking.kt` — `VehicleTracker` owning match/progress/motion/alignment/road-distance caches, direction inference, heading derivation, courses, paths, and progress tracking.
- `TransitLegacyPlanner.kt` — `TransitIndex.planLiveJourneyNestedLoops` kept as the correctness/timing reference oracle for tests.
- `BusTimetable.kt` — Lazily loaded `bus_times.json`; turns the runs due after a moment into `TrackedVehicle`s with `scheduled = true` and made-up `timetable-N` vehicle IDs (`BusTimetable.isRun`), which must never be matched against a feed.
- `LaterPlanner.kt` — "Leave at" / "Arrive by" journeys from the timetables, by repeating the `JourneyPlanner` search.
- `TrainIndex.kt` — Scheduled-only Trenitalia rail (v1) and GTT metro (v2) index and journey search.
- `RouteShape.kt` — Google polyline decoding and DP stop-to-shape alignment.
- `BusSpeeds.kt` — Time-bucketed Bayesian speed estimator with 14-day exponential decay and fix sampler.
- `BusSpeedStore.kt` — Persistence for learned line speeds (`filesDir/bus_speeds.txt`).
- `TerminusWaits.kt` — How long buses really stand at each terminus, per run and per vehicle (`filesDir/terminus_waits.txt`), plus what `tools/collect_terminus_waits.py --publish` uploads to the `data` release as `terminus_waits.txt.gz`.
- `Reliability.kt` — Arrival/walk uncertainty and Normal CDF transfer-chance penalties.

**Offline City & Routing**
- `OfflineCity.kt` — Verifies/extracts `offline/` assets to `noBackupFilesDir`, runs FTS4 search with Italian abbreviation expansion, and exposes lazy `mapPlaces`.
- `WalkGraph.kt` — Custom `MATOWLK1` CSR pedestrian graph with Dijkstra (`distancesFrom`) and bounded A* (`shortWalkMetres`/`shortWalkRoute`).
- `JourneyPlanner.kt` — Multi-modal query orchestration (live buses + scheduled metro/rail + street walks) and `WalkingPreference`.
- `RoundPlanner.kt` — RAPTOR-inspired round-based multi-criteria search and option selection (`BEST`, `FEWEST_CHANGES`, `FASTEST`, `LEAST_WALKING`, `ALTERNATIVE`).
- `LiveTimes.kt` — Moves the times of the journey on screen on between plans and spots a lost change.
- `JourneySteps.kt` — Converts planned journeys into localized UI steps and notes.

**Leave Reminders**
- `BusAlertService.kt` — Foreground service (`WAITING` -> `HEADING` -> `CHECKING`, then the ride itself) tracking walk time, bus ETA, boarding/missed detection and when to get off; metro and trains go by the timetable.
- `AlertPreferences.kt` — Active `BusAlert` store (2h expiry) and standing spare-minutes setting (`1`, `5`, `10`).
- `DepartureTiming.kt` — Leave-in calculation, bus choice logic, and `BoardingCheck` hysteresis.

## Conventions & Invariants

- **Live first:** "Leave now" asks `BusTimetable` only when no live bus, metro or train is worth taking, so `bus_times.json` is not read otherwise (`TimetableFallbackTest`).
- **Keep the package flat and low-ceremony:** All production code stays in `package it.mato.livebus` using plain Kotlin, coroutines, and concise "why" comments rather than DI frameworks or extra layers.
- **Reflection contracts in tests:**
  - Keep `MainActivity`'s shared state properties declared directly on `MainActivity` as `internal` so JVM backing field names (and `transitIndex$delegate`) remain intact for Robolectric field reflection.
  - Prefer calling `internal` Kotlin functions directly from unit tests instead of adding method reflection.
  - Keep `TransitIndex`'s exact primary constructor signature `class TransitIndex private constructor(val patterns: List<TransitPattern>)` — 13 test files invoke it via `getDeclaredConstructor(List::class.java)`.
- **Localization parity:** Keep `androidApp/src/main/res/values/strings.xml` and `values-it/strings.xml` in exact key and `%n$x` placeholder parity (`TranslationParityTest`).
- **Stable channel ID & reference oracle:** Preserve the `bus_approach` notification channel ID (user sound settings) and keep `TransitLegacyPlanner.kt` intact for `PlannerComparisonTest` and `PlannerBenchmarkTest`.
- **Offline asset integrity:** Do not bump `MapTheme.cacheKey` suffixes unless `map-theme.xml` or `map-theme-night.xml` actually change. Whenever `places.sqlite` is rebuilt, keep `androidApp/src/main/assets/offline/manifest.json` and the snapshot numbers in `README.md` in sync.
