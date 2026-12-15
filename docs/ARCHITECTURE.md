# Architecture

Notes on why things are shaped the way they are, for when you come back to this
in six months.

## The one big idea

There is **one player view**, `receiver/index.html`, and it runs everywhere: on
a Chromecast, in a browser on your laptop, in a WebView on an Android TV. The
tablet never renders a frame for the TV; it sends state, and the receiver draws.

The alternative — rendering on the tablet and streaming pixels — was rejected
because panning would be a slideshow over Cast's message channel. Sending
"the viewport moved" is a few dozen bytes.

The cost is that fog is drawn twice, once in Kotlin
(`fog/FogMask.kt`) and once in JavaScript (`applyFogOp` in the receiver). Those
two must stay visually equivalent: same coordinate space, same round caps, same
blur-as-a-fraction-of-radius. If you change one, change the other.

## Coordinate spaces

Three, and keeping them straight is most of the work:

| Space | Where it comes from | Used for |
|---|---|---|
| **Map pixels** | the *display render*, not the original file | viewport, grid, calibration |
| **Fog pixels** | `FogMask.sizeFor()`, long edge capped at 1536 | every brush stroke |
| **Screen pixels** | whatever device is drawing | nothing on the wire |

Two decisions fall out of this:

- **The display render is the source of truth, not the original image.** Import
  downscales to 2048 px on the long edge and everything downstream uses that.
  A 9000 px original would otherwise need tiled rendering to be viewable at all.
  The original is kept so a different render size can be produced later.

- **Fog strokes travel in fog pixels, not normalised coordinates.** The receiver
  allocates a mask of exactly the announced size and replays the same ops, so
  there is no normalisation to get subtly wrong and no aspect correction
  anywhere.

## The viewport is vertical

`ViewportMessage` says "centre here, show this many map pixels above and below".
It deliberately does not say how wide.

The DM's tablet and the TV have different aspect ratios. If the sender dictated
a rectangle, one of them would have to letterbox or crop. Instead the sender
fixes the vertical framing and each receiver widens to its own aspect. A 16:9 TV
shows more to the sides than a 4:3 preview, which is exactly what you want.

The flip side is that the two screens do not show the same amount across. A
16:9 TV shows more along its long side than a portrait tablet's map area, and
that extra used to fall off the DM's canvas: to show the players the edge of
the map, the DM had to push it under the tablet's top bar. So once a receiver
has reported its size, the DM canvas zooms out just far enough to fit the TV's
long side as well (`fitExtentFor`). It never changes `halfH` or anything sent
to the TV, only how this one screen draws it, so the outline of the players'
view always fits on the tablet.

This is also what makes *scale to life* possible: the receiver reports its pixel
size in `ReceiverHello`, the DM enters the physical diagonal, and the sender can
compute the `halfH` that renders one battle square at one real inch.

## Rotation

A TV lying flat on a table has no natural "up", so which edge the map reads
from depends on where people are sitting. There are **two** quarter-turn
values, because there are two different questions.

`tvRotationQuarters` — *how the TV is standing.* This applies to the player
view only; the DM's canvas ignores it. The first version turned both together,
reasoning that the two screens should agree — but they must not. The tablet is
in your hands and you orient it by turning it; the TV lies flat facing the
players, often at ninety degrees to you. Coupled, fixing the TV always broke
the tablet.

`mapRotationQuarters` — *which way the map artwork faces.* That belongs to the
map rather than to either screen, so it turns **both** together, and the
tablet stays an honest preview of the TV.

The receiver only ever needs the sum, so the wire format still carries a single
`RotationMessage`: the sender composes `playerTotalQuarters =
(map + tv) mod 4`. Fog lives in map coordinates, so none of this touches the
mask.

The rule both ends derive from: **`halfH` governs whichever screen axis is
vertical after the rotation.** At 0 and 180 degrees that is the height; at 90
and 270 the width. That is also why turning the picture is what makes a
landscape signal fill a TV stood on its end. Three places implement it and must
agree: the receiver's `framing` in `draw()` and `scaleToLife`, both keyed on
the *total*, and the DM canvas's `fitExtentFor`, keyed on the *map* turn
alone.

