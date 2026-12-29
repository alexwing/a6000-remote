#!/usr/bin/env python3
"""Merge a focus stacking series from the camera into a single sharp photo.

  python stack.py                      latest series (consecutive photos less than 8 s apart)
  python stack.py DSC00001 DSC00003    from the first to the last, both included
  python stack.py --folder C:/photos   the JPGs in a folder on the PC, no camera needed

It only reads from the camera. The result and a copy of the photos go to stacked/.
Needs Pillow and Hugin (https://hugin.sourceforge.io), which includes align_image_stack and enfuse.
The default camera address is $A6000_IP, or the one on the camera's own network.
"""
import argparse
import json
import math
import os
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from datetime import datetime
from pathlib import Path

from PIL import Image

CAMERA = f"http://{os.environ.get('A6000_IP', '192.168.122.1')}:8080"
OUT = Path(__file__).resolve().parent / "stacked"
MAX_GAP_S = 8
FULL_FRAME_WIDTH_MM = 36


def hugin(tool):
    found = shutil.which(tool)
    path = Path(found) if found else Path("C:/Program Files/Hugin/bin") / (tool + ".exe")
    if not path.exists():
        sys.exit(f"{tool} is missing: install Hugin")
    return str(path)


def camera_photos(camera):
    photos = []
    seen = 0
    while True:
        with urllib.request.urlopen(f"{camera}/api/photos?limit=60&offset={seen}", timeout=30) as r:
            page = json.load(r)
        if not page.get("ok", True):
            sys.exit("The camera did not return the photo list: " + str(page.get("error")))
        seen += len(page["photos"])
        photos += [p for p in page["photos"] if p.get("filename", "").upper().endswith(".JPG")]
        if not page["photos"] or seen >= page["total"]:
            return sorted(photos, key=lambda p: (p["folder"], p["filename"]))


def last_series(photos):
    """The latest series of at least two consecutive photos; single photos are ignored."""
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
        print("Downloading", p["filename"])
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
    """Match brightness and color to the photo of middle brightness: in Auto the camera changes them between shots."""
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
        sys.exit(f"{Path(args[0]).stem} failed:\n{(result.stdout + result.stderr)[-1500:]}")


def fuse(files, output):
    images = []
    for f in files:
        with Image.open(f) as im:
            exif, icc = im.info.get("exif"), im.info.get("icc_profile")
            focal = im.getexif().get_ifd(0x8769).get(0xA405)  # 35 mm equivalent focal length
            images.append(im.convert("RGB"))
            if f == files[0]:
                extra = {k: v for k, v in (("exif", exif), ("icc_profile", icc)) if v}
                fov = math.degrees(2 * math.atan(FULL_FRAME_WIDTH_MM / 2 / focal)) if focal else 50
    if len({im.size for im in images}) > 1:
        sys.exit("The photos have different sizes: they are not from the same series")
    with tempfile.TemporaryDirectory() as tmp:
        names = []
        for i, im in enumerate(match_tones(images)):
            names.append(f"in{i:02}.tif")
            im.save(Path(tmp) / names[-1])
        print("Aligning...")
        # -m corrects the slight framing change caused by moving the focus; -C crops to the common area
        run([hugin("align_image_stack"), "-m", "-C", "-s", "2", "-c", "20", "-f", f"{fov:.2f}", "-a", "al", *names], tmp)
        aligned = sorted(p.name for p in Path(tmp).glob("al*.tif"))
        if len(aligned) != len(files):
            sys.exit("Could not align all the photos: did the camera move?")
        print("Merging...")
        run([hugin("enfuse"), "--exposure-weight=0", "--saturation-weight=0", "--contrast-weight=1", "--hard-mask",
             "--contrast-window-size=9", "--output=out.tif", *aligned], tmp)
        with Image.open(Path(tmp) / "out.tif") as im:
            im.convert("RGB").save(output, quality=95, subsampling=0, **extra)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("range", nargs="*", metavar="PHOTO", help="first and last photo of the series")
    ap.add_argument("--folder", type=Path, help="use the JPGs in this folder")
    ap.add_argument("--camera", default=CAMERA, help="camera address (%(default)s)")
    a = ap.parse_args()
    if len(a.range) not in (0, 2) or (a.range and a.folder):
        ap.error("give the first and last photo, or a folder, or nothing")

    if a.folder:
        files = sorted(p for p in a.folder.iterdir() if p.suffix.lower() in (".jpg", ".jpeg"))
        name = a.folder.resolve().name
    else:
        try:
            photos = camera_photos(a.camera)
        except OSError as e:
            sys.exit(f"Cannot connect to the camera at {a.camera}: {e}")
        if a.range:
            first, last = (Path(x).stem.upper() for x in a.range)
            photos = [p for p in photos if first <= Path(p["filename"]).stem.upper() <= last]
        else:
            photos = last_series(photos)
        if len(photos) < 2:
            sys.exit("There is no series of at least two photos")
        files = download(a.camera, photos)
        name = files[0].parent.name
    if len(files) < 2:
        sys.exit("At least two photos are needed")
    print(f"{len(files)} photos: {files[0].name} ... {files[-1].name}")
    OUT.mkdir(exist_ok=True)
    output = OUT / f"{name}_stacked.jpg"
    fuse(files, output)
    print("Done:", output)


if __name__ == "__main__":
    main()
