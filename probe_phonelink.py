"""Read-only diagnostic probe for Microsoft Phone Link / bubble mirrored window.

Run this in your regular Windows terminal (while bubble is visible on screen
via Phone Link). It stays strictly in memory:
  - Saves NO screenshots or files.
  - Prints NO message text.
  - Uses ONLY standard Windows inspection/capture APIs.
"""

from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import json
import sys
from collections import Counter

import numpy as np
from PIL import Image, ImageGrab

# Per-Monitor V2 DPI awareness so coordinates match physical pixels
DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = ctypes.c_void_p(-4)
try:
    ctypes.windll.user32.SetProcessDpiAwarenessContext(
        DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2
    )
except Exception:
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        pass

user32 = ctypes.windll.user32
gdi32 = ctypes.windll.gdi32
dwmapi = ctypes.windll.dwmapi
kernel32 = ctypes.windll.kernel32

# Explicit 64-bit-safe handle signatures
user32.GetWindowDC.argtypes = [wt.HWND]
user32.GetWindowDC.restype = wt.HDC
user32.ReleaseDC.argtypes = [wt.HWND, wt.HDC]
user32.ReleaseDC.restype = ctypes.c_int
user32.PrintWindow.argtypes = [wt.HWND, wt.HDC, wt.UINT]
user32.PrintWindow.restype = wt.BOOL
user32.GetDpiForWindow.argtypes = [wt.HWND]
user32.GetDpiForWindow.restype = wt.UINT
user32.GetWindowDisplayAffinity.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
user32.GetWindowDisplayAffinity.restype = wt.BOOL
user32.GetWindowTextLengthW.argtypes = [wt.HWND]
user32.GetWindowTextW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
user32.GetClassNameW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
user32.GetWindowRect.argtypes = [wt.HWND, ctypes.POINTER(wt.RECT)]
user32.GetClientRect.argtypes = [wt.HWND, ctypes.POINTER(wt.RECT)]
user32.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
user32.IsWindowVisible.argtypes = [wt.HWND]
user32.IsIconic.argtypes = [wt.HWND]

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
    wt.HDC, wt.HBITMAP, wt.UINT, wt.UINT, ctypes.c_void_p, ctypes.c_void_p, wt.UINT
]
gdi32.GetDIBits.restype = ctypes.c_int

kernel32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
kernel32.OpenProcess.restype = wt.HANDLE
kernel32.QueryFullProcessImageNameW.argtypes = [
    wt.HANDLE, wt.DWORD, wt.LPWSTR, ctypes.POINTER(wt.DWORD)
]
kernel32.QueryFullProcessImageNameW.restype = wt.BOOL
kernel32.CloseHandle.argtypes = [wt.HANDLE]
kernel32.CloseHandle.restype = wt.BOOL

dwmapi.DwmGetWindowAttribute.argtypes = [wt.HWND, wt.DWORD, ctypes.c_void_p, wt.DWORD]
dwmapi.DwmGetWindowAttribute.restype = ctypes.HRESULT

DWMWA_EXTENDED_FRAME_BOUNDS = 9
DWMWA_CLOAKED = 14
PW_RENDERFULLCONTENT = 0x00000002
SRCCOPY = 0x00CC0020
BI_RGB = 0
DIB_RGB_COLORS = 0

KEYWORDS = ("phone", "yourphone", "crossdevice", "bubble", "dearu", "手機", "連結")


class BITMAPINFOHEADER(ctypes.Structure):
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


class BITMAPINFO(ctypes.Structure):
    _fields_ = [("bmiHeader", BITMAPINFOHEADER), ("bmiColors", wt.DWORD * 3)]


def get_proc_name(pid: int) -> str:
    h = kernel32.OpenProcess(0x1000, False, pid)
    if not h:
        return "?"
    try:
        buf = ctypes.create_unicode_buffer(1024)
        sz = wt.DWORD(1024)
        if kernel32.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(sz)):
            return buf.value.rsplit("\\", 1)[-1]
        return "?"
    finally:
        kernel32.CloseHandle(h)