The two rotate functions differ in one telling way. `rotateTv` deliberately
does not touch the viewport — this canvas is not rotating, so its framing must
not move. `rotateMap` must, because a quarter turn swaps which canvas axis
`halfH` is measured against; it rescales `halfH` by
`extentAfter / extentBefore` so the on-screen zoom is unchanged by the turn.

Both are global preferences rather than per-map columns. They model where the
TV sits and how the table is laid out, which does not change between maps, and
keeping them out of the database avoided a schema migration on libraries that
already have maps in them.

## Display sinks

`DisplaySink` has two implementations that differ in exactly one interesting
way — how the map image gets across:

- `LanSink` serves the bytes over HTTP and sends a URL. The receiver is on the
  same Wi-Fi and can just fetch.
- `CastSink` has no such option. A Chromecast receiver cannot reach the tablet,
  so the JPEG is base64-encoded and pushed through the Cast message channel in
  48 KB slices, each awaited before the next is sent. Awaiting is what keeps a
  slow first-generation Chromecast from dropping the tail of the transfer, and
  it gives an honest progress figure for free.

Everything else — viewport, fog, grid, curtain — is small JSON and goes through
`send()` unchanged.

`DisplayHub` keeps a full snapshot of player-visible state and replays it
whenever a sink reports a fresh connection or a receiver asks to resync. This is
the most important thing in the display layer: mid-session a Chromecast *will*
drop, and recovering without the DM noticing is the difference between a usable
app and a toy.

## Effects are drawn by the receiver, under the fog

Animated maps (see [ANIMATION.md](ANIMATION.md)) follow the one big idea: the
tablet sends a description, a `.mapfx` bundle, and the receiver draws it. The
alternative, a video in place of the map image, was rejected for three reasons.
It would recompress the art, so the TV would lose quality. Fog, grid and
calibration would need a moving image to line up with. And a Fire TV stick
would be decoding video into a canvas every frame.

Effects are drawn in map pixels straight after the map and before the grid
and fog, so every transform and the fog apply to them unchanged. They sit
inside a `try` that turns them off on any error. The fog is drawn after them,
and a throw there would show the players the whole map.

The bundle travels like the image: a URL on the local network, text slices
over Cast after the image transfer finishes. It is tied to the image revision,
so a map switch drops it. The tablet never draws effects and only checks a
bundle's shape on import.

## Pings are the one message that is not state

Everything else the hub sends is recorded and replayed to a receiver that
connects late, because that replay is what makes a Chromecast drop invisible.
`PingMessage` is deliberately excluded from `pushFullState`: a ping is a
gesture, and repeating one to a receiver that reconnects five minutes later
would point at something the table stopped discussing long ago.

On the wire it is tagged **`mark`, not `ping`** — the DM's button says Ping,
but `ping` was already this protocol's WebSocket keepalive. Two subclasses
claiming one discriminator is worth calling out because of *how* it fails:
kotlinx.serialization does not complain at the declaration, it throws while
building the serializer for the entire sealed hierarchy, so every test that
encodes anything fails at once with an `IllegalStateException` pointing at
whichever line called `encode()` first. Nothing points at the duplicate. And
the tablet decodes real keepalives with that same serializer, so a heartbeat
could have arrived as a marker at (0,0). `tools/check-serial-names.sh` now
names the offenders directly, and CI runs it before the tests.

It carries only `x, y` in map pixels — **no radius**. Each renderer sizes the
marker from its *own* viewport (`PING_RADIUS_FRACTION` of the visible map
height), which is what keeps it legible on a 43" TV while the DM is scouting
elsewhere at a completely different zoom. A radius in map pixels would be a
speck across a whole dungeon level and cover a room close up.

The pulse maths is duplicated in `drawPing` (MapCanvas.kt) and `drawPings`
(receiver/index.html) and the two must agree, so both work from the same
constants in `DisplayMessage.kt`. It draws *over* the fog: a ping swallowed by
the mask looks like the tool failed.

`MapTool.PING` also forced a latent bug into the open. Several checks read
`tool != PAN` as "is editing fog", which was true while `PAN`, `REVEAL` and
`HIDE` were the only tools — adding a fourth made those checks start a brush
stroke, and show brush sliders, for a tool with no brush. They now go through
`MapTool.editsFog`.

## Drawings are a list, not a bitmap

