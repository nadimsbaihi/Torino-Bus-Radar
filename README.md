# Torino Bus Radar

Find your next ride in Torino. See live GTT buses on the map, compare routes
with walking, the metro or regional trains, and get directions to your boarding stop.

**[Download the latest APK](https://github.com/nadimsbaihi/Torino-Bus-Radar/releases/latest)**
· Android 8.0 or newer · English and Italian

## Get started

1. Download and install the APK from the latest release.
2. Allow location access, or tap From to choose a start, and search for a destination.
3. Choose a journey, then tap the directions button on a walking step to open it in Google Maps.

Your phone's location is the starting point unless you pick another. The app opens on the map
each time; your recent destinations wait in the search box, and it remembers whether to include trains
and whether to walk less. A journey on screen comes back if Android closes the app in the background.

## Features

- **Updates in the app.** About twice a day the app looks for a newer release on
  GitHub and offers it at the bottom of the map; Check for updates in the side menu
  looks right away. The app downloads the APK, checks it against the release's
  checksum, and hands it to Android, which asks before installing.
- **Tips to start with.** The first time you open the app, a card at the bottom
  shows what the map answers to: search, tap a bus, press and hold, and where to find the incoming buses.
  Tap Got it to put it away; only then does the app ask for your location. The menu button at the left of the search bar opens
  a side menu that brings it back under How to use, beside your saved places and
  the data credits.
- **Live bus map.** See GTT vehicles across the city, with positions refreshed
  every 15 seconds while the app is open. A label under the search bar reads "Live",
  or "Delayed" when most positions are over two minutes old, counts
  the buses and says how long ago they were fetched, with a refresh icon: a
  tap fetches them again. When GTT's feed fails, it says so in orange and keeps
  the last buses on the map, paler, for up to five minutes. When GTT's positions
  leave buses out, those its trip updates still follow appear as outlines, halfway
  between the last stop they passed and the next one, and the label counts them
  as estimated; journeys can use them too. Select a journey or line to focus the map, or tap a bus
  to highlight its whole course and the stops it has yet to reach, with the other
  buses of its line. Your dot follows you as you move. Zoom buttons above the
  location button can be turned off in the side menu.
- **One line at a time.** Search for a line ("4" or "linea 4"), or tap one of its buses and
  then Only line 4, to see just its buses and route. A label under the search bar says
  the map is filtered; its ✕ shows everything again.
- **Incoming buses.** Incoming buses in the side menu lists the next bus of every line and
  direction at stops within a ten-minute walk, soonest first, with the stop to catch it at and the one after it.
  Only buses that arrive after your walk there, plus the minutes early you chose for reminders, are listed. Tap one to see it and its route on the map.
- **What is coming to a stop.** Search for a stop by name or number, or tap one on the
  route of a bus, to see the next few buses heading there
  with their line, direction and estimated minutes. Metro stations show the timetable's
  next trains. The list updates with each refresh while it is open. From there you can plan
  a journey to the stop or bookmark it.
- **Bus, metro and train journeys.** Find direct trips and connections, including
  bus-to-train and train-to-bus options. Trains include the SFM suburban lines
  (such as the airport and Venaria line), Regionale and Regionale Veloce. The M1
  metro is always included, even with trains left out. A journey shows GTT's
  current notices about the lines it uses, such as a detour, a closure or replacement buses.
  Each ride says its line, direction, stop number, how many stops to stay on and about when you get off.
- **Leave later, or arrive by.** Tap "Leave now" in the journey panel to pick a day and a time to
  leave at or to arrive by, up to two weeks ahead. Buses, trams, the metro and trains (when included) are then
  all planned from their timetables, which know nothing of the traffic: check again when you set off.
- **Changes.** A change to a second bus says when that bus is due and how long you
  wait for it, or "tight change" when it is under a minute or likely to be missed.
- **Routes to pick from.** After a search the panel lists the ways to go, one row each: the walks and lines in
  order, the minutes from setting off to getting there, when to leave, when you arrive, and whether that is live or
  from the timetable. The best comes first and is drawn on the map; between two that arrive together, the one with fewer changes that leaves no earlier goes ahead, unless it means a lot more walking; the one that is clearly the fastest, or has clearly the least
  walking, says so. Other lines and the next bus of the same one are listed too, and so is the walk: first when it
  is the quickest, otherwise last. Tap a row for its steps, and go back to the list with the arrow or the back button.
- **Radar.** The other tab follows only the buses on their way that you can still catch and that bring you
  closer to where you are going; the rest leave the map. The soonest comes first, each with how many minutes sooner than walking it gets you there, what is left to
  walk, where to catch it and when that gets you there. The one that gets there first is marked. Tap one, in the
  list or on the map, for the way to it and where to get off. It looks at one bus at a time (trips with a change
  are under Routes), leaves out those that save less than five minutes on foot or get you there no sooner than walking, and is for leaving now.
  The app opens on the tab you used last, and Radar mode in the side menu switches between the two.
  A trip you are reading stays open through new plans and when you turn the phone. Once the reminder has you on
  board, the panel shows that ride instead of other ways there.
  How long a bus waits at the end of its line starts from the timetable and moves toward what the app has seen
  buses, and that bus, really do there. It only sees them while it is open or a reminder is running, so
  `tools/collect_terminus_waits.py` can watch them all day on a computer. With `--publish` it uploads what it
  saw to the `data` release every six hours, and the app downloads that.
- **Journey steps, out of the way of the map.** A trip opens in a panel at
  the bottom that says how long it takes, when you arrive and when to leave, with
  the first step (walk, board, get off, walk) in view, so the map stays in view
  too. The times follow the buses while the panel is open, and the walk shrinks as you go.
  Once you can no longer make the first ride or a change, the journey is planned again.
  When no live bus, metro or train fits the trip, the panel goes by the timetable of the buses instead, with times of day
  and a line that says why: live positions are unavailable, or no live bus fits. It turns back to live buses by itself once
  positions return or a live bus of the line can be caught. If the timetable has nothing either, it shows the walk, with a button to retry. Pull the panel up for every step and the leave reminder, or swipe it down to
  close it. Pulled up, the search bar turns into From and To, as in map apps,
  while the start and the time stay in one row on the panel. The back button closes things one level at a time:
  a bubble on the map, the expanded panel, a highlighted bus or line, the steps of one trip, then the journey,
  before it leaves the app.
  The refresh button beside the close button fetches fresh bus positions and
  plans the journey again.
- **Leave reminder.** Tap "Remind me when to leave" to be told when to set off
  for your bus. The app works out when the bus reaches your stop and how long you
  need to walk there, and notifies you once it is time to go. Choose to be at the
  stop 1, 5 or 10 minutes before the bus; the app remembers your choice. The button
  is offered only when there is still a while to wait; otherwise it offers the next bus
  of the line, or the journey just says "leave now". If the bus you planned can no longer be caught with that spare
  time, the reminder moves to the next one. If a bus leaves without you, you are
  told when the next one comes and the reminder starts again. Once you are on
  board it tells you when to get off that ride, and ends. For a metro or train leaving within
  two hours, or a bus known only from the timetable, it goes by the timetable. If your bus drops out of the live feed for a moment, the reminder
  goes by the last time it had before turning to another bus. While a reminder runs without its journey on screen, a label under
  the search bar opens the journey again or stops it; tapping the notification opens it too.
- **Leave-by time.** The walk to your boarding stop says when to set off, such
  as "leave in ~3 min", or "leave now" when the bus is about as far away as
  your walk.
- **Start somewhere else.** The first button in the journey panel's row reads "From: My
  location". Tap it to plan from a saved place or any place you search for, tap
  To to change the destination, or use the arrows beside it to swap start and destination
  and plan the way back. The
  journey, the walking estimates and the directions all start from there, and
  the leave reminder is off, since you are not at that start. Closing the
  journey goes back to your location.
- **Other ways to go.** The app picks the journey that best weighs time against
  walking, and lists the others below it. Include or exclude regional trains, or
  switch on Less walking to weigh the walk more heavily.
  A ride that takes more than 1.5 times the walk and 15 minutes longer, such as
  tomorrow's first train, is not offered; when no ride is left, the app shows the walk.
- **Offline search and maps.** Search bundled places, addresses, bus stops,
  and regional stations without a connection or an API key. Zoom right in on the
  offline map to see place labels, including mapped fountains, toilets and bicycle parking;
  tap one to go there. Results say how far away they are, and stops show the number on their sign.
  Enter goes to the best match, or leaves the list open when there is no clear one.
- **On its side.** Turned sideways, or on a tablet, the search bar and the journey keep to one side
  and the map gets the rest.
- **Theme and map type.** The app and its offline map follow your phone's dark-mode
  setting, or stay light or dark if you choose so under Theme in the side menu. Map type
  in the same menu switches between the offline map and Esri's satellite photos, with or
  without street names. The photos need a connection and download only while you look at
  them, so they add nothing to the app's size; ones already seen are kept, up to about 120 MB.
- **Buses and you, in colours you choose.** Buses are solid discs with white numbers and
  your position a dot with a white ring: blue buses and a purple you, unless you pick other
  colours (blue, orange, purple, red or graphite) under Colours in the side menu, one row for the buses and one for you, under a
  preview. A colour too like the other row's is greyed out, so you never look like a bus;
  you can be the blue map apps use for "you are here". The bus to catch is always the app's green.
- **Saved places.** Tap the bookmark beside the search box to give any
  destination a name of your own, such as "Mum's" or "Work". Choosing one goes there. Saved names come
  first in search, and an empty search box lists them, followed by the last few
  places you went to. Each suggestion has an icon for what it is: a saved place,
  a recent one, an address, a GTT stop or a train station. The side menu lists every
  saved place too, with a pencil to rename or remove it, and can clear the recent ones. Saved and
  recent places stay on your phone.
- **Home-screen shortcuts.** Your first four saved places appear when you press
  and hold the app icon; tap one to plan a journey there.
- **Go anywhere from the map.** Press and hold on the map to plan a journey to
  that spot, named after the nearest address when there is one. Bookmark it to keep it.
- **Open locations from other apps.** Share a place from a maps app, a link with
  coordinates, or an address to Torino Bus Radar and it plans a journey there. A shortened
  Google Maps or OpenStreetMap link hides its place, so the app asks before looking it up with its maker.
- **Walking directions.** Open Google Maps
  directions for any walk in the journey: to the boarding stop, between two
  rides, or to the destination. Each walking step has its own directions button,
  and Maps opens only when you tap it.
- **Shared routes.** Share directions text from another app to find a bus line
  mentioned in it and show that line on the map. A number that is no GTT line, as in the name of a shop, is searched for as a place.

## Coverage and live data

The offline map covers Torino and nearby suburbs. Search results and walking
estimates use the data bundled with the app, so some places or addresses may
be missing.

Live bus positions require internet and come from GTT. Delayed positions are
marked, and the app reports feed outages. If most live buses stop matching the
bundled timetable, which happens when GTT publishes a new one, the app looks for a newer one and, if there is none, tells you
once that its data may be out of date and should be updated. The bus, train and metro
timetables refresh on their own (see below), so this should be rare. **Regional train and metro times are
scheduled, not live:** GTT and Trenitalia publish no live positions for them. Connections are
estimates and can change as new bus positions arrive.

Walking directions open in Google Maps, or in your browser if Maps is not
installed. Google Maps may choose a different route from the app's estimate.

## Build and test

Use JDK 17 and Android SDK 35. Open the project in Android Studio and run the
`androidApp` configuration, or build from the command line:

```sh
./gradlew :androidApp:assembleGttDebug
```

Run the unit tests, build, and Android lint:

```sh
./gradlew :androidApp:testGttDebugUnitTest :androidApp:assembleGttDebug :androidApp:lintGttDebug
```

Tests use Robolectric and cover journey planning, location, offline search,
map rendering, and feed handling. Device testing is still needed for location,
network behavior, and map interaction.

<details>
<summary>Debugging and journey estimates</summary>

- Debug logs use the `MatoLiveBus` tag.
- The map rendering test writes `androidApp/build/reports/offline-map-preview.png`.
- Walking estimates follow a bundled pedestrian street graph at 1.2 m/s.
  When no connected path is available, the app uses an approximate distance
  and omits the walking line.
- Train and metro journeys allow two minutes for boarding (the metro's stations are deep).
  The maximum walk to a boarding station is 2.5 km.
  Timetables use Europe/Rome time; once the day's trains have gone, the first
  trains tomorrow are offered, marked "(+1)".
- Bus arrival estimates add 18 s per stop to the drive between stops. Distances
  follow the line's road shape: stop to stop along the shape, and from a bus to the
  next stop from where it sits on the shape. A line without a shape that fits its
  stops falls back to straight lines between stops, 15% longer. The drive
  uses speeds learned from the live feed: between two refreshes, how far each bus got
  along its line, with the time at stops taken out. Standing, jittering,
  off-line, turned-around, and implausible samples are dropped. The app keeps a
  robust running average per line and part of the day (night, morning peak, midday,
  evening peak, evening), pulled towards the city-wide figure for that part of the day while a
  line has few samples, and towards 5.5 m/s (20 km/h between stops, about
  16 km/h with stops) while the city has few. Old samples fade with a two-week
  half-life, and the figures live in a small private file, `bus_speeds.txt`.
  A walker needs 15% slack on the walk to a stop and 20 s to change buses.
- Catching a bus is a chance, not a yes or no. An arrival is treated as normally
  distributed around the estimate, with a spread of at least 20 s that grows by 10% of
  the time still to wait, by half a second per second of position age, and by a minute
  for a bus that has still to turn around; the walker's pace adds 10% of the walk.
  Each boarding and each change gets the chance that its margin holds, and the
  journey's score (not its travel time) is charged 7 min times the chance of missing,
  so a slim connection loses to a safe one that is a little slower. The panel then adds
  "Missed it? Next bus ..." for the next vehicle that reaches the same boarding stop,
  and the same exit, after the planned one.
- Journeys come from one round-based search (in the manner of RAPTOR) over every live bus
  and the day's metro and regional trains. Round k holds the best ways to reach each stop after k
  vehicles; each round boards every run it can catch (a bus must still be ahead, with
  walk plus 15% slack and 20 s to change, or 60 s after a train; a train needs 2 min),
  then walks on to stops within 350 m (500 m between stop and station). The planner keeps
  a few ways per stop rather than one, so a slower way with less walking or a safer
  connection survives. The panel can show a bus, two buses, or a bus and a train (or the
  metro) in either order; the search itself handles three vehicles, but the panel stops at two. Trains
  more than three hours away are ignored and tomorrow's are only offered by the
  train-only search. Beside the best journey the list has the one with fewest changes, the
  soonest and the one with least walking, when they differ, then up to six in all: other lines, or the next bus of
  the same one, that arrive within half an hour of the best. The last walk may be longer (1.6 km) than the one to the first stop (1 km).
- A journey for later uses the same search, given the bus and tram runs due in the next two hours instead
  of the live ones; each counts as up to a minute and a half off its timetable, however far ahead it is.
  To arrive by a time, the search is repeated from up to three hours before, closing in to five minutes on
  the latest start that still gets there. A metro or train alone may start up to six hours before. The
  time to leave is the first ride's, less the walk and two minutes in hand.
- Bus positions older than two minutes are drawn paler (solid, so overlapping buses stay readable);
  positions older than five minutes are excluded. Arrival estimates account
  for the age of the position.
- When a trip ID is missing, the app can estimate direction from the line,
  route geometry, and heading. GTT's trip updates
  (`https://percorsieorari.gtt.to.it/das_gtfsrt/trip_update.aspx`, fetched with each refresh)
  name the trips each vehicle is on or about to start, so the guess is made among those
  variants first. They can name the next run while the bus finishes the current one, so they
  narrow the guess rather than set the trip. Otherwise only the line's variants that run that day
  (holidays included) count: on a weekday, a 67 is not taken for the Sunday run to Borgo Vittoria.
- A bus marker points the way the bus is going: at once for a bus on a known trip, and for a bus
  whose trip is guessed only after it has been seen moving that way (usually within one or two
  refreshes). GTT's own bearing contradicts the bus's trip for about one bus in ten, so it is not
  enough by itself; until then the marker is a plain circle.
- The notices about lines come from GTT's alerts feed
  (`https://percorsieorari.gtt.to.it/das_gtfsrt/alerts.aspx`). Only notices that last at most
  60 days count; GTT keeps standing bulletins (such as the state of the lifts) up for years.

</details>

## License

The app's code and tools are under the [MIT License](LICENSE). The data bundled in
`androidApp/src/main/assets` keeps its own licences: GTT's data (non-commercial use, with credit),
the Trenitalia timetable (CC BY 4.0), and the OpenStreetMap-derived map, search and walking data
(ODbL 1.0). See [Data and credits](#data-and-credits) and the bundled
[NOTICE](androidApp/src/main/assets/offline/NOTICE.txt). The libraries the app is built with keep
their own licences too; their texts are in `androidApp/src/main/assets/licenses`. The MATO live
bus positions are © 5T S.r.l., all rights reserved; the app fetches them live and never bundles them.

## Privacy

The app reads your location from the phone's location service (Google Play services) to plan
journeys, measure the distance to buses and, while a leave reminder is on, to work out your walk to
the stop and to tell whether you got on the bus. The app itself never sends your location anywhere. Requests to GTT,
and the checks to GitHub for updates, timetables and terminus
waits, carry no location or identifier. A shortened map link you share to
the app is looked up with its maker (Google or OpenStreetMap) only if you agree each time; the request
holds the link and nothing else, and the page it leads to is not opened. Searching, saved places and recent destinations work offline and
are stored only on the phone. Your location leaves the phone only when you choose to open walking
directions in Google Maps. The app has no accounts, analytics or ads.

## Two APKs

Each release carries two APKs. They are the same app to Android, so installing one replaces the
other and keeps its saved places and settings:

- `Torino-Bus-Radar-vX.Y.Z.apk`, the standard app, on GTT's GTFS-realtime feeds.
- `Torino-Bus-Radar-vX.Y.Z-mato.apk` ("Torino Bus Radar MATO"), which
  also takes bus positions from the MATO website's live feed (unofficial, MQTT over WebSocket at
  `mapi.5t.torino.it/scre`). The website's buses come first, GTT's fill in the ones it lacks, and
  either feed alone still gives a map when the other fails. Data source, under Advanced in the side menu, turns it off.

Build them locally with `./gradlew :androidApp:assembleGttDebug` and `:androidApp:assembleMatoDebug`.
The in-app updater keeps to the APK installed: the standard app updates to the standard one, the
MATO app to the MATO one. Install the other APK by hand to change over.

## Publish a release

Push a version tag such as `v0.4.20`, or run the workflow manually from the Actions tab with a
`vX.Y.Z` version input. [GitHub Actions](.github/workflows/release.yml)
runs the tests and lint, bundles the newest published timetables (`tools/use_published_data.py`),
builds and signs both APKs, then attaches them to a GitHub
Release. Failed validation prevents publishing. Installed copies find the new
release within about 12 hours, or at once from Check for updates.

The workflow requires the repository secrets `ANDROID_KEYSTORE_BASE64` and
`ANDROID_KEYSTORE_PASSWORD`. Keep a secure backup of the signing key and
password: future updates must use the same key. The tag sets the version name;
the workflow run number sets the version code.

## Data and credits

The app shows these credits itself: tap "© OpenStreetMap · Data GTT" in the corner of the map
for every data source and the licences of the libraries it is built with.

- **GTT:** live vehicle positions, trip updates, service alerts, and static routes, stops, route shapes and
  the metro timetable. Data source: GTT S.p.A. – Gruppo Torinese Trasporti, https://www.gtt.to.it.
  [GTT's licence](https://www.gtt.to.it/gtt_gtfs_license.html) allows non-commercial use only: the app
  is free and has no ads, and charging for it or adding ads would need GTT's written permission first.
- **MATO – Muoversi a Torino (5T S.r.l.):** live bus positions from the MATO website's feed, used only
  when that source is on (the default in the MATO APK). © 5T S.r.l., all rights reserved: the feed has
  no open licence, is not bundled or redistributed, and the app is not affiliated with 5T or MATO.
- **OpenStreetMap contributors:** the offline map, places, addresses, and walking
  network, using a [BBBike Torino extract](https://download.bbbike.org/osm/bbbike/Turin/).
- **Trenitalia:** train timetables from the national NeTEx feed (CCISS National Access Point),
  converted to GTFS by [Clément Desouche](https://github.com/deryclem/trenitalia-gtfs), CC BY 4.0.
- **Mapsforge and osmdroid:** offline map rendering.
- **Esri, Maxar, Earthstar Geographics and the GIS User Community:** the satellite photos and
  their street names, loaded only when a satellite map type is chosen.

Source details and license links are in the bundled
[NOTICE](androidApp/src/main/assets/offline/NOTICE.txt). The
[manifest](androidApp/src/main/assets/offline/manifest.json) records the map
bounds, source hashes, and file checksums.

<details>
<summary>Offline snapshot and rebuilding the data</summary>

The September 20, 2026 map extract covers latitude 44.941–45.210 and longitude
7.430–7.929. It includes a 15.1 MB vector map, a 17.2 MB walking graph, and a
36.7 MB search database with 168,324 OpenStreetMap entries, 4,302 GTT stops, and
27 train stations. Files are compressed in the APK and copied to
private, non-backed-up storage on first use.

To rebuild, download `Turin.osm.mapsforge-osm.zip`, `Turin.osm.gz`, `Turin.poly`,
and `CHECKSUM.txt` from the extract directory into `build/offline-source/`.
Verify the archives against the published checksums, then run:

```sh
python3 tools/build_offline_city.py build/offline-source androidApp/src/main/assets/offline \
  androidApp/src/main/assets/transit_index.json \
  androidApp/src/main/assets/trenitalia_rail_index.json
```

The builder uses only Python's standard library. Rebuild the search index when
either GTFS-derived index changes. The offline map, places and walking graph ship
in the APK only; the app does not download map updates.

**Timetables update without a new APK.** The bus, bus times, train and metro indexes below are the copies
bundled in the APK, and also what the app falls back to. The *Timetable data* workflow
(`.github/workflows/data.yml`) rebuilds all four every night from GTT's and Trenitalia's feeds with
the commands below, and when any changed publishes them gzipped, with a `manifest.json` of checksums
and layout versions (`tools/build_data_release.py`), to the `data` release of this repository (a
prerelease, so the app's own update check never sees it). Twice a day the app reads the manifest,
downloads the files that differ from the ones in use, verifies the checksum, parses them, and keeps
them in its own storage. With nothing open on the map it reads them in at once. Otherwise it says
the timetables are updated, with a Reload button, as reading them in rebuilds the screen (the journey
is then planned again). They are read at every later start.
Timetables, under Advanced in the side menu, shows whether the built-in or downloaded ones are in use, and checks
right away. A file in a layout the installed app does not know is skipped, and one that fails to
read is dropped for the bundled copy. A new APK drops the downloaded files, as it carries newer ones.
Stops that GTT adds are planned with at once but are not found by name in search until the
search database is rebuilt into a new APK. Run the workflow by hand from the Actions tab to publish
right away.

The bus index, including the road shapes drawn when a bus is highlighted, comes from
GTT's GTFS feed (`https://www.gtt.to.it/open_data/gtt_gtfs.zip`):

```sh
python3 tools/build_transit_index.py gtt_gtfs.zip androidApp/src/main/assets/transit_index.json \
  androidApp/src/main/assets/bus_times.json
```

The second file, which can be left out, holds when every bus and tram run leaves and how long it takes from
stop to stop, for journeys planned for later. It names the patterns of the index, so build the two
together: a pattern whose stops differ between them is not planned with. When the app
updates its timetables it takes neither of the two if either fails to download.

The index also records, from the timetable's blocks, which run a bus usually does after
another, so a bus about to finish its line counts as the one coming back from the terminus.
It also marks the last trip of each block: a bus that finishes one is going to the depot, and
the app stops showing and planning with it until the feed gives it another trip. The feed has no
out-of-service flag, so a bus the feed gives no trip at all is also left out when it is more
than 500 m from every road of its line. A bus with no trip that is simply waiting at its
terminus between runs stays. Each pattern also lists the timetable services it runs in, with the
dates of each service, so a bus that reports no trip is matched only to variants running that day.
Trip IDs change when GTT publishes a new feed, and the app matches live buses to routes by
trip ID, so refresh this index when live buses stop matching it.

The train index comes from the Trenitalia GTFS
(`https://github.com/deryclem/trenitalia-gtfs/raw/main/gtfs-trenitalia.zip`, updated weekly).
Only local trains (SFM, Regionale, Regionale Veloce) that call at two or more stations in the
area are kept, and only those stations. Its timetable ends at the next timetable change
(December 12, 2026); rebuild it after that, then swap the stations in the search database
without rebuilding the map:

```sh
python3 tools/build_train_index.py gtfs-trenitalia.zip \
  androidApp/src/main/assets/trenitalia_rail_index.json 44.92,7.41,45.23,7.95
python3 tools/build_offline_city.py --stations androidApp/src/main/assets/offline \
  androidApp/src/main/assets/trenitalia_rail_index.json
```

The metro index comes from the same GTT feed; GTT's live positions do not include the metro, so
it is planned from its timetable. Runs that keep the same times on different days are merged. The
feed's timetable ends on December 31, 2026; rebuild before then. Metro stations are already in the
search database as GTT stops.

```sh
python3 tools/build_train_index.py --metro gtt_gtfs.zip androidApp/src/main/assets/gtt_metro_index.json
```

The live GTT feed is
`https://percorsieorari.gtt.to.it/das_gtfsrt/vehicle_position.aspx`.

</details>
