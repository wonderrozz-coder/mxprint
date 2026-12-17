#!/usr/bin/env python3
"""MX Print — окно для печати PDF на термопринтере MX11 по Bluetooth.

Возможности:
  * выбор или перетаскивание PDF (несколько файлов и страниц сразу);
  * предпросмотр того, как страница ляжет на бумагу;
  * печать на всю ширину головки 48 мм с масштабом, сдвигами и подачей;
  * сохраняемые профили настроек под разные типы этикеток;
  * печать в фоне, чтобы окно не замирало.

Запуск:
    .venv/bin/python app.py [файлы.pdf]
"""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path
from string import Template

from PIL import Image
from PySide6.QtCore import (
    QFileSystemWatcher, QSize, Qt, QThread, QTimer, Signal,
)
from PySide6.QtGui import (
    QColor, QDragEnterEvent, QDropEvent, QIcon, QImage, QPalette, QPixmap,
    QShortcut, QKeySequence,
)
from PySide6.QtWidgets import (
    QAbstractSpinBox, QApplication, QComboBox, QDoubleSpinBox, QFileDialog,
    QFrame, QGridLayout, QHBoxLayout, QInputDialog, QLabel, QListWidget,
    QListWidgetItem, QMainWindow, QMessageBox, QPushButton, QSizePolicy,
    QVBoxLayout, QWidget,
)

BASE_DIR = Path(__file__).resolve().parent
if str(BASE_DIR) not in sys.path:
    sys.path.insert(0, str(BASE_DIR))

from print_pdf import (  # noqa: E402
    DEFAULT_ADDRESS, DOTS_PER_MM, LABEL_HEIGHT, LABEL_WIDTH, PRINTER_WIDTH,
    page_count, prepare_page, render_page,
)

THRESHOLD = 160
ENERGY = 0x8000
DEFAULT_FEED_MM = 7.5          # 60 строк = 7,5 мм: весь отпечаток выходит + 5 мм на отрыв
DEFAULT_SCALE_PCT = 95         # запас на неизбежный зазор 2,5 мм у термоголовки
MIN_SCALE_PCT, MAX_SCALE_PCT = 30, 150
MAX_SHIFT_MM = 30.0
MAX_PREVIEW_W = 320
MAX_PREVIEW_H = 464
COLORS_PATH = Path.home() / ".local/state/omarchy/current/theme/colors.toml"
SETTINGS_PATH = (
    Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config"))
    / "mxprint" / "settings.json"
)
PROFILES_PATH = SETTINGS_PATH.with_name("profiles.json")
DEFAULT_PROFILE_NAME = "Профиль 1"
ICON_PATH = BASE_DIR / "mxprint.svg"

DEFAULT_COLORS = {
    "mode": "dark",
    "accent": "#7daea3",
    "background": "#282828",
    "lighter_background": "#3c3836",
    "foreground": "#d4be98",
    "muted": "#a89984",
    "selection": "#504945",
    "red": "#ea6962",
    "green": "#a9b665",
    "yellow": "#d8a657",
}


@dataclass
class PageItem:
    pdf: Path
    page: int
    png: Path
    rotation: int = 0

    @property
    def title(self) -> str:
        angle = f"  ·  {self.rotation}°" if self.rotation else ""
        return f"{self.pdf.name}  ·  стр. {self.page}{angle}"


# --------------------------------------------------------------------------- тема

def _parse_color(value: str, fallback: str) -> QColor:
    c = QColor(value)
    return c if c.isValid() else QColor(fallback)


def _mix(a: QColor, b: QColor, t: float) -> QColor:
    """Смешать цвета: t=0 → a, t=1 → b."""
    return QColor(
        round(a.red() * (1 - t) + b.red() * t),
        round(a.green() * (1 - t) + b.green() * t),
        round(a.blue() * (1 - t) + b.blue() * t),
    )


def _luminance(c: QColor) -> float:
    def channel(v: int) -> float:
        s = v / 255.0
        return s / 12.92 if s <= 0.04045 else ((s + 0.055) / 1.055) ** 2.4
    return 0.2126 * channel(c.red()) + 0.7152 * channel(c.green()) + 0.0722 * channel(c.blue())


def _contrast(a: QColor, b: QColor) -> float:
    la, lb = _luminance(a), _luminance(b)
    hi, lo = max(la, lb), min(la, lb)
    return (hi + 0.05) / (lo + 0.05)


def _readable(fg: QColor, bg: QColor, min_ratio: float = 3.2) -> QColor:
    """Подтянуть цвет текста к чёрному или белому, пока он не станет читаемым."""
    if _contrast(fg, bg) >= min_ratio:
        return fg
    target = QColor("#000000") if _luminance(bg) > 0.5 else QColor("#ffffff")
    for step in range(1, 11):
        candidate = _mix(fg, target, step / 10)
        if _contrast(candidate, bg) >= min_ratio:
            return candidate
    return target


def _read_theme_colors() -> dict[str, str]:
    colors = dict(DEFAULT_COLORS)
    try:
        text = COLORS_PATH.read_text(encoding="utf-8")
    except OSError:
        return colors
    pattern = re.compile(
        r'^\s*([A-Za-z0-9_]+)\s*=\s*["\']?(#[0-9A-Fa-f]{3,8}|[A-Za-z]+)'
    )
    for line in text.splitlines():
        m = pattern.match(line)
        if m:
            colors[m.group(1)] = m.group(2)
    return colors


def _read_rounding() -> int:
    try:
        out = subprocess.run(
            ["hyprctl", "getoption", "decoration:rounding", "-j"],
            capture_output=True, text=True, timeout=0.35,
        ).stdout
        m = re.search(r'"int"\s*:\s*(\d+)', out)
        if m:
            return max(0, int(m.group(1)))
    except (OSError, subprocess.SubprocessError):
        pass
    return 0


