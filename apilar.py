#!/usr/bin/env python3
"""Une una serie de apilado de enfoque de la cámara en una sola foto nítida.

  python apilar.py                      última serie hecha (fotos seguidas, con menos de 8 s entre ellas)
  python apilar.py DSC04427 DSC04429    de la primera a la última, ambas incluidas
  python apilar.py --carpeta C:/fotos   los JPG de una carpeta del PC, sin cámara

Solo lee de la cámara. El resultado y una copia de las fotos quedan en apilados/.
Necesita Pillow y Hugin (https://hugin.sourceforge.io), que trae align_image_stack y enfuse.
"""
import argparse
import json
import math
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from datetime import datetime
from pathlib import Path

from PIL import Image

CAMERA = "http://192.168.1.172:8080"
OUT = Path(__file__).resolve().parent / "apilados"
MAX_GAP_S = 8
FULL_FRAME_WIDTH_MM = 36


def hugin(tool):
    found = shutil.which(tool)
    path = Path(found) if found else Path("C:/Program Files/Hugin/bin") / (tool + ".exe")
    if not path.exists():
        sys.exit(f"Falta {tool}: instala Hugin")
    return str(path)


def camera_photos(camera):
    photos = []
    seen = 0
    while True:
        with urllib.request.urlopen(f"{camera}/api/photos?limit=60&offset={seen}", timeout=30) as r:
            page = json.load(r)
        if not page.get("ok", True):
            sys.exit("La cámara no da la lista de fotos: " + str(page.get("error")))
        seen += len(page["photos"])
        photos += [p for p in page["photos"] if p.get("filename", "").upper().endswith(".JPG")]
        if not page["photos"] or seen >= page["total"]:
            return sorted(photos, key=lambda p: (p["folder"], p["filename"]))


def last_series(photos):
    """La serie más reciente de al menos dos fotos seguidas; las fotos sueltas se ignoran."""
    series = []
    previous = None
    for p in sorted(photos, key=lambda p: (p["date"], p["filename"])):
        taken = datetime.strptime(p["date"], "%Y-%m-%d %H:%M:%S")
        if previous is None or (taken - previous).total_seconds() > MAX_GAP_S:
            series.append([])
        series[-1].append(p)
        previous = taken
    series = [s for s in series if len(s) > 1]
    return series[-1] if series else []


def download(camera, photos):
    folder = OUT / f"{Path(photos[0]['filename']).stem}-{Path(photos[-1]['filename']).stem}"
    folder.mkdir(parents=True, exist_ok=True)
    files = []
    for p in photos:
        target = folder / p["filename"]
        print("Bajando", p["filename"])
        with urllib.request.urlopen(f"{camera}/api/photo/full?id={p['id']}", timeout=60) as r:
            target.write_bytes(r.read())
        files.append(target)
    return files


def cumulative(channel_histogram):
    total = sum(channel_histogram)
    acc, out = 0, []
    for n in channel_histogram:
        acc += n
        out.append(acc / total)
    return out


def match_tones(images):
    """Iguala brillo y color a los de la foto de brillo intermedio: en Auto la cámara los cambia entre fotos."""
    histograms = [im.reduce(4).histogram() for im in images]
    mean = [sum(i % 256 * n for i, n in enumerate(h)) / sum(h) for h in histograms]
    ref = sorted(range(len(images)), key=lambda i: mean[i])[(len(images) - 1) // 2]
    matched = []
    for i, im in enumerate(images):
        if i == ref:
            matched.append(im)
            continue
        lut = []
        for c in range(3):
            source = cumulative(histograms[i][c * 256:(c + 1) * 256])
            target = cumulative(histograms[ref][c * 256:(c + 1) * 256])
            level = 0
            for value in source:
                while level < 255 and target[level] < value:
                    level += 1
                lut.append(level)
        matched.append(im.point(lut))
    return matched


def run(args, cwd):
    result = subprocess.run(args, cwd=cwd, capture_output=True, text=True, errors="replace")
    if result.returncode:
        sys.exit(f"{Path(args[0]).stem} ha fallado:\n{(result.stdout + result.stderr)[-1500:]}")


def fuse(files, output):
    images = []
    for f in files:
        with Image.open(f) as im:
            exif, icc = im.info.get("exif"), im.info.get("icc_profile")
            focal = im.getexif().get_ifd(0x8769).get(0xA405)  # focal equivalente en 35 mm
            images.append(im.convert("RGB"))
            if f == files[0]:
                extra = {k: v for k, v in (("exif", exif), ("icc_profile", icc)) if v}
                fov = math.degrees(2 * math.atan(FULL_FRAME_WIDTH_MM / 2 / focal)) if focal else 50
    if len({im.size for im in images}) > 1:
        sys.exit("Las fotos tienen tamaños distintos: no son de la misma serie")
    with tempfile.TemporaryDirectory() as tmp:
        names = []
        for i, im in enumerate(match_tones(images)):
            names.append(f"in{i:02}.tif")
            im.save(Path(tmp) / names[-1])
        print("Alineando...")
        # -m corrige el ligero cambio de encuadre que produce mover el enfoque; -C recorta al área común
        run([hugin("align_image_stack"), "-m", "-C", "-s", "2", "-c", "20", "-f", f"{fov:.2f}", "-a", "al", *names], tmp)
        aligned = sorted(p.name for p in Path(tmp).glob("al*.tif"))
        if len(aligned) != len(files):
            sys.exit("No se han podido alinear todas las fotos: ¿se movió la cámara?")
        print("Uniendo...")
        run([hugin("enfuse"), "--exposure-weight=0", "--saturation-weight=0", "--contrast-weight=1", "--hard-mask",
             "--contrast-window-size=9", "--output=out.tif", *aligned], tmp)
        with Image.open(Path(tmp) / "out.tif") as im:
            im.convert("RGB").save(output, quality=95, subsampling=0, **extra)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("rango", nargs="*", metavar="FOTO", help="primera y última foto de la serie")
    ap.add_argument("--carpeta", type=Path, help="usar los JPG de esta carpeta")
    ap.add_argument("--camara", default=CAMERA, help="dirección de la cámara (%(default)s)")
    a = ap.parse_args()
    if len(a.rango) not in (0, 2) or (a.rango and a.carpeta):
        ap.error("indica la primera y la última foto, o una carpeta, o nada")

    if a.carpeta:
        files = sorted(p for p in a.carpeta.iterdir() if p.suffix.lower() in (".jpg", ".jpeg"))
        name = a.carpeta.resolve().name
    else:
        try:
            photos = camera_photos(a.camara)
        except OSError as e:
            sys.exit(f"No se puede conectar con la cámara en {a.camara}: {e}")
        if a.rango:
            first, last = (Path(x).stem.upper() for x in a.rango)
            photos = [p for p in photos if first <= Path(p["filename"]).stem.upper() <= last]
        else:
            photos = last_series(photos)
        if len(photos) < 2:
            sys.exit("No hay una serie de al menos dos fotos")
        files = download(a.camara, photos)
        name = files[0].parent.name
    if len(files) < 2:
        sys.exit("Hacen falta al menos dos fotos")
    print(f"{len(files)} fotos: {files[0].name} ... {files[-1].name}")
    OUT.mkdir(exist_ok=True)
    output = OUT / f"{name}_apilada.jpg"
    fuse(files, output)
    print("Hecho:", output)


if __name__ == "__main__":
    main()
