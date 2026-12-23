"""R07 emulator cold-start measurement across AI states (AI off / AI idle)."""
import json
import re
import statistics
import subprocess
import sys
import time

ADB = ["adb", "shell"]
PKG = "com.coursekeeper"
ACT = f"{PKG}/.MainActivity"
OUT = "C:/Users/12196/.pi/tmp/r07.json"


def sh(*a, t=25):
    return subprocess.run(ADB + list(a), capture_output=True, timeout=t).stdout.decode("utf-8", "replace")


def cold_start_once():
    sh("shell", "am", "force-stop", PKG) if False else sh("am", "force-stop", PKG)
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
    state = sys.argv[1]
    runs = int(sys.argv[2]) if len(sys.argv) > 2 else 20
    rec = measure(state, runs)
    rec["device"] = sh("getprop", "ro.product.model").strip()
    rec["api"] = sh("getprop", "ro.build.version.sdk").strip()
    rec["captured_at"] = time.strftime("%Y-%m-%dT%H:%M:%S")
    try:
        with open(OUT, encoding="utf-8") as f:
            prev = json.load(f)
    except (OSError, ValueError):
        prev = []
    prev = [r for r in prev if r["state"] != state] + [rec]
    try:
        with open(OUT, "w", encoding="utf-8") as f:
            json.dump(prev, f, ensure_ascii=False, indent=1)
    except OSError as exc:
        sys.stderr.write(f"write failed: {exc!r}\n")
    print(json.dumps(rec["summary"], indent=1))


if __name__ == "__main__":
    main()
