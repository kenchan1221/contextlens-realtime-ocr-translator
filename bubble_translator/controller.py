"""Main application controller wiring capture, scroll tracking, OCR, Gemini, overlay, and tray."""

from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import logging
import os
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
from PySide6.QtCore import QAbstractNativeEventFilter, QObject, Qt, QTimer, Signal
from PySide6.QtGui import QAction, QActionGroup, QColor, QFont, QIcon, QPainter, QPixmap
from PySide6.QtWidgets import QApplication, QMenu, QSystemTrayIcon, QWidget

from .bubble_detector import FrameDiffTracker, detect_bubbles, is_frame_blank
from .config import AppConfig, ArtistProfile, load_config, load_profiles
from .layout_solver import solve_layout
from .models import DetectedBubble, DisplayMode, Rect, TranslationItem, WindowState
from .ocr_engine import LocalKoreanOcr, is_translatable_text, is_voice_note_text
from .overlay_ui import OverlayWidget, QtTextMeasurer
from .sidecar_ui import SidecarWidget
from .translator import (
    DeepSeekTranslationError,
    DeepSeekTranslator,
    TranslationCache,
    profile_fingerprint,
)
from .win32_capture import (
    WM_HOTKEY,
    PrintWindowCapturer,
    find_target_window,
    is_peek_key_down,
    refresh_window_state,
    register_hotkey,
    sync_overlay_window,
    unregister_hotkey,
)

logger = logging.getLogger(__name__)


def _make_tray_icon(active: bool) -> QIcon:
    pix = QPixmap(64, 64)
    pix.fill(Qt.GlobalColor.transparent)
    p = QPainter(pix)
    p.setRenderHints(QPainter.RenderHint.Antialiasing | QPainter.RenderHint.TextAntialiasing)
    bg = QColor(56, 168, 224) if active else QColor(120, 128, 140)
    p.setPen(Qt.PenStyle.NoPen)
    p.setBrush(bg)
    p.drawRoundedRect(4, 6, 56, 46, 16, 16)
    font = QFont("Microsoft JhengHei UI")
    font.setPixelSize(28)
    font.setBold(True)
    p.setFont(font)
    p.setPen(QColor(255, 255, 255))
    p.drawText(4, 6, 56, 46, Qt.AlignmentFlag.AlignCenter, "譯")
    p.end()
    return QIcon(pix)


class _WinHotkeyFilter(QAbstractNativeEventFilter):
    def __init__(self, on_hotkey) -> None:
        super().__init__()
        self._on_hotkey = on_hotkey

    def nativeEventFilter(self, event_type, message):  # type: ignore[override]
        if bytes(event_type) == b"windows_generic_MSG":
            msg = ctypes.cast(int(message), ctypes.POINTER(wt.MSG)).contents
            if msg.message == WM_HOTKEY:
                self._on_hotkey(int(msg.wParam))
                return True, 0
        return False, 0


