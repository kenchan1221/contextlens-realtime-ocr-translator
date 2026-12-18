"""Standard, read-only Windows APIs for window tracking, PrintWindow capture, and overlay sync.

Only uses documented public Win32 / DWM APIs. Does not inspect process memory,
hook target apps, or bypass any display/capture protection.
"""

from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
from typing import Callable

import numpy as np

from .config import TargetWindowConfig
from .models import Rect, WindowState

user32 = ctypes.windll.user32
gdi32 = ctypes.windll.gdi32
dwmapi = ctypes.windll.dwmapi
kernel32 = ctypes.windll.kernel32

# Constants
DWMWA_EXTENDED_FRAME_BOUNDS = 9
DWMWA_CLOAKED = 14
PW_RENDERFULLCONTENT = 0x00000002
BI_RGB = 0
DIB_RGB_COLORS = 0

GWL_EXSTYLE = -20
WS_EX_TOPMOST = 0x00000008
WS_EX_TRANSPARENT = 0x00000020
WS_EX_TOOLWINDOW = 0x00000080
WS_EX_LAYERED = 0x00080000
WS_EX_NOACTIVATE = 0x08000000

WDA_NONE = 0x00000000
WDA_EXCLUDEFROMCAPTURE = 0x00000011

GW_HWNDPREV = 3

HWND_TOP = wt.HWND(0)
HWND_TOPMOST = wt.HWND(-1)
HWND_NOTOPMOST = wt.HWND(-2)

SWP_NOSIZE = 0x0001
SWP_NOMOVE = 0x0002
SWP_NOZORDER = 0x0004
SWP_NOACTIVATE = 0x0010
SWP_FRAMECHANGED = 0x0020
SWP_SHOWWINDOW = 0x0040
SWP_HIDEWINDOW = 0x0080

SW_HIDE = 0
SW_SHOWNOACTIVATE = 4

WM_HOTKEY = 0x0312
MOD_ALT = 0x0001
MOD_CONTROL = 0x0002
MOD_SHIFT = 0x0004
MOD_WIN = 0x0008
MOD_NOREPEAT = 0x4000

VK_SHIFT = 0x10
VK_CONTROL = 0x11
VK_MENU = 0x12  # Alt

# 64-bit-safe pointer/handle signatures
LONG_PTR = ctypes.c_ssize_t

user32.SetProcessDpiAwarenessContext.argtypes = [ctypes.c_void_p]
user32.SetProcessDpiAwarenessContext.restype = wt.BOOL
user32.GetWindowDC.argtypes = [wt.HWND]
user32.GetWindowDC.restype = wt.HDC
user32.ReleaseDC.argtypes = [wt.HWND, wt.HDC]
user32.ReleaseDC.restype = ctypes.c_int
user32.PrintWindow.argtypes = [wt.HWND, wt.HDC, wt.UINT]
user32.PrintWindow.restype = wt.BOOL
user32.GetDpiForWindow.argtypes = [wt.HWND]
user32.GetDpiForWindow.restype = wt.UINT
user32.GetWindowTextLengthW.argtypes = [wt.HWND]
user32.GetWindowTextLengthW.restype = ctypes.c_int
user32.GetWindowTextW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
user32.GetWindowTextW.restype = ctypes.c_int
user32.GetClassNameW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
user32.GetClassNameW.restype = ctypes.c_int
user32.GetWindowRect.argtypes = [wt.HWND, ctypes.POINTER(wt.RECT)]
user32.GetWindowRect.restype = wt.BOOL
user32.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
user32.GetWindowThreadProcessId.restype = wt.DWORD
user32.IsWindow.argtypes = [wt.HWND]
user32.IsWindow.restype = wt.BOOL
user32.IsWindowVisible.argtypes = [wt.HWND]
user32.IsWindowVisible.restype = wt.BOOL
user32.IsIconic.argtypes = [wt.HWND]
user32.IsIconic.restype = wt.BOOL
user32.GetForegroundWindow.argtypes = []
user32.GetForegroundWindow.restype = wt.HWND
user32.GetWindow.argtypes = [wt.HWND, wt.UINT]
user32.GetWindow.restype = wt.HWND
user32.SetWindowPos.argtypes = [
    wt.HWND,
    wt.HWND,
    ctypes.c_int,
    ctypes.c_int,
    ctypes.c_int,
    ctypes.c_int,
    wt.UINT,
]
user32.SetWindowPos.restype = wt.BOOL
user32.ShowWindow.argtypes = [wt.HWND, ctypes.c_int]
user32.ShowWindow.restype = wt.BOOL
user32.SetWindowDisplayAffinity.argtypes = [wt.HWND, wt.DWORD]
user32.SetWindowDisplayAffinity.restype = wt.BOOL
user32.GetAsyncKeyState.argtypes = [ctypes.c_int]
user32.GetAsyncKeyState.restype = ctypes.c_short
user32.RegisterHotKey.argtypes = [wt.HWND, ctypes.c_int, wt.UINT, wt.UINT]
user32.RegisterHotKey.restype = wt.BOOL
user32.UnregisterHotKey.argtypes = [wt.HWND, ctypes.c_int]
user32.UnregisterHotKey.restype = wt.BOOL
user32.GetSystemMetrics.argtypes = [ctypes.c_int]
user32.GetSystemMetrics.restype = ctypes.c_int

