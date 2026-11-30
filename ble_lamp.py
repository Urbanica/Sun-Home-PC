"""BLE controller for Sun Home / QH-Tek / Triones RGBW lamps."""

from __future__ import annotations

import asyncio
import math
import threading
import time
from dataclasses import dataclass
from typing import Callable, Optional

from bleak import BleakClient, BleakScanner

WRITE_CHAR_UUID = "0000ffd9-0000-1000-8000-00805f9b34fb"
NOTIFY_CHAR_UUID = "0000ffd4-0000-1000-8000-00805f9b34fb"

# Built-in dynamic effects for Sun Home (com.qh.mlight) 0x8E..0xE8 protocol (1..32).
BUILTIN_EFFECTS: list[tuple[int, str]] = [
    (i, f"Режим {i:02d}") for i in range(1, 33)
]


@dataclass
class LampState:
    """Decoded status reported by the lamp."""

    power: bool = True
    mode: int = 0x00
    r: int = 255
    g: int = 255
    b: int = 255
    w: int = 0


@dataclass
class DiscoveredDevice:
    """BLE device found during discovery."""

    address: str
    name: str
    rssi: int


class BleLampController:
    """Manages an async BLE connection on a dedicated background thread."""

    def __init__(
        self,
        on_connection_changed: Optional[Callable[[bool, str], None]] = None,
        on_state_received: Optional[Callable[[LampState], None]] = None,
        on_scan_finished: Optional[Callable[[list[DiscoveredDevice]], None]] = None,
    ) -> None:
        self._on_connection_changed = on_connection_changed
        self._on_state_received = on_state_received
        self._on_scan_finished = on_scan_finished

        self._client: Optional[BleakClient] = None
        self._target_address: Optional[str] = None
        self._connected = False
        self._stopping = False

        # Unified smooth transition & stream state
        self._smoothness_pct = 35  # 0 (instant) .. 100 (very smooth)
        self._cur_back: Optional[list[float]] = None
        self._target_back: Optional[list[float]] = None
        self._back_dirty = False
        self._cur_front: Optional[list[float]] = None
        self._target_front: Optional[list[float]] = None
        self._front_dirty = False
        self._pending_effect: Optional[bytes] = None
        self._stream_lock = threading.Lock()
        self._stream_event: Optional[asyncio.Event] = None
        self._min_stream_interval = 0.035  # ~28 Hz max BLE write rate

        self._loop = asyncio.new_event_loop()
        self._thread = threading.Thread(target=self._run_loop, daemon=True)
        self._thread.start()

    def _run_loop(self) -> None:
        asyncio.set_event_loop(self._loop)
        self._stream_event = asyncio.Event()
        self._loop.create_task(self._stream_worker())
        self._loop.run_forever()

    def shutdown(self) -> None:
        """Cleanly disconnect and stop the background event loop."""
        self._stopping = True
        if self._loop.is_running():
            fut = asyncio.run_coroutine_threadsafe(self._disconnect_async(), self._loop)
            try:
                fut.result(timeout=3.0)
            except Exception:
                pass
            self._loop.call_soon_threadsafe(self._loop.stop)

    @property
    def is_connected(self) -> bool:
        return self._connected

    def scan_devices(self, timeout: float = 4.0) -> None:
        """Start an asynchronous BLE scan."""
        asyncio.run_coroutine_threadsafe(self._scan_async(timeout), self._loop)

    async def _scan_async(self, timeout: float) -> None:
        try:
            found = await BleakScanner.discover(timeout=timeout, return_adv=True)
            devices: list[DiscoveredDevice] = []
            for dev, adv in sorted(found.values(), key=lambda p: p[1].rssi, reverse=True):
                name = dev.name or adv.local_name or "Без имени"
                devices.append(DiscoveredDevice(address=dev.address, name=name, rssi=adv.rssi))
            if self._on_scan_finished:
                self._on_scan_finished(devices)
        except Exception:
            if self._on_scan_finished:
                self._on_scan_finished([])

    def connect(self, address: str) -> None:
        """Connect to the specified BLE MAC address."""
        self._target_address = address
        asyncio.run_coroutine_threadsafe(self._connect_async(address), self._loop)

    def disconnect(self) -> None:
        """Disconnect from the current lamp."""
        self._target_address = None
        asyncio.run_coroutine_threadsafe(self._disconnect_async(), self._loop)

    async def _connect_async(self, address: str) -> None:
        await self._disconnect_async(silent=True)
        try:
            client = BleakClient(
                address,
                timeout=12.0,
                disconnected_callback=self._handle_ble_disconnect,
            )
            await client.connect()
            self._client = client
            self._connected = True
            try:
                await client.start_notify(NOTIFY_CHAR_UUID, self._handle_notify)
            except Exception:
                pass
            if self._on_connection_changed:
                self._on_connection_changed(True, f"Подключено к {address}")
            # Query initial state
            await self._write_raw(bytes([0xEF, 0x01, 0x77]))
        except Exception as exc:
            self._client = None
            self._connected = False
            if self._on_connection_changed:
                self._on_connection_changed(False, f"Ошибка подключения: {exc}")

    async def _disconnect_async(self, silent: bool = False) -> None:
        client = self._client
        self._client = None
        self._connected = False
        if client is not None:
            try:
                if client.is_connected:
                    try:
                        await client.stop_notify(NOTIFY_CHAR_UUID)
                    except Exception:
                        pass
                    await client.disconnect()
            except Exception:
                pass
        if not silent and self._on_connection_changed:
            self._on_connection_changed(False, "Отключено")

    def _handle_ble_disconnect(self, _client: BleakClient) -> None:
        self._connected = False
        self._client = None
        if not self._stopping and self._on_connection_changed:
            self._on_connection_changed(False, "Соединение потеряно")

    def _handle_notify(self, _sender: object, data: bytearray) -> None:
        if len(data) == 12 and data[0] == 0x66 and data[11] == 0x99:
            state = LampState(
                power=(data[2] == 0x23),
                mode=data[4],
                r=data[6],
                g=data[7],
                b=data[8],
                w=data[9],
            )
            if state.r or state.g or state.b:
                with self._stream_lock:
                    if self._cur_back is None:
                        self._cur_back = [float(state.r), float(state.g), float(state.b), 100.0]
            if self._on_state_received:
                self._on_state_received(state)

    async def _write_raw(self, payload: bytes) -> None:
        client = self._client
        if client is None or not client.is_connected:
            return
        try:
            await client.write_gatt_char(WRITE_CHAR_UUID, payload, response=False)
        except Exception:
            pass

    def _send_command(self, payload: bytes) -> None:
        asyncio.run_coroutine_threadsafe(self._write_raw(payload), self._loop)

    def _wake_worker(self) -> None:
        if self._stream_event is not None and self._loop.is_running():
            self._loop.call_soon_threadsafe(self._stream_event.set)

    def _step_channels(self, cur: list[float], target: list[float], alpha: float) -> bool:
        """Advance cur toward target in-place; returns True once snapped to target."""
        done = True
        for i in range(len(cur)):
            diff = target[i] - cur[i]
            if abs(diff) <= 1.0 or alpha >= 0.999:
                cur[i] = target[i]
            else:
                step = diff * alpha
                if abs(step) < 0.6:
                    step = math.copysign(0.6, diff)
                if abs(step) >= abs(diff):
                    cur[i] = target[i]
                else:
                    cur[i] += step
                    done = False
        return done

    async def _stream_worker(self) -> None:
        assert self._stream_event is not None
        dt = self._min_stream_interval
        while not self._stopping:
            await self._stream_event.wait()
            self._stream_event.clear()

            while not self._stopping:
                t0 = time.monotonic()
                payloads: list[bytes] = []

                with self._stream_lock:
                    s = self._smoothness_pct
                    alpha = 1.0 if s <= 0 else (1.0 - math.exp(-dt / max(0.025, 1.25 * ((s / 100.0) ** 1.55))))

                    if self._pending_effect is not None:
                        payloads.append(self._pending_effect)
                        self._pending_effect = None

                    if self._back_dirty and self._target_back is not None:
                        if self._cur_back is None or s <= 0:
                            self._cur_back = list(self._target_back)
                            self._back_dirty = False
                        else:
                            if self._step_channels(self._cur_back, self._target_back, alpha):
                                self._back_dirty = False
                        r, g, b, br = (int(round(v)) for v in self._cur_back)
                        payloads.append(bytes([
                            0x56,
                            max(0, min(255, r)),
                            max(0, min(255, g)),
                            max(0, min(255, b)),
                            0xF0, 0x00, 0x00,
                            max(3, min(100, br)),
                            0x00, 0xAA,
                        ]))

                    if self._front_dirty and self._target_front is not None:
                        if self._cur_front is None or s <= 0:
                            self._cur_front = list(self._target_front)
                            self._front_dirty = False
                        else:
                            if self._step_channels(self._cur_front, self._target_front, alpha):
                                self._front_dirty = False
                        ww, cw, br = (int(round(v)) for v in self._cur_front)
                        payloads.append(bytes([
                            0x56, 0x00, 0x00, 0x00, 0x0F,
                            max(0, min(255, ww)),
                            max(0, min(255, cw)),
                            max(3, min(100, br)),
                            0x00, 0xAA,
                        ]))

                    keep_going = self._back_dirty or self._front_dirty or (self._pending_effect is not None)

                for pkt in payloads:
                    await self._write_raw(pkt)

                if not keep_going:
                    break

                elapsed = time.monotonic() - t0
                if elapsed < dt:
                    await asyncio.sleep(dt - elapsed)

    # --- Public lamp commands ---

    def set_smoothness(self, smoothness_pct: int) -> None:
        """Set transition smoothness across all modes (0=instant .. 100=very smooth)."""
        with self._stream_lock:
            self._smoothness_pct = max(0, min(100, int(smoothness_pct)))

    def set_power(self, on: bool) -> None:
        """Turn the entire dual lamp on or off."""
        self._send_command(bytes([0xCC, 0x23 if on else 0x24, 0x33]))

    def set_back_power(self, on: bool) -> None:
        """Turn rear RGB backlight on or off (Star5 0xC1)."""
        self._send_command(bytes([0xC1, 0x23 if on else 0x24, 0x1C]))

    def set_front_power(self, on: bool) -> None:
        """Turn front desk white light on or off (Star5 0xC2)."""
        self._send_command(bytes([0xC2, 0x23 if on else 0x24, 0x2C]))

    def set_color(self, r: int, g: int, b: int, brightness_pct: int = 100, stream: bool = False) -> None:
        """Set rear RGB color with smooth transition (brightness 3..100%)."""
        r = max(0, min(255, int(r)))
        g = max(0, min(255, int(g)))
        b = max(0, min(255, int(b)))
        br = max(3, min(100, int(brightness_pct)))
        with self._stream_lock:
            self._pending_effect = None
            self._target_back = [float(r), float(g), float(b), float(br)]
            self._back_dirty = True
        self._wake_worker()

    def set_front_white(self, warm: int, cool: int, brightness_pct: int = 100, stream: bool = False) -> None:
        """Set front desk warm/cool white channels with smooth transition."""
        ww = max(0, min(255, int(warm)))
        cw = max(0, min(255, int(cool)))
        br = max(3, min(100, int(brightness_pct)))
        with self._stream_lock:
            self._target_front = [float(ww), float(cw), float(br)]
            self._front_dirty = True
        self._wake_worker()

    def set_effect(self, effect_id: int, speed_pct: int = 50, brightness_pct: int = 100, stream: bool = False) -> None:
        """Set built-in effect using Sun Home 7-byte 0x8E..0xE8 packet."""
        sp = max(0, min(100, int(speed_pct)))
        speed_byte = max(50, min(255, int(round(50 + sp * 2.05))))
        br_byte = max(8, min(255, int(round(brightness_pct * 2.55))))
        payload = bytes([0x8E, effect_id & 0xFF, 0x00, speed_byte, br_byte, 0x00, 0xE8])
        with self._stream_lock:
            self._back_dirty = False
            self._pending_effect = payload
        self._wake_worker()

    def request_status(self) -> None:
        self._send_command(bytes([0xEF, 0x01, 0x77]))