def build_theme() -> tuple[str, QPalette]:
    raw = _read_theme_colors()
    bg = _parse_color(raw["background"], "#282828")
    fg = _parse_color(raw["foreground"], "#d4be98")
    accent = _parse_color(raw["accent"], "#7daea3")
    panel = _parse_color(raw["lighter_background"], raw["background"])
    light = _luminance(bg) > 0.5

    surface = _mix(bg, fg, 0.055)
    hover = _mix(panel, fg, 0.09)
    border = _mix(bg, fg, 0.18)
    border_strong = _mix(bg, fg, 0.34)
    muted = _readable(_parse_color(raw["muted"], "#a89984"), panel, 3.0)
    disabled = _mix(muted, bg, 0.45)
    accent_soft = _mix(panel, accent, 0.24 if not light else 0.18)
    accent_hover = _mix(accent, fg if light else QColor("#ffffff"), 0.16)
    accent_fg = QColor("#181b1a") if _luminance(accent) > 0.45 else QColor("#ffffff")
    accent_text = _readable(accent, bg, 3.2)
    success = _readable(_parse_color(raw["green"], "#a9b665"), bg, 3.2)
    danger = _readable(_parse_color(raw["red"], "#ea6962"), bg, 3.2)
    warning = _readable(_parse_color(raw["yellow"], "#d8a657"), bg, 3.2)
    r = _read_rounding()
    rs = min(r, 6)

    def hx(c: QColor) -> str:
        return c.name(QColor.NameFormat.HexRgb)

    # Стрелка выпадающего списка: Qt не умеет рисовать её цветом темы из QSS,
    # поэтому кладём маленький SVG под текущий foreground.
    arrow_dir = Path(tempfile.gettempdir()) / "mxprint-ui"
    arrow_dir.mkdir(parents=True, exist_ok=True)
    arrow_path = arrow_dir / f"arrow-{hx(fg).lstrip('#')}.svg"
    arrow_svg = (
        '<svg xmlns="http://www.w3.org/2000/svg" width="12" height="8" '
        'viewBox="0 0 12 8"><path d="M1.5 1.5 6 6 10.5 1.5" fill="none" '
        f'stroke="{hx(fg)}" stroke-width="1.7" stroke-linecap="round" '
        'stroke-linejoin="round"/></svg>'
    )
    try:
        if not arrow_path.exists():
            arrow_path.write_text(arrow_svg, encoding="utf-8")
    except OSError:
        pass

    palette = QPalette()
    palette.setColor(QPalette.ColorRole.Window, bg)
    palette.setColor(QPalette.ColorRole.WindowText, fg)
    palette.setColor(QPalette.ColorRole.Base, surface)
    palette.setColor(QPalette.ColorRole.AlternateBase, panel)
    palette.setColor(QPalette.ColorRole.Text, fg)
    palette.setColor(QPalette.ColorRole.Button, panel)
    palette.setColor(QPalette.ColorRole.ButtonText, fg)
    palette.setColor(QPalette.ColorRole.Highlight, accent)
    palette.setColor(QPalette.ColorRole.HighlightedText, accent_fg)
    palette.setColor(QPalette.ColorRole.ToolTipBase, panel)
    palette.setColor(QPalette.ColorRole.ToolTipText, fg)
    palette.setColor(QPalette.ColorRole.PlaceholderText, muted)
    palette.setColor(QPalette.ColorRole.Mid, border)
    palette.setColor(QPalette.ColorRole.Dark, border_strong)
    palette.setColor(QPalette.ColorRole.Light, hover)

    qss = Template("""
        QWidget#root {
            background: $bg;
            color: $fg;
            font-family: "Noto Sans", "Inter", "DejaVu Sans", sans-serif;
            font-size: 13px;
        }
        QLabel { background: transparent; color: $fg; }
        QLabel#title { font-size: 24px; font-weight: 700; }
        QLabel#subtitle { color: $muted; font-size: 13px; }
        QLabel#section { font-size: 13px; font-weight: 700; }
        QLabel#hint { color: $muted; font-size: 12px; }
        QLabel#fieldLabel { color: $muted; }
        QLabel#badge {
            background: $panel;
            color: $muted;
            border: 1px solid $border;
            border-radius: ${rs}px;
            padding: 6px 12px;
            font-size: 12px;
        }
        QLabel#status { color: $muted; font-size: 12px; }
        QLabel#status[tone="success"] { color: $success; }
        QLabel#status[tone="error"] { color: $danger; }
        QLabel#status[tone="busy"] { color: $accent_text; }

        QPushButton#connPill {
            background: $panel;
            color: $muted;
            border: 1px solid $border;
            border-radius: ${rs}px;
            padding: 6px 12px;
            font-size: 12px;
            font-weight: 600;
        }
        QPushButton#connPill:hover { background: $hover; border-color: $border_strong; }
        QPushButton#connPill:pressed { background: $selection; }
        QPushButton#connPill[state="connected"] {
            color: $success; border-color: $success;
        }
        QPushButton#connPill[state="connecting"],
        QPushButton#connPill[state="printing"] {
            color: $warning; border-color: $warning;
        }
        QPushButton#connPill[state="disconnected"] {
            color: $danger; border-color: $danger;
        }

        QFrame#card {
            background: $panel;
            border: 1px solid $border;
            border-radius: ${r}px;
        }
        QFrame#dropzone {
            background: $surface;
            border: 1px dashed $border_strong;
            border-radius: ${r}px;
        }
        QFrame#dropzone:hover { border-color: $accent; }
        QFrame#dropzone[drag="true"] {
            border: 1px solid $accent;
            background: $accent_soft;
        }
        QFrame#dropzone:disabled { border-color: $border; }
        QLabel#dropTitle { font-size: 14px; font-weight: 600; }
        QLabel#dropHint { color: $muted; font-size: 12px; }

        QPushButton {
            background: $panel;
            color: $fg;
            border: 1px solid $border;
            border-radius: ${rs}px;
            padding: 8px 14px;
            font-weight: 500;
        }
        QPushButton:hover { background: $hover; border-color: $border_strong; }
        QPushButton:pressed { background: $selection; }
        QPushButton:disabled { color: $disabled; background: $panel; border-color: $border; }
        QPushButton#primary {
            background: $accent;
            color: $accent_fg;
            border: 1px solid $accent;
            border-radius: ${r}px;
            font-size: 16px;
            font-weight: 700;
            padding: 12px 16px;
        }
        QPushButton#primary:hover { background: $accent_hover; border-color: $accent_hover; }
        QPushButton#primary:pressed { background: $accent; }
        QPushButton#primary:disabled {
            background: $panel;
            color: $disabled;
            border: 1px solid $border;
        }
        QPushButton#ghost {
            background: $surface;
            border: 1px solid $border;
            color: $muted;
            padding: 5px 10px;
            font-size: 12px;
            font-weight: 500;
        }
        QPushButton#ghost:hover { color: $fg; background: $hover; border-color: $border_strong; }
        QPushButton#ghost:disabled {
            color: $disabled; background: transparent; border-color: $border;
        }
        QPushButton#stepBtn {
            min-width: 28px;
            max-width: 28px;
            padding: 3px 0;
            font-size: 15px;
            font-weight: 600;
        }

        QListWidget {
            background: $surface;
            color: $fg;
            border: 1px solid $border;
            border-radius: ${rs}px;
            padding: 4px;
            outline: 0;
        }
        QListWidget::item { padding: 10px 8px; border-radius: ${rs}px; margin: 1px 0; }
        QListWidget::item:hover { background: $hover; }
        QListWidget::item:selected { background: $accent_soft; color: $fg; }

        QComboBox, QDoubleSpinBox {
            background: $surface;
            color: $fg;
            border: 1px solid $border;
            border-radius: ${rs}px;
            padding: 5px 8px;
            min-height: 22px;
            selection-background-color: $accent;
            selection-color: $accent_fg;
        }
        QComboBox:hover, QDoubleSpinBox:hover { border-color: $border_strong; }
        QComboBox:focus, QDoubleSpinBox:focus { border-color: $accent; }
        QComboBox:disabled, QDoubleSpinBox:disabled {
            color: $disabled;
            background: $panel;
            border-color: $border;
        }
        QComboBox::drop-down { border: none; width: 26px; }
        QComboBox::down-arrow {
            image: url("$arrow_path");
            width: 11px;
            height: 7px;
        }
        QComboBox QAbstractItemView {
            background: $panel;
            color: $fg;
            border: 1px solid $border;
            outline: 0;
            selection-background-color: $accent_soft;
            selection-color: $fg;
        }
        QComboBox QAbstractItemView::item { padding: 7px 8px; }

        QLabel#preview {
            background: #ffffff;
            color: #767676;
            border: 1px solid $border;
            font-size: 13px;
        }
    """).substitute(
        bg=hx(bg), fg=hx(fg), panel=hx(panel), surface=hx(surface),
        hover=hx(hover), border=hx(border), border_strong=hx(border_strong),
        muted=hx(muted), disabled=hx(disabled), accent=hx(accent),
        accent_soft=hx(accent_soft), accent_hover=hx(accent_hover),
        accent_fg=hx(accent_fg), accent_text=hx(accent_text),
        success=hx(success), danger=hx(danger), warning=hx(warning),
        selection=hx(_parse_color(raw["selection"], "#504945")),
        arrow_path=str(arrow_path), r=r, rs=rs,
    )
    return qss, palette


# --------------------------------------------------------------------------- печать

