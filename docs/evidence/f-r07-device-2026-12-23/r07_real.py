"""R07 real-device cold-start measurement (serial-explicit)."""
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


def cold_once():
    sh("am", "force-stop", PKG)
    time.sleep(1.2)
    out = sh("am", "start", "-W", "-n", ACT)
    def val(k):
        m = re.search(rf"^{k}:\s*(.+)$", out, re.M)
        return m.group(1).strip() if m else None
    def num(k):
        try:
            return int(val(k) or 0)
        except ValueError:
            return 0
    return {"LaunchState": val("LaunchState"), "TotalTime": num("TotalTime"), "WaitTime": num("WaitTime")}


def pct(v, p):
    v = sorted(v)
    if len(v) == 1:
        return v[0]
    k = (len(v) - 1) * p
    lo, hi = int(k), min(int(k) + 1, len(v) - 1)
    return v[lo] + (v[hi] - v[lo]) * (k - lo)


def measure(tag, runs=20, warm=2):
    rows = []
    for i in range(warm + runs):
        s = cold_once()
        s["run"] = i + 1
        s["warmup"] = i < warm
        rows.append(s)
        time.sleep(1.2)
    kept = [r for r in rows if not r["warmup"]]
    if not kept or any(r["LaunchState"] != "COLD" or r["TotalTime"] <= 0 for r in kept):
        raise ValueError("Invalid cold-start sample, refusing to publish results")
    tt = [r["TotalTime"] for r in kept]
    return {
        "tag": tag,
        "device": sh("getprop", "ro.product.model").strip(),
        "api": sh("getprop", "ro.build.version.sdk").strip(),
        "android": sh("getprop", "ro.build.version.release").strip(),
        "captured_at": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "cold": kept,
        "summary": {"count": len(tt), "min_ms": min(tt), "median_ms": statistics.median(tt),
                    "mean_ms": round(statistics.mean(tt), 1), "p90_ms": round(pct(tt, 0.90), 1),
                    "p95_ms": round(pct(tt, 0.95), 1), "max_ms": max(tt)},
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
    with args.out.open("x", encoding="utf-8") as f:
        json.dump([rec], f, ensure_ascii=False, indent=1)
    print(json.dumps(rec["summary"], indent=1))


if __name__ == "__main__":
    main()
