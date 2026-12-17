#!/usr/bin/env python3
"""Печать PDF на термопринтере MX11 (BLE).

Два режима:
  * full  — страница масштабируется на всю ширину печатающей головки 48 мм
            (384 точки при 203 dpi = 8 точек/мм), длина — по пропорциям PDF;
  * label — страница вписывается в наклейку 40 x 58 мм (320 x 464 точки).

Поворот задаётся только вручную (0/90/180/270, по умолчанию 0). Масштаб по
умолчанию 95 %: запас на неизбежный зазор печатающей головки (2,5 мм).

Примеры:
    .venv/bin/python print_pdf.py ticket.pdf
    .venv/bin/python print_pdf.py ticket.pdf --mode full
    .venv/bin/python print_pdf.py ticket.pdf --mode label --preview preview.png --no-print
"""
from __future__ import annotations

import argparse
import subprocess
import sys
import tempfile
import uuid
from pathlib import Path

from PIL import Image

# 203 dpi = 203 / 25.4 = 7.99 ≈ 8 точек на мм.
DOTS_PER_MM = 8
PRINTER_WIDTH = 384               # 48 мм, вся печатающая головка
LABEL_WIDTH = 40 * DOTS_PER_MM    # 320 точек — ширина этикетки
LABEL_HEIGHT = 58 * DOTS_PER_MM   # 464 точки — длина этикетки
RENDER_DPI = 600                  # рендер PDF до уменьшения до 203 dpi
DEFAULT_SCALE = 0.95              # запас ~5% на зазор печатающей головки
DEFAULT_FEED_LINES = 60           # 7,5 мм после печати (MX11: 40 строк запаса на отрыв)

DEFAULT_ADDRESS = "CA:06:26:70:66:87"


def render_page(pdf: Path, page: int, workdir: Path) -> Path:
    """Отрендерить одну страницу PDF в серый PNG с высоким разрешением."""
    # У каждой страницы свой префикс, иначе файлы разных PDF в одном каталоге затрут друг друга.
    prefix = workdir / f"page-{uuid.uuid4().hex}"
    cmd = [
        "pdftoppm", "-f", str(page), "-l", str(page),
        "-r", str(RENDER_DPI), "-gray", "-png", "-singlefile",
        str(pdf), str(prefix),
    ]
    subprocess.run(cmd, check=True)
    return prefix.with_suffix(".png")


def page_count(pdf: Path) -> int:
    out = subprocess.run(
        ["pdfinfo", str(pdf)], capture_output=True, text=True, check=True
    ).stdout
    for line in out.splitlines():
        if line.startswith("Pages:"):
            return int(line.split(":", 1)[1].strip())
    raise RuntimeError(f"Не удалось определить число страниц в {pdf}")


def rotate_page(img: Image.Image, rotation: str = "0") -> Image.Image:
    """Повернуть страницу вручную: 0, 90 (против ЧС), 180, 270 (по ЧС)."""
    rotation = str(rotation)
    if rotation == "90":
        return img.transpose(Image.Transpose.ROTATE_90)
    if rotation == "180":
        return img.transpose(Image.Transpose.ROTATE_180)
    if rotation == "270":
        return img.transpose(Image.Transpose.ROTATE_270)
    return img


def _binarize(img: Image.Image, threshold: int) -> Image.Image:
    binary = img.point(lambda p: 255 if p >= threshold else 0)
    return binary.convert("1", dither=Image.Dither.NONE)


def _fit_box(img: Image.Image, box_w: int, box_h: int) -> Image.Image:
    k = min(box_w / img.width, box_h / img.height)
    size = (max(1, round(img.width * k)), max(1, round(img.height * k)))
    return img.resize(size, Image.Resampling.LANCZOS)


