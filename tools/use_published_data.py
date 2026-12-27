#!/usr/bin/env python3
"""Replaces the bundled timetable indexes with the ones published in the `data` release.

Usage: use_published_data.py RELEASE_DIR ASSETS_DIR

RELEASE_DIR holds the downloaded assets of that release: manifest.json and the NAME.json.gz files.
Every file is checked against the manifest before any is replaced. One the app does not bundle, or in
another layout than the bundled copy, is left out: this version of the app could not read it. The bus
times name the patterns of the bus index, so when either is left out both are.
"""
import gzip
import hashlib
import json
import os
import sys
from pathlib import Path


TOGETHER = {"transit_index.json", "bus_times.json"}
MAX_BYTES = 64 * 1024 * 1024


def _is_plain_name(name):
    return isinstance(name, str) and name not in ("", ".", "..") and Path(name).name == name


def _decompress_limited(path):
    with gzip.open(path, "rb") as stream:
        data = stream.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise SystemExit(f"{path.name}: decompressed data exceeds {MAX_BYTES} bytes")
    return data


def _write_atomic(entries):
    backups = []
    installed = []
    temporaries = []
    try:
        for target, data in entries:
            temp = target.with_name(target.name + ".tmp")
            temp.write_bytes(data)
            temporaries.append((temp, target))
        for _, target in temporaries:
            if target.exists():
                backup = target.with_name(target.name + ".bak")
                os.replace(target, backup)
                backups.append((backup, target))
        for temp, target in temporaries:
            os.replace(temp, target)
            installed.append(target)
        for backup, _ in backups:
            backup.unlink(missing_ok=True)
    except Exception:
        for target in installed:
            target.unlink(missing_ok=True)
        for backup, target in backups:
            if backup.exists() and not target.exists():
                os.replace(backup, target)
        for temp, _ in temporaries:
            temp.unlink(missing_ok=True)
        raise


def main(release_dir, assets_dir):
    release, assets = Path(release_dir), Path(assets_dir)
    files = json.loads((release / "manifest.json").read_text(encoding="utf-8"))["files"]
    fresh = {}
    for name, entry in files.items():
        if not _is_plain_name(name):
            raise SystemExit(f"{name}: not a plain file name")
        target = assets / name
        if not target.is_file():
            print(f"{name}: not an index this version bundles; left out")
            continue
        asset = entry.get("asset", "")
        if not _is_plain_name(asset):
            raise SystemExit(f"{name}: asset is not a plain file name")
        bundled = json.loads(target.read_bytes()).get("version", 1)
        if entry["schema"] != bundled:
            print(f"{name}: published in layout {entry['schema']}, the app reads {bundled}; kept the bundled copy")
            continue
        data = _decompress_limited(release / asset)
        if hashlib.sha256(data).hexdigest() != entry["sha256"]:
            raise SystemExit(f"{name}: checksum differs from the manifest")
        actual_schema = json.loads(data).get("version", 1)
        if actual_schema != entry["schema"]:
            raise SystemExit(f"{name}: content layout {actual_schema} differs from manifest schema {entry['schema']}")
        fresh[target] = data
    taken = {target.name for target in fresh}
    paired = {name for name in TOGETHER if (assets / name).is_file()}
    if taken & TOGETHER and not paired <= taken:
        print("::warning::The published bus index and bus times do not come as a pair; kept the bundled ones. "
              "Run the Timetable data workflow, then this one again.")
        fresh = {target: data for target, data in fresh.items() if target.name not in TOGETHER}
    changed = {target: target.read_bytes() != data for target, data in fresh.items()}
    if fresh:
        _write_atomic(list(fresh.items()))
    for target in fresh:
        print(f"{target.name}: {'updated' if changed[target] else 'already the newest'}")


if __name__ == "__main__":
    main(*sys.argv[1:])