_get_win_long_ptr = getattr(user32, "GetWindowLongPtrW", user32.GetWindowLongW)
_set_win_long_ptr = getattr(user32, "SetWindowLongPtrW", user32.SetWindowLongW)
_get_win_long_ptr.argtypes = [wt.HWND, ctypes.c_int]
_get_win_long_ptr.restype = LONG_PTR
_set_win_long_ptr.argtypes = [wt.HWND, ctypes.c_int, LONG_PTR]
_set_win_long_ptr.restype = LONG_PTR

gdi32.CreateCompatibleDC.argtypes = [wt.HDC]
gdi32.CreateCompatibleDC.restype = wt.HDC
gdi32.CreateCompatibleBitmap.argtypes = [wt.HDC, ctypes.c_int, ctypes.c_int]
gdi32.CreateCompatibleBitmap.restype = wt.HBITMAP
gdi32.SelectObject.argtypes = [wt.HDC, wt.HGDIOBJ]
gdi32.SelectObject.restype = wt.HGDIOBJ
gdi32.DeleteObject.argtypes = [wt.HGDIOBJ]
gdi32.DeleteObject.restype = wt.BOOL
gdi32.DeleteDC.argtypes = [wt.HDC]
gdi32.DeleteDC.restype = wt.BOOL
gdi32.GetDIBits.argtypes = [
    wt.HDC,
    wt.HBITMAP,
    wt.UINT,
    wt.UINT,
    ctypes.c_void_p,
    ctypes.c_void_p,
    wt.UINT,
]
gdi32.GetDIBits.restype = ctypes.c_int

kernel32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
kernel32.OpenProcess.restype = wt.HANDLE
kernel32.QueryFullProcessImageNameW.argtypes = [
    wt.HANDLE,
    wt.DWORD,
    wt.LPWSTR,
    ctypes.POINTER(wt.DWORD),
]
kernel32.QueryFullProcessImageNameW.restype = wt.BOOL
kernel32.CloseHandle.argtypes = [wt.HANDLE]
kernel32.CloseHandle.restype = wt.BOOL

dwmapi.DwmGetWindowAttribute.argtypes = [wt.HWND, wt.DWORD, ctypes.c_void_p, wt.DWORD]
dwmapi.DwmGetWindowAttribute.restype = ctypes.HRESULT


