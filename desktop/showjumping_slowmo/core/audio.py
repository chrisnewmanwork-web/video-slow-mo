"""Audio re-timing: resamples the sound along the speed curve (pitch follows speed, like a tape)."""
from __future__ import annotations

import subprocess
import wave
from pathlib import Path

import numpy as np

from .curve import SpeedCurve
from .ffmpeg import ffmpeg_exe

RATE = 48000


def decode_audio(path: str) -> np.ndarray | None:
    """Stereo 48 kHz int16 samples shaped (frames, 2), or None if the file has no audio."""
    cmd = [ffmpeg_exe(), "-v", "error", "-i", path, "-vn", "-ac", "2", "-ar", str(RATE), "-f", "s16le", "-"]
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    if proc.returncode != 0 or len(proc.stdout) < 4:
        return None
    data = np.frombuffer(proc.stdout[: len(proc.stdout) // 4 * 4], dtype="<i2")
    return data.reshape(-1, 2)


def retime(samples: np.ndarray, curve: SpeedCurve) -> np.ndarray:
    """Output sample n plays the source at curve.source_time_at(n / RATE), linearly interpolated."""
    total = int(np.ceil(curve.output_duration * RATE))
    pos = curve.source_time_at_array(np.arange(total) / RATE) * RATE
    idx = np.arange(len(samples), dtype=float)
    out = np.empty((total, 2), dtype=np.float64)
    for c in range(2):
        out[:, c] = np.interp(pos, idx, samples[:, c].astype(np.float64), right=0.0)
    return np.clip(out, -32768, 32767).astype("<i2")


def write_wav(path: Path, samples: np.ndarray) -> None:
    with wave.open(str(path), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(samples.tobytes())
