"""Render the existing adaptive icon as an SVG for the portal, without duplicating artwork."""

from pathlib import Path
from xml.etree import ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
RES = Path(__file__).resolve().parents[2] / "app/src/main/res/drawable"
PORTAL = Path(__file__).resolve().parents[1]
adaptive = ET.parse(RES / "icon.xml").getroot()
color = adaptive.find("background/color").attrib[ANDROID + "color"]
foreground = adaptive.find("foreground").attrib[ANDROID + "drawable"]
vector = ET.parse(RES / (foreground.removeprefix("@drawable/") + ".xml")).getroot()
if (
    vector.tag != "vector"
    or vector.attrib[ANDROID + "viewportWidth"] != "108"
    or vector.attrib[ANDROID + "viewportHeight"] != "108"
):
    raise ValueError("Unexpected adaptive-icon viewport")

# Adaptive-icon artwork's safe region is inside this 72dp crop.
svg = ET.Element(
    "svg", {"xmlns": "http://www.w3.org/2000/svg", "viewBox": "18 18 72 72", "aria-hidden": "true"}
)
ET.SubElement(
    svg, "rect", {"x": "18", "y": "18", "width": "72", "height": "72", "rx": "15", "fill": color}
)
for child in vector:
    if child.tag != "path":
        raise ValueError("Unsupported Android vector element")
    if set(child.attrib) - {ANDROID + key for key in ("fillColor", "pathData", "fillType")}:
        raise ValueError("Unsupported Android vector path attribute")
    attributes = {
        "fill": child.attrib[ANDROID + "fillColor"],
        "d": " ".join(child.attrib[ANDROID + "pathData"].split()),
    }
    if child.attrib.get(ANDROID + "fillType") == "evenOdd":
        attributes["fill-rule"] = "evenodd"
    ET.SubElement(svg, "path", attributes)
for output in (PORTAL / "public/favicon.svg", PORTAL / "src/assets/logo.svg"):
    output.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(svg).write(output, encoding="unicode")
