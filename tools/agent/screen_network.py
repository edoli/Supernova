"""Read ScreenLab timing-only JSON and report batch and warm network deltas."""
import csv
import json
import re
import sys
from pathlib import Path
from statistics import median

FIELDS = "batch mode case status warm first total elapsed frames".split()
METER = "batch mode meterMs tx rx warmTx warmRx".split()


def collect(folder, out):
    trials, meters = [], []
    for path in sorted(folder.glob("net[0-9]*.json")):
        if not re.fullmatch(r"net\d+(periodic|changes|direct|text|compact|blank|lite|luna|terra)", path.stem):
            continue
        data = json.loads(path.read_text(encoding="utf-8"))
        mode = data["mode"]
        assert path.stem.endswith(mode) and mode.isalpha()
        common = dict(batch=path.stem, mode=mode)
        meter = data["meter"]
        for n, row in enumerate(data["rows"]):
            assert row["warm"] == (n > 0)
            assert re.fullmatch("[a-zA-Z0-9_]+", row["status"])
            assert all(type(row[k]) is int for k in ("case", "first", "total", "elapsed", "frames"))
            if row["status"] == "ok":
                assert 0 < row["first"] <= row["total"] <= row["elapsed"]
            trials.append({**common, **{k: row[k] for k in FIELDS[2:]}})
        assert all(type(meter.get(k, -1)) is int for k in METER[2:])
        meters.append({**common, **{k: meter.get(k, -1) for k in METER[2:]}})
    for suffix, fields, data in [("trials", FIELDS, trials), ("batches", METER, meters)]:
        with (out / f"network-{suffix}.csv").open("w", newline="", encoding="utf-8") as f:
            writer = csv.DictWriter(f, fieldnames=fields, lineterminator="\n")
            writer.writeheader()
            writer.writerows(data)


def summarize(folder):
    def read(kind):
        with (folder / f"network-{kind}.csv").open(encoding="utf-8") as f:
            # net0 predates the timing fix. net1blank still included an unnecessary
            # 250 ms image-settling delay. Both remain in the raw CSVs.
            return [r for r in csv.DictReader(f)
                    if not r["batch"].startswith("net0") and r["batch"] != "net1blank"]
    trials, meters = read("trials"), read("batches")
    for mode in sorted({r["mode"] for r in meters}):
        groups = [m for m in meters if m["mode"] == mode]
        rows = [r for r in trials if r["mode"] == mode]
        print(mode, sum(r["status"]=="ok" for r in rows), "/",len(rows))
        for warm in (False, True):
            attempts = [r for r in rows if not warm or r["warm"]=="True"]
            ok = [r for r in attempts if r["status"]=="ok"]
            keys = ("warmTx","warmRx") if warm else ("tx","rx")
            if not attempts or any(int(m[k])<0 for m in groups for k in keys):
                continue
            tx, rx = [sum(int(m[k]) for m in groups)/len(attempts) for k in keys]
            print(" warm" if warm else " all", f"tx={tx:.1f} rx={rx:.1f} total={tx+rx:.1f} B/attempt",
                  "frames", sum(int(r["frames"]) for r in attempts),
                  "success p50 ms", median(int(r["total"]) for r in ok) if ok else "-",
                  "success first ms", median(int(r["first"]) for r in ok) if ok else "-")
        cold = [int(r["total"]) for r in rows if r["warm"]=="False" and r["status"]=="ok"]
        print(" cold ms", cold)


if __name__ == "__main__":
    if len(sys.argv)==3:
        collect(Path(sys.argv[1]), Path(sys.argv[2]))
    summarize(Path(sys.argv[-1]))
