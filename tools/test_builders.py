#!/usr/bin/env python3
"""Checks for the index builders, using small synthetic inputs.

Usage: python3 tools/test_builders.py
"""
import contextlib
import gzip
import io
import json
import sqlite3
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS))
import build_offline_city as city  # noqa: E402
import build_data_release as release  # noqa: E402
import collect_terminus_waits as waits  # noqa: E402
import build_train_index as train  # noqa: E402
import build_transit_index as transit  # noqa: E402
import use_published_data as published_data  # noqa: E402


def run(script, *args):
    subprocess.run([sys.executable, str(TOOLS / script), *map(str, args)],
                   check=True, stdout=subprocess.DEVNULL)


def write_zip(path, files):
    with zipfile.ZipFile(path, 'w') as archive:
        for name, content in files.items():
            archive.writestr(name, content)


class TransitIndexTest(unittest.TestCase):
    def test_patterns_follow_stop_sequences_not_one_sample_trip(self):
        stops = "stop_id,stop_name,stop_lat,stop_lon\n" + "".join(
            f"{s},{s},45.0{i},7.0\n" for i, s in enumerate("ABCD"))
        trips = ("route_id,trip_id,direction_id,trip_headsign,shape_id\n"
                 "r,t1,0,North,s1\nr,t2,0,North,s1\nr,t3,0,North,s1\n"
                 "r,t4,0,North,s2\nr,t5,0,North,\n")

        def times(trip, sequence):
            return "".join(f"{trip},{i},{s},08:00:00,08:00:00\n"
                           for i, s in enumerate(sequence, 1))
        stop_times = ("trip_id,stop_sequence,stop_id,arrival_time,departure_time\n"
                      + times("t1", "ABCD") + times("t2", "ABCD") + times("t3", "ACD")
                      + times("t4", "ABCD") + times("t5", "ABCD"))
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'gtfs.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': "route_id,route_short_name\nr,1\n",
                               'trips.txt': trips, 'stop_times.txt': stop_times})
            run('build_transit_index.py', source, output)
            patterns = json.loads(output.read_text())['patterns']
        by_stops = {tuple(s['id'] for s in p['stops']): p for p in patterns}
        self.assertEqual(2, len(patterns), "identical journeys on different shapes are one pattern")
        self.assertEqual({'t1', 't2', 't4', 't5'}, set(by_stops[tuple('ABCD')]['tripIds']))
        self.assertEqual(['t3'], by_stops[tuple('ACD')]['tripIds'])
        self.assertEqual(2, len({p['id'] for p in patterns}))

    def test_stops_carry_the_number_on_their_sign(self):
        stops = "stop_id,stop_code,stop_name,stop_lat,stop_lon\nA,3204,Campo,45.0,7.0\nB,,Memoria,45.01,7.0\n"
        trips = "route_id,trip_id,direction_id,trip_headsign,shape_id\nr,t1,0,North,s1\n"
        stop_times = ("trip_id,stop_sequence,stop_id,arrival_time,departure_time\n"
                      "t1,1,A,08:00:00,08:00:00\nt1,2,B,08:01:00,08:01:00\n")
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'gtfs.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': "route_id,route_short_name\nr,1\n",
                               'trips.txt': trips, 'stop_times.txt': stop_times})
            run('build_transit_index.py', source, output)
            [pattern] = json.loads(output.read_text())['patterns']
        self.assertEqual('3204', pattern['stops'][0]['code'])
        self.assertNotIn('code', pattern['stops'][1], "a stop with no number has none, not an empty one")

    def test_patterns_know_the_days_they_run(self):
        # Like the 67: to the usual terminus on weekdays, further on to another on Sundays.
        stops = "stop_id,stop_name,stop_lat,stop_lon\n" + "".join(
            f"{s},{s},45.0{i},7.0\n" for i, s in enumerate("ABCD"))
        trips = ("route_id,trip_id,service_id,direction_id,trip_headsign,shape_id\n"
                 "r,w1,wk,0,C,\nr,w2,sat,0,C,\nr,s1,sun,0,D,\n")
        calendar = ("service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,"
                    "start_date,end_date\nwk,1,1,1,1,1,0,0,20261012,20261018\n"
                    "sat,0,0,0,0,0,1,0,20261012,20261018\nsun,0,0,0,0,0,0,1,20261012,20261018\n")
        # A Thursday holiday runs the Sunday timetable.
        exceptions = "service_id,date,exception_type\nwk,20261015,2\nsun,20261015,1\n"
        stop_times = "trip_id,stop_sequence,stop_id,arrival_time,departure_time\n" + "".join(
            f"{trip},{i},{stop},08:00:00,08:00:00\n"
            for trip, path in (("w1", "ABC"), ("w2", "ABC"), ("s1", "ABCD"))
            for i, stop in enumerate(path, 1))
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'gtfs.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': "route_id,route_short_name\nr,67\n",
                               'trips.txt': trips, 'stop_times.txt': stop_times,
                               'calendar.txt': calendar, 'calendar_dates.txt': exceptions})
            run('build_transit_index.py', source, output)
            index = json.loads(output.read_text())
        by_headsign = {p['headsign']: p for p in index['patterns']}
        self.assertEqual(['sat', 'wk'], by_headsign['C']['services'])
        self.assertEqual(['sun'], by_headsign['D']['services'])
        self.assertEqual(['20261015', '20261018'], index['services']['sun'])
        self.assertNotIn('20261015', index['services']['wk'])


