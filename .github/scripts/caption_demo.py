#!/usr/bin/env python3
"""Cut, speed up the long export wait, and burn stage captions into the raw emulator recording.
Usage: caption_demo.py raw.mp4 stages.txt start_ms.txt out.mp4"""
import subprocess, sys

raw, stages_path, start_path, out = sys.argv[1:5]
start = int(open(start_path).read().strip())
stages = [l.split() for l in open(stages_path).read().splitlines() if l.strip()]
# Captions lead the logged time slightly: the test only logs a stage after the UI has settled.
LEAD = 1.0
t = {name: (int(ms) - start) / 1000.0 - LEAD for name, ms in stages}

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
    ("tips", "Quick tips help you get started"),
    ("start", "1. Pick any video from your phone"),
    ("prompt", "2. Find jumps automatically - or mark them yourself"),
    ("settings", "3. Choose how slow: 0.5x looks most professional"),
    ("tap", "4. Watch the video and tap at each jump"),
    ("curve", "5. Each tap adds a smooth slow-down for you"),
    ("options", "6. Blend + Reduce ghosting = smooth slow motion"),
    ("export", "7. Tap Export - it keeps going with the screen off"),
    ("done", "8. Done! Saved to Movies, ready to share"),
    ("save", "Save your settings to reuse on the same video"),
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

def probe(entry):
    return subprocess.check_output(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
                                    f"stream={entry}", "-of", "csv=p=0", raw]).decode().strip()


W, H = [int(x) for x in probe("width,height").split(",")]
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"


def card(name, lines, dur=3.5):
    """A title card: list of (text, size, colour, y-offset-from-centre)."""
    dts = [
        f"drawtext=fontfile={FONT}:text='{txt}':fontsize={int(size * W / 1080)}:fontcolor={col}:x=(w-text_w)/2:y=(h-text_h)/2+({int(dy * W / 1080)})"
        for txt, size, col, dy in lines
    ]
    return f"color=c=0x16171c:s={W}x{H}:r=30:d={dur},format=yuv420p,setsar=1," + ",".join(dts) + f"[{name}]"


intro = card("intro", [("Showjumping", 84, "white", -150), ("Slow-Mo", 84, "0x56a0ff", -40),
                       ("Slow-motion jumps in under a minute", 34, "0xcdd2dc", 120)])
outro = card("outro", [("Showjumping Slow-Mo", 56, "white", -110), ("Free  \\\\|  No ads  \\\\|  No uploads", 32, "0x56a0ff", 10),
                       ("Your videos stay on your phone", 32, "0xcdd2dc", 80)])

parts = []
labels = []
for i, (a, b, sp) in enumerate(segs):
    parts.append(f"[0:v]trim=start={a:.2f}:end={b:.2f},setpts=(PTS-STARTPTS)/{sp}[v{i}]")
    labels.append(f"[v{i}]")
fc = (";".join(parts) + ";" + "".join(labels) + f"concat=n={len(segs)}:v=1:a=0[cat];[cat]" + ",".join(dt or ["null"])
      + ",fps=30,format=yuv420p,setsar=1[main];" + intro + ";" + outro + ";[intro][main][outro]concat=n=3:v=1:a=0[outv]")
cmd = ["ffmpeg", "-y", "-i", raw, "-filter_complex", fc, "-map", "[outv]",
       "-c:v", "libx264", "-preset", "veryfast", "-crf", "24", "-pix_fmt", "yuv420p", "-movflags", "+faststart", out]
print(" ".join(cmd))
subprocess.run(cmd, check=True, timeout=900)
