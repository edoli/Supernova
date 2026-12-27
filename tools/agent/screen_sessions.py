"""Export ScreenLab repeated-session timings without prompts, screenshots or account data."""
import csv
import json
import re
import sys
from pathlib import Path
from statistics import median

MODELS = {"terra": "gpt-6.1-terra", "luna": "gpt-6-luna", "rtc": "skydive", "direct": "direct"}
NUMBERS = "case ready first total elapsed steps inputs calls frames dispatch streamed porterMs firstBoardMs".split()
FIELDS = ["run", "model", "warm", "fast", "status"] + NUMBERS


def collect(folder):
    for path in sorted(folder.glob("*.log")):
        match = re.fullmatch(r"(rtc|luna|terra|direct)(0|18|26)([wc])f?\d*", path.stem)
        if not match:
            continue
        model, start, mode = match.groups()
        lines = path.read_text(encoding="utf-8-sig").splitlines()
        # Cancelling managed() on deadline can terminate instrumentation after the
        # failed row. Keep the measured failure, never drop it from the denominator.
        assert lines[-1] == "lab_finished" or (
            lines[-1].startswith("lab_failed=CancellationException") and
            json.loads(lines[-2])["status"] != "ok"
        ), path
        timing = {}
        n = 0
        for line in lines:
            if m := re.fullmatch(r"porterMs=(\d+) firstBoardMs=(\d+)", line):
                timing = dict(zip(NUMBERS[-2:], map(int, m.groups())))
            if not line.startswith('{"engine":'):
                continue
            item = {**json.loads(line), **timing}
            assert item["model"] == MODELS[model] and item["case"] == int(start)+n, path
            assert item["warm"] == (mode == "w" and n > 0)
            assert re.fullmatch("[a-zA-Z0-9_]+", item["status"])
            assert all(type(item[k]) is int for k in NUMBERS)
            if item["status"] == "ok":
                assert 0 <= item["ready"] <= item["first"] <= item["total"] <= item["elapsed"]
                assert item["steps"] == item["inputs"]
            yield dict(run=path.stem, **{k: item[k] for k in FIELDS[1:]})
            n += 1
        assert n, path


def group(i):
    if i >= 26:
        return "converter"
    if i >= 18:
        return "lookup"
    return "triple" if i % 3 else "single"


def summary(rows):
    for task in ["lookup", "single", "triple", "converter"]:
        for model in MODELS.values():
            for warm in (False, True):
                sample = [r for r in rows if r["model"] == model and r["warm"] == warm
                          and group(r["case"]) == task]
                if not sample:
                    continue
                ok = [r for r in sample if r["status"] == "ok"]
                print(task, model, "warm" if warm else "cold", f"{len(ok)}/{len(sample)}",
                      *(f"{k}={median(r[k] for r in ok):g}" for k in ("ready","first","total") if ok),
                      "max_ms", max(r["elapsed"] for r in sample))


if __name__ == "__main__":
    source = Path(sys.argv[1])
    if source.is_dir():
        rows = list(collect(source))
        with Path(sys.argv[2]).open("w", newline="", encoding="utf-8") as f:
            writer = csv.DictWriter(f, fieldnames=FIELDS, lineterminator="\n")
            writer.writeheader()
            writer.writerows(rows)
    else:
        with source.open(encoding="utf-8") as f:
            rows = [{k: int(v) if k in NUMBERS else v=="True" if k in ("warm","fast") else v
                     for k,v in row.items()} for row in csv.DictReader(f)]
    summary(rows)