def decode_polyline(encoded):
    points, index, lat, lon = [], 0, 0, 0
    while index < len(encoded):
        for axis in (0, 1):
            result = shift = 0
            while True:
                chunk = ord(encoded[index]) - 63
                index += 1
                result |= (chunk & 0x1F) << shift
                shift += 5
                if chunk < 0x20:
                    break
            delta = ~(result >> 1) if result & 1 else result >> 1
            if axis == 0:
                lat += delta
            else:
                lon += delta
        points.append((lat / 1e5, lon / 1e5))
    return points


class TerminusWaitTest(unittest.TestCase):
    INDEX = {"patterns": [
        {"id": "out", "tripIds": ["1"], "stops": [{"lat": 45.0, "lon": 7.0}, {"lat": 45.02, "lon": 7.0}],
         "next": {"id": "back", "wait": 300, "trips": ["1"]}},
        {"id": "back", "tripIds": ["2"], "stops": [{"lat": 45.02, "lon": 7.0}, {"lat": 45.0, "lon": 7.0}]}]}

    def test_a_wait_counts_once_the_bus_is_seen_arriving_and_leaving(self):
        watcher = waits.Watcher(waits.Terminus(self.INDEX))
        fixes = [(0, "1", 45.015), (60, "1", 45.0199), (400, "2", 45.0199), (720, "2", 45.0199)]
        self.assertTrue(all(watcher.see("7", [trip], (lat, 7.0), at) is None for at, trip, lat in fixes))
        self.assertEqual(("back", "7", 690, 780), watcher.see("7", ["2"], (45.017, 7.0), 780))

    def test_a_bus_already_standing_teaches_nothing_and_exports_are_read_back(self):
        watcher = waits.Watcher(waits.Terminus(self.INDEX))
        watcher.see("7", ["1"], (45.0199, 7.0), 0)
        self.assertIsNone(watcher.see("7", ["2"], (45.017, 7.0), 60))
        with tempfile.TemporaryDirectory() as folder:
            history, target = Path(folder, "history"), Path(folder, "waits.txt")
            history.write_text("back\t7\t600\t1000000\nback\t7\t60\t1\n")
            self.assertEqual(1, waits.export(history, target, 1210000))
            self.assertEqual("terminus-waits-1\nback\t7\t600\t1000000\n", target.read_text())


class TransitShapeTest(unittest.TestCase):
    def test_polyline_matches_the_reference_encoding(self):
        self.assertEqual("_p~iF~ps|U_ulLnnqC_mqNvxq`@",
                         transit.encode_polyline([(38.5, -120.2), (40.7, -120.95), (43.252, -126.453)]))

    def test_simplify_drops_points_on_the_line_and_keeps_the_bends(self):
        line = [(45.0, 7.0), (45.0, 7.005), (45.0, 7.01), (45.005, 7.01), (45.01, 7.01)]
        self.assertEqual([(45.0, 7.0), (45.0, 7.01), (45.01, 7.01)], transit.simplify(line))

    def test_patterns_carry_the_shape_most_trips_drive(self):
        stops = "stop_id,stop_name,stop_lat,stop_lon\n" + "".join(
            f"{s},{s},45.0{i},7.0\n" for i, s in enumerate("ABC"))
        trips = ("route_id,trip_id,direction_id,trip_headsign,shape_id\n"
                 "r,t1,0,North,rare\nr,t2,0,North,common\nr,t3,0,North,common\nr,t4,0,North,\n")
        stop_times = ("trip_id,stop_sequence,stop_id,arrival_time,departure_time\n" + "".join(
            f"{t},{i},{s},08:00:00,08:00:00\n" for t in ("t1", "t2", "t3", "t4")
            for i, s in enumerate("ABC", 1)))
        shapes = ("shape_id,shape_pt_lat,shape_pt_lon,shape_pt_sequence\n"
                  "common,45.0,7.0,1\ncommon,45.0,7.01,2\ncommon,45.01,7.01,3\n"
                  "rare,45.0,7.0,1\nrare,45.01,7.0,2\nunused,45.0,7.0,1\nunused,45.5,7.5,2\n")
        files = {'stops.txt': stops, 'routes.txt': "route_id,route_short_name\nr,1\n",
                 'trips.txt': trips, 'stop_times.txt': stop_times}
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'gtfs.zip'), Path(directory, 'out.json')
            write_zip(source, {**files, 'shapes.txt': shapes})
            run('build_transit_index.py', source, output)
            index = json.loads(output.read_text())
            write_zip(source, files)
            run('build_transit_index.py', source, output)
            shapeless = json.loads(output.read_text())
        self.assertEqual(6, index['version'])
        self.assertEqual([], index['trams'], "a route without a route_type is a bus")
        self.assertEqual(1, len(index['patterns']))
        self.assertEqual('common', index['patterns'][0]['shape'])
        self.assertEqual({'common'}, set(index['shapes']), "only shapes a pattern uses are shipped")
        self.assertEqual([(45.0, 7.0), (45.0, 7.01), (45.01, 7.01)],
                         decode_polyline(index['shapes']['common']))
        self.assertNotIn('shape', shapeless['patterns'][0], "a feed without shapes still builds")
        self.assertEqual({}, shapeless['shapes'])


