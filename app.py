"""Sun Home PC — Lightweight WebView2 desktop & Wi-Fi mobile PWA controller for Sun Home lamps."""

from __future__ import annotations

import ctypes
import io
import json
import os
import socket
import sys
import threading
import time
import winreg
from collections import deque
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional
from urllib.parse import parse_qs, urlparse

import mss
import numpy as np
import pystray
import qrcode
import qrcode.image.svg
import webview
from PIL import Image, ImageDraw, ImageGrab

from audio_sync import AudioSyncEngine
from ble_lamp import BleLampController, DiscoveredDevice, LampState

DEFAULT_ADDRESS = "2B:80:03:E5:4B:9C"
DEFAULT_NAME = "iStar&4B9C"
IS_FROZEN = getattr(sys, "frozen", False)
RESOURCE_DIR = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
APP_DIR = Path(sys.executable).resolve().parent if IS_FROZEN else Path(__file__).resolve().parent
UI_PATH = RESOURCE_DIR / "ui" / "index.html"
SETTINGS_PATH = APP_DIR / "settings.json"
ICON_ICO = RESOURCE_DIR / "assets" / "app_icon.ico"
ICON_PNG = RESOURCE_DIR / "assets" / "app_icon.png"
SINGLE_INSTANCE_PORT = 47391
REMOTE_PORT = 47865
DISCOVERY_PORT = 47866
AUTOSTART_REG_PATH = r"Software\Microsoft\Windows\CurrentVersion\Run"
AUTOSTART_VALUE_NAME = "SunHomePC"


class _POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


def _enable_dpi_awareness() -> None:
    try:
        ctypes.windll.user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


def _autostart_command() -> str:
    if IS_FROZEN:
        return f'"{Path(sys.executable).resolve()}" --minimized'
    pythonw = Path(sys.executable).resolve().with_name("pythonw.exe")
    exe = pythonw if pythonw.exists() else Path(sys.executable).resolve()
    return f'"{exe}" "{Path(__file__).resolve()}" --minimized'


def _get_autostart_enabled() -> bool:
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, AUTOSTART_REG_PATH, 0, winreg.KEY_READ) as key:
            val, _ = winreg.QueryValueEx(key, AUTOSTART_VALUE_NAME)
            return bool(val)
    except FileNotFoundError:
        return False
    except Exception:
        return False


def _set_autostart_enabled(enabled: bool) -> bool:
    try:
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, AUTOSTART_REG_PATH) as key:
            if enabled:
                winreg.SetValueEx(key, AUTOSTART_VALUE_NAME, 0, winreg.REG_SZ, _autostart_command())
            else:
                try:
                    winreg.DeleteValue(key, AUTOSTART_VALUE_NAME)
                except FileNotFoundError:
                    pass
        return _get_autostart_enabled()
    except Exception:
        return _get_autostart_enabled()


def _get_lan_ips() -> list[str]:
    """Return candidate IPv4 LAN addresses sorted so real Wi-Fi/Ethernet comes first."""
    try:
        raw = [info[4][0] for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)]
    except Exception:
        raw = []
    candidates = sorted({ip for ip in raw if not ip.startswith("127.") and not ip.startswith("169.254.")})

    def score(ip: str) -> tuple[int, str]:
        if ip.startswith("192.168.") and not ip.endswith(".1") and not ip.startswith("192.168.56."):
            return (0, ip)
        if ip.startswith("10.") and not ip.endswith(".1"):
            return (1, ip)
        if ip.startswith("192.168.") and not ip.endswith(".1"):
            return (2, ip)
        if not ip.endswith(".1") and not ip.startswith("26."):
            return (3, ip)
        return (4, ip)

    candidates.sort(key=score)
    return candidates or ["127.0.0.1"]


def _make_qr_svg(url: str) -> str:
    qr = qrcode.QRCode(border=2, box_size=6)
    qr.add_data(url)
    qr.make(fit=True)
    img = qr.make_image(image_factory=qrcode.image.svg.SvgPathImage)
    buf = io.BytesIO()
    img.save(buf)
    return buf.getvalue().decode("utf-8")


def make_tray_image() -> Image.Image:
    if ICON_PNG.exists():
        try:
            return Image.open(ICON_PNG).convert("RGBA").resize((64, 64), Image.Resampling.LANCZOS)
        except Exception:
            pass
    img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)
    draw.ellipse((8, 8, 56, 56), fill=(208, 188, 255, 255))
    return img


