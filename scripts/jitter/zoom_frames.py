#!/usr/bin/env python3
# How evenly the map was drawn in a trace of scripts/jitter/zoom_trace.sh.
#   python3 scripts/jitter/zoom_frames.py [--app app.vela] a.pb b.pb ...
# "Shown" is when the screen's compositor took each new picture of the map; the gaps between them
# are what the eye sees. A gap over 100 ms is the pause between two pinches and is left out. "Work"
# is the render thread's processor time for one picture. Needs the perfetto pip package.
import sys
import numpy as np
from perfetto.trace_processor import TraceProcessor

args = sys.argv[1:]
app = "app.vela"
if args[0] == "--app":
    app = args[1]
    args = args[2:]
for f in args:
    tp = TraceProcessor(trace=f)
    q = lambda s: list(tp.query(s))
    tracks = q(f"""select t.id, t.name, count(*) n from counter_track t join counter c on c.track_id = t.id
        where t.name like 'BufferTX%SurfaceView%{app}/%' group by t.id order by n desc""")
    if not tracks:
        print(f"{f}: no map surface in the trace")
        continue
    rows = q(f"select ts, value from counter where track_id = {tracks[0].id} order by ts")
    shown = np.array([b.ts for a, b in zip(rows, rows[1:]) if b.value < a.value]) / 1e6
    gaps = np.diff(shown)
    gaps = gaps[gaps < 100]
    hz = q("select value from counter c join counter_track t on c.track_id = t.id where t.name like 'VSYNC-app%' limit 1")
    # Each picture ends with a swap on the thread that draws the map.
    swaps = q(f"""select s.ts, s.dur, tt.utid from slice s join thread_track tt on s.track_id = tt.id join thread t using (utid)
        join process p using (upid) where p.name = '{app}' and s.name like 'eglSwapBuffers%' and t.name != 'RenderThread' order by s.ts""")
    work = np.array([])
    if swaps:
        utid = max({r.utid for r in swaps}, key=lambda u: sum(r.utid == u for r in swaps))
        ends = np.array([r.ts + r.dur for r in swaps if r.utid == utid])
        run = np.zeros(len(ends) + 1)
        for r in q(f"select ts, dur from sched where utid = {utid} order by ts"):
            run[np.searchsorted(ends, r.ts + r.dur // 2)] += r.dur / 1e6
        work = run[1:-1]
    p = lambda a, x: np.percentile(a, x) if len(a) else float("nan")
    # The screen's own step: the shortest gap there is much of.
    step = 1000 / 120 if p(gaps, 5) < 12 else 1000 / 60
    n = np.maximum(1, np.round(gaps / step))
    print(f"{f}: {len(gaps)} pictures, {1000 / gaps.mean():.0f} a second at a {step:.1f} ms step | "
          f"on the next step {np.mean(n == 1):.0%}, one late {np.mean(n == 2):.0%}, two {np.mean(n == 3):.0%}, more {np.mean(n > 3):.1%} | "
          f"changes of pace {np.mean(np.diff(n) != 0):.0%} | gap p50 {p(gaps, 50):.1f} p90 {p(gaps, 90):.1f} p99 {p(gaps, 99):.1f} ms | "
          f"work p50 {p(work, 50):.1f} p90 {p(work, 90):.1f} p99 {p(work, 99):.1f} ms")