class TransitTramTest(unittest.TestCase):
    def test_routes_of_type_tram_are_listed_apart_from_buses(self):
        stops = "stop_id,stop_name,stop_lat,stop_lon\nA,A,45.00,7.0\nB,B,45.01,7.0\n"
        routes = "route_id,route_short_name,route_type\n4U,4,0\n67U,67,3\nM,M1,1\n"
        trips = ("route_id,trip_id,direction_id,trip_headsign,shape_id\n"
                 "4U,t1,0,North,\n67U,t2,0,North,\nM,t3,0,North,\n")
        stop_times = ("trip_id,stop_sequence,stop_id,arrival_time,departure_time\n" + "".join(
            f"{t},{i},{s},08:00:00,08:00:00\n" for t in ("t1", "t2", "t3") for i, s in enumerate("AB", 1)))
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'gtfs.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': routes,
                               'trips.txt': trips, 'stop_times.txt': stop_times})
            run('build_transit_index.py', source, output)
            index = json.loads(output.read_text())
        self.assertEqual(['4U'], index['trams'])


class BusTimesTest(unittest.TestCase):
    def test_runs_with_the_same_pace_are_written_once_and_the_metro_not_at_all(self):
        stops = "stop_id,stop_name,stop_lat,stop_lon\nA,A,45.00,7.0\nB,B,45.01,7.0\nC,C,45.02,7.0\n"
        routes = "route_id,route_short_name,route_type\n67U,67,3\nM,M1,1\n"
        trips = ("route_id,trip_id,service_id,direction_id,trip_headsign,shape_id\n"
                 "67U,late,wk,0,C,\n67U,early,wk,0,C,\n67U,slow,wk,0,C,\n67U,sunday,sun,0,C,\nM,m,wk,0,C,\n")
        # A service of the metro alone would claim a day on which no bus is known.
        trips += "M,holiday,xmas,0,C,\n"
        calendar = "service_id,date,exception_type\nwk,20261015,1\nsun,20261018,1\nxmas,20261225,1\n"
        runs = {"late": ("24:10:00", "24:12:00", "24:15:00"), "early": ("08:00:00", "08:02:00", "08:05:00"),
                "slow": ("09:00:00", "09:04:00", "09:09:00"), "sunday": ("08:00:00", "08:02:00", "08:05:00"),
                "m": ("08:00:00", "08:01:00", "08:02:00"), "holiday": ("08:00:00", "08:01:00", "08:02:00")}
        stop_times = "trip_id,stop_sequence,stop_id,arrival_time,departure_time\n" + "".join(
            f"{trip},{i},{stop},{at},{at}\n"
            for trip, clock in runs.items() for i, (stop, at) in enumerate(zip("ABC", clock), 1))
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory, 'gtfs.zip')
            output, times = Path(directory, 'out.json'), Path(directory, 'times.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': routes, 'trips.txt': trips,
                               'stop_times.txt': stop_times, 'calendar_dates.txt': calendar})
            run('build_transit_index.py', source, output, times)
            index, result = json.loads(output.read_text()), json.loads(times.read_text())
        [bus] = [pattern['id'] for pattern in index['patterns'] if pattern['routeId'] == '67U']
        self.assertEqual(1, result['version'])
        self.assertEqual({bus}, set(result['patterns']))
        self.assertEqual(2, len(result['services']))
        week, sunday = (str(result['services'].index([day])) for day in ('20261015', '20261018'))
        self.assertEqual([[[120, 180], {week: [28800, 87000], sunday: [28800]}], [[240, 300], {week: [32400]}]],
                         result['patterns'][bus])


class TransitTurnaroundTest(unittest.TestCase):
    def test_patterns_know_what_the_same_bus_does_next(self):
        stops = "stop_id,stop_name,stop_lat,stop_lon\nA,A,45.00,7.0\nB,B,45.01,7.0\nC,C,45.02,7.0\nFar,Far,45.5,7.5\n"
        # Block b1 runs out (t1), back (t2), out again (t3), then ends. t5 starts at a different
        # terminus and t6 waits two hours: neither is a turnaround.
        trips = ("route_id,service_id,trip_id,direction_id,trip_headsign,shape_id,block_id\n"
                 "r,s,t1,0,Out,,b1\nr,s,t2,1,Back,,b1\nr,s,t3,0,Out,,b1\n"
                 "r,s,t4,0,Out,,b2\nr,s,t5,1,Back,,b2\n"
                 "r,s,t6,0,Out,,b3\nr,s,t7,1,Back,,b3\n")

        def trip(trip_id, sequence, first, last):
            return "".join(f"{trip_id},{i},{stop},{when},{when}\n"
                           for i, (stop, when) in enumerate(zip(sequence, (first, last)), 1))
        stop_times = ("trip_id,stop_sequence,stop_id,arrival_time,departure_time\n"
                      + trip("t1", "AC", "08:00:00", "08:20:00")
                      + trip("t2", "CA", "08:30:00", "08:50:00")
                      + trip("t3", "AC", "09:00:00", "09:20:00")
                      + trip("t4", "AC", "10:00:00", "10:20:00")
                      + trip("t5", ["Far", "A"], "10:30:00", "10:50:00")
                      + trip("t6", "AC", "11:00:00", "11:20:00")
                      + trip("t7", "CA", "13:30:00", "13:50:00"))
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'gtfs.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': "route_id,route_short_name\nr,1\n",
                               'trips.txt': trips, 'stop_times.txt': stop_times})
            run('build_transit_index.py', source, output)
            patterns = json.loads(output.read_text())['patterns']
        out = next(p for p in patterns if p['headsign'] == 'Out')
        back = next(p for p in patterns if p['headsign'] == 'Back')
        # t1 -> t2 waits 10 minutes; t3 ends the block; t4, t5 and t6 do not turn around.
        self.assertEqual(back['id'], out['next']['id'])
        self.assertEqual(['t1'], out['next']['trips'])
        self.assertEqual(600, out['next']['wait'])
        self.assertEqual(out['id'], back['next']['id'])
        self.assertEqual(['t2'], back['next']['trips'])

    def test_patterns_list_the_trips_that_end_a_bus_s_duty(self):
        stops = "stop_id,stop_name,stop_lat,stop_lon\nA,A,45.00,7.0\nC,C,45.02,7.0\n"
        # b1 runs t1, t2, t3 and then goes home; b2 is a single trip; t9 has no block at all.
        trips = ("route_id,service_id,trip_id,direction_id,trip_headsign,shape_id,block_id\n"
                 "r,s,t1,0,Out,,b1\nr,s,t2,1,Back,,b1\nr,s,t3,0,Out,,b1\n"
                 "r,s,t4,0,Out,,b2\nr,s,t9,0,Out,,\n"
                 "r,other,t5,0,Out,,b1\n")

        def trip(trip_id, sequence, first, last):
            return "".join(f"{trip_id},{i},{stop},{when},{when}\n"
                           for i, (stop, when) in enumerate(zip(sequence, (first, last)), 1))
        stop_times = ("trip_id,stop_sequence,stop_id,arrival_time,departure_time\n"
                      + trip("t1", "AC", "08:00:00", "08:20:00") + trip("t2", "CA", "08:30:00", "08:50:00")
                      + trip("t3", "AC", "09:00:00", "09:20:00") + trip("t4", "AC", "10:00:00", "10:20:00")
                      + trip("t9", "AC", "11:00:00", "11:20:00")
                      # The same block id under another service is another day's duty.
                      + trip("t5", "AC", "12:00:00", "12:20:00"))
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'gtfs.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': "route_id,route_short_name\nr,1\n",
                               'trips.txt': trips, 'stop_times.txt': stop_times})
            run('build_transit_index.py', source, output)
            patterns = json.loads(output.read_text())['patterns']
        out = next(p for p in patterns if p['headsign'] == 'Out')
        back = next(p for p in patterns if p['headsign'] == 'Back')
        self.assertEqual(['t3', 't4', 't5'], out['last'])
        self.assertNotIn('last', back, "t2 is followed by t3 in the same duty")


