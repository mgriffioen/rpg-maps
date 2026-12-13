"""Cut floating lily pads out of a battlemap for the animated-map effects layer.

Writes <out>/sprites.png (one atlas) and <out>/sprites.json (where each piece sits in
the atlas and on the map). The map image itself is never changed.

Per pad there are two pieces:
  pad     the pad with a soft alpha edge, cut from the map at its exact place
  shadow  a soft dark copy of its outline, drawn just under it on the water
The player draws each pad at 100-106 % of its size around its centre, never smaller,
so the original pad in the map is always covered and nothing has to be repainted.

"occluders" are bits of art in front of a pad (the rock over the big pad's edge),
cut by a hand-drawn polygon and redrawn on top so a pad never grows over them.

Usage: python cut_pads.py <map.png> <pads.json> <outdir>
pads.json: {"pads": [{"id": "big", "x": 450, "y": 685, "rx": 162, "ry": 118,
                      "roi": 1.06}, ...],
            "occluders": [{"id": "rock", "poly": [[x, y], ...]}]}
"""
import json, sys
import numpy as np, cv2

src, spec_path, out = sys.argv[1], sys.argv[2], sys.argv[3]
im = cv2.imread(src, cv2.IMREAD_COLOR)
H, W = im.shape[:2]
spec = json.load(open(spec_path))
b, g, r = [im[:, :, i].astype(int) for i in range(3)]

# Pad leaf or its reddish rim: a much brighter red channel than the dark green water,
# and little blue (rocks, dirt and the glowing mushrooms all carry more blue).
padlike = ((r > 45) & (b < 58) & ~((g > r * 1.7) & (r < 60))).astype(np.uint8)

occ = {}
for o in spec.get("occluders", []):
    m = np.zeros((H, W), np.uint8)
    cv2.fillPoly(m, [np.array(o["poly"], np.int32)], 1)
    occ[o["id"]] = m
occ_all = np.zeros((H, W), np.uint8)
for m in occ.values(): occ_all |= m


def fill_holes(m):
    ff = m.copy() * 255
    cv2.floodFill(ff, np.zeros((m.shape[0] + 2, m.shape[1] + 2), np.uint8), (0, 0), 128)
    return (ff != 128).astype(np.uint8)


def crop(alpha_f, img, padpx):
    ys, xs = np.where(alpha_f > 2)
    x0, y0 = max(0, xs.min() - padpx), max(0, ys.min() - padpx)
    x1, y1 = min(W, xs.max() + padpx + 1), min(H, ys.max() + padpx + 1)
    return x0, y0, np.dstack([img[y0:y1, x0:x1], alpha_f[y0:y1, x0:x1].clip(0, 255).astype(np.uint8)])


pieces = []  # (pad id, kind, map x, map y, rgba)
for p in spec["pads"]:
    cx, cy, rx, ry = p["x"], p["y"], p["rx"], p["ry"]
    k = p.get("roi", 1.3)
    roi = np.zeros((H, W), np.uint8)
    cv2.ellipse(roi, (cx, cy), (int(rx * k) + 3, int(ry * k) + 3), 0, 0, 360, 1, -1)
    m = padlike & roi & (1 - occ_all)
    m = cv2.morphologyEx(m, cv2.MORPH_OPEN, np.ones((2, 2), np.uint8))
    n, lab, _, _ = cv2.connectedComponentsWithStats(m, 8)
    core = np.zeros((H, W), np.uint8)
    cv2.ellipse(core, (cx, cy), (max(2, rx // 2), max(2, ry // 2)), 0, 0, 360, 1, -1)
    best, bestov = 0, 0
    for i in range(1, n):
        ov = int(((lab == i) & (core > 0)).sum())
        if ov > bestov: best, bestov = i, ov
    if not best:
        print("no pad found for", p["id"]); continue
    m = (lab == best).astype(np.uint8)
    m = cv2.morphologyEx(m, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)))
    m = fill_holes(m) & (1 - occ_all)
    pa = cv2.GaussianBlur((m * 255).astype(np.float32), (0, 0), 0.7)
    x0, y0, px = crop(pa, im, 2)
    pieces.append((p["id"], "pad", x0, y0, px))
    sh = cv2.GaussianBlur((m * 255).astype(np.float32), (0, 0), 2.2 + rx / 40)
    x0, y0, px = crop(sh, np.zeros_like(im), 4)
    pieces.append((p["id"], "shadow", x0, y0, px))

for oid, m in occ.items():
    a = cv2.GaussianBlur((m * 255).astype(np.float32), (0, 0), 0.8)
    x0, y0, px = crop(a, im, 1)
    pieces.append((oid, "occluder", x0, y0, px))

# Shelf-pack into one atlas, tallest first, 2 px gutters.
pieces.sort(key=lambda t: -t[4].shape[0])
AW = 1024
x = y = shelf = 0
placed = []
for pc in pieces:
    h, w = pc[4].shape[:2]
    if x + w > AW: x, y, shelf = 0, y + shelf + 2, 0
    placed.append((pc, x, y)); x += w + 2; shelf = max(shelf, h)
atlas = np.zeros((y + shelf, AW, 4), np.uint8)
meta = {"map": {"w": W, "h": H}, "pads": {}, "occluders": {}}
for (pid, kind, mx, my, px), ax, ay in placed:
    h, w = px.shape[:2]
    atlas[ay:ay + h, ax:ax + w] = px
    e = {"sx": int(ax), "sy": int(ay), "w": int(w), "h": int(h), "x": int(mx), "y": int(my)}
    if kind == "occluder": meta["occluders"][pid] = e
    else: meta["pads"].setdefault(pid, {})[kind] = e
for p in spec["pads"]:
    if p["id"] in meta["pads"]:
        meta["pads"][p["id"]].update({"cx": p["x"], "cy": p["y"], "rx": p["rx"], "ry": p["ry"]})
cv2.imwrite(f"{out}/sprites.png", atlas, [cv2.IMWRITE_PNG_COMPRESSION, 9])  # BGRA in, PNG out
json.dump(meta, open(f"{out}/sprites.json", "w"), indent=1)
print("atlas", atlas.shape[1], "x", atlas.shape[0], "pieces", len(pieces))
