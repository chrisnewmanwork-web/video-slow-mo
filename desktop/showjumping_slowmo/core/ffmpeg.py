from __future__ import annotations

import shutil


def ffmpeg_exe() -> str:
    """The bundled ffmpeg (imageio-ffmpeg) if available, otherwise the one on PATH."""
    try:
        import imageio_ffmpeg

        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        found = shutil.which("ffmpeg")
        if not found:
            raise RuntimeError("ffmpeg was not found")
        return found