class TrainIndexTest(unittest.TestCase):
    def test_weekly_calendar_and_exceptions(self):
        stops = "stop_id,stop_name,stop_lat,stop_lon\nA,A,45.0,7.0\nB,B,45.1,7.0\n"
        calendar = ("service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,"
                    "start_date,end_date\nwk,1,1,1,1,1,0,0,20261012,20261018\n")
        exceptions = "service_id,date,exception_type\nwk,20261014,2\nwk,20261017,1\n"
        times = ("trip_id,stop_sequence,stop_id,arrival_time,departure_time\n"
                 "x,1,A,25:10:00,25:12:00\nx,2,B,25:30:00,25:31:00\n")
        trips = "route_id,trip_id,service_id,trip_short_name,trip_headsign\nr,x,wk,0123,Foo\n"
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'rail.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'trips.txt': trips, 'calendar.txt': calendar,
                               'calendar_dates.txt': exceptions, 'stop_times.txt': times})
            run('build_train_index.py', source, output)
            trip = json.loads(output.read_text())['trips'][0]
        self.assertEqual(['20261012', '20261013', '20261015', '20261016', '20261017'], trip['dates'])
        self.assertEqual('123', trip['number'])
        self.assertEqual(25 * 3600 + 10 * 60, trip['stops'][0]['arrival'])


    def test_national_feed_keeps_local_trains_inside_the_area(self):
        stops = ("stop_id,stop_name,stop_lat,stop_lon,location_type\n"
                 "A,TORINO PORTA SUSA,45.07,7.66,0\nB,COLLEGNO,45.08,7.57,0\n"
                 "C,SUSA,45.13,7.05,0\nS,TORINO PORTA SUSA,45.07,7.66,1\n")
        routes = ("route_id,route_short_name,route_long_name,route_type\n"
                  "sfm,0083_SFM,sfm,2\nfr,0083_FR,Frecciarossa,2\nbus,0083_BUS,Autobus,3\n")
        calendar = ("service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,"
                    "start_date,end_date\nwk,1,1,1,1,1,0,0,20261012,20261016\n")
        trips = ("route_id,trip_id,service_id,trip_short_name,trip_headsign\n"
                 "sfm,local,wk,10235,\nfr,fast,wk,9500,\nbus,coach,wk,1,\nsfm,away,wk,7,\n")
        times = "trip_id,stop_sequence,stop_id,arrival_time,departure_time\n" + "".join(
            f"{trip},{n},{stop},08:0{n}:00,08:0{n}:00\n"
            for trip, path in (("local", "ABC"), ("fast", "AB"), ("coach", "AB"), ("away", "AC"))
            for n, stop in enumerate(path, 1))
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'rail.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': routes, 'trips.txt': trips,
                               'calendar.txt': calendar, 'stop_times.txt': times})
            run('build_train_index.py', source, output, '44.9,7.4,45.2,7.9')
            found = json.loads(output.read_text())['trips']
        # Only the local train calls twice in the area; long-distance trains and coaches go.
        self.assertEqual(['10235'], [trip['number'] for trip in found])
        trip = found[0]
        self.assertEqual('SFM', trip['category'])
        self.assertEqual('Susa', trip['headsign'], "the last station, though outside the area")
        self.assertEqual(['A', 'B'], [stop['id'] for stop in trip['stops']])

    def test_metro_keeps_only_the_metro_once_per_timetable(self):
        stops = ("stop_id,stop_name,stop_lat,stop_lon\n"
                 "1,METRO FERMI,45.07,7.59\n2,METRO PORTA SUSA,45.07,7.66\n3,PIAZZA,45.06,7.67\n")
        routes = ("route_id,route_short_name,route_long_name,route_type\n"
                  "METROU,M1,metropolitana,1\nM1SU,M1S,bus sostitutivo,3\n")
        calendar = ("service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,"
                    "start_date,end_date\nwk,1,1,1,1,1,0,0,20261012,20261016\n"
                    "sat,0,0,0,0,0,1,0,20261012,20261018\n")
        trips = ("route_id,trip_id,service_id,trip_short_name,trip_headsign\n"
                 "METROU,a,wk,1,METRO PORTA SUSA\nMETROU,b,sat,1,METRO PORTA SUSA\n"
                 "METROU,c,wk,2,METRO PORTA SUSA\nM1SU,bus,wk,,PORTA SUSA\n")
        times = "trip_id,stop_sequence,stop_id,arrival_time,departure_time\n" + "".join(
            f"{trip},{n},{stop},07:{minute + n:02d}:00,07:{minute + n:02d}:00\n"
            for trip, minute, path in (("a", 0, "12"), ("b", 0, "12"), ("c", 4, "12"), ("bus", 0, "32"))
            for n, stop in enumerate(path, 1))
        with tempfile.TemporaryDirectory() as directory:
            source, output = Path(directory, 'gtt.zip'), Path(directory, 'out.json')
            write_zip(source, {'stops.txt': stops, 'routes.txt': routes, 'trips.txt': trips,
                               'calendar.txt': calendar, 'stop_times.txt': times})
            run('build_train_index.py', '--metro', source, output)
            index = json.loads(output.read_text())
        self.assertEqual(2, index['version'])
        self.assertEqual(['Metro Fermi', 'Metro Porta Susa'], [station['name'] for station in index['stations']])
        # The 07:01 runs on weekdays and on Saturday are one run; the 07:05 is another; the bus goes.
        self.assertEqual(2, len(index['trips']))
        first = index['trips'][0]
        self.assertEqual(('M1', 'METRO', 'Porta Susa'), (first['number'], first['category'], first['headsign']))
        self.assertEqual(['20261012', '20261013', '20261014', '20261015', '20261016', '20261017'], first['dates'])
        self.assertEqual([0, 1], first['calls'])
        self.assertEqual([7 * 3600 + 60, 7 * 3600 + 60, 7 * 3600 + 120, 7 * 3600 + 120], first['times'])


