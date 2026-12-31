#!/usr/bin/env python3
"""Watches GTT's live positions and records how long buses really stand at the end of their lines.

Usage: collect_terminus_waits.py [--data DIR] [--publish]  watch until stopped
       collect_terminus_waits.py [--data DIR] --export OUT   write what has been seen, as the app reads it

The app only sees buses while it is open; this can run all day. It goes by the same rules as the
app's TransitIndex.layover, and writes the same format as TerminusWaits.serialize. With --publish
it uploads that to the `data` release every few hours, with the GitHub CLI's own login, and the app
downloads it from there.
"""
import argparse
import gzip
import hashlib
import json
import math
import struct
import subprocess
import sys
import time
import urllib.request
from collections import defaultdict
from pathlib import Path

POSITIONS = "https://percorsieorari.gtt.to.it/das_gtfsrt/vehicle_position.aspx"
# The positions name the line; which trip a bus is on is in here.
UPDATES = "https://percorsieorari.gtt.to.it/das_gtfsrt/trip_update.aspx"
REPOSITORY = "nadimsbaihi/Torino-Bus-Radar"
RELEASE = f"https://github.com/{REPOSITORY}/releases/download/data/"
PUBLISH_AFTER_SECONDS = 10 * 60
PUBLISH_EVERY_SECONDS = 6 * 3600
RETRY_SECONDS = 3600
BUNDLED = Path(__file__).resolve().parents[1] / "androidApp/src/main/assets/transit_index.json"
FORMAT = "terminus-waits-1"
SCHEMA = 6
POLL_SECONDS = 20
AT_TERMINUS_METRES = 60
LEFT_TERMINUS_METRES = 100
MAX_FIX_GAP_SECONDS = 120
LONGEST_WAIT_SECONDS = 30 * 60
KEPT_SECONDS = 14 * 86_400
KEPT_PER_PATTERN = 20
MAX_BYTES = 64 * 1024 * 1024


def metres(a, b):
    return math.hypot(a[0] - b[0], (a[1] - b[1]) * math.cos(math.radians(a[0]))) * 111_195


class Terminus:
    """The ends of the lines, as the trips that wait at them need them."""

    def __init__(self, index):
        patterns = {p["id"]: p for p in index["patterns"]}
        follows = {p["next"]["id"] for p in patterns.values() if "next" in p}
        ends = lambda p, i: (p["stops"][i]["lat"], p["stops"][i]["lon"])
        # trip id -> [(where it may stand, the run that sets off from there)]
        self.stands = defaultdict(list)
        for pattern in patterns.values():
            follower = pattern.get("next")
            if follower:
                for trip in follower["trips"]:
                    self.stands[trip].append((ends(pattern, -1), follower["id"]))
            if pattern["id"] in follows:
                for trip in pattern["tripIds"]:
                    self.stands[trip].append((ends(pattern, 0), pattern["id"]))

    def at(self, trips, position):
        return next((run for trip in trips for place, run in self.stands.get(trip, ())
                     if metres(place, position) <= AT_TERMINUS_METRES), None)


class Watcher:
    """Follows each bus and reports a wait once it has been seen both arriving and leaving."""

    def __init__(self, terminus):
        self.terminus = terminus
        self.standing = {}
        self.moving = {}

    def see(self, vehicle, trips, position, at):
        """One fix; returns (run, vehicle, seconds waited, when it left) or None."""
        stand = self.standing.get(vehicle)
        if stand and at < stand["last"]:
            return None
        run = self.terminus.at(trips, position)
        if run:
            if stand and (stand["run"] == run or metres(stand["position"], position) <= AT_TERMINUS_METRES):
                stand["last"] = at
            else:
                moved = self.moving.pop(vehicle, None)
                self.standing[vehicle] = {"run": run, "position": position, "since": at, "last": at,
                                          "arrived": moved is not None and 0 <= at - moved <= MAX_FIX_GAP_SECONDS}
            return None
        if not stand:
            self.moving[vehicle] = at
            return None
        if metres(stand["position"], position) <= LEFT_TERMINUS_METRES:
            return None
        del self.standing[vehicle]
        self.moving[vehicle] = at
        gap = at - stand["last"]
        waited = stand["last"] + gap // 2 - stand["since"]
        if not stand["arrived"] or gap > MAX_FIX_GAP_SECONDS or not 0 <= waited <= LONGEST_WAIT_SECONDS:
            return None
        return stand["run"], vehicle, waited, at


def fields(data):
    """The (number, value) pairs of one protobuf message."""
    at = 0

    def varint():
        nonlocal at
        value = shift = 0
        while True:
            byte = data[at]
            at += 1
            value |= (byte & 127) << shift
            shift += 7
            if byte < 128:
                return value

    while at < len(data):
        key = varint()
        number, wire = key >> 3, key & 7
        if wire == 0:
            yield number, varint()
            continue
        size = varint() if wire == 2 else 4 if wire == 5 else 8
        yield number, data[at:at + size]
        at += size


def entities(data, kind):
    """The fields of each entity of a GTFS-realtime feed that holds a [kind]."""
    for number, entity in fields(data):
        if number == 2:
            found = dict(fields(entity)).get(kind)
            if found:
                yield dict(fields(found))


def text(message, number, key):
    return dict(fields(message.get(number, b""))).get(key, b"").decode()