def get_title(hwnd: int) -> str:
    n = user32.GetWindowTextLengthW(hwnd)
    if n <= 0:
        return ""
    buf = ctypes.create_unicode_buffer(n + 1)
    user32.GetWindowTextW(hwnd, buf, n + 1)
    return buf.value


def get_class(hwnd: int) -> str:
    buf = ctypes.create_unicode_buffer(256)
    user32.GetClassNameW(hwnd, buf, 256)
    return buf.value


def get_rect(hwnd: int) -> list[int]:
    r = wt.RECT()
    user32.GetWindowRect(hwnd, ctypes.byref(r))
    return [r.left, r.top, r.right, r.bottom]


def get_dwm_rect(hwnd: int) -> list[int] | None:
    r = wt.RECT()
    hr = dwmapi.DwmGetWindowAttribute(
        hwnd, DWMWA_EXTENDED_FRAME_BOUNDS, ctypes.byref(r), ctypes.sizeof(r)
    )
    return [r.left, r.top, r.right, r.bottom] if hr == 0 else None


def get_client_size(hwnd: int) -> list[int]:
    r = wt.RECT()
    user32.GetClientRect(hwnd, ctypes.byref(r))
    return [r.right - r.left, r.bottom - r.top]


def get_affinity(hwnd: int) -> int:
    aff = wt.DWORD(0)
    user32.GetWindowDisplayAffinity(hwnd, ctypes.byref(aff))
    return int(aff.value)


def is_cloaked(hwnd: int) -> int:
    val = ctypes.c_int(0)
    dwmapi.DwmGetWindowAttribute(hwnd, DWMWA_CLOAKED, ctypes.byref(val), ctypes.sizeof(val))
    return int(val.value)


def capture_print_window(hwnd: int, w: int, h: int) -> np.ndarray | None:
    if w <= 0 or h <= 0 or w > 6000 or h > 6000:
        return None
    hdc_win = user32.GetWindowDC(hwnd)
    if not hdc_win:
        return None
    hdc_mem = gdi32.CreateCompatibleDC(hdc_win)
    hbmp = gdi32.CreateCompatibleBitmap(hdc_win, w, h)
    old = gdi32.SelectObject(hdc_mem, hbmp)
    try:
        ok = user32.PrintWindow(hwnd, hdc_mem, PW_RENDERFULLCONTENT)
        if not ok:
            return None
        bmi = BITMAPINFO()
        bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.bmiHeader.biWidth = w
        bmi.bmiHeader.biHeight = -h  # top-down
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = BI_RGB
        buf = (ctypes.c_ubyte * (w * h * 4))()
        lines = gdi32.GetDIBits(hdc_mem, hbmp, 0, h, buf, ctypes.byref(bmi), DIB_RGB_COLORS)
        if lines == 0:
            return None
        arr = np.frombuffer(buf, dtype=np.uint8).reshape((h, w, 4))
        return arr[:, :, [2, 1, 0]].copy()  # BGR -> RGB
    finally:
        gdi32.SelectObject(hdc_mem, old)
        gdi32.DeleteObject(hbmp)
        gdi32.DeleteDC(hdc_mem)
        user32.ReleaseDC(hwnd, hdc_win)