Fog is a mask because a session produces thousands of strokes. Drawings are
the opposite case -- a few arrows and circles an evening -- so they are a list
of `Drawing` objects in **map pixels**, persisted as `drawings.json` beside
the fog. Three things fall out of that:

- **The eraser removes whole objects.** A swipe over an arrow takes the arrow,
  head and all. A pixel eraser would leave arrowheads floating without their
  shafts, which nobody wants on a battle map.
- **Lines stay crisp at any zoom.** Both renderers stroke the geometry at the
  current transform instead of scaling a raster.
- **Drawings can be picked up again.** The select tool frames one drawing by
  the box around its points; dragging the body moves it and dragging a corner
  scales every point about the opposite corner, each axis on its own (stroke
  width stays as drawn). Each frame of the gesture is recomputed from the
  drawing as it was at touch-down, so a resize can pass through zero and back
  unharmed, and the whole gesture is one undo step. The TV follows through the
  same `draw` upsert as a shape being dragged out; selection itself is the
  DM's alone and never goes on the wire.
- **Undo is a snapshot of the list.** The lists are immutable and share their
  items, so a snapshot is one array of references (`DrawingLayer`).

Width is chosen in *screen* pixels and converted to map pixels at the zoom the
line is drawn at, so a line looks as thick as the DM picked while drawing it and
then scales with the map like everything else on it.

On the wire, `draw` upserts one drawing by id, `drawpts` extends a pen line in
40 ms batches, `undraw` removes, and `drawset` replaces the lot. Upsert is what
lets a rectangle follow the DM's finger on the TV, and the final upsert on
finger-up repairs anything a receiver missed mid-stroke. Unlike pings they are
state, so `pushFullState` sends `drawset` -- always, even empty, because that is
also what clears the previous map's drawings off a receiver that stayed
connected. The hub asks a provider for them rather than tracking pen points
itself, the same arrangement as the fog snapshot.

They draw **over** the fog, for the same reason pings do. `drawDrawing`
(MapCanvas.kt) and `drawDrawings` (receiver) must agree on round caps and
joins and on the arrowhead, which both derive from the constants in
`DisplayMessage.kt`.

**Undo is one timeline across two layers.** Fog keeps PNG snapshots and
drawings keep lists, but the DM has one pair of buttons and expects them to
step back through whatever was done last. `MapViewModel` records which layer
each edit touched and walks that order; each layer only knows how to undo its
own steps, and a new edit on either one clears the other's redo branch.

## Staying alive in the background

Nothing in this app ever stopped the LAN server or the Cast session — the hub
and its sinks live on the `Application`, started once in `onCreate`. And yet
the TV froze the moment the DM switched to a dice roller. That is Android: a
process with no foreground component is a candidate for the cached-app
freezer, and a frozen process cannot service a socket.

`DisplayService` is the fix, and the interesting decision is its **type**.
Android 14 requires one, and the two plausible choices behave very
differently:

- `dataSync` is the obvious-looking pick and the wrong one. Android 15 caps it
  at six hours in any 24 and then stops the service — which is precisely the
  failure this class exists to prevent, just later in the evening. A long
  session can genuinely reach six hours.
- `connectedDevice` has no such budget and is the honest description: the app
  is driving an external display. Its prerequisite is one of a short list of
  permissions, satisfied by `CHANGE_WIFI_MULTICAST_STATE`, which the app
  already holds for Chromecast discovery.

The service runs **exactly while a map is presented** — `DisplayHub.presenting`
— rather than for the app's lifetime or while a receiver is connected. Not the
app's lifetime, because an ongoing notification with nothing on the TV is
noise. Not receiver-connected, because Android 12+ refuses a foreground-service
start from the background, and a receiver can connect at any time; presenting
a map always happens with the app on screen.

It also holds a `WifiLock`. A foreground service keeps the CPU scheduled but
says nothing about the Wi-Fi chip, and fog updates are bursty enough to look
idle to power management.

`POST_NOTIFICATIONS` is requested but not required. Denied, the service still
runs and the map stays live; the DM just loses the status line and the Stop
button.

## Fog

The mask is a bitmap, not a stroke list. Replaying strokes would make drawing
cost grow through a session, and a three-hour dungeon crawl is a lot of strokes.

Undo is a stack of PNG snapshots. That sounds expensive until you notice the
mask is two-tone — black and transparent — so a 1536 px PNG of it is tens of
kilobytes. Thirty levels of history costs a couple of megabytes.