class _BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [
        ("biSize", wt.DWORD),
        ("biWidth", wt.LONG),
        ("biHeight", wt.LONG),
        ("biPlanes", wt.WORD),
        ("biBitCount", wt.WORD),
        ("biCompression", wt.DWORD),
        ("biSizeImage", wt.DWORD),
        ("biXPelsPerMeter", wt.LONG),
        ("biYPelsPerMeter", wt.LONG),
        ("biClrUsed", wt.DWORD),
        ("biClrImportant", wt.DWORD),
    ]


class _BITMAPINFO(ctypes.Structure):
    _fields_ = [("bmiHeader", _BITMAPINFOHEADER), ("bmiColors", wt.DWORD * 3)]


def enable_per_monitor_dpi_awareness() -> None:
    """Call before creating any Qt window so Win32 rects are always physical pixels."""
    try:
        user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))  # PER_MONITOR_AWARE_V2
    except Exception:
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(2)
        except Exception:
            pass


def get_process_name(pid: int) -> str:
    h = kernel32.OpenProcess(0x1000, False, pid)
    if not h:
        return ""
    try:
        buf = ctypes.create_unicode_buffer(1024)
        sz = wt.DWORD(1024)
        if kernel32.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(sz)):
            return buf.value.rsplit("\\", 1)[-1]
        return ""
    finally:
        kernel32.CloseHandle(h)


def get_window_title(hwnd: int) -> str:
    n = user32.GetWindowTextLengthW(hwnd)
    if n <= 0:
        return ""
    buf = ctypes.create_unicode_buffer(n + 1)
    user32.GetWindowTextW(hwnd, buf, n + 1)
    return buf.value


def get_window_class(hwnd: int) -> str:
    buf = ctypes.create_unicode_buffer(256)
    user32.GetClassNameW(hwnd, buf, 256)
    return buf.value


def get_window_rect(hwnd: int) -> Rect:
    r = wt.RECT()
    if not user32.GetWindowRect(hwnd, ctypes.byref(r)):
        return Rect(0, 0, 0, 0)
    return Rect.from_ltrb(r.left, r.top, r.right, r.bottom)


def get_dwm_rect(hwnd: int) -> Rect:
    r = wt.RECT()
    hr = dwmapi.DwmGetWindowAttribute(
        hwnd, DWMWA_EXTENDED_FRAME_BOUNDS, ctypes.byref(r), ctypes.sizeof(r)
    )
    if hr == 0:
        return Rect.from_ltrb(r.left, r.top, r.right, r.bottom)
    return get_window_rect(hwnd)


def is_window_cloaked(hwnd: int) -> bool:
    val = ctypes.c_int(0)
    hr = dwmapi.DwmGetWindowAttribute(
        hwnd, DWMWA_CLOAKED, ctypes.byref(val), ctypes.sizeof(val)
    )
    return hr == 0 and val.value != 0


def get_virtual_screen_rect() -> Rect:
    return Rect(
        user32.GetSystemMetrics(76),  # SM_XVIRTUALSCREEN
        user32.GetSystemMetrics(77),  # SM_YVIRTUALSCREEN
        user32.GetSystemMetrics(78),  # SM_CXVIRTUALSCREEN
        user32.GetSystemMetrics(79),  # SM_CYVIRTUALSCREEN
    )


def _find_child_by_class(parent_hwnd: int, target_class: str) -> int:
    found = 0
    enum_proc = ctypes.WINFUNCTYPE(ctypes.c_bool, wt.HWND, wt.LPARAM)

    def cb(ch: int, _lp: int) -> bool:
        nonlocal found
        if user32.IsWindowVisible(ch) and get_window_class(ch) == target_class:
            found = int(ch)
            return False
        return True

    user32.EnumChildWindows(parent_hwnd, enum_proc(cb), 0)
    return found


