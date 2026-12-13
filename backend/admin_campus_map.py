"""A fixed OpenStreetMap viewport for CBNU's Gaesin campus."""

from math import asinh, ceil, floor, pi, radians, tan


TILE_ORIGIN = "https://tile.openstreetmap.org"
ZOOM = 16


def tile_coordinates(latitude, longitude):
    """Project WGS84 degrees to fractional Web Mercator tile coordinates."""
    scale = 2**ZOOM
    x = (longitude + 180) * scale / 360
    y = (1 - asinh(tan(radians(latitude))) / pi) * scale / 2
    return x, y


NORTH, WEST, SOUTH, EAST = 36.635, 127.448, 36.623, 127.468
LEFT, TOP = tile_coordinates(NORTH, WEST)
RIGHT, BOTTOM = tile_coordinates(SOUTH, EAST)
WIDTH, HEIGHT = RIGHT - LEFT, BOTTOM - TOP
ASPECT_RATIO = WIDTH / HEIGHT


def position(latitude, longitude):
    """Return a percent position on the map, or None outside its extent."""
    if not (SOUTH <= latitude <= NORTH and WEST <= longitude <= EAST):
        return None
    x, y = tile_coordinates(latitude, longitude)
    return (x - LEFT) * 100 / WIDTH, (y - TOP) * 100 / HEIGHT


TILES_HTML = "".join(
    f'<img src="{TILE_ORIGIN}/{ZOOM}/{x}/{y}.png" alt="" loading="lazy" decoding="async"'
    f' style="left:{(x - LEFT) * 100 / WIDTH:.6f}%;top:{(y - TOP) * 100 / HEIGHT:.6f}%;'
    f'width:{100 / WIDTH:.6f}%;height:{100 / HEIGHT:.6f}%">'
    for y in range(floor(TOP), ceil(BOTTOM))
    for x in range(floor(LEFT), ceil(RIGHT))
)
