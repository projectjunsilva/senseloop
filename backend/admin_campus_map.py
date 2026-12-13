"""Render the game map's Gaesin campus snapshot without external tiles.

The bundled GeoJSON is clipped to OpenStreetMap relation 6705106.
Source: https://www.openstreetmap.org/relation/6705106
© OpenStreetMap contributors, ODbL 1.0 (https://www.openstreetmap.org/copyright).
"""

import json
from base64 import b64encode
from collections import defaultdict
from hashlib import sha256
from math import asinh, radians, tan
from pathlib import Path


def project(latitude, longitude):
    """Project WGS84 degrees to Web Mercator coordinates."""
    return radians(longitude), -asinh(tan(radians(latitude)))


FEATURES = json.loads(Path(__file__).with_suffix(".geojson").read_text(encoding="utf-8"))["features"]
CAMPUS = next(item["geometry"]["coordinates"][0] for item in FEATURES
              if item["properties"]["kind"] == "campus")
# Keep a little room for marker labels and zoom controls around the campus.
PADDING = 0.0008
NORTH = max(lat for _, lat in CAMPUS) + PADDING
SOUTH = min(lat for _, lat in CAMPUS) - PADDING
WEST = min(lon for lon, _ in CAMPUS) - PADDING
EAST = max(lon for lon, _ in CAMPUS) + PADDING
LEFT, TOP = project(NORTH, WEST)
RIGHT, BOTTOM = project(SOUTH, EAST)
WIDTH, HEIGHT = RIGHT - LEFT, BOTTOM - TOP
ASPECT_RATIO = WIDTH / HEIGHT


def map_point(latitude, longitude):
    x, y = project(latitude, longitude)
    return (x - LEFT) * 100 / WIDTH, (y - TOP) * 100 / HEIGHT


def position(latitude, longitude):
    """Return a percent position on the map, or None outside its extent."""
    if not (SOUTH <= latitude <= NORTH and WEST <= longitude <= EAST):
        return None
    return map_point(latitude, longitude)


def svg_path(points):
    return "M" + " ".join(f"{x:.3f},{y:.3f}" for x, y in
                          (map_point(lat, lon) for lon, lat in points))


def render_basemap():
    paths = defaultdict(list)
    for item in FEATURES:
        kind = item["properties"]["kind"]
        geom = item["geometry"]
        if geom["type"] == "Polygon":
            paths[f"{kind}-area"].append("".join(svg_path(ring) + "Z" for ring in geom["coordinates"]))
        elif geom["type"] == "LineString":
            paths[f"{kind}-line"].append(svg_path(geom["coordinates"]))

    return (
        '<svg class="campus-basemap" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">'
        + "".join(
            f'<g class="{layer}" fill-rule="evenodd">'
            + "".join(f'<path vector-effect="non-scaling-stroke" d="{path}"/>' for path in paths[layer])
            + "</g>"
            for layer in ("campus-area", "green-area", "water-area", "building-area",
                          "road-area", "path-area", "path-line", "road-line")
            if paths[layer]
        )
        + f'<path class="campus-outline" vector-effect="non-scaling-stroke" d="{svg_path(CAMPUS)}Z"/>'
        + "</svg>"
    )


BASEMAP_HTML = render_basemap()
SCRIPT = Path(__file__).with_suffix(".js").read_text(encoding="utf-8")
SCRIPT_HTML = f"<script>{SCRIPT}</script>"
SCRIPT_HASH = b64encode(sha256(SCRIPT.encode("utf-8")).digest()).decode("ascii")
