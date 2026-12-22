"""Export: re-times the video along the speed curve, generating extra frames when slowed down."""
from __future__ import annotations

import math
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

import numpy as np

from . import audio as audio_mod
from .curve import SpeedCurve
from .ffmpeg import ffmpeg_exe
from .interpolate import PairMap, build_pair_map, interpolate
from .video import FrameReader, VideoInfo


class Cancelled(Exception):
    pass


@dataclass
class ExportOptions:
    interpolation: str = "BLEND"      # "BLEND" or "NONE"
    reduce_ghosting: bool = True
    output_fps: int = 0               # 0 = same as the source
    keep_audio: bool = True


def export(
    info: VideoInfo,
    curve: SpeedCurve,
    out_path: str,
    opts: ExportOptions,
    progress: Callable[[float], None] = lambda p: None,
    cancelled: Callable[[], bool] = lambda: False,
) -> None:
    fps = float(opts.output_fps) if opts.output_fps > 0 else info.fps
    total = max(1, int(math.ceil(curve.output_duration * fps)))
    w, h = info.width - info.width % 2, info.height - info.height % 2

    with tempfile.TemporaryDirectory() as tmp:
        wav = None
        if opts.keep_audio:
            samples = audio_mod.decode_audio(info.path)
            if samples is not None:
                wav = Path(tmp) / "audio.wav"
                audio_mod.write_wav(wav, audio_mod.retime(samples, curve))
        if cancelled():
            raise Cancelled()

        cmd = [
            ffmpeg_exe(), "-y", "-v", "error",
            "-f", "rawvideo", "-pix_fmt", "bgr24", "-s", f"{w}x{h}", "-r", f"{fps:g}", "-i", "-",
        ]
        if wav is not None:
            cmd += ["-i", str(wav)]
        cmd += ["-c:v", "libx264", "-preset", "veryfast", "-crf", "17", "-pix_fmt", "yuv420p"]
        if wav is not None:
            cmd += ["-c:a", "aac", "-b:a", "160k", "-shortest"]
        cmd += ["-movflags", "+faststart", out_path]
        proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stderr=subprocess.PIPE)

        reader = FrameReader(info.path, info.frame_count)
        pair_cache: dict[int, PairMap | None] = {}
        try:
            span = 1.0 / info.fps
            for k in range(total):
                if cancelled():
                    raise Cancelled()
                s = curve.source_time_at(k / fps)
                s_next = curve.source_time_at((k + 1) / fps)
                x = min(max(s, 0.0) * info.fps, info.frame_count - 1)
                i = int(math.floor(x))
                alpha = x - i
                step = s_next - s
                nearest = opts.interpolation == "NONE" or step >= 0.9 * span or i + 1 >= info.frame_count
                a = reader.get(i)
                if nearest:
                    frame = a if alpha < 0.5 or i + 1 >= info.frame_count else reader.get(i + 1)
                else:
                    b = reader.get(i + 1)
                    pm = None
                    if opts.reduce_ghosting and alpha > 0.0:
                        if i not in pair_cache:
                            pair_cache.clear()
                            pair_cache[i] = build_pair_map(a, b)
                        pm = pair_cache[i]
                    frame = interpolate(a, b, alpha, pm)
                if frame.shape[1] != w or frame.shape[0] != h:
                    frame = frame[:h, :w]
                try:
                    proc.stdin.write(np.ascontiguousarray(frame).tobytes())
                except BrokenPipeError:
                    break
                if k % 3 == 0:
                    progress(k / total)
            proc.stdin.close()
            err = proc.stderr.read().decode(errors="replace")
            if proc.wait() != 0:
                lines = err.strip().splitlines()
                raise RuntimeError("ffmpeg failed: " + (lines[-1] if lines else "unknown error"))
            progress(1.0)
        except BaseException:
            try:
                proc.kill()
            except Exception:
                pass
            raise
        finally:
            reader.close()
