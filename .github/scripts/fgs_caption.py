#!/usr/bin/env python3
"""Caption a foreground-service demo recording. Usage: fgs_caption.py mode raw.mp4 stages.txt start_ms.txt out.mp4"""
import subprocess, sys

mode, raw, stages_path, start_path, out = sys.argv[1:6]
start = int(open(start_path).read().strip())
t = {n: (int(ms) - start) / 1000.0 - 0.5 for n, ms in (l.split() for l in open(stages_path).read().splitlines() if l.strip())}
label = "Exporting a video" if mode == "export" else "Finding the jumps in a video"
CAPTIONS = {
    "start": f"Showjumping Slow-Mo: {label}",
    "work": "1. The user starts the task",
    "shade": "2. A foreground-service notification shows progress and a Cancel button",
    "home": "3. The user leaves the app - the task keeps running",
    "shade2": "4. The notification shows the task is still running",
    "return": "5. Tapping the notification returns to the app",
    "wait": "6. The task continues in the app",
    "done": "7. The task finishes" + (" and the video is saved to Movies" if mode == "export" else " and suggestions appear"),
}
order = [k for k in ["start", "work", "shade", "home", "shade2", "return", "wait", "done"] if k in t]
first = max(t[order[0]] - 1.0, 0)
end = t.get("end", t[order[-1]] + 4)
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
dts = []
for i, k in enumerate(order):
    a = t[k] - first
    b = (t[order[i + 1]] if i + 1 < len(order) else end) - first
    text = CAPTIONS[k].replace("'", "\u2019").replace(":", "\\:").replace(",", "\\,")
    dts.append(f"drawtext=fontfile={FONT}:text='{text}':fontsize=30:fontcolor=white:box=1:boxcolor=black@0.75:"
               f"boxborderw=14:x=(w-text_w)/2:y=h-360:enable='between(t,{a:.2f},{b:.2f})'")
cmd = ["ffmpeg", "-y", "-ss", f"{first:.2f}", "-i", raw, "-t", f"{end - first + 1:.2f}", "-vf", ",".join(dts),
       "-c:v", "libx264", "-preset", "veryfast", "-crf", "24", "-pix_fmt", "yuv420p", "-movflags", "+faststart", out]
print(" ".join(cmd))
subprocess.run(cmd, check=True, timeout=600)