def analyze_pixels(rgb: np.ndarray | None) -> dict:
    if rgb is None or rgb.size == 0:
        return {"ok": False}
    h, w, _ = rgb.shape
    # Crop out outer 12% top (title/header) and 12% bottom (input bar) for chat-area stats
    y0, y1 = int(h * 0.14), int(h * 0.86)
    x0, x1 = int(w * 0.04), int(w * 0.96)
    roi = rgb[y0:y1, x0:x1] if (y1 > y0 and x1 > x0) else rgb

    mean_val = float(roi.mean())
    std_val = float(roi.std())
    max_val = int(roi.max())
    is_black = max_val <= 5
    is_uniform = std_val < 1.5

    # Quantize to buckets of 4 to summarize dominant background / bubble colors (no image/text leaked)
    small = np.asarray(Image.fromarray(roi).resize((min(160, roi.shape[1]), min(320, roi.shape[0]))))
    q = (small // 4) * 4
    counts = Counter(map(tuple, q.reshape(-1, 3)))
    total = q.shape[0] * q.shape[1]
    top_colors = [
        {"rgb": [int(c) for c in color], "pct": round(cnt * 100.0 / total, 1)}
        for color, cnt in counts.most_common(6)
    ]

    return {
        "ok": True,
        "shape": [w, h],
        "is_black": is_black,
        "is_uniform": is_uniform,
        "mean_brightness": round(mean_val, 1),
        "std_brightness": round(std_val, 1),
        "top_chat_colors": top_colors,
    }


def list_children(hwnd: int) -> list[dict]:
    children: list[dict] = []
    EnumProc = ctypes.WINFUNCTYPE(ctypes.c_bool, wt.HWND, wt.LPARAM)

    def cb(ch: int, _lp: int) -> bool:
        pid = wt.DWORD()
        user32.GetWindowThreadProcessId(ch, ctypes.byref(pid))
        r = get_rect(ch)
        children.append(
            {
                "hwnd": hex(ch),
                "process": get_proc_name(pid.value),
                "class": get_class(ch),
                "visible": bool(user32.IsWindowVisible(ch)),
                "rect": r,
                "size": [r[2] - r[0], r[3] - r[1]],
            }
        )
        return True

    user32.EnumChildWindows(hwnd, EnumProc(cb), 0)
    return children


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    matches: list[dict] = []
    EnumProc = ctypes.WINFUNCTYPE(ctypes.c_bool, wt.HWND, wt.LPARAM)

    def cb(hwnd: int, _lp: int) -> bool:
        if not user32.IsWindowVisible(hwnd):
            return True
        r = get_rect(hwnd)
        w, h = r[2] - r[0], r[3] - r[1]
        if w < 120 or h < 120:
            return True
        pid = wt.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        proc = get_proc_name(pid.value)
        title = get_title(hwnd)
        children = list_children(hwnd)
        haystack = " ".join([proc, title] + [c["process"] for c in children]).lower()
        if not any(k in haystack for k in KEYWORDS):
            return True

        dr = get_dwm_rect(hwnd) or r
        dw, dh = dr[2] - dr[0], dr[3] - dr[1]
        minimized = bool(user32.IsIconic(hwnd))
        cloaked = is_cloaked(hwnd)

        pw_stats = None
        grab_stats = None
        if not minimized and not cloaked:
            pw_stats = analyze_pixels(capture_print_window(hwnd, w, h))
            try:
                img = ImageGrab.grab(bbox=tuple(dr), all_screens=True)
                grab_stats = analyze_pixels(np.asarray(img.convert("RGB")))
            except Exception as e:
                grab_stats = {"ok": False, "error": str(e)}

        matches.append(
            {
                "hwnd": hex(hwnd),
                "process": proc,
                "class": get_class(hwnd),
                "title": title,
                "dpi": int(user32.GetDpiForWindow(hwnd)),
                "scale_pct": round(int(user32.GetDpiForWindow(hwnd)) * 100 / 96),
                "display_affinity": get_affinity(hwnd),
                "cloaked": cloaked,
                "minimized": minimized,
                "window_rect": r,
                "dwm_rect": dr,
                "dwm_size": [dw, dh],
                "client_size": get_client_size(hwnd),
                "children": children,
                "capture_print_window": pw_stats,
                "capture_screen_grab": grab_stats,
            }
        )
        return True

    user32.EnumWindows(EnumProc(cb), 0)

    report = {
        "matched_windows": len(matches),
        "windows": matches,
        "note": "No screenshots or text were saved or exported.",
    }
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
