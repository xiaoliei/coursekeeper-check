"""Week-switch frame measurement on real device via gfxinfo (tap next/prev)."""
import argparse
import json
import os
from pathlib import Path
import re
import statistics
import subprocess
import time


PKG = "com.coursekeeper"
CAPTURE_S = 1.2


def sh(*args, t=30):
    serial = os.environ.get("ANDROID_SERIAL")
    if not serial:
        raise SystemExit("Set ANDROID_SERIAL to the selected test device first.")
    result = subprocess.run(["adb", "-s", serial, "shell", *args], capture_output=True, timeout=t)
    if result.returncode:
        raise RuntimeError("ADB command failed, sampling stopped")
    return result.stdout.decode("utf-8", "replace")


def frame_times(raw):
    # Column positions vary across Android versions. Never guess an index.
    columns = None
    ms = []
    for line in raw.splitlines():
        cells = [v.strip() for v in line.split(",")]
        if cells[0] == "Flags":
            columns = [cells.index(k) for k in ("Flags", "IntendedVsync", "FrameCompleted")]
        elif columns and cells[0].isdigit() and len(cells) > max(columns):
            try:
                flags, start, end = (int(cells[i]) for i in columns)
            except ValueError:
                continue
            if flags == 0 and 0 < start < end < 2**63 - 1:
                ms.append((end - start) / 1e6)
    if not ms:
        raise ValueError("No valid framestats samples")
    return ms


def frames_once(hop):
    x, y = hop
    if not re.search(r"mCurrentFocus=[^\n]*\s" + re.escape(PKG) + r"/", sh("dumpsys", "window", "displays")):
        raise RuntimeError("CourseKeeper must be in the foreground on the schedule page")
    sh("dumpsys", "gfxinfo", PKG, "reset")
    time.sleep(0.4)
    sh("input", "tap", str(x), str(y))
    time.sleep(CAPTURE_S)
    summary = sh("dumpsys", "gfxinfo", PKG)
    raw = sh("dumpsys", "gfxinfo", PKG, "framestats")
    ms = frame_times(raw)
    jk = re.search(r"^Janky frames:\s*(\d+) \(([\d.]+)%\)", summary, re.M)
    return {"frames": len(ms), "first5_max": round(max(ms[:5]), 2),
            "max_ms": round(max(ms), 2),
            "med": round(statistics.median(ms), 2),
            "p95": round(pct(ms, 0.95), 2),
            "janky_pct": float(jk.group(2)) if jk else None}


def pct(v, p):
    v = sorted(v)
    if len(v) == 1:
        return v[0]
    k = (len(v) - 1) * p
    lo, hi = int(k), min(int(k) + 1, len(v) - 1)
    return v[lo] + (v[hi] - v[lo]) * (k - lo)


def run(tag, n, next_xy, prev_xy):
    rows = []
    for i in range(n):
        hop = next_xy if i % 2 == 0 else prev_xy
        rows.append(frames_once(hop))
        time.sleep(0.6)
    f5 = [r["first5_max"] for r in rows if r["first5_max"] is not None]
    med = [r["med"] for r in rows if r["med"] is not None]
    p95 = [r["p95"] for r in rows if r["p95"] is not None]
    return {"tag": tag, "metric": "FrameCompleted-IntendedVsync", "rows": rows, "summary": {
        "n": len(rows),
        "first5_max_median": round(statistics.median(f5), 1) if f5 else None,
        "first5_max_p95": round(pct(f5, 0.95), 1) if f5 else None,
        "frames_med_median": round(statistics.median(med), 1) if med else None,
        "frames_p95_median": round(statistics.median(p95), 1) if p95 else None,
    }}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag")
    parser.add_argument("runs", nargs="?", type=int, default=20)
    parser.add_argument("--out", type=Path, required=True, help="New JSON file for this run")
    parser.add_argument("--next-xy", nargs=2, type=int, required=True)
    parser.add_argument("--prev-xy", nargs=2, type=int, required=True)
    args = parser.parse_args()
    if args.runs < 1 or args.out.exists():
        parser.error("Use a positive run count and a new output path")
    rec = run(args.tag, args.runs, args.next_xy, args.prev_xy)
    rec["device"] = sh("getprop", "ro.product.model").strip()
    rec["api"] = sh("getprop", "ro.build.version.sdk").strip()
    rec["captured_at"] = time.strftime("%Y-%m-%dT%H:%M:%S")
    with args.out.open("x", encoding="utf-8") as f:
        json.dump([rec], f, ensure_ascii=False, indent=1)
    print(json.dumps(rec["summary"], indent=1))


if __name__ == "__main__":
    main()