def find_target_window(cfg: TargetWindowConfig) -> WindowState | None:
    """Locate the Microsoft Phone Link mirrored Android display window."""
    wanted_procs = {p.lower() for p in cfg.process_names}
    keywords = [k.lower() for k in cfg.title_keywords if k.strip()]
    candidates: list[tuple[int, WindowState]] = []
    fg_hwnd = int(user32.GetForegroundWindow() or 0)

    enum_proc = ctypes.WINFUNCTYPE(ctypes.c_bool, wt.HWND, wt.LPARAM)

    def cb(hwnd: int, _lp: int) -> bool:
        if not user32.IsWindowVisible(hwnd):
            return True
        pid = wt.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        proc = get_process_name(int(pid.value))
        if proc.lower() not in wanted_procs:
            return True

        title = get_window_title(hwnd)
        if keywords and not any(k in title.lower() for k in keywords):
            return True

        minimized = bool(user32.IsIconic(hwnd))
        cloaked = is_window_cloaked(hwnd)
        top_rect = get_window_rect(hwnd)
        if not minimized and (top_rect.w < 120 or top_rect.h < 120):
            return True

        display_hwnd = _find_child_by_class(hwnd, cfg.display_child_class)
        if display_hwnd:
            display_rect = get_window_rect(display_hwnd)
            if display_rect.w < 80 or display_rect.h < 80:
                display_rect = get_dwm_rect(hwnd)
            score = 10_000_000 + display_rect.area
        else:
            display_rect = get_dwm_rect(hwnd)
            score = display_rect.area

        if not minimized and not cloaked:
            score += 5_000_000

        dpi = int(user32.GetDpiForWindow(hwnd) or 96)
        state = WindowState(
            top_hwnd=int(hwnd),
            display_hwnd=display_hwnd or int(hwnd),
            title=title,
            process=proc,
            top_rect=top_rect,
            display_rect=display_rect,
            dpi=dpi,
            is_minimized=minimized,
            is_cloaked=cloaked,
            is_visible=True,
            is_foreground=(int(hwnd) == fg_hwnd),
        )
        candidates.append((score, state))
        return True

    user32.EnumWindows(enum_proc(cb), 0)
    if not candidates:
        return None
    candidates.sort(key=lambda item: item[0], reverse=True)
    return candidates[0][1]


def refresh_window_state(
    state: WindowState, cfg: TargetWindowConfig
) -> WindowState | None:
    """Fast O(1) refresh for an already-located HWND without calling EnumWindows."""
    hwnd = state.top_hwnd
    if not hwnd or not user32.IsWindow(hwnd) or not user32.IsWindowVisible(hwnd):
        return None
    minimized = bool(user32.IsIconic(hwnd))
    cloaked = is_window_cloaked(hwnd)
    top_rect = get_window_rect(hwnd)
    display_hwnd = state.display_hwnd
    if (
        display_hwnd == hwnd
        or not user32.IsWindow(display_hwnd)
        or not user32.IsWindowVisible(display_hwnd)
    ):
        display_hwnd = _find_child_by_class(hwnd, cfg.display_child_class) or hwnd
    if display_hwnd != hwnd:
        display_rect = get_window_rect(display_hwnd)
        if display_rect.w < 80 or display_rect.h < 80:
            display_rect = get_dwm_rect(hwnd)
    else:
        display_rect = get_dwm_rect(hwnd)
    dpi = int(user32.GetDpiForWindow(hwnd) or state.dpi or 96)
    fg_hwnd = int(user32.GetForegroundWindow() or 0)
    return WindowState(
        top_hwnd=hwnd,
        display_hwnd=display_hwnd,
        title=state.title,
        process=state.process,
        top_rect=top_rect,
        display_rect=display_rect,
        dpi=dpi,
        is_minimized=minimized,
        is_cloaked=cloaked,
        is_visible=True,
        is_foreground=(hwnd == fg_hwnd),
    )


