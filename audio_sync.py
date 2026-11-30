"""Real-time audio capture (WASAPI loopback & microphone) for music sync."""

from __future__ import annotations

import colorsys
import threading
import time
from typing import Callable, Optional

import numpy as np
import pyaudiowpatch as pyaudio


class AudioSyncEngine:
    """Captures system loopback or microphone audio via non-blocking callback."""

    def __init__(
        self,
        on_color: Callable[[int, int, int, int, float], None],
        on_error: Optional[Callable[[str], None]] = None,
    ) -> None:
        self._on_color = on_color
        self._on_error = on_error
        self._stop_event = threading.Event()
        self._thread: Optional[threading.Thread] = None

        self.source: str = "loopback"  # "loopback" | "mic"
        self.mode: str = "disco"       # "disco" | "pulse" | "spectrum"
        self.sensitivity: float = 1.5
        self.base_rgb: tuple[int, int, int] = (0, 180, 255)

        self._smooth_level = 0.0
        self._prev_bass = 0.0
        self._hue = 0.0
        self._last_emit = 0.0

    @property
    def is_running(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def start(self) -> None:
        if self.is_running:
            return
        self._stop_event.clear()
        self._smooth_level = 0.0
        self._prev_bass = 0.0
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)
            self._thread = None

    def _select_device(self, p: pyaudio.PyAudio) -> dict:
        if self.source == "loopback":
            wasapi_info = p.get_host_api_info_by_type(pyaudio.paWASAPI)
            default_speakers = p.get_device_info_by_index(wasapi_info["defaultOutputDevice"])
            if not default_speakers.get("isLoopbackDevice", False):
                for loopback in p.get_loopback_device_info_generator():
                    if default_speakers["name"] in loopback["name"]:
                        return loopback
            return default_speakers
        return p.get_default_input_device_info()

    def _process_samples(self, raw: bytes, channels: int, rate: int) -> None:
        samples = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
        if channels > 1:
            samples = samples.reshape(-1, channels).mean(axis=1)
        if len(samples) == 0:
            return

        rms = float(np.sqrt(np.mean(samples * samples)))
        scaled = min(1.0, rms * 6.0 * self.sensitivity)
        if scaled > self._smooth_level:
            self._smooth_level = 0.55 * scaled + 0.45 * self._smooth_level
        else:
            self._smooth_level = 0.15 * scaled + 0.85 * self._smooth_level

        spectrum = np.abs(np.fft.rfft(samples))
        freqs = np.fft.rfftfreq(len(samples), d=1.0 / rate)
        bass = float(np.mean(spectrum[(freqs >= 20) & (freqs < 200)])) if np.any(freqs < 200) else 0.0
        mid = float(np.mean(spectrum[(freqs >= 200) & (freqs < 2000)])) if np.any((freqs >= 200) & (freqs < 2000)) else 0.0
        high = float(np.mean(spectrum[freqs >= 2000])) if np.any(freqs >= 2000) else 0.0

        br_pct = max(5, min(100, int(round(5 + self._smooth_level * 95))))

        if self.mode == "pulse":
            r, g, b = self.base_rgb
        elif self.mode == "spectrum":
            norm = max(1.0, bass + mid + high)
            r = int(min(255, (bass / norm) * 520))
            g = int(min(255, (mid / norm) * 520))
            b = int(min(255, (high / norm) * 520))
        else:  # disco
            if bass > self._prev_bass * 1.35 and bass > 1.5:
                self._hue = (self._hue + 0.17) % 1.0
            else:
                self._hue = (self._hue + 0.012) % 1.0
            self._prev_bass = 0.7 * self._prev_bass + 0.3 * bass
            rf, gf, bf = colorsys.hsv_to_rgb(self._hue, 1.0, 1.0)
            r, g, b = int(rf * 255), int(gf * 255), int(bf * 255)

        now = time.monotonic()
        if now - self._last_emit >= 0.04:
            self._last_emit = now
            self._on_color(r, g, b, br_pct, self._smooth_level)

    def _run(self) -> None:
        p = pyaudio.PyAudio()
        stream = None
        try:
            dev = self._select_device(p)
            rate = int(dev["defaultSampleRate"])
            channels = max(1, min(2, int(dev["maxInputChannels"])))
            chunk = max(512, int(rate / 30))

            def callback(in_data, _frame_count, _time_info, _status):
                if not self._stop_event.is_set() and in_data:
                    self._process_samples(in_data, channels, rate)
                return (None, pyaudio.paContinue)

            stream = p.open(
                format=pyaudio.paInt16,
                channels=channels,
                rate=rate,
                input=True,
                frames_per_buffer=chunk,
                input_device_index=int(dev["index"]),
                stream_callback=callback,
            )
            stream.start_stream()
            while not self._stop_event.wait(timeout=0.1):
                if not stream.is_active():
                    break
        except Exception as exc:
            if not self._stop_event.is_set() and self._on_error:
                self._on_error(str(exc))
        finally:
            self._stop_event.set()
            if stream is not None:
                try:
                    stream.stop_stream()
                    stream.close()
                except Exception:
                    pass
            p.terminate()