class TranslatorController(QObject):
    _ocr_done = Signal(int, object, object, object, bool, str)
    _ocr_ready = Signal(str)
    _tr_done = Signal(object, object, str)

    def __init__(self, app: QApplication, base_dir: Path) -> None:
        super().__init__()
        self._app = app
        self._base_dir = base_dir
        self._cfg: AppConfig = load_config(base_dir)
        self._profiles: dict[str, ArtistProfile] = load_profiles(base_dir, self._cfg)
        self._profile: ArtistProfile = self._profiles.get(
            self._cfg.active_profile, self._profiles["default"]
        )
        self._profile_fp: str = profile_fingerprint(self._profile)

        self._enabled = True
        self._mode: DisplayMode = self._cfg.overlay.display_mode
        self._target: WindowState | None = None
        self._last_find_ts = 0.0
        self._last_overlay_rect: Rect | None = None

        self._capturer = PrintWindowCapturer()
        self._diff_tracker = FrameDiffTracker()
        self._ocr = LocalKoreanOcr(self._cfg.ocr)
        self._translator = DeepSeekTranslator(self._cfg.deepseek)
        self._cache = TranslationCache(self._cfg.cache_max_entries)

        self._ocr_pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="bubble-ocr")
        self._tr_pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="bubble-tr")

        self._generation = 0
        self._ocr_busy = False
        self._ocr_initialized = False
        self._pending_scan = False
        self._last_change_ts = 0.0
        self._last_frame: np.ndarray | None = None
        self._inflight_keys: set[str] = set()
        self._current_roi = Rect(0, 140, 500, 780)
        self._current_bubbles: list[DetectedBubble] = []
        self._current_obstacles: list[Rect] = []
        self._current_keys: list[str] = []

        self._measurer = QtTextMeasurer(self._cfg.overlay.font_family)
        self._overlay = OverlayWidget(self._cfg.overlay)
        self._sidecar = SidecarWidget(self._cfg.overlay.font_family)
        self._sidecar.set_profile_name(self._profile.display_name)
        self._hotkey_sink = QWidget()
        self._hotkey_hwnd = int(self._hotkey_sink.winId())
        self._hotkey_filter = _WinHotkeyFilter(self._handle_hotkey)
        self._registered_hotkeys: list[int] = []

        self._banner_timer = QTimer(self)
        self._banner_timer.setSingleShot(True)
        self._banner_timer.timeout.connect(self._clear_transient_banner)
        self._sticky_banner = False

        self._ocr_done.connect(self._on_ocr_done)
        self._ocr_ready.connect(self._on_ocr_ready)
        self._tr_done.connect(self._on_translation_done)

        self._tray = self._setup_tray()
        self._register_hotkeys()
        self._app.installNativeEventFilter(self._hotkey_filter)
        self._app.aboutToQuit.connect(self.shutdown)

        self._sync_timer = QTimer(self)
        self._sync_timer.setInterval(30)
        self._sync_timer.timeout.connect(self._on_sync_tick)

        self._poll_timer = QTimer(self)
        self._poll_timer.setInterval(max(40, int(self._cfg.capture.poll_interval_ms)))
        self._poll_timer.timeout.connect(self._on_poll_tick)

    def start(self) -> None:
        self._tray.show()
        if not self._translator.has_api_key:
            self._set_banner("尚未設定 DEEPSEEK_API_KEY（請填入 .env）", is_error=True, sticky=True)
            self._tray.showMessage(
                "Bubble 翻譯",
                "尚未設定 DEEPSEEK_API_KEY，請將金鑰填入 .env 檔後重新載入設定。",
                QSystemTrayIcon.MessageIcon.Warning,
                5000,
            )
        else:
            self._set_banner("正在載入韓文 OCR 模型…", sticky=True)
            self._tray.showMessage(
                "Bubble 翻譯已啟動",
                "熱鍵：Ctrl+Shift+T 開關｜Ctrl+Shift+S 切換模式｜按住 Alt 看原文",
                QSystemTrayIcon.MessageIcon.Information,
                3500,
            )

        self._ocr_pool.submit(self._warmup_ocr)
        self._sync_timer.start()
        self._poll_timer.start()

    def _warmup_ocr(self) -> None:
        try:
            self._ocr.ensure_loaded()
            self._ocr_ready.emit("")
        except Exception as exc:
            self._ocr_ready.emit(str(exc))

    def _on_ocr_ready(self, err: str) -> None:
        if err:
            logger.error("OCR init failed: %s", err)
            self._set_banner("韓文 OCR 載入失敗，請檢查網路或日誌", is_error=True, sticky=True)
            return
        self._ocr_initialized = True
        if self._translator.has_api_key:
            self._set_banner("韓文 OCR 就緒", duration_ms=1600)
        self.force_rescan()

    # --- Tray & Hotkeys ---

    def _setup_tray(self) -> QSystemTrayIcon:
        tray = QSystemTrayIcon(_make_tray_icon(True), self)
        tray.setToolTip("Bubble 翻譯（執行中）")
        self._tray_menu = QMenu()
        self._rebuild_tray_menu()
        tray.setContextMenu(self._tray_menu)
        tray.activated.connect(self._on_tray_activated)
        return tray

    def _rebuild_tray_menu(self) -> None:
        menu = self._tray_menu
        menu.clear()

        hk = self._cfg.overlay.hotkeys
        self._act_toggle = QAction(
            f"{'暫停' if self._enabled else '啟用'}翻譯 ({hk.toggle_overlay.upper()})", menu
        )
        self._act_toggle.triggered.connect(self.toggle_enabled)
        menu.addAction(self._act_toggle)

        act_rescan = QAction(f"立即重新掃描 ({hk.force_rescan.upper()})", menu)
        act_rescan.triggered.connect(self.force_rescan)
        menu.addAction(act_rescan)

        menu.addSeparator()

        mode_menu = menu.addMenu(f"顯示模式 ({hk.cycle_mode.upper()})")
        mode_group = QActionGroup(mode_menu)
        mode_group.setExclusive(True)
        labels = {
            DisplayMode.OVERLAY: "原地覆蓋（預設）",
            DisplayMode.SIDECAR: "伴隨側欄",
            DisplayMode.HYBRID: "混合（覆蓋＋側欄）",
        }
        self._mode_actions: dict[DisplayMode, QAction] = {}
        for mode, label in labels.items():
            act = QAction(label, mode_menu)
            act.setCheckable(True)
            act.setChecked(self._mode == mode)
            act.triggered.connect(lambda _chk=False, m=mode: self.set_mode(m))
            mode_group.addAction(act)
            mode_menu.addAction(act)
            self._mode_actions[mode] = act

        prof_menu = menu.addMenu("藝人 Profile")
        prof_group = QActionGroup(prof_menu)
        prof_group.setExclusive(True)
        for name, prof in self._profiles.items():
            act = QAction(f"{prof.display_name} ({name})", prof_menu)
            act.setCheckable(True)
            act.setChecked(name == self._profile.name)
            act.triggered.connect(lambda _chk=False, n=name: self.set_profile(n))
            prof_group.addAction(act)
            prof_menu.addAction(act)

        menu.addSeparator()

        act_clear = QAction("清除記憶體翻譯快取", menu)
        act_clear.triggered.connect(self.clear_caches)
        menu.addAction(act_clear)

        act_reload = QAction("重新載入設定與 Profile", menu)
        act_reload.triggered.connect(self.reload_config)
        menu.addAction(act_reload)

        act_open = QAction("開啟設定資料夾", menu)
        act_open.triggered.connect(self._open_base_dir)
        menu.addAction(act_open)

        menu.addSeparator()

        act_quit = QAction("結束", menu)
        act_quit.triggered.connect(self._app.quit)
        menu.addAction(act_quit)

    def _on_tray_activated(self, reason) -> None:
        if reason == QSystemTrayIcon.ActivationReason.DoubleClick:
            self.toggle_enabled()

    def _open_base_dir(self) -> None:
        try:
            os.startfile(str(self._base_dir))
        except Exception:
            subprocess.Popen(["explorer", str(self._base_dir)])

    def _register_hotkeys(self) -> None:
        self._unregister_hotkeys()
        hk = self._cfg.overlay.hotkeys
        mapping = [
            (1, hk.toggle_overlay),
            (2, hk.force_rescan),
            (3, hk.cycle_mode),
        ]
        for hid, spec in mapping:
            if register_hotkey(self._hotkey_hwnd, hid, spec):
                self._registered_hotkeys.append(hid)
            else:
                logger.warning("Could not register global hotkey %s (may be in use).", spec)

    def _unregister_hotkeys(self) -> None:
        for hid in self._registered_hotkeys:
            unregister_hotkey(self._hotkey_hwnd, hid)
        self._registered_hotkeys.clear()

    def _handle_hotkey(self, hotkey_id: int) -> None:
        if hotkey_id == 1:
            self.toggle_enabled()
        elif hotkey_id == 2:
            self.force_rescan()
        elif hotkey_id == 3:
            self.cycle_mode()

    # --- Public actions ---

    def toggle_enabled(self) -> None:
        self._enabled = not self._enabled
        self._tray.setIcon(_make_tray_icon(self._enabled))
        self._tray.setToolTip(f"Bubble 翻譯（{'執行中' if self._enabled else '已暫停'}）")
        self._rebuild_tray_menu()
        if not self._enabled:
            self._overlay.hide()
            self._sidecar.hide()
            self._last_overlay_rect = None
        else:
            self._diff_tracker.reset()
            self.force_rescan()

    def set_mode(self, mode: DisplayMode) -> None:
        self._mode = mode
        for m, act in self._mode_actions.items():
            act.setChecked(m == mode)
        if mode == DisplayMode.SIDECAR:
            self._overlay.hide()
            self._last_overlay_rect = None
        elif mode == DisplayMode.OVERLAY:
            self._sidecar.hide()
        names = {
            DisplayMode.OVERLAY: "原地覆蓋模式",
            DisplayMode.SIDECAR: "伴隨側欄模式",
            DisplayMode.HYBRID: "混合模式（覆蓋＋側欄）",
        }
        self._set_banner(f"已切換：{names[mode]}", duration_ms=1500)
        self._relayout_current()

    def cycle_mode(self) -> None:
        order = [DisplayMode.OVERLAY, DisplayMode.HYBRID, DisplayMode.SIDECAR]
        nxt = order[(order.index(self._mode) + 1) % len(order)]
        self.set_mode(nxt)

    def set_profile(self, name: str) -> None:
        if name not in self._profiles:
            return
        self._profile = self._profiles[name]
        self._profile_fp = profile_fingerprint(self._profile)
        self._translator.clear_history()
        self._sidecar.set_profile_name(self._profile.display_name)
        self._rebuild_tray_menu()
        self._set_banner(f"Profile：{self._profile.display_name}", duration_ms=1500)
        self.force_rescan()

    def clear_caches(self) -> None:
        self._cache.clear()
        self._ocr.clear_cache()
        self._translator.clear_history()
        self._set_banner("已清除記憶體快取", duration_ms=1500)
        self.force_rescan()

    def reload_config(self) -> None:
        self._cfg = load_config(self._base_dir)
        self._profiles = load_profiles(self._base_dir, self._cfg)
        self._profile = self._profiles.get(
            self._profile.name,
            self._profiles.get(self._cfg.active_profile, self._profiles["default"]),
        )
        self._profile_fp = profile_fingerprint(self._profile)
        self._translator = DeepSeekTranslator(self._cfg.deepseek)
        self._measurer.set_font_family(self._cfg.overlay.font_family)
        self._overlay.update_config(self._cfg.overlay)
        self._sidecar.set_profile_name(self._profile.display_name)
        self._poll_timer.setInterval(max(40, int(self._cfg.capture.poll_interval_ms)))
        self._register_hotkeys()
        self._rebuild_tray_menu()
        if not self._translator.has_api_key:
            self._set_banner("尚未設定 DEEPSEEK_API_KEY（請填入 .env）", is_error=True, sticky=True)
        else:
            self._set_banner("已重新載入設定", duration_ms=1500)
        self.force_rescan()

    def force_rescan(self) -> None:
        self._diff_tracker.reset()
        self._pending_scan = True
        self._last_change_ts = 0.0

    def _set_banner(
        self, text: str, *, is_error: bool = False, duration_ms: int = 0, sticky: bool = False
    ) -> None:
        self._sticky_banner = sticky
        self._banner_timer.stop()
        self._overlay.set_status_banner(text, is_error=is_error)
        self._sidecar.set_status(text)
        if not sticky and duration_ms > 0:
            self._banner_timer.start(duration_ms)

    def _clear_transient_banner(self) -> None:
        if not self._sticky_banner:
            self._overlay.set_status_banner("")
            self._sidecar.set_status("")

    # --- Sync & Capture Loops ---

    def _on_sync_tick(self) -> None:
        if not self._enabled:
            return

        now = time.monotonic()
        if self._target is not None:
            self._target = refresh_window_state(self._target, self._cfg.target_window)
        if self._target is None and (now - self._last_find_ts) >= 1.0:
            self._last_find_ts = now
            self._target = find_target_window(self._cfg.target_window)
            if self._target is not None:
                logger.info(
                    "Attached to %s (%s) display=%s dpi=%d",
                    self._target.process,
                    self._target.title,
                    self._target.display_rect,
                    self._target.dpi,
                )
                self._diff_tracker.reset()
                self._pending_scan = True
                self._last_change_ts = 0.0

        t = self._target
        target_active = (
            t is not None
            and t.is_visible
            and not t.is_minimized
            and not t.is_cloaked
            and t.display_rect.w >= 80
            and t.display_rect.h >= 80
        )

        show_overlay = target_active and self._mode in (DisplayMode.OVERLAY, DisplayMode.HYBRID)
        show_sidecar = target_active and self._mode in (DisplayMode.SIDECAR, DisplayMode.HYBRID)

        if show_overlay and t is not None:
            self._overlay.set_display_size(t.display_rect.w, t.display_rect.h)
            if not self._overlay.isVisible():
                self._overlay.show()
                self._last_overlay_rect = None
            elif not self._overlay._win32_configured:
                self._overlay.ensure_win32_style()
            self._last_overlay_rect = sync_overlay_window(
                int(self._overlay.winId()),
                t.top_hwnd,
                t.display_rect,
                visible=True,
                last_rect=self._last_overlay_rect,
            )
            self._overlay.set_peek(is_peek_key_down(self._cfg.overlay.peek_key))
            self._overlay.tick_animation()
        else:
            if self._last_overlay_rect is not None or self._overlay.isVisible():
                self._overlay.hide()
                self._last_overlay_rect = None

        if show_sidecar and t is not None:
            if not self._sidecar.isVisible():
                self._sidecar.show()
            self._sidecar.dock_beside(t.display_rect)
        else:
            if self._sidecar.isVisible():
                self._sidecar.hide()

        if not target_active and self._current_bubbles:
            self._current_bubbles = []
            self._current_keys = []
            self._overlay.clear_bubbles()
            self._sidecar.set_status("等待開啟 Phone Link 手機投影視窗…")

    def _on_poll_tick(self) -> None:
        if not self._enabled or not self._ocr_initialized:
            return
        t = self._target
        if t is None or t.is_minimized or t.is_cloaked:
            return

        frame = self._capturer.capture_display(t)
        if frame is None:
            return
        self._last_frame = frame

        h, w = frame.shape[:2]
        approx_roi = Rect(0, int(h * 0.14), w, int(h * 0.78))
        diff, shift_px = self._diff_tracker.update(frame, approx_roi)
        now = time.monotonic()

        if diff >= self._cfg.capture.diff_threshold:
            if diff >= self._cfg.capture.scroll_threshold and self._current_bubbles:
                self._overlay.apply_scroll_shift(shift_px)
            self._last_change_ts = now
            self._pending_scan = True

        settle_s = max(0.05, self._cfg.capture.settle_delay_ms / 1000.0)
        if self._pending_scan and not self._ocr_busy and (now - self._last_change_ts) >= settle_s:
            self._pending_scan = False
            self._ocr_busy = True
            self._generation += 1
            gen = self._generation
            frame_copy = frame.copy()
            self._ocr_pool.submit(self._run_detect_and_ocr, gen, frame_copy)

    # --- Background Workers ---

    def _run_detect_and_ocr(self, gen: int, frame_bgr: np.ndarray) -> None:
        try:
            if is_frame_blank(frame_bgr):
                h, w = frame_bgr.shape[:2]
                self._ocr_done.emit(gen, Rect(0, 0, w, h), [], [], True, "")
                return

            det = detect_bubbles(
                frame_bgr,
                translate_user_messages=self._cfg.capture.translate_user_messages,
                preserve_emojis=self._cfg.capture.preserve_emojis,
            )
            valid: list[DetectedBubble] = []
            obstacles = list(det.obstacles)

            for b in det.bubbles:
                text, conf = self._ocr.read_bubble(frame_bgr, b)
                b.ocr_text = text
                b.ocr_confidence = conf
                if is_voice_note_text(text):
                    b.is_voice_note = True
                    obstacles.append(b.bbox)
                    continue
                if not is_translatable_text(text, require_hangul=self._cfg.ocr.require_hangul):
                    obstacles.append(b.bbox)
                    continue
                valid.append(b)

            for idx, b in enumerate(valid, start=1):
                b.bubble_id = f"b_{idx:02d}"

            self._ocr_done.emit(gen, det.chat_roi, valid, obstacles, False, "")
        except Exception as exc:
            logger.exception("Detection/OCR error")
            self._ocr_done.emit(gen, Rect(0, 0, 1, 1), [], [], False, str(exc))

    def _on_ocr_done(
        self,
        gen: int,
        chat_roi: Rect,
        bubbles: list[DetectedBubble],
        obstacles: list[Rect],
        blank: bool,
        err: str,
    ) -> None:
        self._ocr_busy = False
        if err:
            self._set_banner(f"辨識錯誤：{err[:60]}", is_error=True, duration_ms=4000)
            return
        if gen != self._generation:
            return
        if blank:
            self._current_bubbles = []
            self._current_keys = []
            self._overlay.clear_bubbles()
            self._set_banner("畫面為全黑（可能受系統或 App 擷取保護）", is_error=True, sticky=True)
            return

        if self._sticky_banner and self._translator.has_api_key:
            self._sticky_banner = False
            self._clear_transient_banner()

        self._current_roi = chat_roi
        self._current_bubbles = bubbles
        self._current_obstacles = obstacles

        keys: list[str] = []
        missing: list[tuple[str, str, str]] = []  # (cache_key, bubble_id, source)
        visible_cached_texts: list[str] = []
        prev_src = ""
        for b in bubbles:
            key = self._cache.make_key(self._profile_fp, b.ocr_text, prev_src)
            keys.append(key)
            prev_src = b.ocr_text
            if self._cache.get(key) is not None:
                visible_cached_texts.append(b.ocr_text)
            elif key not in self._inflight_keys:
                missing.append((key, b.bubble_id, b.ocr_text))

        self._current_keys = keys
        self._relayout_current()

        if missing and self._translator.has_api_key:
            # Deduplicate identical missing keys in the same batch
            dedup: dict[str, tuple[str, str]] = {}
            for key, bid, src in missing:
                if key not in dedup:
                    dedup[key] = (bid, src)
                    self._inflight_keys.add(key)
            batch_items = [(bid, src) for bid, src in dedup.values()]
            bid_to_key = {bid: key for key, (bid, _src) in dedup.items()}
            self._tr_pool.submit(
                self._run_translate,
                batch_items,
                bid_to_key,
                list(dedup.keys()),
                self._profile,
                visible_cached_texts,
            )

    def _run_translate(
        self,
        batch_items: list[tuple[str, str]],
        bid_to_key: dict[str, str],
        keys: list[str],
        profile: ArtistProfile,
        extra_context: list[str],
    ) -> None:
        try:
            results = self._translator.translate_batch(
                batch_items, profile, extra_context=extra_context
            )
            key_to_item: dict[str, TranslationItem] = {}
            for item in results:
                k = bid_to_key.get(item.bubble_id)
                if k:
                    key_to_item[k] = item
            self._tr_done.emit(key_to_item, keys, "")
        except DeepSeekTranslationError as exc:
            logger.warning("DeepSeek translation error: %s", exc)
            self._tr_done.emit({}, keys, str(exc))
        except Exception as exc:
            logger.exception("Unexpected translation error")
            self._tr_done.emit({}, keys, f"翻譯失敗：{exc.__class__.__name__}")

    def _on_translation_done(
        self,
        key_to_item: dict[str, TranslationItem],
        finished_keys: list[str],
        err: str,
    ) -> None:
        for k in finished_keys:
            self._inflight_keys.discard(k)
        for k, item in key_to_item.items():
            self._cache.put(k, item)
        if err:
            self._set_banner(err[:80], is_error=True, duration_ms=5000)
        self._relayout_current()

    def _relayout_current(self) -> None:
        if not self._current_bubbles:
            self._overlay.clear_bubbles()
            self._sidecar.set_bubbles([])
            if self._target is not None and not self._sticky_banner:
                self._sidecar.set_status("目前畫面無待翻譯韓文氣泡")
            return

        items: list[tuple[str, TranslationItem | None, bool]] = []
        for key in self._current_keys:
            cached = self._cache.get(key)
            loading = cached is None and key in self._inflight_keys
            items.append((key, cached, loading))

        placed = solve_layout(
            self._current_bubbles,
            items,
            self._current_roi,
            self._current_obstacles,
            self._cfg.overlay,
            self._measurer,
        )
        if self._mode in (DisplayMode.OVERLAY, DisplayMode.HYBRID):
            self._overlay.set_bubbles(self._current_roi, placed)
        if self._mode in (DisplayMode.SIDECAR, DisplayMode.HYBRID):
            self._sidecar.set_bubbles(placed)
            if not self._sticky_banner:
                self._sidecar.set_status("")

    def shutdown(self) -> None:
        self._sync_timer.stop()
        self._poll_timer.stop()
        self._unregister_hotkeys()
        self._app.removeNativeEventFilter(self._hotkey_filter)
        self._overlay.hide()
        self._sidecar.hide()
        self._tray.hide()
        self._capturer.close()
        self._ocr_pool.shutdown(wait=False, cancel_futures=True)
        self._tr_pool.shutdown(wait=False, cancel_futures=True)
