"""Move a map's effects onto a widened (outpainted) copy of its art.

    python widen.py <fx dir> <original.png> <widened.png> <out dir> [--restore-centre]

When a battlemap is extended to fill the TV (say 4:3 to 16:9) the original art
sits somewhere inside the new image, maybe slightly moved or resized by the
tool that extended it. This finds exactly where, by matching the two images,
and writes the same effects for the widened map:

  - every position (x/y, cx/cy, the corners of an area, each point of a path)
    is moved by the offset;
  - sizes, speeds and radii are left alone. If the original was also resized,
    "map" w/h are set to the widened image's size in the original's pixels,
    and the player view scales everything by the same factor, sizes included.

<fx dir> holds fx.json and, for floaters, the sprites.json/sprites.png that
cut_pads.py wrote. All of them are written, shifted, to <out dir>; then pack
the result with make_bundle.py as usual.

--restore-centre also writes <out dir>/map.png: the widened image with the
original's own pixels pasted back where they belong, softly blended at the
seam. Extending tools often redraw the middle slightly blurrier or with
different colours; this keeps the art exactly as it was. Only done when the
original was not resized.

Nothing is added in the new side areas: a river or mist that carries on past
the old edge needs its effect extended by hand.
"""
import json, os, shutil, sys

import cv2
import numpy as np


def locate(orig, wide):
    """Scale and offset placing `orig` inside `wide`: wide ~= orig * s + (dx, dy)."""
    g1 = cv2.cvtColor(orig, cv2.COLOR_BGR2GRAY)
    g2 = cv2.cvtColor(wide, cv2.COLOR_BGR2GRAY)
    orb = cv2.ORB_create(6000)
    k1, d1 = orb.detectAndCompute(g1, None)
    k2, d2 = orb.detectAndCompute(g2, None)
    if d1 is None or d2 is None:
        sys.exit("could not find matching detail in the two images")
    matches = cv2.BFMatcher(cv2.NORM_HAMMING, crossCheck=True).match(d1, d2)
    if len(matches) < 30:
        sys.exit(f"only {len(matches)} matching spots; is this the same artwork?")
    a = np.float32([k1[m.queryIdx].pt for m in matches])
    b = np.float32([k2[m.trainIdx].pt for m in matches])
    M, inliers = cv2.estimateAffinePartial2D(a, b, method=cv2.RANSAC, ransacReprojThreshold=2.0)
    if M is None:
        sys.exit("could not work out where the original sits in the widened image")
    s = float(np.hypot(M[0, 0], M[1, 0]))
    angle = float(np.degrees(np.arctan2(M[1, 0], M[0, 0])))
    if abs(angle) > 0.2:
        sys.exit(f"the original looks rotated by {angle:.2f} degrees in the widened image; it must only be moved or resized")
    if abs(s - 1) < 0.004:
        s = 1.0
    dx, dy = float(M[0, 2]), float(M[1, 2])
    return s, dx, dy, int(inliers.sum())


def refine(orig, wide, dx, dy):
    """Whole-pixel offset at scale 1, by direct comparison around the estimate."""
    h, w = orig.shape[:2]
    best = None
    for oy in range(round(dy) - 2, round(dy) + 3):
        for ox in range(round(dx) - 2, round(dx) + 3):
            if ox < 0 or oy < 0 or ox + w > wide.shape[1] or oy + h > wide.shape[0]:
                continue
            d = np.abs(wide[oy:oy + h, ox:ox + w].astype(np.int16) - orig.astype(np.int16)).mean()
            if best is None or d < best[0]:
                best = (d, ox, oy)
    if best is None:
        sys.exit("the original does not fit inside the widened image at that offset")
    return best[1], best[2], best[0]


def shift(node, dx, dy):
    """Moves every map position in an fx.json or sprites.json structure."""
    if isinstance(node, list):
        return [shift(v, dx, dy) for v in node]
    if not isinstance(node, dict):
        return node
    out = {}
    for k, v in node.items():
        if k in ("x", "cx") and isinstance(v, (int, float)):
            out[k] = round(v + dx, 2)
        elif k in ("y", "cy") and isinstance(v, (int, float)):
            out[k] = round(v + dy, 2)
        elif k == "area" and isinstance(v, list) and len(v) >= 2:
            out[k] = [round(v[0] + dx, 2), round(v[1] + dy, 2)] + v[2:]
        elif k == "points" and isinstance(v, list):
            out[k] = [move_point(p, dx, dy) for p in v]
        elif k == "paths" and isinstance(v, list):
            out[k] = [move_path(p, dx, dy) for p in v]
        elif k == "map":
            out[k] = v  # set by the caller
        else:
            # Nested objects (a fire's reflection, cut-out placements) are walked
            # too. Plain numbers under other names -- sx/sy (places in the
            # cut-out atlas), w/h, radii, drift -- are not map positions.
            out[k] = shift(v, dx, dy)
    return out