class OfflineCityGeometryTest(unittest.TestCase):
    def test_only_walkable_highways_become_footpaths(self):
        self.assertTrue(city.pedestrian_way({'highway': 'residential'}))
        self.assertTrue(city.pedestrian_way({'highway': 'service', 'access': 'private', 'foot': 'yes'}))
        self.assertFalse(city.pedestrian_way({'highway': 'bus_guideway'}))
        self.assertFalse(city.pedestrian_way({'highway': 'via_ferrata'}))
        self.assertFalse(city.pedestrian_way({'highway': 'trunk'}))
        self.assertFalse(city.pedestrian_way({'highway': 'footway', 'foot': 'no'}))
        self.assertFalse(city.pedestrian_way({'building': 'yes'}))

    def test_street_midpoint_is_half_way_by_length_not_the_middle_vertex(self):
        points = [(45.0, 7.0), (45.0, 7.0002), (45.0, 7.21)]
        lat, lon = city.polyline_midpoint(points)
        self.assertAlmostEqual(7.105, lon, places=3)

    def test_area_point_lies_inside_a_concave_area(self):
        ring = [(0.0, 0.0), (0.0, 10.0), (1.0, 10.0), (1.0, 1.0), (10.0, 1.0), (10.0, 0.0), (0.0, 0.0)]
        self.assertTrue(city.inside_polygon(city.polygon_point(ring), ring))

    def test_same_named_streets_far_apart_stay_separate(self):
        near = [(45.000, 7.000, {}), (45.002, 7.000, {})]
        far = [(45.050, 7.080, {})]
        streets = city.cluster_streets(near + far)
        self.assertEqual(2, len(streets))

    def test_a_missing_name_falls_back_to_the_next_best(self):
        tags = {'name': 'a', 'name:it': 'b', 'official_name': 'c', 'brand': 'd', 'short_name': 'e', 'alt_name': 'f'}
        for key, expected in list(tags.items()):
            self.assertEqual(expected, city.mapped_name(tags))
            del tags[key]
        self.assertIsNone(city.mapped_name({'name': '', 'operator': 'GTT'}))

    def test_waterways_junctions_and_the_like_are_no_destinations(self):
        self.assertFalse(city.destination('way', {'waterway': 'canal'}))
        self.assertFalse(city.destination('node', {'highway': 'motorway_junction'}))
        self.assertFalse(city.destination('way', {'power': 'line'}))
        self.assertFalse(city.destination('node', {'barrier': 'toll_booth'}))
        self.assertFalse(city.destination('way', {'indoor': 'corridor'}))
        self.assertFalse(city.destination('way', {'room': 'toilet'}))
        self.assertFalse(city.destination('node', {'enforcement': 'traffic_signals'}))
        self.assertFalse(city.destination('node', {'man_made': 'surveillance'}))
        self.assertFalse(city.destination('node', {'disused:amenity': 'car_sharing'}))
        self.assertTrue(city.destination('way', {'building': 'university'}))
        self.assertTrue(city.destination('way', {'building': 'university', 'indoor': 'room'}))
        self.assertTrue(city.destination('node', {'entrance': 'main'}))
        self.assertTrue(city.destination('relation', {'landuse': 'commercial'}))

    def test_end_to_end_places(self):
        def node(i, lat, lon, **tags):
            inner = ''.join(f'<tag k="{k}" v="{v}"/>' for k, v in tags.items())
            return f'<node id="{i}" lat="{lat}" lon="{lon}">{inner}</node>'

        def way(i, refs, **tags):
            return (f'<way id="{i}">' + ''.join(f'<nd ref="{r}"/>' for r in refs)
                    + ''.join(f'<tag k="{k}" v="{v}"/>' for k, v in tags.items()) + '</way>')
        xml = ('<osm><bounds minlat="44.9" minlon="6.9" maxlat="45.5" maxlon="7.5"/>'
               + node(1, 45.000, 7.000) + node(2, 45.001, 7.000) + node(3, 45.050, 7.080)
               + node(4, 45.051, 7.080) + node(5, 45.0, 7.0005, name='Torino', place='city')
               + node(6, 45.05, 7.0805, name='Moncalieri', place='town')
               + node(7, 45.4, 7.4) + node(8, 45.4, 7.401) + node(9, 45.401, 7.401)
               + node(10, 45.401, 7.4, name='Ingresso Nord')
               + node(11, 45.1, 7.1, amenity='drinking_water')
               + node(12, 45.11, 7.1, amenity='bench') + node(13, 45.12, 7.1, amenity='waste_basket')
               + node(14, 45.13, 7.1, highway='motorway_junction', name='Uscita Moncalieri')
               + node(15, 45.14, 7.1, power='substation', name='Cabina Martinetto')
               + node(16, 45.15, 7.1, barrier='toll_booth', name='Barriera Falchera')
               + node(17, 45.16, 7.1, shop='bakery', brand='Pane Buono')
               + node(18, 45.17, 7.1, tourism='museum', operator='Fondazione Rossi',
                      **{'name:it': 'Museo Egizio', 'name:en': 'Egyptian Museum'})
               + node(19, 45.20, 7.20)
               + node(20, 45.21, 7.20)
               + node(21, 45.20, 7.21)
               + node(22, 45.25, 7.25)
               + way(10, [1, 2], highway='residential', name='Via Roma')
               + way(11, [3, 4], highway='residential', name='Via Roma')
               + way(12, [7, 8]) + way(13, [8, 9]) + way(15, [7, 9], waterway='canal', name='Canale Cavour')
               + way(14, [7, 8, 9, 10, 7], building='university', name='Dipartimento di Informatica')
               + way(16, [19, 20, 21, 19])
               + '<relation id="20"><member type="way" ref="12" role="outer"/>'
                 '<member type="way" ref="13" role="outer"/><tag k="type" v="multipolygon"/>'
                 '<tag k="name" v="Parco Rel"/><tag k="leisure" v="park"/></relation>'
                 '<relation id="21"><member type="way" ref="14" role="outer"/>'
                 '<tag k="type" v="multipolygon"/><tag k="name" v="Centro Studi"/>'
                 '<tag k="landuse" v="commercial"/></relation>'
                 '<relation id="22"><member type="way" ref="16" role="outline"/>'
                 '<tag k="type" v="building"/></relation>'
                 '<relation id="23"><member type="relation" ref="22" role="outline"/>'
                 '<tag k="type" v="site"/><tag k="name" v="Campus Nested"/>'
                 '<tag k="amenity" v="university"/></relation>'
                 '<relation id="24"><member type="way" ref="16" role="outline"/>'
                 '<member type="node" ref="22" role="label"/>'
                 '<tag k="type" v="site"/><tag k="name" v="Complesso Label"/></relation></osm>')
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'src').mkdir()
            with gzip.open(root / 'src' / 'Turin.osm.gz', 'wb') as stream:
                stream.write(xml.encode())
            write_zip(root / 'src' / 'Turin.osm.mapsforge-osm.zip', {
                'Turin-mapsforge-osm/Turin.map': 'map', 'Turin-mapsforge-osm/README.txt': 'readme'})
            (root / 'transit.json').write_text(json.dumps({'patterns': []}))
            (root / 'train.json').write_text(json.dumps({'trips': []}))
            run('build_offline_city.py', root / 'src', root / 'out', root / 'transit.json', root / 'train.json')
            database = sqlite3.connect(root / 'out' / 'places.sqlite')
            streets = database.execute(
                "SELECT label FROM places WHERE kind = 'street' AND name = 'Via Roma' ORDER BY label").fetchall()
            places = database.execute(
                "SELECT name FROM places WHERE kind = 'place' ORDER BY name").fetchall()
            features = database.execute(
                "SELECT name FROM places WHERE kind = 'feature' ORDER BY name").fetchall()
            amenities = database.execute("SELECT name FROM places WHERE kind = 'amenity'").fetchall()
            campus_lat, campus_lon = database.execute(
                "SELECT lat, lon FROM places WHERE name = 'Campus Nested'").fetchone()
            label_lat, label_lon = database.execute(
                "SELECT lat, lon FROM places WHERE name = 'Complesso Label'").fetchone()

            def found(words):
                return [name for name, in database.execute(
                    'SELECT p.name FROM search JOIN places p ON p.id = search.rowid WHERE search MATCH ?', (words,))]
            self.assertEqual(['Fontanella'], found('drinking water'))
            self.assertEqual(['Museo Egizio'], found('egyptian'))
            self.assertEqual(['Museo Egizio'], found('fondazione rossi'))
            for words in ('bench', 'waste', 'canale', 'uscita', 'cabina', 'barriera'):
                self.assertEqual([], found(words), words)
            database.close()
        self.assertEqual([('Fontanella',)], amenities)
        self.assertEqual([('Via Roma · Moncalieri',), ('Via Roma · Torino',)], streets)
        self.assertEqual(
            [('Campus Nested',), ('Moncalieri',), ('Museo Egizio',), ('Pane Buono',), ('Parco Rel',), ('Torino',)],
            places)
        self.assertEqual(
            [('Centro Studi',), ('Complesso Label',), ('Dipartimento di Informatica',), ('Ingresso Nord',)],
            features)
        self.assertAlmostEqual(45.205, campus_lat, places=3)
        self.assertAlmostEqual(7.205, campus_lon, places=3)
        self.assertAlmostEqual(45.25, label_lat, places=5)
        self.assertAlmostEqual(7.25, label_lon, places=5)