def prepare_full(
    png: Path,
    *,
    threshold: int = 160,
    rotation: str = "0",
    scale: float = DEFAULT_SCALE,
    offset_mm: float = 0.0,
    offset_y_mm: float = 0.0,
) -> Image.Image:
    """Вписать страницу в ширину головки 48 мм с учётом масштаба."""
    img = rotate_page(Image.open(png).convert("L"), rotation)
    width = max(1, round(PRINTER_WIDTH * scale))
    height = max(1, round(img.height * width / img.width))
    img = img.resize((width, height), Image.Resampling.LANCZOS)
    binary = _binarize(img, threshold).convert("L")

    x = (PRINTER_WIDTH - width) // 2 + round(offset_mm * DOTS_PER_MM)
    y = round(offset_y_mm * DOTS_PER_MM)
    if y >= 0:
        canvas = Image.new("L", (PRINTER_WIDTH, height + y), color=255)
        canvas.paste(binary, (x, y))
    else:
        crop = min(-y, height)
        canvas = Image.new("L", (PRINTER_WIDTH, height - crop), color=255)
        if crop < height:
            canvas.paste(binary.crop((0, crop, width, height)), (x, 0))
    return _binarize(canvas, 128)


def prepare_label(
    png: Path,
    *,
    threshold: int = 160,
    rotation: str = "0",
    scale: float = DEFAULT_SCALE,
    offset_mm: float = 0.0,
    offset_y_mm: float = 0.0,
    valign: str = "top",
) -> Image.Image:
    """Вписать страницу в наклейку 40x58 мм, учесть масштаб и сдвиги."""
    img = rotate_page(Image.open(png).convert("L"), rotation)
    box_w = max(1, round(LABEL_WIDTH * scale))
    box_h = max(1, round(LABEL_HEIGHT * scale))
    img = _fit_box(img, box_w, box_h)
    binary = _binarize(img, threshold).convert("L")

    x = (PRINTER_WIDTH - img.width) // 2 + round(offset_mm * DOTS_PER_MM)
    if valign == "center":
        y = (LABEL_HEIGHT - img.height) // 2
    elif valign == "bottom":
        y = LABEL_HEIGHT - img.height
    else:
        y = 0
    y += round(offset_y_mm * DOTS_PER_MM)

    canvas = Image.new("L", (PRINTER_WIDTH, LABEL_HEIGHT), color=255)
    canvas.paste(binary, (x, y))
    return _binarize(canvas, 128)


