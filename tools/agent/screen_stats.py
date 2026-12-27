"""Collect only numeric trial data from ScreenLab. No transcripts, tokens or images."""
import csv
import json
import math
import re
import sys
from pathlib import Path
from statistics import median, mean, stdev

FIELDS = "engine case status ready first total elapsed steps inputs calls frames dispatch streamed porterMs firstBoardMs".split()


def load(folder):
    for path in sorted(folder.glob("*.log")):
        if not re.fullmatch(r"(local|rtc|labels)\d+", path.stem):
            continue
        timing = {}
        for line in path.read_text(encoding="utf-8-sig").splitlines():
            if match := re.fullmatch(r"porterMs=(\d+) firstBoardMs=(\d+)", line):
                timing = dict(zip(FIELDS[-2:], map(int, match.groups())))
            if line.startswith('{"engine":'):
                row = json.loads(line)
                if "warm" in row and (row["warm"] or row["case"] >= 18 or row["fast"]):
                    raise ValueError("Use screen_sessions.py for repeated-session logs")
                if row["engine"] not in ("local", "rtc", "labels"):
                    raise ValueError(path)
                assert re.fullmatch(r"[a-zA-Z0-9_]+", row["status"])
                assert all(isinstance(row.get(key, 0), int) for key in FIELDS[3:])
                yield {**{key: row[key] for key in FIELDS[:-2] if key in row}, **timing}


def summary(rows):
    success = [r for r in rows if r["status"] == "ok"]
    print(len(success), "/", len(rows), end=" ")
    if not success:
        print()
        return
    for field in ("ready", "first", "total", "elapsed"):
        vals = sorted(r[field] for r in success)
        print(f"{field} p50={median(vals):g} p95={vals[math.ceil(.95*len(vals))-1]} mean={mean(vals):.1f}", end=" ")
    print("sd=%.1f" % (stdev(r["total"] for r in success) if len(success)>1 else 0))
    for case in range(3):
        vals = [r["total"] for r in success if r["case"] % 3 == case]
        if vals:
            print("   ",case,"median",median(vals),"range",min(vals),max(vals))
    print("   input ms",sum(r["dispatch"] for r in success)/max(1,sum(r["steps"] for r in success)),
          "steps",sum(r["steps"] for r in success),"calls",sum(r["calls"] for r in success))


if __name__ == "__main__":
    source = Path(sys.argv[1])
    if source.is_dir():
        trials = list(load(source))
        assert len({(r["engine"],r["case"]) for r in trials}) == len(trials)
        with Path(sys.argv[2]).open("w", newline="", encoding="utf-8") as f:
            writer = csv.DictWriter(f, fieldnames=FIELDS, lineterminator="\n")
            writer.writeheader()
            writer.writerows(trials)
    else:
        with source.open(encoding="utf-8") as f:
            trials = [{k: int(v) if v and k in FIELDS[3:]+["case"] else v for k,v in r.items()}
                      for r in csv.DictReader(f)]
    for engine in sorted({r["engine"] for r in trials}):
        print(engine, end=" ")
        summary([r for r in trials if r["engine"] == engine])