class PrintWindowCapturer:
    """In-memory capturer reusing a single compatible DC/bitmap for the target HWND."""

    def __init__(self) -> None:
        self._hdc_mem: int = 0
        self._hbmp: int = 0
        self._old_obj: int = 0
        self._w: int = 0
        self._h: int = 0
        self._buf = None
        self._bmi: _BITMAPINFO | None = None

    def _ensure_surface(self, hdc_win: int, w: int, h: int) -> bool:
        if self._hdc_mem and self._hbmp and self._w == w and self._h == h:
            return True
        self.close()
        hdc_mem = gdi32.CreateCompatibleDC(hdc_win)
        if not hdc_mem:
            return False
        hbmp = gdi32.CreateCompatibleBitmap(hdc_win, w, h)
        if not hbmp:
            gdi32.DeleteDC(hdc_mem)
            return False
        old_obj = gdi32.SelectObject(hdc_mem, hbmp)
        bmi = _BITMAPINFO()
        bmi.bmiHeader.biSize = ctypes.sizeof(_BITMAPINFOHEADER)
        bmi.bmiHeader.biWidth = w
        bmi.bmiHeader.biHeight = -h  # top-down BGRX
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = BI_RGB

        self._hdc_mem = int(hdc_mem)
        self._hbmp = int(hbmp)
        self._old_obj = int(old_obj)
        self._w = w
        self._h = h
        self._buf = (ctypes.c_ubyte * (w * h * 4))()
        self._bmi = bmi
        return True

    def capture_display(self, state: WindowState) -> np.ndarray | None:
        """Return a BGR numpy array matching state.display_rect, strictly in RAM."""
        if state.is_minimized or state.is_cloaked or not user32.IsWindow(state.top_hwnd):
            return None
        w, h = state.top_rect.w, state.top_rect.h
        if w <= 0 or h <= 0 or w > 6000 or h > 6000:
            return None

        hdc_win = user32.GetWindowDC(state.top_hwnd)
        if not hdc_win:
            return None
        try:
            if not self._ensure_surface(hdc_win, w, h):
                return None
            ok = user32.PrintWindow(state.top_hwnd, self._hdc_mem, PW_RENDERFULLCONTENT)
            if not ok:
                return None
            lines = gdi32.GetDIBits(
                self._hdc_mem,
                self._hbmp,
                0,
                h,
                self._buf,
                ctypes.byref(self._bmi),
                DIB_RGB_COLORS,
            )
            if lines == 0:
                return None
            frame = np.frombuffer(self._buf, dtype=np.uint8).reshape((h, w, 4))[:, :, :3]
            ox, oy = state.display_offset_in_top
            x0 = max(0, ox)
            y0 = max(0, oy)
            x1 = min(w, ox + state.display_rect.w)
            y1 = min(h, oy + state.display_rect.h)
            if x1 - x0 < 60 or y1 - y0 < 60:
                return None
            return frame[y0:y1, x0:x1].copy()
        finally:
            user32.ReleaseDC(state.top_hwnd, hdc_win)

    def close(self) -> None:
        if self._hdc_mem and self._old_obj:
            gdi32.SelectObject(self._hdc_mem, self._old_obj)
        if self._hbmp:
            gdi32.DeleteObject(self._hbmp)
        if self._hdc_mem:
            gdi32.DeleteDC(self._hdc_mem)
        self._hdc_mem = 0
        self._hbmp = 0
        self._old_obj = 0
        self._w = 0
        self._h = 0
        self._buf = None
        self._bmi = None

    def __del__(self) -> None:
        try:
            self.close()
        except Exception:
            pass


def configure_overlay_window(hwnd: int) -> None:
    """Make our own overlay click-through, non-activating, and excluded from screen capture."""
    ex_style = int(_get_win_long_ptr(hwnd, GWL_EXSTYLE))
    ex_style |= WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE
    ex_style &= ~WS_EX_TOPMOST
    _set_win_long_ptr(hwnd, GWL_EXSTYLE, ex_style)
    # Prevent our own overlay from ever appearing in screenshots or desktop capture
    user32.SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE)
    user32.SetWindowPos(
        hwnd,
        0,
        0,
        0,
        0,
        0,
        SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED,
    )