class PrintWorker(QThread):
    progress = Signal(int, int, str)
    succeeded = Signal(int)
    failed = Signal(str)

    def __init__(
        self,
        jobs: list[tuple[str, str, int]],
        *, mode: str, scale: float = 1.0, offset_mm: float = 0.0,
        offset_y_mm: float = 0.0, valign: str = "top", feed_lines: int,
        threshold: int = THRESHOLD, energy: int = ENERGY,
        address: str = DEFAULT_ADDRESS,
    ) -> None:
        super().__init__()
        self.jobs = jobs
        self.mode = mode
        self.scale = scale
        self.offset_mm = offset_mm
        self.offset_y_mm = offset_y_mm
        self.valign = valign
        self.feed_lines = feed_lines
        self.threshold = threshold
        self.energy = energy
        self.address = address

    def run(self) -> None:
        total = len(self.jobs)
        try:
            from mx11 import MX11Printer
            from mx_ble import GattTransport
        except ImportError as exc:
            self.failed.emit(f"Не установлена библиотека mx11: {exc}")
            return

        try:
            with tempfile.TemporaryDirectory(prefix="mxprint-job-") as tmp:
                out = Path(tmp) / "page.png"
                with MX11Printer(
                    address=self.address,
                    transport=GattTransport(self.address),
                    max_rows_warn=None,
                ) as printer:
                    for index, (name, png_path, rotation) in enumerate(self.jobs, start=1):
                        self.progress.emit(
                            index - 1, total,
                            f"Печать {index} из {total}: {name}",
                        )
                        img = prepare_page(
                            Path(png_path), mode=self.mode,
                            threshold=self.threshold, rotation=str(rotation),
                            scale=self.scale, offset_mm=self.offset_mm,
                            offset_y_mm=self.offset_y_mm, valign=self.valign,
                        )
                        img.save(out)
                        printer.print_image(
                            str(out), dither=False, threshold=128,
                            rotate=0, feed_lines=self.feed_lines,
                            energy=self.energy,
                        )
                        self.progress.emit(
                            index, total,
                            f"Готово {index} из {total}: {name}",
                        )
            self.succeeded.emit(total)
        except Exception as exc:  # noqa: BLE001 — показываем причину пользователю
            self.failed.emit(str(exc) or exc.__class__.__name__)


class ConnectionMonitor(QThread):
    """Держит живое BLE-соединение и сообщает, действительно ли MX11 на связи."""

    stateChanged = Signal(str, str)

    def __init__(self, address: str, parent=None) -> None:
        super().__init__(parent)
        self.address = address
        self._loop = None
        self._watch_task = None
        self._stop_event = None
        self._stopping = False
        self._client = None

    def run(self) -> None:
        import asyncio

        loop = asyncio.new_event_loop()
        self._loop = loop
        asyncio.set_event_loop(loop)
        try:
            loop.run_until_complete(self._watch())
        except asyncio.CancelledError:
            pass
        finally:
            try:
                pending = [t for t in asyncio.all_tasks(loop) if not t.done()]
                for task in pending:
                    task.cancel()
                if pending:
                    loop.run_until_complete(
                        asyncio.gather(*pending, return_exceptions=True)
                    )
                loop.run_until_complete(loop.shutdown_asyncgens())
            except Exception:
                pass
            self._client = None
            self._watch_task = None
            self._stop_event = None
            self._loop = None
            loop.close()

    async def _find_device(self):
        from mx_ble import _find_bluez_device

        device = await _find_bluez_device(self.address)
        if device is not None:
            return device
        # Устройство ещё не известно BlueZ — ищем по рекламе.
        from bleak import BleakScanner

        devices = await BleakScanner.discover(timeout=5.0)
        wanted = self.address.upper()
        for dev in devices:
            if dev.address.upper() == wanted:
                return dev
        return None

    async def _watch(self) -> None:
        import asyncio

        from bleak import BleakClient
        from mx11.transport import TX_CHARACTERISTIC_UUID

        loop = asyncio.get_running_loop()
        self._watch_task = asyncio.current_task()
        self._stop_event = asyncio.Event()
        if self._stopping:
            self._stop_event.set()

        self.stateChanged.emit("connecting", "Подключение к MX11…")
        disconnected = asyncio.Event()
        client = None

        def on_disconnected(_client) -> None:
            try:
                loop.call_soon_threadsafe(disconnected.set)
            except RuntimeError:
                pass

        try:
            device = await self._find_device()
            if device is None:
                raise RuntimeError("Принтер MX11 не найден в Bluetooth")
            client = BleakClient(
                device, timeout=10.0, disconnected_callback=on_disconnected
            )
            self._client = client
            await client.connect()
            if client.services.get_characteristic(
                TX_CHARACTERISTIC_UUID
            ) is None:
                raise RuntimeError("Устройство не похоже на MX11: нет сервиса печати")
            if self._stopping:
                return
            self.stateChanged.emit(
                "connected", f"MX11 подключён: {self.address}"
            )
            stop_task = asyncio.create_task(self._stop_event.wait())
            disc_task = asyncio.create_task(disconnected.wait())
            try:
                await asyncio.wait(
                    {stop_task, disc_task},
                    return_when=asyncio.FIRST_COMPLETED,
                )
            finally:
                for task in (stop_task, disc_task):
                    if not task.done():
                        task.cancel()
            if disc_task.done() and not self._stopping:
                self.stateChanged.emit(
                    "disconnected",
                    "Связь с MX11 потеряна. Включите принтер и нажмите сюда для повтора.",
                )
        except asyncio.CancelledError:
            pass
        except Exception as exc:  # noqa: BLE001
            if not self._stopping:
                self.stateChanged.emit(
                    "disconnected", str(exc) or exc.__class__.__name__
                )
        finally:
            if client is not None:
                try:
                    await asyncio.wait_for(client.disconnect(), timeout=2.0)
                except BaseException:
                    pass
            self._client = None

    def _cancel_on_loop(self) -> None:
        if self._stop_event is not None:
            self._stop_event.set()
        task = self._watch_task
        if task is not None and not task.done():
            task.cancel()

    def stop(self, timeout_ms: int = 3000) -> None:
        self._stopping = True
        loop = self._loop
        if loop is not None:
            try:
                loop.call_soon_threadsafe(self._cancel_on_loop)
            except RuntimeError:
                pass
        self.wait(timeout_ms)


def _friendly_print_error(detail: str) -> str:
    low = detail.lower()
    if any(k in low for k in (
        "bleak", "mx11", "connect", "device", "adapter", "gatt", "not found",
        "timeout", "bluetooth", "org.bluez",
    )):
        return (
            "Не удалось связаться с принтером MX11. Проверьте, что он включён, "
            "находится рядом и не подключён к телефону или другому компьютеру."
        )
    return "Печать не удалась."


# --------------------------------------------------------------------------- виджеты

class DropZone(QFrame):
    clicked = Signal()

    def mouseReleaseEvent(self, event) -> None:  # type: ignore[override]
        if event.button() == Qt.MouseButton.LeftButton and self.isEnabled():
            self.clicked.emit()
        super().mouseReleaseEvent(event)


class Stepper(QWidget):
    """Числовое поле с явными кнопками «−» и «+» (работает и набор с клавиатуры)."""

    valueChanged = Signal(float)

    def __init__(
        self,
        minimum: float,
        maximum: float,
        step: float,
        decimals: int,
        suffix: str = "",
        parent: QWidget | None = None,
    ) -> None:
        super().__init__(parent)
        layout = QHBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(4)

        self.minus_button = QPushButton("−")
        self.minus_button.setObjectName("stepBtn")
        self.minus_button.setAutoRepeat(True)
        self.minus_button.setToolTip("Уменьшить")

        self.spin = QDoubleSpinBox()
        self.spin.setButtonSymbols(QAbstractSpinBox.ButtonSymbols.NoButtons)
        self.spin.setDecimals(decimals)
        self.spin.setRange(minimum, maximum)
        self.spin.setSingleStep(step)
        self.spin.setSuffix(suffix)
        self.spin.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        self.spin.setFixedWidth(92)

        self.plus_button = QPushButton("+")
        self.plus_button.setObjectName("stepBtn")
        self.plus_button.setAutoRepeat(True)
        self.plus_button.setToolTip("Увеличить")

        layout.addWidget(self.minus_button)
        layout.addWidget(self.spin)
        layout.addWidget(self.plus_button)

        self.minus_button.clicked.connect(lambda: self.spin.stepBy(-1))
        self.plus_button.clicked.connect(lambda: self.spin.stepBy(1))
        self.spin.valueChanged.connect(self.valueChanged.emit)

    def value(self) -> float:
        return self.spin.value()

    def setValue(self, value: float) -> None:
        self.spin.setValue(value)

    def setToolTip(self, text: str) -> None:
        super().setToolTip(text)
        self.spin.setToolTip(text)