def move_point(p, dx, dy):
    if isinstance(p, list) and len(p) >= 2:
        return [round(p[0] + dx, 2), round(p[1] + dy, 2)] + p[2:]
    return p


def move_path(path, dx, dy):
    if isinstance(path, dict):
        path = dict(path)
        path["pts"] = [move_point(p, dx, dy) for p in path.get("pts", [])]
        return path
    return [move_point(p, dx, dy) for p in path]


def restore_centre(orig, wide, ox, oy, feather=24):
    h, w = orig.shape[:2]
    out = wide.copy()
    mask = np.ones((h, w), np.float32)
    ramp = np.linspace(0, 1, feather, dtype=np.float32)
    # Only feather edges that border new art; an edge on the image border stays hard.
    if ox > 0:
        mask[:, :feather] *= ramp[None, :]
    if ox + w < wide.shape[1]:
        mask[:, -feather:] *= ramp[::-1][None, :]
    if oy > 0:
        mask[:feather, :] *= ramp[:, None]
    if oy + h < wide.shape[0]:
        mask[-feather:, :] *= ramp[::-1][:, None]
    region = out[oy:oy + h, ox:ox + w].astype(np.float32)
    blended = orig.astype(np.float32) * mask[..., None] + region * (1 - mask[..., None])
    out[oy:oy + h, ox:ox + w] = np.clip(blended + 0.5, 0, 255).astype(np.uint8)
    return out


def main(argv):
    args = [a for a in argv if not a.startswith("--")]
    if len(args) != 4:
        sys.exit(__doc__)
    fx_dir, orig_path, wide_path, out_dir = args
    restore = "--restore-centre" in argv or "--restore-center" in argv

    orig = cv2.imread(orig_path, cv2.IMREAD_COLOR)
    wide = cv2.imread(wide_path, cv2.IMREAD_COLOR)
    if orig is None or wide is None:
        sys.exit("could not read one of the images")
    spec = json.load(open(os.path.join(fx_dir, "fx.json")))
    mw, mh = spec["map"]["w"], spec["map"]["h"]
    oh, ow = orig.shape[:2]
    if abs(mw / mh - ow / oh) > 0.02 * (ow / oh):
        sys.exit(f"fx.json was placed on a {mw}x{mh} map, but the original image is {ow}x{oh}")

    s, dx, dy, n = locate(orig, wide)
    diff = None
    if s == 1.0:
        dx, dy, diff = refine(orig, wide, dx, dy)
    # Offsets in the units fx.json uses (its own map size may differ from the file's).
    k = mw / ow
    fdx, fdy = dx / s * k, dy / s * k
    W, H = wide.shape[1], wide.shape[0]
    new_map = dict(spec["map"])
    new_map["w"] = round(W / s * k, 2) if s != 1.0 or k != 1 else W
    new_map["h"] = round(H / s * k, 2) if s != 1.0 or k != 1 else H
    new_map["file"] = os.path.basename(wide_path)

    os.makedirs(out_dir, exist_ok=True)
    out_spec = shift(spec, fdx, fdy)
    out_spec["map"] = new_map
    json.dump(out_spec, open(os.path.join(out_dir, "fx.json"), "w"), indent=1)

    # Cut-outs: sprites.json places them on the map; the atlas image is unchanged.
    for e in spec["effects"]:
        if e.get("type") != "floaters":
            continue
        if isinstance(e.get("sprites"), str):
            sp = json.load(open(os.path.join(fx_dir, e["sprites"])))
            sp = shift({kk: vv for kk, vv in sp.items() if kk != "map"}, fdx, fdy)
            sp["map"] = {"w": new_map["w"], "h": new_map["h"]}
            json.dump(sp, open(os.path.join(out_dir, e["sprites"]), "w"), indent=1)
        if isinstance(e.get("atlas"), str) and os.path.abspath(fx_dir) != os.path.abspath(out_dir):
            shutil.copy(os.path.join(fx_dir, e["atlas"]), os.path.join(out_dir, e["atlas"]))

    print(f"original found at x {dx:.1f}, y {dy:.1f}" + (f", scale {s:.4f}" if s != 1.0 else ", same scale")
          + f" ({n} matching spots" + (f", mean pixel difference {diff:.1f}" if diff is not None else "") + ")")
    print(f"effects moved by {fdx:.1f}, {fdy:.1f}; map is now {new_map['w']} x {new_map['h']}")
    if diff is not None and diff > 12:
        print("note: the middle of the widened image differs noticeably from the original;"
              " --restore-centre puts the original pixels back")

    if restore:
        if s != 1.0:
            print("--restore-centre skipped: the original was resized in the widened image")
        else:
            path = os.path.join(out_dir, "map.png")
            cv2.imwrite(path, restore_centre(orig, wide, int(dx), int(dy)))
            print(f"wrote {path} with the original's pixels in the middle")


if __name__ == "__main__":
    main(sys.argv[1:])
