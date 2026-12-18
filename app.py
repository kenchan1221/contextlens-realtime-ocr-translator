"""Entry point for Bubble Translator."""

from __future__ import annotations

import logging
import sys
from pathlib import Path

from bubble_translator.win32_capture import enable_per_monitor_dpi_awareness


def main() -> int:
    # Must be set before QApplication is constructed so Win32 coordinates are physical px
    enable_per_monitor_dpi_awareness()

    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
        datefmt="%H:%M:%S",
    )
    logging.getLogger("RapidOCR").setLevel(logging.ERROR)

    from PySide6.QtWidgets import QApplication

    from bubble_translator.controller import TranslatorController

    app = QApplication(sys.argv)
    app.setQuitOnLastWindowClosed(False)
    app.setApplicationName("Bubble Translator")

    base_dir = Path(__file__).resolve().parent
    controller = TranslatorController(app, base_dir)
    controller.start()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