class DataReleaseTest(unittest.TestCase):
    def index(self, directory, name, key, count, version):
        path = Path(directory, name)
        path.write_text(json.dumps({"version": version, key: list(range(count))}))
        return path

    def test_manifest_lists_each_index_with_checksum_and_layout(self):
        with tempfile.TemporaryDirectory() as directory:
            bus = self.index(directory, 'transit_index.json', 'patterns', 150, 6)
            metro = self.index(directory, 'gtt_metro_index.json', 'trips', 120, 2)
            out = Path(directory, 'out')
            release.main(out, [bus, metro])
            manifest = json.loads((out / 'manifest.json').read_text())['files']
            self.assertEqual(6, manifest['transit_index.json']['schema'])
            self.assertEqual(2, manifest['gtt_metro_index.json']['schema'])
            packed = gzip.decompress((out / 'transit_index.json.gz').read_bytes())
            self.assertEqual(bus.read_bytes(), packed)
            import hashlib
            self.assertEqual(hashlib.sha256(packed).hexdigest(), manifest['transit_index.json']['sha256'])

    def test_unchanged_indexes_publish_nothing(self):
        with tempfile.TemporaryDirectory() as directory:
            bus = self.index(directory, 'transit_index.json', 'patterns', 150, 6)
            first = Path(directory, 'first')
            release.main(first, [bus])
            second = Path(directory, 'second')
            release.main(second, [bus], first / 'manifest.json')
            self.assertFalse(second.exists())
            bus = self.index(directory, 'transit_index.json', 'patterns', 151, 6)
            release.main(second, [bus], first / 'manifest.json')
            self.assertTrue((second / 'manifest.json').exists())

    def test_a_broken_build_is_not_published(self):
        with tempfile.TemporaryDirectory() as directory:
            tiny = self.index(directory, 'transit_index.json', 'patterns', 3, 6)
            with self.assertRaises(SystemExit):
                release.main(Path(directory, 'out'), [tiny])
            self.assertFalse(Path(directory, 'out').exists())

    def test_packing_is_deterministic(self):
        with tempfile.TemporaryDirectory() as directory:
            bus = self.index(directory, 'transit_index.json', 'patterns', 150, 6)
            release.main(Path(directory, 'a'), [bus])
            release.main(Path(directory, 'b'), [bus])
            self.assertEqual(Path(directory, 'a/transit_index.json.gz').read_bytes(),
                             Path(directory, 'b/transit_index.json.gz').read_bytes())

    def test_a_release_build_takes_the_published_indexes_it_can_read(self):
        with tempfile.TemporaryDirectory() as directory:
            published, assets = Path(directory, 'published'), Path(directory, 'assets')
            assets.mkdir()
            bus = self.index(directory, 'transit_index.json', 'patterns', 150, 6)
            metro = self.index(directory, 'gtt_metro_index.json', 'trips', 150, 3)
            release.main(published, [bus, metro])
            old_bus = self.index(assets, 'transit_index.json', 'patterns', 120, 6)
            # A layout this app does not know yet.
            old_metro = self.index(assets, 'gtt_metro_index.json', 'trips', 120, 2)
            kept = old_metro.read_bytes()
            with contextlib.redirect_stdout(io.StringIO()):
                published_data.main(published, assets)
            self.assertEqual(bus.read_bytes(), old_bus.read_bytes())
            self.assertEqual(kept, old_metro.read_bytes())

    def test_the_bus_index_and_its_times_come_as_a_pair_or_not_at_all(self):
        with tempfile.TemporaryDirectory() as directory:
            published, assets = Path(directory, 'published'), Path(directory, 'assets')
            assets.mkdir()
            bus = self.index(directory, 'transit_index.json', 'patterns', 150, 6)
            times = self.index(directory, 'bus_times.json', 'patterns', 150, 1)
            old = [self.index(assets, 'transit_index.json', 'patterns', 120, 6),
                   self.index(assets, 'bus_times.json', 'patterns', 120, 1)]
            before = [path.read_bytes() for path in old]
            with contextlib.redirect_stdout(io.StringIO()) as said:
                release.main(published, [bus])
                published_data.main(published, assets)
            self.assertEqual(before, [path.read_bytes() for path in old])
            self.assertIn('::warning::', said.getvalue())
            with contextlib.redirect_stdout(io.StringIO()):
                release.main(Path(directory, 'both'), [bus, times])
                published_data.main(Path(directory, 'both'), assets)
            self.assertEqual([bus.read_bytes(), times.read_bytes()], [path.read_bytes() for path in old])

    def test_a_damaged_download_replaces_nothing(self):
        with tempfile.TemporaryDirectory() as directory:
            published, assets = Path(directory, 'published'), Path(directory, 'assets')
            assets.mkdir()
            bus = self.index(directory, 'transit_index.json', 'patterns', 150, 6)
            release.main(published, [bus])
            (published / 'transit_index.json.gz').write_bytes(gzip.compress(b'{}'))
            old = self.index(assets, 'transit_index.json', 'patterns', 120, 6)
            before = old.read_bytes()
            with self.assertRaises(SystemExit):
                published_data.main(published, assets)
            self.assertEqual(before, old.read_bytes())

    def test_use_published_data_checks_schema_before_decompress_and_rejects_traversal(self):
        with tempfile.TemporaryDirectory() as directory:
            published, assets = Path(directory, 'published'), Path(directory, 'assets')
            published.mkdir()
            assets.mkdir()
            old = self.index(assets, 'gtt_metro_index.json', 'trips', 120, 2)
            kept = old.read_bytes()
            (published / 'manifest.json').write_text(json.dumps({
                'files': {'gtt_metro_index.json': {'asset': 'gtt_metro_index.json.gz', 'schema': 9, 'sha256': '0' * 64}}
            }), encoding='utf-8')
            (published / 'gtt_metro_index.json.gz').write_bytes(b'not gzip')
            with contextlib.redirect_stdout(io.StringIO()):
                published_data.main(published, assets)
            self.assertEqual(kept, old.read_bytes())

            (published / 'manifest.json').write_text(json.dumps({
                'files': {'../evil.json': {'asset': 'evil.gz', 'schema': 1, 'sha256': '0' * 64}}
            }), encoding='utf-8')
            with self.assertRaises(SystemExit):
                published_data.main(published, assets)

            payload = json.dumps({'version': 3, 'trips': [{}] * 120}).encode('utf-8')
            import hashlib
            (published / 'gtt_metro_index.json.gz').write_bytes(gzip.compress(payload))
            (published / 'manifest.json').write_text(json.dumps({
                'files': {'gtt_metro_index.json': {
                    'asset': 'gtt_metro_index.json.gz', 'schema': 2,
                    'sha256': hashlib.sha256(payload).hexdigest()
                }}
            }), encoding='utf-8')
            with self.assertRaises(SystemExit):
                published_data.main(published, assets)


