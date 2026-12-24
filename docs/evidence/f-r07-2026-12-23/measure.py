"""R07 emulator cold-start measurement across AI states (AI off / AI idle)."""
import argparse
import json
import os
from pathlib import Path
import re
import statistics
import subprocess
import time


PKG = "com.coursekeeper"
ACT = f"{PKG}/.MainActivity"


def sh(*args, t=30):
    serial = os.environ.get("ANDROID_SERIAL")
    if not serial:
        raise SystemExit("Set ANDROID_SERIAL to the selected test device first.")
    result = subprocess.run(["adb", "-s", serial, "shell", *args], capture_output=True, timeout=t)
    if result.returncode:
        raise RuntimeError("ADB command failed, sampling stopped")
    return result.stdout.decode("utf-8", "replace")


def cold_start_once():
    sh("am", "force-stop", PKG)
    time.sleep(1.0)
    out = sh("am", "start", "-W", "-n", ACT)

    def val(key):
        m = re.search(rf"^{key}:\s*(.+)$", out, re.M)
        return m.group(1).strip() if m else None

    def to_int(key):
        raw = val(key) or "0"
        try:
            return int(raw)
        except ValueError:
            return 0

    return {"LaunchState": val("LaunchState"), "TotalTime": to_int("TotalTime"),
            "WaitTime": to_int("WaitTime")}


def pct(v, p):
    v = sorted(v)
    if len(v) == 1:
        return v[0]
    k = (len(v) - 1) * p
    lo, hi = int(k), min(int(k) + 1, len(v) - 1)
    return v[lo] + (v[hi] - v[lo]) * (k - lo)


def measure(state, runs=20, warm=2):
    cold = []
    for i in range(warm + runs):
        s = cold_start_once()
        s["run"] = i + 1
        s["warmup"] = i < warm
        cold.append(s)
        time.sleep(1.0)
    kept = [c for c in cold if not c["warmup"]]
    if not kept or any(r["LaunchState"] != "COLD" or r["TotalTime"] <= 0 for r in kept):
        raise ValueError("Invalid cold-start sample, refusing to publish results")
    tt = [c["TotalTime"] for c in kept]
    wt = [c["WaitTime"] for c in kept]
    return {
        "state": state,
        "cold": kept,
        "summary": {
            "count": len(tt), "min_ms": min(tt), "median_ms": statistics.median(tt),
            "mean_ms": round(statistics.mean(tt), 1), "p90_ms": round(pct(tt, 0.90), 1),
            "p95_ms": round(pct(tt, 0.95), 1), "max_ms": max(tt),
            "wait_median_ms": statistics.median(wt),
        },
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag")
    parser.add_argument("runs", nargs="?", type=int, default=20)
    parser.add_argument("--out", type=Path, required=True, help="New JSON file for this run")
    args = parser.parse_args()
    if args.runs < 1 or args.out.exists():
        parser.error("Use a positive run count and a new output path")
    rec = measure(args.tag, args.runs)
    rec["device"] = sh("getprop", "ro.product.model").strip()
    rec["api"] = sh("getprop", "ro.build.version.sdk").strip()
    rec["captured_at"] = time.strftime("%Y-%m-%dT%H:%M:%S")
    with args.out.open("x", encoding="utf-8") as f:
        json.dump([rec], f, ensure_ascii=False, indent=1)
    print(json.dumps(rec["summary"], indent=1))


if __name__ == "__main__":
    main()
