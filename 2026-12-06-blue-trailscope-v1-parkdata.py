"""Builds the bundled offline park file from OpenStreetMap map data.

Usage: python3 2026-12-06-blue-trailscope-v1-parkdata.py MAP_XML BOUNDARY_XML OUT_JSON RELATION_ID
"""
import json
import sys
import xml.etree.ElementTree as ET

TRAIL_HW = {"path", "footway", "track", "bridleway", "steps"}
POI_AMENITY = {"toilets", "drinking_water", "parking"}


def tags(el):
    return {t.get("k"): t.get("v") for t in el.findall("tag")}


def load(paths):
    nodes, ways, rels = {}, {}, {}
    for p in paths:
        root = ET.parse(p).getroot()
        for n in root.findall("node"):
            nodes[n.get("id")] = (float(n.get("lat")), float(n.get("lon")), tags(n))
        for w in root.findall("way"):
            ways[w.get("id")] = ([nd.get("ref") for nd in w.findall("nd")], tags(w))
        for r in root.findall("relation"):
            rels[r.get("id")] = ([(m.get("type"), m.get("ref"), m.get("role")) for m in r.findall("member")], tags(r))
    return nodes, ways, rels


def geom(ways, nodes, wid):
    if wid not in ways:
        return None
    pts = [[round(nodes[r][0], 6), round(nodes[r][1], 6)] for r in ways[wid][0] if r in nodes]
    return pts if len(pts) > 1 else None


def main():
    map_xml, bound_xml, out, rid = sys.argv[1:5]
    nodes, ways, rels = load([map_xml, bound_xml])
    o = {"boundary": [], "trails": [], "routes": [], "pois": []}

    members, _ = rels[rid]
    for typ, ref, role in members:
        if typ == "way" and role != "inner":
            g = geom(ways, nodes, ref)
            if g:
                o["boundary"].append(g)

    for wid, (refs, t) in ways.items():
        if t.get("highway") in TRAIL_HW:
            g = geom(ways, nodes, wid)
            if g:
                o["trails"].append({"id": "w" + wid, "name": t.get("name", ""), "hw": t["highway"], "coords": g})

    for r_id, (mem, t) in rels.items():
        if r_id == rid or t.get("route") not in ("hiking", "foot"):
            continue
        segs = [g for g in (geom(ways, nodes, ref) for typ, ref, role in mem if typ == "way") if g]
        if segs:
            o["routes"].append({"id": "r" + r_id, "name": t.get("name") or t.get("ref") or "Hiking route", "segs": segs})

    def kind(t):
        if t.get("waterway") == "waterfall":
            return "waterfall"
        if t.get("highway") == "trailhead":
            return "trailhead"
        if t.get("tourism") == "viewpoint":
            return "viewpoint"
        if t.get("natural") == "peak":
            return "peak"
        if t.get("amenity") in POI_AMENITY:
            return t["amenity"]
        return None

    for nid, (lat, lon, t) in nodes.items():
        k = kind(t)
        if k:
            o["pois"].append({"kind": k, "name": t.get("name", ""), "lat": lat, "lon": lon, "height": t.get("height", ""), "ele": t.get("ele", "")})
    for wid, (refs, t) in ways.items():
        k = kind(t)
        if k in ("waterfall", "parking"):
            g = geom(ways, nodes, wid)
            if g:
                lat = sum(p[0] for p in g) / len(g)
                lon = sum(p[1] for p in g) / len(g)
                o["pois"].append({"kind": k, "name": t.get("name", ""), "lat": round(lat, 6), "lon": round(lon, 6), "height": t.get("height", ""), "ele": t.get("ele", "")})

    with open(out, "w") as f:
        json.dump(o, f, separators=(",", ":"))
    print(len(o["boundary"]), "boundary lines,", len(o["trails"]), "trail ways,", len(o["routes"]), "routes,", len(o["pois"]), "points")


if __name__ == "__main__":
    main()
