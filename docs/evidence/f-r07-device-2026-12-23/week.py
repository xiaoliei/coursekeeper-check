"""Week-switch frame measurement on real device via gfxinfo (tap next/prev)."""
import json
import re
import statistics
import subprocess
import sys
import time

SERIAL = "96785a11"
PKG = "com.coursekeeper"
OUT = "C:/Users/12196/.pi/tmp/week.json"
NEXT = (1300, 916)
PREV = (140, 916)
CAPTURE_S = 1.2


def sh(*a, t=30):
    return subprocess.run(["adb", "-s", SERIAL, "shell", *a], capture_output=True, timeout=t).stdout.decode("utf-8", "replace")


def frames_once(hop):
    x, y = hop
    sh("dumpsys", "gfxinfo", PKG, "reset")
    time.sleep(0.4)
    sh("input", "tap", str(x), str(y))
    time.sleep(CAPTURE_S)
    summary = sh("dumpsys", "gfxinfo", PKG)
    raw = sh("dumpsys", "gfxinfo", PKG, "framestats")
    ms = []
    for line in raw.splitlines():
        c = line.strip().split(",")
        if len(c) < 15 or not c[1].isdigit() or c[1] == "0":
            continue
        try:
            ms.append((int(c[14]) - int(c[2])) / 1e6)
        except ValueError:
            continue
    jk = re.search(r"^Janky frames:\s*(\d+) \(([\d.]+)%\)", summary, re.M)
    return {"frames": len(ms), "first5_max": round(max(ms[:5]), 2) if ms else None,
            "med": round(statistics.median(ms), 2) if ms else None,
            "p95": round(sorted(ms)[int((len(ms) - 1) * 0.95)], 2) if ms else None,
            "janky_pct": float(jk.group(2)) if jk else None}


def pct(v, p):
    v = sorted(v)
    if len(v) == 1:
        return v[0]
    k = (len(v) - 1) * p
    lo, hi = int(k), min(int(k) + 1, len(v) - 1)
    return v[lo] + (v[hi] - v[lo]) * (k - lo)


def run(tag, n=20):
    rows = []
    for i in range(n):
        hop = NEXT if i % 2 == 0 else PREV
        rows.append(frames_once(hop))
        time.sleep(0.6)
    f5 = [r["first5_max"] for r in rows if r["first5_max"] is not None]
    med = [r["med"] for r in rows if r["med"] is not None]
    p95 = [r["p95"] for r in rows if r["p95"] is not None]
    return {"tag": tag, "rows": rows, "summary": {
        "n": len(rows),
        "first5_max_median": round(statistics.median(f5), 1) if f5 else None,
        "first5_max_p95": round(pct(f5, 0.95), 1) if f5 else None,
        "frames_med_median": round(statistics.median(med), 1) if med else None,
        "frames_p95_median": round(statistics.median(p95), 1) if p95 else None,
    }}


if __name__ == "__main__":
    tag = sys.argv[1]
    n = int(sys.argv[2]) if len(sys.argv) > 2 else 20
    rec = run(tag, n)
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