def trip_hints(data):
    """The trips each vehicle has in the trip updates, the one that starts first first, as in the app."""
    found = defaultdict(list)
    for update in entities(data, 3):
        vehicle, trip = text(update, 3, 1), dict(fields(update.get(1, b"")))
        if vehicle and trip.get(1):
            # start date, start time
            found[vehicle].append((trip.get(3, b""), trip.get(2, b""), trip[1].decode()))
    return {vehicle: [trip for _, _, trip in sorted(trips)][:2] for vehicle, trips in found.items()}


def positions(data, hints):
    """(vehicle id, trip ids, (lat, lon), timestamp) for each bus of the positions feed."""
    for found in entities(data, 4):
        if not {2, 5} <= found.keys():
            continue
        vehicle = text(found, 8, 1)
        trip = text(found, 1, 1)
        trips = [trip] if trip else hints.get(vehicle)
        place = dict(fields(found[2]))
        if trips and vehicle and 1 in place and 2 in place:
            lat, lon = (struct.unpack("<f", place[key])[0] for key in (1, 2))
            yield vehicle, trips, (lat, lon), found[5]


def download(url):
    with urllib.request.urlopen(url, timeout=30) as response:
        data = response.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise ValueError(f"{url}: more than {MAX_BYTES} bytes")
    return data


def newest_index():
    """The timetable the app itself would download, else the one in this checkout; and whether it was."""
    try:
        entry = json.loads(download(RELEASE + "manifest.json"))["files"]["transit_index.json"]
        if entry["schema"] == SCHEMA and Path(entry["asset"]).name == entry["asset"]:
            data = gzip.decompress(download(RELEASE + entry["asset"]))
            if len(data) <= MAX_BYTES and hashlib.sha256(data).hexdigest() == entry["sha256"]:
                return json.loads(data), True
    except Exception as error:
        print(f"Published timetable unavailable ({error}); using the checkout's", file=sys.stderr)
    return json.loads(BUNDLED.read_bytes()), False


def read_waits(path, now):
    """The records of [path] still young enough to count, oldest first."""
    if not path.is_file():
        return []
    records = []
    for line in path.read_text().splitlines():
        parts = line.split("\t")
        if len(parts) == 4 and now - int(parts[3]) < KEPT_SECONDS:
            records.append((parts[0], parts[1], int(parts[2]), int(parts[3])))
    return sorted(records, key=lambda record: record[3])


def export(history, target, now):
    kept = defaultdict(list)
    for record in read_waits(history, now):
        kept[record[0]].append(record)
    lines = [FORMAT] + ["\t".join(map(str, r)) for p in sorted(kept) for r in kept[p][-KEPT_PER_PATTERN:]]
    target.write_text("\n".join(lines) + "\n")
    return len(lines) - 1


def publish(history, now):
    """Uploads the waits beside the timetables; False when there were none to upload."""
    plain = history.with_name("terminus_waits.txt")
    if not export(history, plain, now):
        return False
    packed = plain.with_name(plain.name + ".gz")
    packed.write_bytes(gzip.compress(plain.read_bytes(), mtime=0))
    subprocess.run(["gh", "release", "upload", "data", str(packed), "--clobber", "--repo", REPOSITORY],
                   check=True, timeout=300, capture_output=True, text=True)
    return True


def complain(what):
    print(f"{time.strftime('%F %T')} {what}", file=sys.stderr, flush=True)


def watch(history, publishing=False):
    # Drops what has aged out, so the file does not grow for ever.
    export_all = read_waits(history, time.time())
    history.write_text("".join("\t".join(map(str, r)) + "\n" for r in export_all))
    watcher, index_due, seen = None, 0, {}
    publish_due = time.time() + PUBLISH_AFTER_SECONDS
    while True:
        started = time.time()
        try:
            if started >= index_due:
                index, published = newest_index()
                if watcher:
                    watcher.terminus = Terminus(index)
                else:
                    watcher = Watcher(Terminus(index))
                # Trip numbers change with the timetable: look daily, and sooner while offline.
                index_due = started + (86_400 if published else RETRY_SECONDS)
            with history.open("a") as out:
                hints = trip_hints(download(UPDATES))
                for vehicle, trips, position, at in positions(download(POSITIONS), hints):
                    if seen.get(vehicle) == at:
                        continue
                    seen[vehicle] = at
                    wait = watcher.see(vehicle, trips, position, at)
                    if wait:
                        out.write("\t".join(map(str, wait)) + "\n")
        except Exception as error:
            # The feed or the network being away for a while is no reason to stop watching.
            complain(error)
        if publishing and started >= publish_due:
            try:
                if publish(history, started):
                    print("Published the waits", flush=True)
                publish_due = started + PUBLISH_EVERY_SECONDS
            except Exception as error:
                complain(f"Could not publish: {getattr(error, 'stderr', None) or error}")
                publish_due = started + RETRY_SECONDS
        time.sleep(max(1, POLL_SECONDS - (time.time() - started)))


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--data", type=Path, default=Path.home() / ".local/share/torino-bus-radar")
    parser.add_argument("--export", type=Path, metavar="OUT")
    parser.add_argument("--publish", action="store_true")
    args = parser.parse_args()
    args.data.mkdir(parents=True, exist_ok=True)
    history = args.data / "terminus_waits.tsv"
    if args.export:
        print(f"{export(history, args.export, time.time())} waits written to {args.export}")
    else:
        watch(history, args.publish)


if __name__ == "__main__":
    main()
