#!/usr/bin/env python3
"""Burn stage captions into the raw emulator recording. Usage: caption_demo.py raw.mp4 stages.txt start_ms.txt out.mp4"""
import subprocess, sys

raw, stages_path, start_path, out = sys.argv[1:5]
start = int(open(start_path).read().strip())
stages = [l.split() for l in open(stages_path).read().splitlines() if l.strip()]
t = {name: (int(ms) - start) / 1000.0 for name, ms in stages}

CAPTIONS = [
    ("tips", "Quick tips appear the first time you open the app"),
    ("start", "1. Choose a video from your phone"),
    ("prompt", "2. Choose: find the jumps automatically, or mark them by hand"),
    ("tap", "3. Play the video and tap Slow down here at each jump"),
    ("curve", "4. Each tap adds a slow-down to the speed curve"),
    ("options", "5. Pick Blend and Reduce ghosting for smooth slow motion"),
    ("export", "6. Export - it keeps running with the screen off"),
    ("done", "7. Your slow-motion video is saved to Movies/SlowMo"),
    ("save", "Save settings for this video to reload next time"),
]
present = [(n, c) for n, c in CAPTIONS if n in t]
end = t.get("end", 9999)
filters = []
for i, (n, c) in enumerate(present):
    a = max(t[n], 0)
    b = present[i + 1][0] if i + 1 < len(present) else None
    b = t[b] if b else end
    text = c.replace("'", "\u2019").replace(":", "\\:").replace(",", "\\,")
    filters.append(
        "drawtext=fontfile=/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf:"
        f"text='{text}':fontsize=30:fontcolor=white:box=1:boxcolor=black@0.7:boxborderw=14:"
        f"x=(w-text_w)/2:y=h-170:enable='between(t,{a:.2f},{b:.2f})'"
    )
vf = ",".join(filters) if filters else "null"
first = max(min(t.values()) - 1.0, 0) if t else 0
cmd = ["ffmpeg", "-y", "-ss", f"{first:.2f}", "-i", raw, "-t", f"{max(end - first + 1, 5):.2f}", "-vf", vf,
       "-c:v", "libx264", "-preset", "veryfast", "-crf", "24", "-pix_fmt", "yuv420p", "-movflags", "+faststart", out]
print(" ".join(cmd))
subprocess.run(cmd, check=True)