class BuilderEdgeCasesTest(unittest.TestCase):
    def test_train_index_skips_blank_times_on_filtered_trips(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory, 'rail.zip')
            out = Path(directory, 'out.json')
            with zipfile.ZipFile(source, 'w') as zf:
                zf.writestr('routes.txt', 'route_id,route_short_name,route_long_name,route_type\nR1,SFM1,SFM1,2\nBUS,B,Bus,3\n')
                zf.writestr('stops.txt', 'stop_id,stop_name,stop_lat,stop_lon\nS1,A,45.0,7.6\nS2,B,45.1,7.7\n')
                zf.writestr('calendar.txt', 'service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date\nD,1,1,1,1,1,1,1,20261001,20261001\n')
                zf.writestr('trips.txt', 'route_id,service_id,trip_id,trip_short_name\nR1,D,T1,000\nBUS,D,TB,1\n')
                zf.writestr('stop_times.txt', 'trip_id,arrival_time,departure_time,stop_id,stop_sequence\nT1,08:00:00,08:00:00,S1,1\nT1,08:10:00,08:10:00,S2,2\nTB,,,S1,1\n')
            train.main(source, out)
            data = json.loads(out.read_text(encoding='utf-8'))
            self.assertEqual('0', data['trips'][0]['number'])

    def test_bus_times_falls_back_to_arrival_time_on_last_stop(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory, 'bus.zip')
            out = Path(directory, 'transit.json')
            times_out = Path(directory, 'times.json')
            with zipfile.ZipFile(source, 'w') as zf:
                zf.writestr('routes.txt', 'route_id,route_short_name,route_type\n4U,4,0\n')
                zf.writestr('stops.txt', 'stop_id,stop_name,stop_lat,stop_lon\nA,Stop A,45.0,7.6\nB,Stop B,45.01,7.6\n')
                zf.writestr('calendar.txt', 'service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date\nS,1,1,1,1,1,1,1,20261001,20261001\n')
                zf.writestr('trips.txt', 'route_id,service_id,trip_id,direction_id,trip_headsign,shape_id,block_id\n4U,S,T1,0,North,,B1\n')
                zf.writestr('stop_times.txt', 'trip_id,arrival_time,departure_time,stop_id,stop_sequence\nT1,08:00:00,08:00:00,A,1\nT1,08:05:00,,B,2\n')
            transit.main(source, out, times_out)
            times = json.loads(times_out.read_text(encoding='utf-8'))
            self.assertEqual(1, len(times['patterns']))

    def test_name_lang_regex_excludes_wikidata_metadata(self):
        self.assertTrue(city.NAME_LANG.fullmatch('name:it'))
        self.assertTrue(city.NAME_LANG.fullmatch('name:en-GB'))
        self.assertIsNone(city.NAME_LANG.fullmatch('name:etymology:wikidata'))
        self.assertIsNone(city.NAME_LANG.fullmatch('name:signed'))


if __name__ == '__main__':
    unittest.main()
