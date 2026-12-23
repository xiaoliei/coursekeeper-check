"""R07 real-device cold-start measurement (serial-explicit)."""
import json
import re
import statistics
import subprocess
import sys
import time

SERIAL = sys.argv[1]
PKG = "com.coursekeeper"
ACT = f"{PKG}/.MainActivity"
OUT = sys.argv[2] if len(sys.argv) > 2 else "C:/Users/12196/.pi/tmp/r07_real.json"


def sh(*a, t=30):
    return subprocess.run(["adb", "-s", SERIAL, "shell", *a], capture_output=True, timeout=t).stdout.decode("utf-8", "replace")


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


if __name__ == "__main__":
    tag = sys.argv[3] if len(sys.argv) > 3 else "baseline"
    runs = int(sys.argv[4]) if len(sys.argv) > 4 else 20
    rec = measure(tag, runs)
    try:
        with open(OUT, encoding="utf-8") as f:
            prev = json.load(f)
    except (OSError, ValueError):
        prev = []
    prev = [r for r in prev if r.get("tag") != tag] + [rec]
    try:
        with open(OUT, "w", encoding="utf-8") as f:
            json.dump(prev, f, ensure_ascii=False, indent=1)
    except OSError as exc:
        sys.stderr.write(f"write failed: {exc!r}\n")
    print(json.dumps(rec["summary"], indent=1))
