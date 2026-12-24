#!/usr/bin/env python3
"""Cut, speed up the long export wait, and burn stage captions into the raw emulator recording.
Usage: caption_demo.py raw.mp4 stages.txt start_ms.txt out.mp4"""
import subprocess, sys

raw, stages_path, start_path, out = sys.argv[1:5]
start = int(open(start_path).read().strip())
stages = [l.split() for l in open(stages_path).read().splitlines() if l.strip()]
t = {name: (int(ms) - start) / 1000.0 for name, ms in stages}

first = max(min(t.values()) - 1.0, 0)
end = t.get("end", None)
dur = float(subprocess.check_output(
    ["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", raw]).decode().strip())
last = min((end + 1.0) if end else dur, dur)

# Segments of the source as (start, end, speed). The export wait is sped up.
segs = []
SPEED = 6.0
if "export" in t:
    ex_end = t.get("done", t.get("save", last))
    wait_a, wait_b = t["export"] + 8.0, ex_end - 3.0
    if wait_b - wait_a > 12:
        segs = [(first, wait_a, 1.0), (wait_a, wait_b, SPEED), (wait_b, last, 1.0)]
if not segs:
    segs = [(first, last, 1.0)]


def remap(x):
    """Source time -> output time."""
    acc = 0.0
    for a, b, sp in segs:
        if x <= a:
            return acc
        if x < b:
            return acc + (x - a) / sp
        acc += (b - a) / sp
    return acc


CAPTIONS = [
    ("tips", "Quick tips appear the first time you open the app"),
    ("start", "1. Choose a video from your phone"),
    ("prompt", "2. Choose: find the jumps automatically, or mark them by hand"),
    ("settings", "3. Choose the slow-down speed and length first"),
    ("tap", "4. Play the video and tap Slow down here at each jump"),
    ("curve", "5. Each tap adds a slow-down to the speed curve"),
    ("options", "6. Pick Blend and Reduce ghosting for smooth slow motion"),
    ("export", "7. Export - it keeps running even if the screen turns off"),
    ("done", "8. Your slow-motion video is saved to Movies/SlowMo"),
    ("save", "Save settings for this video to reload next time"),
]
present = [(n, c) for n, c in CAPTIONS if n in t]
total = remap(last)
dt = []
for i, (n, c) in enumerate(present):
    a = remap(t[n])
    b = remap(t[present[i + 1][0]]) if i + 1 < len(present) else total
    text = c.replace("'", "\u2019").replace(":", "\\:").replace(",", "\\,")
    dt.append(
        "drawtext=fontfile=/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf:"
        f"text='{text}':fontsize=30:fontcolor=white:box=1:boxcolor=black@0.7:boxborderw=14:"
        f"x=(w-text_w)/2:y=110:enable='between(t,{a:.2f},{b:.2f})'"
    )

parts = []
labels = []
for i, (a, b, sp) in enumerate(segs):
    parts.append(f"[0:v]trim=start={a:.2f}:end={b:.2f},setpts=(PTS-STARTPTS)/{sp}[v{i}]")
    labels.append(f"[v{i}]")
fc = ";".join(parts) + ";" + "".join(labels) + f"concat=n={len(segs)}:v=1:a=0[cat];[cat]" + ",".join(dt or ["null"]) + "[outv]"
cmd = ["ffmpeg", "-y", "-i", raw, "-filter_complex", fc, "-map", "[outv]",
       "-c:v", "libx264", "-preset", "veryfast", "-crf", "24", "-pix_fmt", "yuv420p", "-movflags", "+faststart", out]
print(" ".join(cmd))
subprocess.run(cmd, check=True)
