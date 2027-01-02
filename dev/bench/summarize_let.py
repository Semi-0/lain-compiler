"""Medians for each independent fork, and the mean of the two fork medians."""
import csv
import statistics
import sys
from pathlib import Path

def read(run):
    result = {}
    with (Path(sys.argv[1]) / (run + ".csv")).open() as f:
        for row in csv.DictReader(f):
            key = row["case"], row["phase"]
            series = result.setdefault(key, [])
            assert int(row["trial"]) == len(series)
            series.append(tuple(int(row[k]) for k in ("bytes", "cpu_ns", "wall_ns", "entries")))
    assert len(result) == 16 and all(len(series) == 41 for series in result.values())
    return {key: tuple(map(statistics.median, zip(*series))) for key, series in result.items()}

runs = [read(run) for run in ("A1", "B1", "B2", "A2")]
assert all(run.keys() == runs[0].keys() for run in runs)
out = csv.writer(sys.stdout, lineterminator="\n")
out.writerow(["case", "phase", "measure", "A1", "B1", "B2", "A2", "baseline", "candidate", "delta_pct"])
for key in runs[0]:
    for measure, (a, b, c, d) in zip(("bytes", "cpu_ns", "wall_ns", "entries"), zip(*(r[key] for r in runs))):
        out.writerow([*key, measure, a, b, c, d, (a+d)/2, (b+c)/2, round(100*((b+c)/(a+d)-1), 2)])