class MainWindow(QMainWindow):
    def __init__(self, initial_pdfs: list[Path] | None = None) -> None:
        super().__init__()
        self.setWindowTitle("MX Print — термопринтер")
        self.setAcceptDrops(True)
        self.resize(980, 780)
        self.setMinimumSize(920, 740)

        self.pages: list[PageItem] = []
        self.tmpdir = Path(tempfile.mkdtemp(prefix="mxprint-"))
        self._printing = False
        self._worker: PrintWorker | None = None
        self._monitor: ConnectionMonitor | None = None
        self._closed = False
        self._conn_state = "connecting"
        self.last_dir = str(BASE_DIR)
        self._theme_dirs: list[str] = []
        self._theme_files: list[str] = []
        self._loading_settings = True

        self._build_ui()
        self._load_settings()
        self._loading_settings = False
        self._update_controls()
        self._setup_theme_watch()
        self._apply_theme()
        self._refresh_preview()
        self._set_status("Добавьте PDF — здесь появится предпросмотр.", "normal")

        if initial_pdfs:
            QTimer.singleShot(0, lambda: self.add_pdfs(initial_pdfs))
        if os.environ.get("MXPRINT_NO_CONNECT"):
            self._set_connection_state(
                "disconnected", "Автопроверка подключения отключена."
            )
        else:
            QTimer.singleShot(150, self._start_connection_monitor)

    # ---- сборка окна

    def _build_ui(self) -> None:
        root = QWidget()
        root.setObjectName("root")
        self.setCentralWidget(root)

        outer = QVBoxLayout(root)
        outer.setContentsMargins(24, 20, 24, 18)
        outer.setSpacing(16)

        header = QHBoxLayout()
        header.setSpacing(12)
        titles = QVBoxLayout()
        titles.setSpacing(2)
        title = QLabel("MX Print")
        title.setObjectName("title")
        subtitle = QLabel("Печать PDF на термопринтере MX11 · 203 dpi")
        subtitle.setObjectName("subtitle")
        titles.addWidget(title)
        titles.addWidget(subtitle)
        header.addLayout(titles)
        header.addStretch(1)
        self.conn_button = QPushButton("● Проверяю…")
        self.conn_button.setObjectName("connPill")
        self.conn_button.setCursor(Qt.CursorShape.PointingHandCursor)
        self.conn_button.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.conn_button.clicked.connect(self._on_connection_clicked)
        header.addWidget(self.conn_button, 0, Qt.AlignmentFlag.AlignVCenter)
        outer.addLayout(header)

        main = QHBoxLayout()
        main.setSpacing(20)

        # ---- левая колонка
        left = QVBoxLayout()
        left.setSpacing(12)

        self.dropzone = DropZone()
        self.dropzone.setObjectName("dropzone")
        self.dropzone.setCursor(Qt.CursorShape.PointingHandCursor)
        self.dropzone.setMinimumHeight(122)
        self.dropzone.clicked.connect(self.open_dialog)
        drop_layout = QVBoxLayout(self.dropzone)
        drop_layout.setContentsMargins(16, 12, 16, 12)
        drop_layout.setSpacing(5)
        drop_layout.addStretch(1)
        drop_title = QLabel("Перетащите PDF сюда")
        drop_title.setObjectName("dropTitle")
        drop_title.setAlignment(Qt.AlignmentFlag.AlignCenter)
        drop_hint = QLabel("или выберите файлы на диске — можно сразу несколько")
        drop_hint.setObjectName("dropHint")
        drop_hint.setAlignment(Qt.AlignmentFlag.AlignCenter)
        drop_hint.setWordWrap(True)
        self.open_button = QPushButton("Выбрать PDF")
        self.open_button.setCursor(Qt.CursorShape.PointingHandCursor)
        self.open_button.clicked.connect(self.open_dialog)
        drop_layout.addWidget(drop_title)
        drop_layout.addWidget(drop_hint)
        drop_layout.addSpacing(4)
        drop_layout.addWidget(self.open_button, 0, Qt.AlignmentFlag.AlignHCenter)
        drop_layout.addStretch(1)
        left.addWidget(self.dropzone)

        queue_header = QHBoxLayout()
        queue_header.setSpacing(4)
        queue_title = QLabel("Очередь печати")
        queue_title.setObjectName("section")
        queue_header.addWidget(queue_title)
        queue_header.addStretch(1)
        self.rotate_ccw_button = QPushButton("↺ 90°")
        self.rotate_ccw_button.setObjectName("ghost")
        self.rotate_ccw_button.setToolTip(
            "Повернуть выбранную страницу на 90° против часовой стрелки\n"
            "(поворот только ручной, по умолчанию страницы не поворачиваются)"
        )
        self.rotate_ccw_button.clicked.connect(lambda: self.rotate_selected(90))
        self.rotate_cw_button = QPushButton("↻ 90°")
        self.rotate_cw_button.setObjectName("ghost")
        self.rotate_cw_button.setToolTip(
            "Повернуть выбранную страницу на 90° по часовой стрелке"
        )
        self.rotate_cw_button.clicked.connect(lambda: self.rotate_selected(-90))
        queue_header.addWidget(self.rotate_ccw_button)
        queue_header.addWidget(self.rotate_cw_button)
        self.remove_button = QPushButton("Удалить")
        self.remove_button.setObjectName("ghost")
        self.remove_button.setToolTip("Удалить выбранную страницу (Delete)")
        self.remove_button.clicked.connect(self.remove_selected)
        self.clear_button = QPushButton("Очистить")
        self.clear_button.setObjectName("ghost")
        self.clear_button.clicked.connect(self.clear_pages)
        queue_header.addWidget(self.remove_button)
        queue_header.addWidget(self.clear_button)
        left.addLayout(queue_header)

        self.list_widget = QListWidget()
        self.list_widget.setAcceptDrops(False)
        self.list_widget.setMinimumHeight(118)
        self.list_widget.setSelectionMode(
            QListWidget.SelectionMode.SingleSelection
        )
        self.list_widget.setSizePolicy(
            QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding
        )
        self.list_widget.currentRowChanged.connect(self._on_selection_changed)
        left.addWidget(self.list_widget, 1)
        delete_shortcut = QShortcut(QKeySequence(Qt.Key.Key_Delete), self.list_widget)
        delete_shortcut.setContext(Qt.ShortcutContext.WidgetShortcut)
        delete_shortcut.activated.connect(self.remove_selected)

        self.settings_card = QFrame()
        self.settings_card.setObjectName("card")
        grid = QGridLayout(self.settings_card)
        grid.setContentsMargins(14, 12, 14, 12)
        grid.setHorizontalSpacing(12)
        grid.setVerticalSpacing(8)
        grid.setColumnStretch(1, 1)

        profile_label = QLabel("Профиль")
        profile_label.setObjectName("fieldLabel")
        profile_row = QHBoxLayout()
        profile_row.setContentsMargins(0, 0, 0, 0)
        profile_row.setSpacing(6)
        self.profile_combo = QComboBox()
        self.profile_combo.setToolTip(
            "Сохранённый набор настроек для типа этикеток: масштаб, сдвиги и подача.\n"
            "Переключайте профили, чтобы быстро менять параметры печати."
        )
        self.profile_combo.currentIndexChanged.connect(self._on_profile_selected)
        self.new_profile_button = QPushButton("Новый")
        self.new_profile_button.setObjectName("ghost")
        self.new_profile_button.setToolTip(
            "Создать новый профиль из текущих настроек"
        )
        self.new_profile_button.clicked.connect(self._new_profile)
        self.delete_profile_button = QPushButton("−")
        self.delete_profile_button.setObjectName("ghost")
        self.delete_profile_button.setFixedWidth(32)
        self.delete_profile_button.setToolTip("Удалить выбранный профиль")
        self.delete_profile_button.clicked.connect(self._delete_profile)
        profile_row.addWidget(self.profile_combo, 1)
        profile_row.addWidget(self.new_profile_button)
        profile_row.addWidget(self.delete_profile_button)
        profile_widget = QWidget()
        profile_widget.setLayout(profile_row)
        grid.addWidget(profile_label, 0, 0)
        grid.addWidget(profile_widget, 0, 1)

        scale_label = QLabel("Масштаб")
        scale_label.setObjectName("fieldLabel")
        self.scale_spin = Stepper(
            MIN_SCALE_PCT, MAX_SCALE_PCT, 1.0, 0, " %"
        )
        self.scale_spin.setValue(DEFAULT_SCALE_PCT)
        self.scale_spin.setToolTip(
            "Масштаб страницы в процентах (по умолчанию 95 %).\n"
            "Меньше — компактнее и с запасом на зазор бумаги у термоголовки."
        )
        self.scale_spin.valueChanged.connect(self._on_settings_changed)
        grid.addWidget(scale_label, 1, 0)
        grid.addWidget(self.scale_spin, 1, 1)

        offset_label = QLabel("Сдвиг по горизонтали")
        offset_label.setObjectName("fieldLabel")
        self.offset_spin = Stepper(-MAX_SHIFT_MM, MAX_SHIFT_MM, 0.5, 1, " мм")
        self.offset_spin.setValue(0.0)
        self.offset_spin.setToolTip(
            "Сдвиг макета влево/вправо: + вправо, − влево."
        )
        self.offset_spin.valueChanged.connect(self._on_settings_changed)
        grid.addWidget(offset_label, 2, 0)
        grid.addWidget(self.offset_spin, 2, 1)

        offset_y_label = QLabel("Сдвиг по вертикали")
        offset_y_label.setObjectName("fieldLabel")
        self.offset_y_spin = Stepper(-MAX_SHIFT_MM, MAX_SHIFT_MM, 0.5, 1, " мм")
        self.offset_y_spin.setValue(0.0)
        self.offset_y_spin.setToolTip(
            "Сдвиг макета вверх/вниз: + вниз, − вверх.\n"
            "Можно подвинуть отпечаток от края рулона."
        )
        self.offset_y_spin.valueChanged.connect(self._on_settings_changed)
        grid.addWidget(offset_y_label, 3, 0)
        grid.addWidget(self.offset_y_spin, 3, 1)

        feed_label = QLabel("Подача после печати")
        feed_label.setObjectName("fieldLabel")
        self.feed_spin = Stepper(0.0, 30.0, 0.5, 1, " мм")
        self.feed_spin.setValue(DEFAULT_FEED_MM)
        self.feed_spin.setToolTip(
            "Сколько пустой бумаги протянуть после страницы.\n"
            "7,5 мм (60 строк) выводят отпечаток целиком + 5 мм запаса на отрыв."
        )
        self.feed_spin.valueChanged.connect(self._on_settings_changed)
        grid.addWidget(feed_label, 4, 0)
        grid.addWidget(self.feed_spin, 4, 1)

        save_row = QHBoxLayout()
        save_row.setSpacing(8)
        self.settings_hint = QLabel("Изменения сохраняются в профиль")
        self.settings_hint.setObjectName("hint")
        self.save_button = QPushButton("Сохранить")
        self.save_button.setObjectName("ghost")
        self.save_button.setToolTip(
            "Сохранить текущие параметры в выбранный профиль"
        )
        self.save_button.clicked.connect(self._on_save_clicked)
        save_row.addWidget(self.settings_hint, 1)
        save_row.addWidget(self.save_button)
        grid.addLayout(save_row, 5, 0, 1, 2)

        left.addWidget(self.settings_card)

        self.print_button = QPushButton("Печать")
        self.print_button.setObjectName("primary")
        self.print_button.setMinimumHeight(46)
        self.print_button.setCursor(Qt.CursorShape.PointingHandCursor)
        self.print_button.setToolTip("Отправить очередь на принтер MX11 (Ctrl+P)")
        self.print_button.clicked.connect(self.start_print)
        left.addWidget(self.print_button)

        self.status_label = QLabel("")
        self.status_label.setObjectName("status")
        self.status_label.setWordWrap(True)
        self.status_label.setMinimumHeight(32)
        self.status_label.setAlignment(
            Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignTop
        )
        left.addWidget(self.status_label)

        main.addLayout(left, 1)

        # ---- правая колонка
        right = QVBoxLayout()
        right.setSpacing(8)
        preview_header = QHBoxLayout()
        preview_title = QLabel("Предпросмотр")
        preview_title.setObjectName("section")
        self.preview_info = QLabel("как ляжет на бумагу")
        self.preview_info.setObjectName("hint")
        preview_header.addWidget(preview_title)
        preview_header.addStretch(1)
        preview_header.addWidget(self.preview_info)
        right.addLayout(preview_header)

        self.preview_card = QFrame()
        self.preview_card.setObjectName("card")
        preview_layout = QVBoxLayout(self.preview_card)
        preview_layout.setContentsMargins(18, 18, 18, 18)
        preview_layout.setSpacing(0)
        self.preview = QLabel("Добавьте PDF\nдля предпросмотра")
        self.preview.setObjectName("preview")
        self.preview.setFixedSize(MAX_PREVIEW_W + 2, MAX_PREVIEW_H + 2)
        self.preview.setAlignment(Qt.AlignmentFlag.AlignCenter)
        preview_layout.addWidget(self.preview, 0, Qt.AlignmentFlag.AlignCenter)
        right.addWidget(self.preview_card, 0, Qt.AlignmentFlag.AlignHCenter)
        right.addStretch(1)
        main.addLayout(right, 0)

        outer.addLayout(main, 1)

        QShortcut(QKeySequence.StandardKey.Open, self, activated=self.open_dialog)
        QShortcut(QKeySequence("Ctrl+P"), self, activated=self.start_print)

    # ---- тема

    def _setup_theme_watch(self) -> None:
        self._theme_watcher = QFileSystemWatcher(self)
        self._theme_watcher.fileChanged.connect(self._on_theme_paths_changed)
        self._theme_watcher.directoryChanged.connect(self._on_theme_paths_changed)
        self._arm_theme_watch()

    def _arm_theme_watch(self) -> None:
        for path in self._theme_files:
            if path in self._theme_watcher.files():
                self._theme_watcher.removePath(path)
        for path in self._theme_dirs:
            if path in self._theme_watcher.directories():
                self._theme_watcher.removePath(path)
        self._theme_files = []
        self._theme_dirs = []
        paths = [COLORS_PATH, COLORS_PATH.resolve()]
        for path in paths:
            if path.is_file() and str(path) not in self._theme_files:
                if self._theme_watcher.addPath(str(path)):
                    self._theme_files.append(str(path))
        for parent in {COLORS_PATH.parent, COLORS_PATH.resolve().parent}:
            if parent.is_dir() and str(parent) not in self._theme_dirs:
                if self._theme_watcher.addPath(str(parent)):
                    self._theme_dirs.append(str(parent))

    def _on_theme_paths_changed(self, _path: str) -> None:
        self._apply_theme()
        self._arm_theme_watch()

    def _apply_theme(self) -> None:
        qss, palette = build_theme()
        self.setPalette(palette)
        self.setStyleSheet(qss)

    # ---- добавление и очередь

    def open_dialog(self) -> None:
        if self._printing:
            return
        files, _ = QFileDialog.getOpenFileNames(
            self, "Выбрать PDF", self.last_dir, "PDF-файлы (*.pdf)",
        )
        if files:
            self.add_pdfs([Path(f) for f in files])

    @staticmethod
    def _page_rotation_key(pdf: Path, page: int) -> str:
        return f"{pdf.name}#{page}"

    @staticmethod
    def _valid_angle(value: object, default: int = 0) -> int:
        try:
            angle = int(round(float(value))) % 360
        except (TypeError, ValueError):
            return default
        return angle if angle in (0, 90, 180, 270) else default

    def _rotation_for_page(self, pdf: Path, page: int) -> int:
        profile = self.profiles.get(self.current_profile_name, {})
        rotations = profile.get("rotations")
        key = self._page_rotation_key(pdf, page)
        if isinstance(rotations, dict) and key in rotations:
            return self._valid_angle(rotations[key])
        return self._valid_angle(profile.get("rotation", 0))

    def add_pdfs(self, paths: list[Path], *, quiet: bool = False) -> None:
        if self._printing:
            return
        pdfs = [p for p in paths if p.is_file() and p.suffix.lower() == ".pdf"]
        if not pdfs:
            if not quiet:
                self._set_status("PDF-файлы не выбраны.", "normal")
            return

        QApplication.setOverrideCursor(Qt.CursorShape.WaitCursor)
        first_new = len(self.pages)
        errors: list[str] = []
        added_pages = 0
        try:
            for pdf in pdfs:
                try:
                    total = page_count(pdf)
                    for page in range(1, total + 1):
                        png = render_page(pdf, page, self.tmpdir)
                        self.pages.append(PageItem(
                            pdf.resolve(), page, png,
                            rotation=self._rotation_for_page(pdf, page),
                        ))
                        added_pages += 1
                except Exception as exc:  # noqa: BLE001
                    errors.append(f"{pdf.name}: {exc}")
        finally:
            QApplication.restoreOverrideCursor()

        if added_pages:
            self.last_dir = str(pdfs[0].parent)
            self._rebuild_list(select_row=first_new)
            self._set_status(
                f"Добавлено страниц: {added_pages}. Проверьте предпросмотр и нажмите «Печать».",
                "normal",
            )
        if errors:
            box = QMessageBox(self)
            box.setIcon(QMessageBox.Icon.Warning)
            box.setWindowTitle("Не удалось открыть PDF")
            box.setText("Некоторые файлы не удалось подготовить к печати.")
            box.setDetailedText("\n".join(errors))
            box.exec()

    def _rebuild_list(self, select_row: int | None = None) -> None:
        self.list_widget.blockSignals(True)
        self.list_widget.clear()
        for item in self.pages:
            row = QListWidgetItem(item.title)
            row.setToolTip(str(item.pdf))
            row.setSizeHint(QSize(0, 40))
            self.list_widget.addItem(row)
        self.list_widget.blockSignals(False)

        if self.pages:
            row = select_row if select_row is not None else 0
            row = max(0, min(row, len(self.pages) - 1))
            self.list_widget.setCurrentRow(row)
        else:
            self.list_widget.setCurrentRow(-1)
        self._on_selection_changed(self.list_widget.currentRow())
        self._update_controls()

    def rotate_selected(self, delta: int) -> None:
        if self._printing:
            return
        row = self.list_widget.currentRow()
        if not 0 <= row < len(self.pages):
            return
        item = self.pages[row]
        item.rotation = (item.rotation + delta) % 360
        # Поворот запоминается в профиле: и как общий угол, и для этого PDF.
        profile = self.profiles.setdefault(self.current_profile_name, {})
        profile["rotation"] = item.rotation
        rotations = profile.get("rotations")
        if not isinstance(rotations, dict):
            rotations = {}
            profile["rotations"] = rotations
        rotations[self._page_rotation_key(item.pdf, item.page)] = item.rotation
        self._save_settings()
        self._rebuild_list(select_row=row)
        self._set_status(
            f"Поворот {item.rotation}° сохранён в профиль "
            f"«{self.current_profile_name}».",
            "normal",
        )

    def remove_selected(self) -> None:
        if self._printing:
            return
        row = self.list_widget.currentRow()
        if not 0 <= row < len(self.pages):
            return
        del self.pages[row]
        self._rebuild_list(select_row=min(row, len(self.pages) - 1))
        if self.pages:
            self._set_status("Страница удалена из очереди.", "normal")
        else:
            self._set_status("Очередь пуста. Добавьте PDF для печати.", "normal")

    def clear_pages(self) -> None:
        if self._printing or not self.pages:
            return
        self.pages.clear()
        self._rebuild_list(select_row=-1)
        self._set_status("Очередь очищена. Добавьте PDF для печати.", "normal")

    def _on_selection_changed(self, _row: int) -> None:
        self._refresh_preview()
        self._update_controls()

    # ---- настройки и предпросмотр

    def _current_profile_values(self) -> dict:
        return {
            "scale_pct": int(round(self.scale_spin.value())),
            "offset_x_mm": round(self.offset_spin.value(), 2),
            "offset_y_mm": round(self.offset_y_spin.value(), 2),
            "feed_mm": round(self.feed_spin.value(), 2),
        }

    def _normalize_profile(self, raw: object) -> dict:
        data = raw if isinstance(raw, dict) else {}

        def num(key: str, default: float, lo: float, hi: float) -> float:
            try:
                return max(lo, min(hi, float(data.get(key, default))))
            except (TypeError, ValueError):
                return default

        rotations: dict[str, int] = {}
        raw_rotations = data.get("rotations")
        if isinstance(raw_rotations, dict):
            for key, value in raw_rotations.items():
                key_text = str(key).strip()
                if key_text:
                    rotations[key_text] = self._valid_angle(value)

        return {
            "scale_pct": int(round(num(
                "scale_pct", DEFAULT_SCALE_PCT, MIN_SCALE_PCT, MAX_SCALE_PCT
            ))),
            "offset_x_mm": round(num(
                "offset_x_mm", 0.0, -MAX_SHIFT_MM, MAX_SHIFT_MM
            ), 2),
            "offset_y_mm": round(num(
                "offset_y_mm", 0.0, -MAX_SHIFT_MM, MAX_SHIFT_MM
            ), 2),
            "feed_mm": round(num("feed_mm", DEFAULT_FEED_MM, 0.0, 30.0), 2),
            "rotation": self._valid_angle(data.get("rotation", 0)),
            "rotations": rotations,
        }

    def _apply_profile_values(self, values: dict) -> None:
        previous = self._loading_settings
        self._loading_settings = True
        try:
            self.scale_spin.setValue(values["scale_pct"])
            self.offset_spin.setValue(values["offset_x_mm"])
            self.offset_y_spin.setValue(values["offset_y_mm"])
            self.feed_spin.setValue(values["feed_mm"])
        finally:
            self._loading_settings = previous

        # Применяем сохранённые в профиле повороты к страницам очереди.
        default_rotation = self._valid_angle(values.get("rotation", 0))
        rotations = values.get("rotations")
        if not isinstance(rotations, dict):
            rotations = {}
        rotations_changed = False
        for item in self.pages:
            key = self._page_rotation_key(item.pdf, item.page)
            new_rotation = self._valid_angle(
                rotations.get(key, default_rotation)
            )
            if item.rotation != new_rotation:
                item.rotation = new_rotation
                rotations_changed = True

        if rotations_changed:
            row = self.list_widget.currentRow()
            self._rebuild_list(select_row=row if row >= 0 else 0)
        else:
            self._refresh_preview()

    def _populate_profile_combo(self, select_name: str) -> None:
        self.profile_combo.blockSignals(True)
        try:
            self.profile_combo.clear()
            for name in self.profiles:
                self.profile_combo.addItem(name, name)
            index = self.profile_combo.findData(select_name)
            if index < 0 and self.profile_combo.count():
                index = 0
            self.profile_combo.setCurrentIndex(index)
        finally:
            self.profile_combo.blockSignals(False)

    def _on_settings_changed(self, *_args) -> None:
        if self._loading_settings:
            return
        name = str(self.profile_combo.currentData() or self.current_profile_name)
        if name in self.profiles:
            self.profiles[name].update(self._current_profile_values())
            self._save_settings()
        self._refresh_preview()

    def _on_save_clicked(self) -> None:
        if self._save_settings():
            self._set_status(
                f"Профиль «{self.current_profile_name}» сохранён.", "success"
            )

    def _on_profile_selected(self, _index: int) -> None:
        if self._loading_settings:
            return
        name = self.profile_combo.currentData()
        if not name or name not in self.profiles:
            return
        name = str(name)
        if name == self.current_profile_name:
            return
        self.current_profile_name = name
        self._apply_profile_values(self.profiles[name])
        self._save_settings()
        self._set_status(f"Выбран профиль «{name}».", "normal")

    def _new_profile(self) -> None:
        if self._printing:
            return
        suggested = f"Профиль {len(self.profiles) + 1}"
        name, ok = QInputDialog.getText(
            self, "Новый профиль", "Название профиля:", text=suggested
        )
        if not ok:
            return
        name = name.strip()
        if not name:
            return
        if name in self.profiles:
            QMessageBox.warning(
                self, "Профиль уже есть",
                f"Профиль «{name}» уже существует. Введите другое название.",
            )
            return
        values = self._current_profile_values()
        values["rotations"] = {
            self._page_rotation_key(item.pdf, item.page): item.rotation
            for item in self.pages
        }
        row = self.list_widget.currentRow()
        if 0 <= row < len(self.pages):
            values["rotation"] = self.pages[row].rotation
        else:
            current = self.profiles.get(self.current_profile_name, {})
            values["rotation"] = self._valid_angle(current.get("rotation", 0))
        self.profiles[name] = values
        self.current_profile_name = name
        self._populate_profile_combo(name)
        self._save_settings()
        self._update_controls()
        self._set_status(
            f"Создан профиль «{name}». Меняйте настройки — они сохранятся в него.",
            "success",
        )

    def _delete_profile(self) -> None:
        if self._printing:
            return
        name = self.current_profile_name
        if len(self.profiles) <= 1:
            QMessageBox.information(
                self, "Нельзя удалить профиль",
                "Это единственный профиль — его нужно оставить.",
            )
            return
        answer = QMessageBox.question(
            self, "Удалить профиль",
            f"Удалить профиль «{name}»?",
            QMessageBox.StandardButton.Yes | QMessageBox.StandardButton.No,
            QMessageBox.StandardButton.No,
        )
        if answer != QMessageBox.StandardButton.Yes:
            return
        self.profiles.pop(name, None)
        next_name = next(iter(self.profiles))
        self._loading_settings = True
        try:
            self.current_profile_name = next_name
            self._populate_profile_combo(next_name)
            self._apply_profile_values(self.profiles[next_name])
        finally:
            self._loading_settings = False
        self._save_settings()
        self._update_controls()
        self._set_status(
            f"Профиль «{name}» удалён. Выбран «{next_name}».", "normal"
        )

    def _load_settings(self) -> None:
        profiles: dict[str, dict] = {}
        selected = DEFAULT_PROFILE_NAME
        if PROFILES_PATH.is_file():
            try:
                raw = json.loads(PROFILES_PATH.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                raw = {}
            raw_profiles = raw.get("profiles") if isinstance(raw, dict) else None
            if isinstance(raw_profiles, dict):
                for name, values in raw_profiles.items():
                    key = str(name).strip()
                    if key:
                        profiles[key] = self._normalize_profile(values)
                raw_selected = raw.get("selected")
                if isinstance(raw_selected, str) and raw_selected in profiles:
                    selected = raw_selected

        if not profiles:
            # Первый запуск: переносим старые настройки из settings.json в профиль.
            legacy: object = {}
            try:
                legacy = json.loads(SETTINGS_PATH.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                pass
            profiles[DEFAULT_PROFILE_NAME] = self._normalize_profile(legacy)
            selected = DEFAULT_PROFILE_NAME

        self.profiles = profiles
        if selected not in profiles:
            selected = next(iter(profiles))
        self.current_profile_name = selected
        self._populate_profile_combo(selected)
        self._apply_profile_values(profiles[selected])

    def _save_settings(self) -> bool:
        if getattr(self, "_loading_settings", True):
            return False
        name = str(self.profile_combo.currentData() or self.current_profile_name)
        if name in self.profiles:
            profile = self.profiles[name]
            profile.update(self._current_profile_values())
            profile.setdefault("rotation", 0)
            profile.setdefault("rotations", {})
            self.current_profile_name = name
        data = {
            "selected": self.current_profile_name,
            "profiles": self.profiles,
        }
        try:
            PROFILES_PATH.parent.mkdir(parents=True, exist_ok=True)
            tmp = PROFILES_PATH.with_suffix(".tmp")
            tmp.write_text(
                json.dumps(data, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
            tmp.replace(PROFILES_PATH)
            return True
        except OSError as exc:
            self._set_status(f"Не удалось сохранить профиль: {exc}", "error")
            return False

    def _refresh_preview(self) -> None:
        row = self.list_widget.currentRow()
        if not 0 <= row < len(self.pages):
            self.preview.clear()
            self.preview.setText("Добавьте PDF\nдля предпросмотра")
            self.preview_info.setText("как ляжет на бумагу")
            return

        item = self.pages[row]
        scale = self.scale_spin.value() / 100.0
        try:
            img = prepare_page(
                item.png, mode="full", threshold=THRESHOLD,
                rotation=str(item.rotation), scale=scale,
                offset_mm=self.offset_spin.value(),
                offset_y_mm=self.offset_y_spin.value(),
            )
        except Exception as exc:  # noqa: BLE001
            self.preview.clear()
            self.preview.setText("Не удалось\nподготовить страницу")
            self._set_status(f"Ошибка подготовки: {exc}", "error")
            return

        pix = _pil_to_pixmap(img)
        k = min(
            MAX_PREVIEW_W / pix.width(),
            MAX_PREVIEW_H / pix.height(),
            1.0,
        )
        if k < 0.999:
            pix = pix.scaled(
                max(1, round(pix.width() * k)),
                max(1, round(pix.height() * k)),
                Qt.AspectRatioMode.KeepAspectRatio,
                Qt.TransformationMode.SmoothTransformation,
            )
        self.preview.setPixmap(pix)
        pct = round(scale * 100)
        angle = f" · поворот {item.rotation}°" if item.rotation else ""
        length_mm = img.height / DOTS_PER_MM
        self.preview_info.setText(
            f"ширина головки 48 мм · {length_mm:.0f} мм длиной · {pct} %{angle}"
        )

    def _update_controls(self) -> None:
        has_pages = bool(self.pages)
        has_selection = has_pages and self.list_widget.currentRow() >= 0
        busy = self._printing

        self.print_button.setEnabled(has_pages and not busy)
        self.print_button.setText(
            f"Печать ({len(self.pages)})" if has_pages else "Печать"
        )
        self.list_widget.setEnabled(not busy)
        self.dropzone.setEnabled(not busy)
        self.open_button.setEnabled(not busy)
        self.rotate_ccw_button.setEnabled(has_selection and not busy)
        self.rotate_cw_button.setEnabled(has_selection and not busy)
        self.remove_button.setEnabled(has_selection and not busy)
        self.clear_button.setEnabled(has_pages and not busy)
        for widget in (
            self.profile_combo, self.scale_spin, self.offset_spin,
            self.offset_y_spin, self.feed_spin, self.save_button,
        ):
            widget.setEnabled(not busy)
        self.new_profile_button.setEnabled(not busy)
        self.delete_profile_button.setEnabled(
            not busy and len(self.profiles) > 1
        )

    def _set_status(self, text: str, tone: str) -> None:
        self.status_label.setText(text)
        self.status_label.setProperty("tone", tone)
        self.status_label.style().unpolish(self.status_label)
        self.status_label.style().polish(self.status_label)

    # ---- индикатор подключения

    def _set_connection_state(self, state: str, detail: str = "") -> None:
        self._conn_state = state
        labels = {
            "connected": "● Подключено",
            "connecting": "● Подключение…",
            "printing": "● Печать…",
            "disconnected": "● Не подключено",
        }
        texts = {
            "connected": "MX11 на связи — можно печатать.",
            "connecting": "Ищу MX11 по Bluetooth и проверяю соединение…",
            "printing": "Идёт печать. Индикатор обновится после завершения.",
            "disconnected": "MX11 не на связи. Включите принтер и нажмите сюда.",
        }
        self.conn_button.setText(labels.get(state, "● Не подключено"))
        self.conn_button.setProperty("state", state)
        self.conn_button.style().unpolish(self.conn_button)
        self.conn_button.style().polish(self.conn_button)
        tip = detail or texts.get(state, "")
        if detail and state == "connected":
            tip = f"{tip}\n{texts['connected']}"
        self.conn_button.setToolTip(
            f"{tip}\nАдрес: {DEFAULT_ADDRESS}\nНажмите, чтобы проверить заново."
        )

    def _on_connection_state(self, state: str, detail: str) -> None:
        # Старый монитор мог прислать сигнал после замены — не путаем индикатор.
        if self._printing and state == "disconnected":
            return
        if self.sender() is not None and self.sender() is not self._monitor:
            return
        self._set_connection_state(state, detail)

    def _stop_connection_monitor(self) -> None:
        monitor = self._monitor
        self._monitor = None
        if monitor is not None:
            try:
                monitor.stateChanged.disconnect(self._on_connection_state)
            except (RuntimeError, TypeError):
                pass
            monitor.stop()

    def _start_connection_monitor(self) -> None:
        if self._closed or self._printing or os.environ.get("MXPRINT_NO_CONNECT"):
            return
        if self._monitor is not None and self._monitor.isRunning():
            return
        self._stop_connection_monitor()
        self._set_connection_state("connecting")
        monitor = ConnectionMonitor(DEFAULT_ADDRESS, self)
        monitor.stateChanged.connect(self._on_connection_state)
        self._monitor = monitor
        monitor.start()

    def _on_connection_clicked(self) -> None:
        if self._printing:
            return
        self._stop_connection_monitor()
        self._set_connection_state("connecting")
        QTimer.singleShot(0, self._start_connection_monitor)

    # ---- печать

    def start_print(self) -> None:
        if self._printing or not self.pages:
            return
        if self._worker is not None and not self._worker.isRunning():
            self._worker.deleteLater()
            self._worker = None

        # Освобождаем BLE-канал: монитор отключается, печать сама откроет GATT.
        self._stop_connection_monitor()
        self._set_connection_state("printing")

        jobs = [
            (item.title, str(item.png), item.rotation) for item in self.pages
        ]
        feed_lines = round(self.feed_spin.value() * DOTS_PER_MM)
        self._printing = True
        self._update_controls()
        self._set_status("Подключаюсь к принтеру MX11…", "busy")

        worker = PrintWorker(
            jobs,
            mode="full",
            scale=self.scale_spin.value() / 100.0,
            offset_mm=self.offset_spin.value(),
            offset_y_mm=self.offset_y_spin.value(),
            feed_lines=feed_lines,
            threshold=THRESHOLD,
            energy=ENERGY,
            address=DEFAULT_ADDRESS,
        )
        worker.progress.connect(self._on_print_progress)
        worker.succeeded.connect(self._on_print_succeeded)
        worker.failed.connect(self._on_print_failed)
        self._worker = worker
        worker.start()

    def _on_print_progress(self, _done: int, _total: int, text: str) -> None:
        self._set_status(text, "busy")

    def _on_print_succeeded(self, total: int) -> None:
        self._printing = False
        self._update_controls()
        self._set_status(
            f"Готово: отправлено на печать страниц — {total}.", "success"
        )
        QTimer.singleShot(350, self._start_connection_monitor)

    def _on_print_failed(self, detail: str) -> None:
        self._printing = False
        self._update_controls()
        self._set_status("Ошибка печати. Проверьте принтер и попробуйте ещё раз.", "error")
        QTimer.singleShot(350, self._start_connection_monitor)
        box = QMessageBox(self)
        box.setIcon(QMessageBox.Icon.Critical)
        box.setWindowTitle("Ошибка печати")
        box.setText(_friendly_print_error(detail))
        box.setInformativeText("Когда принтер будет готов, нажмите «Печать» ещё раз.")
        box.setDetailedText(detail)
        box.exec()

    # ---- drag & drop

    @staticmethod
    def _pdf_from_mime(mime) -> list[Path]:
        if not mime.hasUrls():
            return []
        paths: list[Path] = []
        for url in mime.urls():
            if url.isLocalFile():
                p = Path(url.toLocalFile())
                if p.suffix.lower() == ".pdf":
                    paths.append(p)
        return paths

    def dragEnterEvent(self, event: QDragEnterEvent) -> None:
        if not self._printing and self._pdf_from_mime(event.mimeData()):
            self._set_drag(True)
            event.acceptProposedAction()
        else:
            event.ignore()

    def dragMoveEvent(self, event) -> None:  # type: ignore[override]
        if not self._printing and self._pdf_from_mime(event.mimeData()):
            event.acceptProposedAction()

    def dragLeaveEvent(self, event) -> None:  # type: ignore[override]
        self._set_drag(False)
        super().dragLeaveEvent(event)

    def dropEvent(self, event: QDropEvent) -> None:
        self._set_drag(False)
        if self._printing:
            event.ignore()
            return
        paths = self._pdf_from_mime(event.mimeData())
        if paths:
            event.acceptProposedAction()
            self.add_pdfs(paths)
        else:
            event.ignore()

    def _set_drag(self, active: bool) -> None:
        self.dropzone.setProperty("drag", active)
        self.dropzone.style().unpolish(self.dropzone)
        self.dropzone.style().polish(self.dropzone)

    # ---- закрытие

    def _cleanup_temp(self) -> None:
        if not self._closed:
            self._closed = True
            shutil.rmtree(self.tmpdir, ignore_errors=True)

    def closeEvent(self, event) -> None:  # type: ignore[override]
        worker = self._worker
        if worker is not None and worker.isRunning():
            if self._printing:
                QMessageBox.information(
                    self, "Идёт печать",
                    "Дождитесь окончания печати — окно закроется после этого.",
                )
                event.ignore()
                return
            worker.wait(2000)
        self._stop_connection_monitor()
        self._monitor = None
        self._save_settings()
        self._cleanup_temp()
        event.accept()


def _pil_to_pixmap(img: Image.Image) -> QPixmap:
    gray = img.convert("L")
    w, h = gray.size
    buf = gray.tobytes()
    qimg = QImage(buf, w, h, w, QImage.Format.Format_Grayscale8).copy()
    return QPixmap.fromImage(qimg)


def main() -> int:
    args = sys.argv[1:]
    screenshot: str | None = None
    if "--screenshot" in args:
        i = args.index("--screenshot")
        if i + 1 < len(args):
            screenshot = args[i + 1]
            del args[i:i + 2]
    initial = [Path(a) for a in args if a.lower().endswith(".pdf")]

    app = QApplication(sys.argv)
    app.setStyle("Fusion")
    app.setApplicationName("mxprint")
    app.setApplicationDisplayName("MX Print")
    app.setDesktopFileName("mxprint")
    if ICON_PATH.is_file():
        app.setWindowIcon(QIcon(str(ICON_PATH)))

    window = MainWindow(initial_pdfs=initial)
    window.resize(980, 820)
    window.show()

    if screenshot:
        def snap() -> None:
            window.grab().save(screenshot)
            app.quit()
        QTimer.singleShot(800, snap)

    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
