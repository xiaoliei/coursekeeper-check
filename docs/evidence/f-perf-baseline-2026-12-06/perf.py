"""F 锁包性能采样：冷启动 N 次 + 看板首次进入/切回各 N 次（模拟器，gfxinfo）。

用法: python -I perf.py <out.json> <cold_runs> <dash_runs> <data_x> <data_y> <home_x> <home_y> <commit> <apk_sha256>
"""
import json
import re
import statistics
import subprocess
import sys
import time

ADB = ["adb", "-s", "emulator-5554"]
PKG = "com.coursekeeper"
ACTIVITY = f"{PKG}/.MainActivity"
SETTLE_S = 3.0   # 冷启动完成后、点击前的静置时间
CAPTURE_S = 1.2  # 点击后到采集 gfxinfo 的间隔（沿用 12-03）


def sh(*args):
    return subprocess.run(ADB + list(args), capture_output=True, text=True, encoding="utf-8",
                          errors="replace").stdout


def cold_start():
    sh("shell", "am", "force-stop", PKG)
    time.sleep(1.0)
    out = sh("shell", "am", "start", "-W", "-n", ACTIVITY)
    g = lambda k: re.search(rf"^{k}:\s*(.+)$", out, re.M).group(1).strip()
    return {"LaunchState": g("LaunchState"), "TotalTime": g("TotalTime"), "WaitTime": g("WaitTime")}


def pct(values, p):
    values = sorted(values)
    if len(values) == 1:
        return values[0]
    k = (len(values) - 1) * p
    lo, hi = int(k), min(int(k) + 1, len(values) - 1)
    return values[lo] + (values[hi] - values[lo]) * (k - lo)


def frames_after_tap(x, y):
    sh("shell", "dumpsys", "gfxinfo", PKG, "reset")
    time.sleep(0.3)
    sh("shell", "input", "tap", str(x), str(y))
    time.sleep(CAPTURE_S)
    summary = sh("shell", "dumpsys", "gfxinfo", PKG)
    raw = sh("shell", "dumpsys", "gfxinfo", PKG, "framestats")
    ms = []
    for line in raw.splitlines():
        cols = line.strip().split(",")
        if len(cols) < 15 or not cols[1].isdigit() or cols[1] == "0":
            continue
        # FrameCompleted - Vsync；本机镜像 IntendedVsync 列读数约 0，无法沿用 12-03 的 FrameCompleted-IntendedVsync
        ms.append((int(cols[14]) - int(cols[2])) / 1e6)
    m = lambda k: int(re.search(rf"^{k}th percentile:\s*(\d+)\s*ms", summary, re.M).group(1))
    janky = re.search(r"^Janky frames:\s*(\d+) \(([\d.]+)%\)", summary, re.M)
    return {
        "total_frames": len(ms),
        "janky_frames": int(janky.group(1)),
        "janky_pct": float(janky.group(2)),
        "p50_ms": m(50), "p90_ms": m(90), "p95_ms": m(95), "p99_ms": m(99),
        "tap": True,
        "frame_count": len(ms),
        "first5_max_ms": round(max(ms[:5]), 2) if ms else None,
        "frames_med_ms": round(statistics.median(ms), 2) if ms else None,
        "frames_p95_ms": round(pct(ms, 0.95), 2) if ms else None,
        "frames": [round(v, 2) for v in ms],
    }


def main():
    out, cold_runs, dash_runs = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
    data_xy, home_xy = sys.argv[4:6], sys.argv[6:8]
    commit, sha = sys.argv[8], sys.argv[9]
    warm, cold = 2, []
    for i in range(warm + cold_runs):
        s = cold_start()
        s["run"] = i + 1
        s["warmup"] = i < warm
        cold.append(s)
        time.sleep(1.0)
    first_entry, back = [], []
    for _ in range(dash_runs):
        cold_start()
        time.sleep(SETTLE_S)
        first_entry.append(frames_after_tap(*data_xy))
        time.sleep(1.5)
        sh("shell", "input", "tap", *home_xy)
        time.sleep(2.0)
        back.append(frames_after_tap(*data_xy))
    kept = [c for c in cold if not c["warmup"]]
    tt = [int(c["TotalTime"]) for c in kept]
    res = {
        "commit": commit,
        "apk_sha256": sha,
        "device": sh("shell", "getprop", "ro.product.model").strip(),
        "api": sh("shell", "getprop", "ro.build.version.sdk").strip(),
        "captured_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "params": {"warmup_discarded": warm, "settle_s": SETTLE_S, "capture_s": CAPTURE_S,
                   "first_frame": "max of first 5 frames after tap",
                   "frame_metric": "FrameCompleted-Vsync (IntendedVsync column reads ~0 ns on this image/AVD state; differs from 2026-12-03's FrameCompleted-IntendedVsync by at most about one vsync period)"},
        "cold": kept,
        "cold_summary": {"count": len(tt), "min_ms": min(tt), "median_ms": statistics.median(tt),
                         "mean_ms": round(statistics.mean(tt), 1), "p95_ms": pct(tt, 0.95),
                         "max_ms": max(tt)},
        "first_entry": first_entry,
        "back": back,
    }
    for key in ("first_entry", "back"):
        v = [r["first5_max_ms"] for r in res[key]]
        res[key + "_summary"] = {"median_ms": round(statistics.median(v), 1), "p95_ms": round(pct(v, 0.95), 1)}
    with open(out, "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=2)
    print(json.dumps({k: res[k] for k in ("cold_summary", "first_entry_summary", "back_summary")}, indent=1))


if __name__ == "__main__":
    main()
