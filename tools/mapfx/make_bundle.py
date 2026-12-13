"""Pack a map's effects into one .mapfx bundle for RPG Maps.

    python make_bundle.py <fx.json> <out.mapfx>

fx.json lists the effects (see docs/ANIMATION.md). A "floaters" effect may name
its cut-outs by file, "atlas": "sprites.png" and "sprites": "sprites.json",
as written by cut_pads.py; they are read relative to fx.json and folded in, so
the bundle is a single self-contained file to put on the tablet.
"""
import base64, json, os, sys

src, out = sys.argv[1], sys.argv[2]
base = os.path.dirname(os.path.abspath(src))
spec = json.load(open(src))

m = spec.get("map") or {}
if not m.get("w") or not m.get("h"):
    sys.exit("fx.json needs \"map\": {\"w\": ..., \"h\": ...}, the size of the image the effects were placed on")

bundle = {
    "format": "rpgmaps-fx",
    "version": 1,
    "name": spec.get("name") or os.path.splitext(m.get("file") or os.path.basename(out))[0],
    "map": {"w": int(m["w"]), "h": int(m["h"])},
    "effects": [],
}
atlas = None
for e in spec["effects"]:
    e = dict(e)
    if e.get("type") == "floaters":
        if isinstance(e.get("sprites"), str):
            sprites = json.load(open(os.path.join(base, e["sprites"])))
            e["sprites"] = {"pads": sprites.get("pads", {}), "occluders": sprites.get("occluders", {})}
        if isinstance(e.get("atlas"), str):
            if atlas is not None:
                sys.exit("only one floaters atlas per bundle")
            atlas = open(os.path.join(base, e["atlas"]), "rb").read()
        e.pop("atlas", None)
    bundle["effects"].append(e)
if atlas is not None:
    bundle["atlas"] = "data:image/png;base64," + base64.b64encode(atlas).decode("ascii")

with open(out, "w") as f:
    json.dump(bundle, f, separators=(",", ":"))
print(f"{out}: {len(bundle['effects'])} effects, {os.path.getsize(out) // 1024} KB")
