"""Offline checks for the R07 collection scripts. No connected devices needed."""
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from contextlib import redirect_stdout, redirect_stderr
from unittest.mock import patch


def module(path):
    spec = importlib.util.spec_from_file_location(path.stem, path)
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


HERE = Path(__file__).parent
week = module(HERE / "week.py")
device = module(HERE / "r07_real.py")
emulator = module(HERE.parent / "f-r07-2026-12-23" / "measure.py")


class MeasurementTests(unittest.TestCase):
    def test_frame_columns_and_flag_filter(self):
        raw = ("Flags,IntendedVsync,FrameCompleted,\n0,100,1000100,\n"
               "1,10,70000010,\n0,50,5,\n0,123,9223372036854775807,\n"
               "Flags,FrameTimelineVsyncId,IntendedVsync,SyncQueued,FrameCompleted,\n"
               "0,3,1000,5000,20001000,\n")
        self.assertEqual(week.frame_times(raw), [1.0, 20.0])

    def test_bad_samples(self):
        for raw in ("", "Flags,IntendedVsync,SyncQueued,\n0,1,100,\n",
                    "Flags,IntendedVsync,FrameCompleted,\n0,0,0,\n"):
            with self.assertRaises(ValueError):
                week.frame_times(raw)

    def test_invalid_launch_never_counts(self):
        for script in (device, emulator):
            for result in ("LaunchState: WARM\nTotalTime: 99", "LaunchState: COLD"):
                with patch.object(script, "sh", return_value=result), patch.object(script.time, "sleep"):
                    with self.assertRaises(ValueError):
                        script.measure("check", runs=1, warm=0)

    def test_no_device_or_wrong_foreground_stops_before_tap(self):
        with patch.dict(os.environ, ANDROID_SERIAL=""), patch.object(week.subprocess, "run") as adb:
            for script in (week, device, emulator):
                with self.assertRaises(SystemExit):
                    script.sh("getprop")
            adb.assert_not_called()
        with patch.object(week, "sh", return_value="mCurrentFocus=Window{abc u0 com.other/.Page}") as sh:
            with self.assertRaises(RuntimeError):
                week.frames_once((10, 10))
            self.assertEqual(sh.call_count, 1)

    def test_help_and_existing_file_never_start_sampling(self):
        for script in (week, device, emulator):
            for args in (["--help"], ["sample", "--out", __file__]):
                if script is week and args[0] != "--help":
                    args += ["--next-xy", "10", "20", "--prev-xy", "30", "20"]
                with patch.object(sys, "argv", ["test", *args]), patch.object(script, "sh") as sh:
                    with redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                        script.main()
                    sh.assert_not_called()

    def test_record_peak_separately_from_median(self):
        def fake(*args):
            if args[0:2] == ("dumpsys", "window"):
                return "mCurrentFocus=Window{abc u0 com.coursekeeper/.MainActivity}"
            if args[-1] == "framestats":
                return "Flags,IntendedVsync,FrameCompleted,\n" + "0,1,1000001,\n" * 5 + "0,1,45000001,\n"
            return ""

        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder) / "sample.json"
            args = ["week", "test", "1", "--next-xy", "1", "2", "--prev-xy", "3", "4", "--out", str(out)]
            with patch.object(week, "sh", fake), patch.object(week.time, "sleep"), patch.object(sys, "argv", args):
                with redirect_stdout(io.StringIO()):
                    week.main()
            row = json.loads(out.read_text(encoding="utf-8"))[0]["rows"][0]
            self.assertEqual((row["med"], row["first5_max"], row["max_ms"]), (1, 1, 45))


if __name__ == "__main__":
    unittest.main()
