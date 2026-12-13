# Animated maps

A map can carry **effects** that play on the TV: a campfire that flickers and
throws sparks, smoke that rises and drifts, lily pads that bob in the water,
ripples, glowing fungus. The map image itself is never changed. The effects
are drawn on top of it by the player view, in map pixels, between the map and
the fog. So zoom, pan, both rotations, scale to life and fog of war all apply
to them with no extra work, and anything still under fog stays hidden.

The tablet's own canvas stays still. Animation is for the table.

## Using it

1. In the library, open a map's **⋮** menu and choose **Add animation**. Pick
   the map's `.mapfx` file, from Drive or Downloads. It is copied into the app
   like the image, so a session needs no internet.
2. Open the map. An **Animated / Still** chip appears next to *Hide TV*. It
   switches the effects on the TV on and off, and the choice is remembered for
   every map. Turn it off if a slow TV stick stutters.

*Replace animation* swaps in a new bundle; *Remove animation* goes back to a
still map. A bundle made for a different map is refused, because its effects
would land in the wrong places. The check is the image's shape, so a bundle
made on the full-size original still fits the smaller copy the app makes on
import.

## The `.mapfx` bundle

One JSON file holding everything a map's effects need:

```json
{
  "format": "rpgmaps-fx",
  "version": 1,
  "name": "Rm 02 - Bullywug Hollow",
  "map": { "w": 1447, "h": 1087 },
  "atlas": "data:image/png;base64,...",
  "effects": [ { "type": "fire", ... }, ... ]
}
```

- `map` is the size of the image the effects were placed on. The player view
  scales from there to the map's render, so positions are in the original's
  pixels.
- `atlas` is optional: a PNG of cut-outs used by `floaters`.
- `effects` is a list, drawn in a fixed layer order: firelight, running
  water, ripples, floaters, flames, smoke, mist, motes, glows. Any option left out takes the default shown
  below. An effect with `"off": true` is skipped.

| Type | What it draws | Main options (defaults) |
|---|---|---|
| `fire` | Flickering light on the ground around it and, optionally, its reflection; flame tongues over the painted flames; embers | `x`, `y` centre of the flames, `w` 40 / `h` 18 their size; `lightRadius` 150, `lightAlpha` 0.2, `lightColor` "255,150,60"; `reflection` `{x, y, w, h, alpha}`; `flameRate` 55/s, `flameRise` 34, `flameSize` 11, `flameAlpha` 0.65; `emberRate` 4/s |
| `smoke` | Smoke or steam: puffs that rise, grow, drift with a gusting wind and fade | `x`, `y` source; `rise` 120, `drift` -26, `gust` 10; `rate` 2.6/s, `life` 6 s; `size0` 10 → `size1` 54; `alpha` 0.32; `width` 6 (spread of where puffs start); `pulse` 0 s (puff in bursts this often), `pulseDepth` 0.85. A negative `rise` sinks, for steam rolling down steps |
| `floaters` | Cut-outs that bob (swell, lift and rock) with a shadow that moves under them, and a ripple when they settle | `sprites` `{pads, occluders}` (from `cut_pads.py`); `amp` 0.055 / `period` 4.5 s, big pads (`rx` > 100) `ampBig` 0.018 / `periodBig` 8 s; `tilt` 1.6°, `shadow` 0.55; `ripples` true, `rippleMinRx` 24, `rippleLife` 2.6, `rippleAlpha` 0.26 |
| `ripples` | Small rings on open water now and then | `points` `[[x, y, spread], ...]`; `every` 2.2 s, `life` 2.2 s, `size` 18, `alpha` 0.3 |
| `glows` | Soft pulsing light | `points` `[[x, y, radius?], ...]`; `color` "110,255,190", `radius` 38, `period` 4 s, `min` 0.06 / `max` 0.24; `beat` 1 makes every point thump together in a lub-dub once per `period`, `delay` (s) shifts the beat so a second glow can echo it |
| `mist` | Big soft banks of mist or steam that swell into view somewhere in an area, wander with the wind and thin away, then gather again elsewhere | `area` `[x, y, w, h]` where they form (they may drift past it as they fade); `count` 8; `size0` 120 → `size1` 220; `alpha` 0.16; `life` 14 s; `drift` `[8, -2]` px/s, `wander` 10; `color` optional tint, e.g. "200,255,220" |
| `motes` | Specks drifting and twinkling in an area: dust in a beam of light, spores, fireflies, magic | `area` `[x, y, w, h]`; `count` 30, `size` 3, `color` "255,245,220", `alpha` 0.7; `rise` 4 px/s (negative sinks), `wander` 6; `twinkle` 0.5; `life` 6 s |
| `flow` | Foam flecks and glints carried along a stream: fast and white over rapids, slow and sparse in pools, slower near the banks | `paths` `[{pts: [[x, y, width?, speed?, foam?], ...], density?}, ...]` down the middle of each stream, in the direction it runs; per-point values default to the effect's `width` 40, `speed` 45 px/s, `foam` 1 (0 = no flecks there); `density` 1 (flecks per 10 px of path), `alpha` 0.42, `streak` 0.22 (fleck length per unit of speed), `glints` 0.18 (share that twinkle instead), `lineWidth` 1.4, `soft` 1 (fuzzy edges on flecks and glints; 0 = crisp lines), `color` "235,250,255" |