class SunHomeApi:
    """Deadlock-free bridge shared by the WebView2 desktop UI and the Wi-Fi mobile PWA."""

    def __init__(self) -> None:
        self._window: Optional[webview.Window] = None
        self._tray: Optional[pystray.Icon] = None
        self._ipc_sock: Optional[socket.socket] = None
        self._http_server: Optional[ThreadingHTTPServer] = None
        self._disc_sock: Optional[socket.socket] = None
        self._quitting = False
        self._applied_on_connect = False

        self._ev_lock = threading.Lock()
        self._events: deque[tuple[str, Any]] = deque(maxlen=64)
        self._state_ver = 1
        self._last_writer_cid = ""

        self._settings: dict[str, Any] = self._load_settings_file()
        self._devices: list[dict[str, str]] = [
            {
                "address": self._settings.get("device_address", DEFAULT_ADDRESS),
                "label": self._settings.get("device_label", f"{DEFAULT_NAME} ({DEFAULT_ADDRESS})"),
            }
        ]
        if self._devices[0]["address"] != DEFAULT_ADDRESS:
            self._devices.append(
                {"address": DEFAULT_ADDRESS, "label": f"{DEFAULT_NAME} ({DEFAULT_ADDRESS})"}
            )

        self._ambi_running = False
        self._ambi_br = int(self._settings.get("rgb_brightness", 100))
        self._ambi_monitor = self._settings.get("ambi_monitor", None)
        self._ambi_thread: Optional[threading.Thread] = None

        self._countdown_target: Optional[datetime] = None
        self._countdown_action = "off"
        self._countdown_text = "--:--"
        self._last_schedule_minute: Optional[str] = None

        self._live_state: dict[str, Any] = {
            "connected": False,
            "connecting": True,
            "statusMsg": "Подключение...",
            "powerAll": True,
            "powerFront": bool(self._settings.get("front_on", True)),
            "powerBack": bool(self._settings.get("back_on", True)),
            "frontMode": str(self._settings.get("front_mode", "mix")),
            "frontTone": int(self._settings.get("front_tone", 127)),
            "frontWW": int(self._settings.get("front_ww", 128)),
            "frontCW": int(self._settings.get("front_cw", 127)),
            "frontBr": int(self._settings.get("front_brightness", 100)),
            "rgb": list(self._settings.get("rgb", [0, 180, 255])),
            "rgbBr": int(self._settings.get("rgb_brightness", 100)),
            "backMode": str(self._settings.get("active_back_mode", "color")),
            "effectId": int(self._settings.get("effect_id", 1)),
            "effectSpeed": int(self._settings.get("effect_speed", 65)),
            "smoothness": int(self._settings.get("smoothness", 35)),
            "ambiRunning": False,
            "musicRunning": False,
            "countdownRunning": False,
            "countdownText": "--:--",
            "liveLevel": None,
        }

        self._ble = BleLampController(
            on_connection_changed=self._on_connection_changed,
            on_state_received=self._on_state_received,
            on_scan_finished=self._on_scan_finished,
        )
        self._audio = AudioSyncEngine(
            on_color=self._on_audio_color,
            on_error=self._on_audio_error,
        )
        self._ble.set_smoothness(int(self._settings.get("smoothness", 35)))

        self._clock_thread = threading.Thread(target=self._clock_loop, daemon=True)
        self._clock_thread.start()

    # --- Event & state sync helpers ---

    def _bump_ver(self, cid: str = "") -> None:
        with self._ev_lock:
            self._state_ver += 1
            self._last_writer_cid = cid

    def _push_event(self, kind: str, payload: Any, coalesce_live: bool = False) -> None:
        if self._quitting:
            return
        with self._ev_lock:
            if coalesce_live:
                self._events = deque((ev for ev in self._events if ev[0] != kind), maxlen=64)
            self._events.append((kind, payload))

    def poll_events(self) -> list[list[Any]]:
        with self._ev_lock:
            if not self._events:
                return []
            batch = [[k, v] for k, v in self._events]
            self._events.clear()
            return batch

    def get_remote_poll(self, client_ver: int) -> dict[str, Any]:
        with self._ev_lock:
            if client_ver == self._state_ver:
                return {"ver": self._state_ver}
            return {
                "ver": self._state_ver,
                "cid": self._last_writer_cid,
                "state": dict(self._live_state),
                "devices": list(self._devices),
            }

    # --- Settings & monitors ---

    def _load_settings_file(self) -> dict[str, Any]:
        if not SETTINGS_PATH.exists():
            return {}
        try:
            data = json.loads(SETTINGS_PATH.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else {}
        except Exception:
            return {}

    def _write_settings_file(self) -> None:
        try:
            SETTINGS_PATH.write_text(
                json.dumps(self._settings, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
        except Exception:
            pass

    def _list_monitors(self) -> tuple[list[dict[str, Any]], int]:
        items: list[dict[str, Any]] = []
        primary_idx = 1
        try:
            with mss.MSS() as sct:
                for idx, m in enumerate(sct.monitors):
                    if idx == 0:
                        items.append({
                            "index": 0,
                            "label": f"Все мониторы ({m['width']}×{m['height']})",
                        })
                    else:
                        side = "центр"
                        if m["left"] < 0:
                            side = "слева"
                        elif m["left"] > 0:
                            side = "справа"
                        prim = " [Основной]" if m.get("is_primary") else ""
                        if m.get("is_primary"):
                            primary_idx = idx
                        items.append({
                            "index": idx,
                            "label": f"Монитор {idx}: {m['width']}×{m['height']} ({side}){prim}",
                        })
        except Exception:
            items = [{"index": 0, "label": "Основной экран"}]
            primary_idx = 0
        return items, primary_idx

    def _get_remote_info(self) -> dict[str, Any]:
        ips = _get_lan_ips()
        urls = [f"http://{ip}:{REMOTE_PORT}" for ip in ips]
        return {"urls": urls, "primaryUrl": urls[0], "qrSvg": _make_qr_svg(urls[0])}

    def get_init_payload(self, connect_if_needed: bool = False) -> dict[str, Any]:
        monitors, primary_idx = self._list_monitors()
        if self._ambi_monitor is None or not any(m["index"] == self._ambi_monitor for m in monitors):
            self._ambi_monitor = primary_idx
        self._settings.setdefault("ambi_monitor", self._ambi_monitor)

        if connect_if_needed and not self._ble.is_connected:
            addr = self._settings.get("device_address", DEFAULT_ADDRESS)
            self._live_state["connecting"] = True
            self._live_state["statusMsg"] = f"Подключение к {addr}..."
            self._push_event("connection", {"connected": False, "connecting": True, "msg": f"Подключение к {addr}..."})
            self._ble.connect(addr)

        return {
            "settings": self._settings,
            "devices": self._devices,
            "monitors": monitors,
            "autostart": _get_autostart_enabled(),
            "liveState": dict(self._live_state),
            "ver": self._state_ver,
            "remote": self._get_remote_info(),
        }

    # --- JS -> Python API ---

    def on_ui_ready(self) -> dict[str, Any]:
        return self.get_init_payload(connect_if_needed=True)

    def get_qr_svg(self, url: str) -> str:
        return _make_qr_svg(str(url))

    def set_autostart(self, enabled: bool) -> bool:
        return _set_autostart_enabled(bool(enabled))

    def scan_devices(self) -> None:
        self._ble.scan_devices(timeout=4.0)

    def toggle_connect(self, address: str) -> None:
        if self._ble.is_connected:
            self._ble.disconnect()
        elif address:
            self._live_state["connecting"] = True
            self._live_state["statusMsg"] = f"Подключение к {address}..."
            self._bump_ver()
            self._push_event("connection", {"connected": False, "connecting": True, "msg": f"Подключение к {address}..."})
            self._ble.connect(address)

    def set_smoothness(self, pct: int, cid: str = "") -> None:
        val = max(0, min(100, int(pct)))
        self._ble.set_smoothness(val)
        self._live_state["smoothness"] = val
        self._bump_ver(cid)
        if cid:
            self._push_event("stateSync", dict(self._live_state), coalesce_live=True)

    def minimize_win(self) -> None:
        if self._window is not None:
            threading.Thread(target=self._window.minimize, daemon=True).start()

    def hide_win(self) -> None:
        self._write_settings_file()
        if self._window is not None:
            threading.Thread(target=self._window.hide, daemon=True).start()

    def quit_app(self) -> None:
        def _do_quit() -> None:
            self.shutdown()
            if self._window is not None:
                try:
                    self._window.destroy()
                except Exception:
                    pass
            os._exit(0)

        threading.Thread(target=_do_quit, daemon=True).start()

    def set_power(self, zone: str, on: bool, cid: str = "") -> None:
        flag = bool(on)
        if zone == "all":
            self._ble.set_power(flag)
            self._live_state["powerAll"] = flag
        elif zone == "front":
            self._ble.set_front_power(flag)
            self._live_state["powerFront"] = flag
        elif zone == "back":
            self._ble.set_back_power(flag)
            self._live_state["powerBack"] = flag
        self._bump_ver(cid)
        if cid:
            self._push_event("stateSync", dict(self._live_state), coalesce_live=True)

    def set_front_white(self, ww: int, cw: int, br: int, stream: bool = False, cid: str = "") -> None:
        ww_i, cw_i, br_i = int(ww), int(cw), int(br)
        self._ble.set_front_white(ww_i, cw_i, brightness_pct=br_i, stream=bool(stream))
        self._live_state.update({
            "powerFront": True,
            "frontWW": ww_i,
            "frontCW": cw_i,
            "frontBr": br_i,
        })
        self._bump_ver(cid)
        if cid:
            self._push_event("stateSync", dict(self._live_state), coalesce_live=True)

    def set_rgb(self, r: int, g: int, b: int, br: int, stream: bool = False, cid: str = "") -> None:
        self._stop_live_modes()
        ri, gi, bi, bri = int(r), int(g), int(b), int(br)
        self._ble.set_color(ri, gi, bi, brightness_pct=bri, stream=bool(stream))
        self._live_state.update({
            "powerBack": True,
            "backMode": "color",
            "rgb": [ri, gi, bi],
            "rgbBr": bri,
        })
        self._bump_ver(cid)
        if cid:
            self._push_event("stateSync", dict(self._live_state), coalesce_live=True)

    def set_effect(self, eff_id: int, speed: int, br: int, stream: bool = False, cid: str = "") -> None:
        self._stop_live_modes()
        ei, sp, bri = int(eff_id), int(speed), int(br)
        self._ble.set_effect(ei, sp, bri, stream=bool(stream))
        self._live_state.update({
            "powerBack": True,
            "backMode": "effect",
            "effectId": ei,
            "effectSpeed": sp,
            "rgbBr": bri,
        })
        self._bump_ver(cid)
        if cid:
            self._push_event("stateSync", dict(self._live_state), coalesce_live=True)

    def start_picker(self) -> None:
        self._stop_live_modes()

        def worker() -> None:
            time.sleep(2.0)
            pt = _POINT()
            ctypes.windll.user32.GetCursorPos(ctypes.byref(pt))
            try:
                with mss.MSS() as sct:
                    shot = sct.grab({"left": pt.x, "top": pt.y, "width": 1, "height": 1})
                    b, g, r = shot.raw[0], shot.raw[1], shot.raw[2]
                    self._push_event("pickerDone", [int(r), int(g), int(b)])
                    return
            except Exception:
                pass
            try:
                img = ImageGrab.grab(bbox=(pt.x, pt.y, pt.x + 1, pt.y + 1), all_screens=True)
                r, g, b = img.getpixel((0, 0))[:3]
                self._push_event("pickerDone", [int(r), int(g), int(b)])
            except Exception:
                self._push_event("pickerDone", None)

        threading.Thread(target=worker, daemon=True).start()

    def toggle_ambilight(self, enabled: bool, br: int, monitor_idx: int = 1, cid: str = "") -> None:
        self._ambi_br = int(br)
        self._ambi_monitor = int(monitor_idx)
        self._live_state["ambiRunning"] = bool(enabled)
        if enabled:
            self._stop_live_modes(keep_ambi=True)
            if not self._ambi_running:
                self._ambi_running = True
                self._ambi_thread = threading.Thread(target=self._ambi_loop, daemon=True)
                self._ambi_thread.start()
        else:
            self._ambi_running = False
        self._bump_ver(cid)
        if cid:
            self._push_event("stateSync", dict(self._live_state), coalesce_live=True)

    def set_ambi_monitor(self, monitor_idx: int) -> None:
        self._ambi_monitor = int(monitor_idx)
        self._settings["ambi_monitor"] = self._ambi_monitor
        self._write_settings_file()

    def update_audio(self, source: str, mode: str, sens: float, base_rgb: list[int]) -> None:
        self._audio.source = str(source)
        self._audio.mode = str(mode)
        self._audio.sensitivity = float(sens)
        if isinstance(base_rgb, list) and len(base_rgb) == 3:
            self._audio.base_rgb = (int(base_rgb[0]), int(base_rgb[1]), int(base_rgb[2]))

    def toggle_music(self, enabled: bool, cid: str = "") -> None:
        self._live_state["musicRunning"] = bool(enabled)
        if enabled:
            self._stop_live_modes(keep_music=True)
            self._audio.start()
        else:
            threading.Thread(target=self._audio.stop, daemon=True).start()
        self._bump_ver(cid)
        if cid:
            self._push_event("stateSync", dict(self._live_state), coalesce_live=True)

    def toggle_countdown(self, action: str, minutes: int, cid: str = "") -> None:
        if self._countdown_target is not None:
            self._countdown_target = None
            self._live_state["countdownRunning"] = False
            self._live_state["countdownText"] = "--:--"
            self._push_event("countdown", {"running": False, "text": "--:--"})
        else:
            self._countdown_action = str(action)
            m = max(1, int(minutes))
            self._countdown_target = datetime.now() + timedelta(minutes=m)
            self._live_state["countdownRunning"] = True
            self._live_state["countdownText"] = f"{m:02d}:00"
            self._push_event("countdown", {"running": True, "text": f"{m:02d}:00"})
        self._bump_ver(cid)

    def save_ui_settings(self, settings: dict[str, Any]) -> None:
        if isinstance(settings, dict):
            self._settings.update(settings)
            self._ambi_br = int(self._settings.get("rgb_brightness", 100))
            self._write_settings_file()

    # --- Background workers & BLE callbacks ---

    def _stop_live_modes(self, keep_music: bool = False, keep_ambi: bool = False) -> None:
        if not keep_music and self._audio.is_running:
            threading.Thread(target=self._audio.stop, daemon=True).start()
            self._live_state["musicRunning"] = False
            self._push_event("liveStopped", {"kind": "music", "err": None})
        if not keep_ambi and self._ambi_running:
            self._ambi_running = False
            self._live_state["ambiRunning"] = False
            self._push_event("liveStopped", {"kind": "ambi", "err": None})

    def _on_scan_finished(self, devices: list[DiscoveredDevice]) -> None:
        items = [
            {"address": d.address, "label": f"{d.name} ({d.address}) [{d.rssi} dBm]"}
            for d in devices
        ]
        if items:
            self._devices = items
        selected = self._settings.get("device_address", DEFAULT_ADDRESS)
        for d in items:
            if "istar" in d["label"].lower():
                selected = d["address"]
                break
        self._bump_ver()
        self._push_event("devices", {"list": self._devices, "selected": selected})

    def _on_connection_changed(self, connected: bool, msg: str) -> None:
        if not connected:
            self._applied_on_connect = False
        self._live_state["connected"] = connected
        self._live_state["connecting"] = False
        self._live_state["statusMsg"] = msg
        self._bump_ver()
        self._push_event("connection", {"connected": connected, "connecting": False, "msg": msg})

    def _on_state_received(self, state: LampState) -> None:
        self._live_state["powerAll"] = state.power
        if not self._applied_on_connect:
            self._applied_on_connect = True
            if self._settings.get("restore_on_connect", True) and SETTINGS_PATH.exists():
                self._bump_ver()
                self._push_event("state", {"powerAll": state.power, "rgb": None, "mode": 0})
                if state.power:
                    self._apply_saved_to_lamp()
                return

        rgb = [state.r, state.g, state.b] if (state.r or state.g or state.b) else None
        if rgb:
            self._live_state["rgb"] = rgb
        if 1 <= state.mode <= 32:
            self._live_state["backMode"] = "effect"
            self._live_state["effectId"] = int(state.mode)
        self._bump_ver()
        self._push_event("state", {"powerAll": state.power, "rgb": rgb, "mode": int(state.mode)})

    def _apply_saved_to_lamp(self) -> None:
        def worker() -> None:
            if not self._ble.is_connected:
                return
            front_on = bool(self._settings.get("front_on", True))
            self._ble.set_front_power(front_on)
            if front_on:
                time.sleep(0.07)
                self._ble.set_front_white(
                    int(self._settings.get("front_ww", 128)),
                    int(self._settings.get("front_cw", 127)),
                    brightness_pct=int(self._settings.get("front_brightness", 100)),
                    stream=False,
                )
            time.sleep(0.07)
            back_on = bool(self._settings.get("back_on", True))
            self._ble.set_back_power(back_on)
            if back_on:
                time.sleep(0.07)
                if self._settings.get("active_back_mode") == "effect":
                    self._ble.set_effect(
                        int(self._settings.get("effect_id", 1)),
                        int(self._settings.get("effect_speed", 65)),
                        int(self._settings.get("rgb_brightness", 100)),
                        stream=False,
                    )
                else:
                    rgb = self._settings.get("rgb", [0, 180, 255])
                    self._ble.set_color(
                        int(rgb[0]),
                        int(rgb[1]),
                        int(rgb[2]),
                        brightness_pct=int(self._settings.get("rgb_brightness", 100)),
                        stream=False,
                    )

        threading.Thread(target=worker, daemon=True).start()

    def _on_audio_color(self, r: int, g: int, b: int, br_pct: int, level: float) -> None:
        if not self._audio.is_running:
            return
        self._ble.set_color(r, g, b, brightness_pct=br_pct, stream=True)
        self._live_state["rgb"] = [r, g, b]
        self._live_state["liveLevel"] = round(level, 3)
        self._push_event("liveColor", {"rgb": [r, g, b], "level": round(level, 3)}, coalesce_live=True)

    def _on_audio_error(self, message: str) -> None:
        self._live_state["musicRunning"] = False
        self._bump_ver()
        self._push_event("liveStopped", {"kind": "music", "err": message})

    def _ambi_loop(self) -> None:
        last_err: Optional[str] = None
        sct = None
        try:
            sct = mss.MSS()
        except Exception as exc:
            sct = None
            last_err = str(exc)

        try:
            while self._ambi_running and not self._quitting:
                rgb: Optional[tuple[int, int, int]] = None
                idx = int(self._ambi_monitor or 0)
                rect: Optional[tuple[int, int, int, int]] = None

                if sct is not None:
                    try:
                        mons = sct.monitors
                        mon = mons[idx] if 0 <= idx < len(mons) else mons[0]
                        rect = (mon["left"], mon["top"], mon["left"] + mon["width"], mon["top"] + mon["height"])
                        shot = sct.grab(mon)
                        arr = np.frombuffer(shot.bgra, dtype=np.uint8).reshape((shot.height, shot.width, 4))
                        step_y = max(1, shot.height // 36)
                        step_x = max(1, shot.width // 64)
                        sub = arr[::step_y, ::step_x, :3]
                        rgb = (int(sub[..., 2].mean()), int(sub[..., 1].mean()), int(sub[..., 0].mean()))
                    except Exception as exc:
                        last_err = str(exc)

                if rgb is None:
                    try:
                        img = ImageGrab.grab(bbox=rect, all_screens=True).resize((32, 18), Image.Resampling.BILINEAR)
                        arr = np.asarray(img, dtype=np.uint8)
                        rgb = (int(arr[..., 0].mean()), int(arr[..., 1].mean()), int(arr[..., 2].mean()))
                    except Exception as exc:
                        last_err = str(exc)

                if rgb is not None:
                    r, g, b = rgb
                    mx = max(r, g, b)
                    mn = min(r, g, b)
                    if mx > 10 and mx > mn:
                        avg = (r + g + b) / 3.0
                        r = max(0, min(255, int(avg + (r - avg) * 1.45)))
                        g = max(0, min(255, int(avg + (g - avg) * 1.45)))
                        b = max(0, min(255, int(avg + (b - avg) * 1.45)))
                    if self._ble.is_connected:
                        self._ble.set_color(r, g, b, brightness_pct=self._ambi_br, stream=True)
                    self._live_state["rgb"] = [r, g, b]
                    self._push_event("liveColor", {"rgb": [r, g, b], "level": None}, coalesce_live=True)
                elif last_err:
                    self._ambi_running = False
                    self._live_state["ambiRunning"] = False
                    self._bump_ver()
                    self._push_event("liveStopped", {"kind": "ambi", "err": last_err})
                    break

                time.sleep(0.11)
        finally:
            if sct is not None:
                try:
                    sct.close()
                except Exception:
                    pass

    def _clock_loop(self) -> None:
        while not self._quitting:
            now = datetime.now()
            if self._countdown_target is not None:
                secs = int((self._countdown_target - now).total_seconds())
                if secs <= 0:
                    turn_on = self._countdown_action == "on"
                    self._countdown_target = None
                    self._ble.set_power(turn_on)
                    self._live_state["powerAll"] = turn_on
                    self._live_state["countdownRunning"] = False
                    self._live_state["countdownText"] = "00:00"
                    self._bump_ver()
                    self._push_event("countdown", {"running": False, "text": "00:00"})
                    self._push_event("state", {"powerAll": turn_on, "rgb": None, "mode": 0})
                else:
                    m, s = divmod(secs, 60)
                    txt = f"{m:02d}:{s:02d}"
                    self._live_state["countdownRunning"] = True
                    self._live_state["countdownText"] = txt
                    self._bump_ver()
                    self._push_event("countdown", {"running": True, "text": txt})

            hhmm = now.strftime("%H:%M")
            if hhmm != self._last_schedule_minute:
                self._last_schedule_minute = hhmm
                if self._settings.get("sch_on_enabled") and self._settings.get("sch_on_time") == hhmm:
                    self._ble.set_power(True)
                    self._live_state["powerAll"] = True
                    self._bump_ver()
                    self._push_event("state", {"powerAll": True, "rgb": None, "mode": 0})
                if self._settings.get("sch_off_enabled") and self._settings.get("sch_off_time") == hhmm:
                    self._ble.set_power(False)
                    self._live_state["powerAll"] = False
                    self._bump_ver()
                    self._push_event("state", {"powerAll": False, "rgb": None, "mode": 0})

            time.sleep(1.0)

    def dispatch_remote_cmd(self, method: str, args: list[Any], cid: str) -> Any:
        """Safe allowlisted dispatcher for Wi-Fi mobile remote HTTP commands."""
        if method == "set_power" and len(args) >= 2:
            self.set_power(args[0], args[1], cid=cid)
        elif method == "set_front_white" and len(args) >= 3:
            self.set_front_white(args[0], args[1], args[2], args[3] if len(args) > 3 else False, cid=cid)
        elif method == "set_rgb" and len(args) >= 4:
            self.set_rgb(args[0], args[1], args[2], args[3], args[4] if len(args) > 4 else False, cid=cid)
        elif method == "set_effect" and len(args) >= 3:
            self.set_effect(args[0], args[1], args[2], args[3] if len(args) > 3 else False, cid=cid)
        elif method == "set_smoothness" and len(args) >= 1:
            self.set_smoothness(args[0], cid=cid)
        elif method == "toggle_ambilight" and len(args) >= 2:
            self.toggle_ambilight(args[0], args[1], args[2] if len(args) > 2 else 1, cid=cid)
        elif method == "set_ambi_monitor" and len(args) >= 1:
            self.set_ambi_monitor(args[0])
        elif method == "update_audio" and len(args) >= 4:
            self.update_audio(args[0], args[1], args[2], args[3])
        elif method == "toggle_music" and len(args) >= 1:
            self.toggle_music(args[0], cid=cid)
        elif method == "toggle_countdown" and len(args) >= 2:
            self.toggle_countdown(args[0], args[1], cid=cid)
        elif method == "save_ui_settings" and len(args) >= 1:
            self.save_ui_settings(args[0])
        elif method == "scan_devices":
            self.scan_devices()
        elif method == "toggle_connect" and len(args) >= 1:
            self.toggle_connect(args[0])
        return {"ok": True, "ver": self._state_ver}

    def shutdown(self) -> None:
        self._quitting = True
        self._ambi_running = False
        self._audio.stop()
        self._write_settings_file()
        self._ble.shutdown()
        if self._http_server is not None:
            try:
                self._http_server.shutdown()
                self._http_server.server_close()
            except Exception:
                pass
        if self._disc_sock is not None:
            try:
                self._disc_sock.close()
            except Exception:
                pass
        if self._ipc_sock is not None:
            try:
                self._ipc_sock.close()
            except Exception:
                pass
        if self._tray is not None:
            try:
                self._tray.stop()
            except Exception:
                pass


def _start_remote_server(api: SunHomeApi) -> Optional[ThreadingHTTPServer]:
    manifest_bytes = json.dumps(
        {
            "name": "Sun Home",
            "short_name": "Sun Home",
            "start_url": "/",
            "display": "standalone",
            "background_color": "#120f17",
            "theme_color": "#120f17",
            "icons": [{"src": "/assets/app_icon.png", "sizes": "256x256", "type": "image/png"}],
        },
        ensure_ascii=False,
    ).encode("utf-8")

    sw_bytes = b"self.addEventListener('fetch', function() {});\n"

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, _format, *_args) -> None:
            pass

        def _send(self, code: int, body: bytes, ctype: str) -> None:
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self) -> None:
            parsed = urlparse(self.path)
            path = parsed.path
            if path in ("/", "/index.html"):
                self._send(200, UI_PATH.read_bytes(), "text/html; charset=utf-8")
            elif path == "/manifest.webmanifest":
                self._send(200, manifest_bytes, "application/manifest+json; charset=utf-8")
            elif path == "/sw.js":
                self._send(200, sw_bytes, "application/javascript; charset=utf-8")
            elif path == "/assets/app_icon.png" and ICON_PNG.exists():
                self._send(200, ICON_PNG.read_bytes(), "image/png")
            elif path == "/SunHome.apk" and (APP_DIR / "SunHome.apk").exists():
                apk_bytes = (APP_DIR / "SunHome.apk").read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                self.send_header("Content-Disposition", 'attachment; filename="SunHome.apk"')
                self.send_header("Content-Length", str(len(apk_bytes)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(apk_bytes)
            elif path == "/api/init":
                data = json.dumps(api.get_init_payload(connect_if_needed=False), ensure_ascii=False).encode("utf-8")
                self._send(200, data, "application/json; charset=utf-8")
            elif path == "/api/poll":
                qs = parse_qs(parsed.query)
                ver = int(qs.get("ver", ["0"])[0])
                data = json.dumps(api.get_remote_poll(ver), ensure_ascii=False).encode("utf-8")
                self._send(200, data, "application/json; charset=utf-8")
            elif path == "/api/qr":
                qs = parse_qs(parsed.query)
                url = qs.get("url", [""])[0]
                svg = _make_qr_svg(url).encode("utf-8")
                self._send(200, svg, "image/svg+xml; charset=utf-8")
            else:
                self._send(404, b"Not found", "text/plain")

        def do_POST(self) -> None:
            if self.path != "/api/cmd":
                self._send(404, b"Not found", "text/plain")
                return
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            try:
                body = json.loads(raw.decode("utf-8"))
                res = api.dispatch_remote_cmd(
                    str(body.get("method", "")),
                    list(body.get("args", [])),
                    str(body.get("cid", "")),
                )
                self._send(200, json.dumps(res).encode("utf-8"), "application/json; charset=utf-8")
            except Exception as exc:
                self._send(400, json.dumps({"error": str(exc)}).encode("utf-8"), "application/json; charset=utf-8")

    try:
        srv = ThreadingHTTPServer(("0.0.0.0", REMOTE_PORT), Handler)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        return srv
    except Exception:
        return None


def _start_discovery_responder(api: SunHomeApi) -> Optional[socket.socket]:
    """Reply to Android LAN UDP discovery broadcasts on DISCOVERY_PORT."""
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("0.0.0.0", DISCOVERY_PORT))
        sock.settimeout(0.8)
    except Exception:
        return None

    host = socket.gethostname()

    def loop() -> None:
        while not api._quitting:
            try:
                data, addr = sock.recvfrom(256)
                if data.strip() == b"SUNHOME_DISCOVER":
                    payload = json.dumps(
                        {
                            "app": "SunHomePC",
                            "host": host,
                            "port": REMOTE_PORT,
                            "ips": _get_lan_ips(),
                        },
                        ensure_ascii=False,
                    ).encode("utf-8")
                    sock.sendto(payload, addr)
            except socket.timeout:
                continue
            except Exception:
                break

    threading.Thread(target=loop, daemon=True).start()
    return sock


def _acquire_single_instance() -> Optional[socket.socket]:
    """Bind local IPC port; if already running, ask existing instance to show and return None."""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        srv.bind(("127.0.0.1", SINGLE_INSTANCE_PORT))
        srv.listen(4)
        return srv
    except OSError:
        srv.close()
        try:
            with socket.create_connection(("127.0.0.1", SINGLE_INSTANCE_PORT), timeout=1.0) as cli:
                cli.sendall(b"SHOW")
        except Exception:
            pass
        return None


def main() -> None:
    ipc_sock = _acquire_single_instance()
    if ipc_sock is None:
        return

    _enable_dpi_awareness()
    try:
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("SunHomePC.App.1")
    except Exception:
        pass

    api = SunHomeApi()
    api._ipc_sock = ipc_sock
    api._http_server = _start_remote_server(api)
    api._disc_sock = _start_discovery_responder(api)

    start_hidden = "--minimized" in sys.argv
    window = webview.create_window(
        "Sun Home PC",
        url=UI_PATH.as_uri(),
        js_api=api,
        width=480,
        height=760,
        min_size=(430, 660),
        hidden=start_hidden,
        frameless=True,
        easy_drag=False,
        shadow=True,
        background_color="#120f17",
    )
    api._window = window

    def on_closing() -> bool:
        if api._quitting:
            return True
        api._write_settings_file()
        window.hide()
        return False

    window.events.closing += on_closing

    def show_win(_icon=None, _item=None) -> None:
        window.show()
        window.restore()

    def ipc_listener() -> None:
        ipc_sock.settimeout(0.5)
        while not api._quitting:
            try:
                conn, _ = ipc_sock.accept()
                with conn:
                    data = conn.recv(32)
                    if data == b"SHOW":
                        show_win()
            except socket.timeout:
                continue
            except Exception:
                break

    threading.Thread(target=ipc_listener, daemon=True).start()

    tray_menu = pystray.Menu(
        pystray.MenuItem("Открыть", show_win, default=True),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem("Включить лампу", lambda _i, _m: api.set_power("all", True)),
        pystray.MenuItem("Выключить лампу", lambda _i, _m: api.set_power("all", False)),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem("Выход", lambda _i, _m: api.quit_app()),
    )
    tray = pystray.Icon("sun_home_pc", make_tray_image(), "Sun Home PC", tray_menu)
    api._tray = tray
    threading.Thread(target=tray.run, daemon=True).start()

    icon_arg = str(ICON_ICO) if ICON_ICO.exists() else None
    webview.start(gui="edgechromium", icon=icon_arg, debug=False)
    api.shutdown()


if __name__ == "__main__":
    main()