def _is_topmost(hwnd: int) -> bool:
    return bool(int(_get_win_long_ptr(hwnd, GWL_EXSTYLE)) & WS_EX_TOPMOST)


def sync_overlay_window(
    overlay_hwnd: int,
    target_top_hwnd: int,
    display_rect: Rect,
    visible: bool,
    last_rect: Rect | None = None,
) -> Rect | None:
    """Keep overlay aligned with display_rect in physical px, right above target_top_hwnd."""
    if not visible or display_rect.w <= 0 or display_rect.h <= 0:
        if user32.IsWindowVisible(overlay_hwnd):
            user32.ShowWindow(overlay_hwnd, SW_HIDE)
        return None

    target_topmost = _is_topmost(target_top_hwnd)
    prev_hwnd = int(user32.GetWindow(target_top_hwnd, GW_HWNDPREV) or 0)

    flags = SWP_NOACTIVATE
    insert_after = 0
    if prev_hwnd == overlay_hwnd:
        flags |= SWP_NOZORDER
    elif prev_hwnd == 0:
        insert_after = HWND_TOPMOST if target_topmost else HWND_TOP
    elif _is_topmost(prev_hwnd) and not target_topmost:
        insert_after = HWND_NOTOPMOST
    else:
        insert_after = wt.HWND(prev_hwnd)

    if last_rect == display_rect:
        flags |= SWP_NOMOVE | SWP_NOSIZE

    was_visible = bool(user32.IsWindowVisible(overlay_hwnd))
    if not was_visible:
        flags |= SWP_SHOWWINDOW

    if was_visible and (flags & SWP_NOZORDER) and (flags & SWP_NOMOVE) and (flags & SWP_NOSIZE):
        return display_rect

    user32.SetWindowPos(
        overlay_hwnd,
        insert_after,
        display_rect.left,
        display_rect.top,
        display_rect.w,
        display_rect.h,
        flags,
    )
    return display_rect


def is_peek_key_down(peek_key: str) -> bool:
    vk_map = {"alt": VK_MENU, "ctrl": VK_CONTROL, "shift": VK_SHIFT}
    vk = vk_map.get(peek_key.lower())
    if not vk:
        return False
    return bool(user32.GetAsyncKeyState(vk) & 0x8000)


def parse_hotkey(spec: str) -> tuple[int, int] | None:
    """Parse 'ctrl+shift+t' into (modifiers, vk_code)."""
    parts = [p.strip().lower() for p in spec.split("+") if p.strip()]
    if not parts:
        return None
    mods = MOD_NOREPEAT
    key = ""
    for part in parts:
        if part in ("ctrl", "control"):
            mods |= MOD_CONTROL
        elif part == "shift":
            mods |= MOD_SHIFT
        elif part == "alt":
            mods |= MOD_ALT
        elif part in ("win", "meta", "super"):
            mods |= MOD_WIN
        else:
            key = part
    if not key:
        return None
    if len(key) == 1 and ("a" <= key <= "z" or "0" <= key <= "9"):
        return mods, ord(key.upper())
    if key.startswith("f") and key[1:].isdigit():
        fn = int(key[1:])
        if 1 <= fn <= 24:
            return mods, 0x6F + fn
    special = {"space": 0x20, "tab": 0x09, "esc": 0x1B, "escape": 0x1B}
    if key in special:
        return mods, special[key]
    return None


def register_hotkey(hwnd: int, hotkey_id: int, spec: str) -> bool:
    parsed = parse_hotkey(spec)
    if not parsed:
        return False
    mods, vk = parsed
    return bool(user32.RegisterHotKey(hwnd, hotkey_id, mods, vk))


def unregister_hotkey(hwnd: int, hotkey_id: int) -> None:
    user32.UnregisterHotKey(hwnd, hotkey_id)