A floating pad only ever grows, to 100–106 % of its size, and never shrinks.
That way the pad painted in the map is always covered and nothing underneath
has to be repainted. `occluders` are bits of art in front of a pad, such as a
rock over its edge. They are redrawn on top so a pad never grows over them.

## Making a bundle

The tools are in `tools/mapfx/` and need Python 3 with `pillow`, `numpy` and
`opencv-python-headless`.

1. **Cut out the floaters** (skip this if nothing floats). List each pad's
   centre and radii in `pads.json`, plus a polygon for anything in front of
   one, then:

   ```
   python tools/mapfx/cut_pads.py map.png pads.json outdir
   ```

   This writes `outdir/sprites.png` and `outdir/sprites.json`.
2. **Write `fx.json`**: `map` (`w`, `h` and optionally `file`) and `effects`.
   A `floaters` effect can name the cut-outs by file, as
   `"atlas": "sprites.png", "sprites": "sprites.json"`.
3. **Pack it**:

   ```
   python tools/mapfx/make_bundle.py fx.json "My Map.mapfx"
   ```

4. **Preview it** without the tablet. Serve the repository folder (for
   example `python3 -m http.server`) and open `tools/mapfx/preview.html`. Pick
   the map image and the bundle, or pass them in the address:
   `preview.html?map=local/map.png&fx=local/map.mapfx`. The `tools/mapfx/local/`
   folder is ignored by git. The preview runs the real player view, so what
   you see is what the TV draws. It also has buttons to test fog, rotation and
   zoom.

## Widening a map

If a map is extended to fill the TV (say from 4:3 to 16:9), its effects do not
need placing again. Keep the original art unchanged in the middle of the new
image, then:

```
python tools/mapfx/widen.py <fx dir> original.png widened.png <out dir> --restore-centre
python tools/mapfx/make_bundle.py <out dir>/fx.json "My Map.mapfx"
```

`<fx dir>` holds the map's `fx.json` (and `sprites.json`/`sprites.png` for
floaters). The tool matches the two images to find exactly where the original
sits in the widened one, even if the extending tool moved or resized it a
little, and writes the effects moved by that amount to `<out dir>`. If the
original was resized, it sets `map` `w`/`h` so the player view scales every
effect to match. `--restore-centre` also writes `<out dir>/map.png`: the
widened image with the original's own pixels pasted back in the middle, for
tools that redraw it slightly softer. Nothing is added in the new side areas,
so extend a river, mist or snow that carries on past the old edge by hand.

On the tablet, import a widened map as a new map rather than using **Replace
image**: that treats the new file as the same picture at another resolution
and would stretch the grid, fog and drawings.

## How it travels

The bundle goes across exactly like the image, after it:

- **Local network:** the tablet serves it at `/effects?rev=N` and sends
  `{"t":"fxurl"}`. The player view fetches it.
- **Cast:** it is sent as text slices, `{"t":"fx"}`, once the image transfer
  has finished. The map matters more than its effects.

`{"t":"anim","on":...}` carries the Animate switch. All three are replayed to a
receiver that reconnects, like the rest of the player-visible state. A new map
announcement drops the old effects. An effect that throws turns the effects
off rather than stopping the frame, so the fog is always drawn.