Rectangles and ovals are the same `FogOp`, not a new message: `shape` says how
to read `pts` -- a polyline for a brush, two opposite corners for a shape. One
op type means one ordering, sequencing and undo path for both. Shapes have no
incremental phase, so they skip the stroke buffer and commit through
`FogEditor.applyOnce` as a single undo step.

Softness is a blur in both cases, but from different bases: `radius * softness`
for a brush, and a capped fraction of the shorter side for a shape, which has
no radius. `SHAPE_SOFTNESS_FACTOR` and its neighbours live in the protocol file
precisely because `applyFogOp` in the receiver has to compute the same number.

**The receiver blurs with `shadowBlur`, not `ctx.filter`.** Android has
`BlurMaskFilter`; the obvious canvas equivalent is
`ctx.filter = 'blur(Npx)'`, and that is what the receiver used to do. Safari
does not implement `CanvasRenderingContext2D.filter` — it accepts the
assignment and silently ignores it — so on an Apple TV or an iPad browser every
soft edge came out hard while the tablet showed it correctly. The replacement
draws the shape *off-screen* with a shadow offset back into view: the shadow is
the blurred copy, and it is the only thing that lands in the visible region.
`shadowBlur` is roughly twice the standard deviation of `filter: blur()`, hence
the `blur * 2`. This costs one scratch canvas and works everywhere.

Chromium *does* support `ctx.filter`, which is why the whole browser test suite
stayed green while the real target was broken. `shapes.js` now runs a second
time under `NO_CANVAS_FILTER=1`, which stubs the property out to behave the way
Safari does.

Strokes are **batched, not sent per touch event**. `FogEditor` buffers points
and flushes every 40 ms; the flush produces one `FogOp` that is both drawn
locally and sent over the wire. Applying the identical op on both sides is what
keeps the tablet and the TV from drifting apart. Undo and redo cannot be
expressed as an op, so those send the whole mask instead.

## Threading

**A `DisplaySink.send` must never block, and must never touch the network on
the calling thread.** Both sinks therefore encode on the caller's thread and
hand the string to an unbounded channel drained by a single coroutine.

This is not a stylistic preference, it is the fix for a bug that cost a full
debugging session. `LanSink.send` used to write to the socket synchronously.
Every fog stroke, grid toggle and curtain originates in `viewModelScope`, which
is `Dispatchers.Main`, and Android answers a blocking socket write there with
`NetworkOnMainThreadException` — which `DisplayHub.broadcast` caught and logged
at warning level. The result was a player view that connected perfectly, showed
the right map, tracked pan and zoom, and silently ignored every reveal. The two
things that worked were the two that never ran on the main thread: the viewport
pump and full-state pushes, both on the hub's own scope.

The single consumer matters too. Independent `launch` calls reach a socket in
whatever order the dispatcher picks, and fog ops applied out of order leave the
receiver's mask quietly wrong.

Fog snapshots (`toPng`) do run on the **main thread** on purpose, even though
they take tens of milliseconds. That is CPU work, not I/O. The mask is mutated
from the main thread while painting, so encoding it anywhere else risks a torn
snapshot mid-stroke; a one-off frame hitch when a receiver connects is the
better trade. The file write that follows *is* on IO, debounced ~1.2 s so a
burst of strokes doesn't hammer flash.

## A trap worth knowing about

Kotlin generates a JVM setter for every non-private `var`, including one marked
`private set`. Writing a function of the same name -- the natural thing to do
when setting a property should also have a side effect, like persisting it or
mirroring it to the TV -- is a duplicate JVM method, and the build fails with
*"Platform declaration clash"*.

This project hit it three times: `setView`, `setBrushSoftness`, `setFogShape`.
The convention is to name those functions `update*`, `apply*` or `select*`
instead, and `tools/check-declaration-clashes.sh` finds any that slip through.

## What is deliberately not here

- **Tiled rendering.** Capping the display render at 2048 px sidesteps it. If
  you want to zoom deep into a 10000 px map, this is the thing to build.
- **A `PresentationSink`** for HDMI second screens. The `DisplaySink` interface
  exists partly so this can be added without touching anything else.
- **Token / miniature tracking.** The TV is the map; real minis sit on it.
- **Multiple maps on screen at once.**