def prepare_page(
    png: Path,
    *,
    mode: str = "full",
    threshold: int = 160,
    rotation: str = "0",
    scale: float = DEFAULT_SCALE,
    offset_mm: float = 0.0,
    offset_y_mm: float = 0.0,
    valign: str = "top",
) -> Image.Image:
    """Подготовить страницу к печати в выбранном режиме."""
    if mode == "full":
        return prepare_full(
            png, threshold=threshold, rotation=rotation, scale=scale,
            offset_mm=offset_mm, offset_y_mm=offset_y_mm,
        )
    return prepare_label(
        png, threshold=threshold, rotation=rotation, scale=scale,
        offset_mm=offset_mm, offset_y_mm=offset_y_mm, valign=valign,
    )


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="Печать PDF на термопринтере MX11 (BLE)"
    )
    p.add_argument("pdfs", nargs="+", type=Path, help="PDF-файлы для печати")
    p.add_argument(
        "--mode", choices=("full", "label"), default="full",
        help="full — на всю ширину головки 48 мм (по умолчанию); "
             "label — наклейка 40x58 мм",
    )
    p.add_argument(
        "--page", type=int, default=None,
        help="Печатать только указанную страницу (по умолчанию все)",
    )
    p.add_argument(
        "--rotate", choices=("0", "90", "180", "270"), default="0",
        help="Ручной поворот: 0 — без поворота (по умолчанию), "
             "90 — против ЧС, 270 — по ЧС, 180 — вверх ногами",
    )
    p.add_argument(
        "--scale", type=float, default=DEFAULT_SCALE,
        help="Масштаб 0.3-1.5 (по умолчанию 0.95 — запас на зазор головки)",
    )
    p.add_argument(
        "--offset-mm", type=float, default=0.0,
        help="Сдвиг по горизонтали в мм: + вправо, - влево (по умолчанию 0)",
    )
    p.add_argument(
        "--offset-y-mm", type=float, default=0.0,
        help="Сдвиг по вертикали в мм: + вниз, - вверх (по умолчанию 0)",
    )
    p.add_argument(
        "--valign", choices=("top", "center", "bottom"), default="top",
        help="Выравнивание по высоте этикетки 40x58 (по умолчанию top)",
    )
    p.add_argument(
        "--feed", type=int, default=DEFAULT_FEED_LINES,
        help="Подача пустой бумаги после страницы в строках "
             "(по умолчанию 60 = 7,5 мм: 5 мм запаса на отрыв)",
    )
    p.add_argument(
        "--energy", type=lambda s: int(s, 0), default=0x8000,
        help="Термоэнергия 0x0000-0xFFFF (по умолчанию 0x8000)",
    )
    p.add_argument(
        "--threshold", type=int, default=160,
        help="Порог ч/б 0-255 (по умолчанию 160)",
    )

    p.add_argument(
        "--address", default=DEFAULT_ADDRESS,
        help=f"Bluetooth-адрес принтера (по умолчанию {DEFAULT_ADDRESS})",
    )
    p.add_argument(
        "--preview", type=Path, default=None,
        help="Сохранить подготовленное изображение первой этикетки в PNG",
    )
    p.add_argument(
        "--no-print", action="store_true",
        help="Только подготовить/показать, не отправлять на принтер",
    )
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)

    jobs: list[tuple[Path, int, Image.Image]] = []
    with tempfile.TemporaryDirectory(prefix="mx11-pdf-") as tmp:
        workdir = Path(tmp)
        for pdf in args.pdfs:
            if not pdf.is_file():
                print(f"Файл не найден: {pdf}", file=sys.stderr)
                return 2
            total = page_count(pdf)
            pages = [args.page] if args.page is not None else range(1, total + 1)
            for page in pages:
                if not 1 <= page <= total:
                    print(f"{pdf}: нет страницы {page} (всего {total})", file=sys.stderr)
                    return 2
                png = render_page(pdf, page, workdir)
                jobs.append((pdf, page, prepare_page(
                    png, mode=args.mode, threshold=args.threshold,
                    rotation=args.rotate, scale=args.scale,
                    offset_mm=args.offset_mm, offset_y_mm=args.offset_y_mm,
                    valign=args.valign,
                )))

        if args.preview and jobs:
            jobs[0][2].save(args.preview)
            print(f"Превью сохранено: {args.preview}")

        if args.no_print:
            for pdf, page, img in jobs:
                print(f"Готово к печати: {pdf.name}, стр. {page}, {img.size[0]}x{img.size[1]} px")
            return 0

        if not jobs:
            print("Нет страниц для печати", file=sys.stderr)
            return 2

        try:
            from mx11 import MX11Printer
            from mx_ble import GattTransport
        except ImportError:
            print("Не установлена библиотека mx11. Установите: "
                  ".venv/bin/pip install git+https://github.com/Adano89859/mx11-printer",
                  file=sys.stderr)
            return 1

        prepared = workdir / "label.png"
        with MX11Printer(
            address=args.address,
            transport=GattTransport(args.address),
            max_rows_warn=None,
        ) as printer:
            for pdf, page, img in jobs:
                img.save(prepared)
                print(f"Печатаю: {pdf.name}, стр. {page} ...", flush=True)
                printer.print_image(
                    str(prepared),
                    dither=False,
                    threshold=128,
                    rotate=0,
                    feed_lines=args.feed,
                    energy=args.energy,
                )
                print(f"  готово: {pdf.name}, стр. {page}", flush=True)
    print("Печать завершена.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
