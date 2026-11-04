#!/usr/bin/env python3
"""Regenerate the missing BUS trajectory segments for a Pseudo-PFLOW Ver3.0 city.

Why this is needed
------------------
`TripGenerator_WebAPI_refactor.extractNodesFromMixedResults` classifies any route
feature that carries a `station` name as rail, routes it on the *railway* network
and labels it TRAIN. Bus stops carry station names too, so bus segments are routed
on a network they do not belong to, the lookup returns null, and no nodes are
emitted -- the code says as much:

    // nodes may be empty for bus-only routes without railway network coverage

Result: trip files contain BUS legs, trajectories contain zero BUS points, and the
travellers teleport from boarding stop to alighting stop.

What this does
--------------
Only BUS legs are rebuilt; every existing point is preserved byte-for-byte. For
each BUS leg in the trip file we route origin->destination on the DRM road network,
stamp the nodes between the leg's departure time and the next leg's departure, and
merge the new points into the person's trajectory in time order.

The same (origin, destination) stop pair recurs across passengers -- 125,009 bus
legs in city 11237 reduce to 28,045 distinct pairs (77.6% duplication) -- so routes
are cached and each pair is solved once.

Limitation: DRM is a road network, so the path is the shortest road route between
stops, not the surveyed bus alignment. Stop spacing is short (median 0.44 km in
11237) so the deviation is small, but it is an approximation.
"""
from __future__ import annotations

import argparse, bisect, json, math, os, sys, time
from concurrent.futures import ProcessPoolExecutor, as_completed
from collections import defaultdict
from pathlib import Path

BUS = 5
BUS_SPEED_KMH = 20.0
EARTH_KM_PER_DEG_LAT = 111.0


def km(lon1, lat1, lon2, lat2):
    mlat = math.radians((lat1 + lat2) / 2)
    return math.hypot((lon2 - lon1) * EARTH_KM_PER_DEG_LAT * math.cos(mlat),
                      (lat2 - lat1) * EARTH_KM_PER_DEG_LAT)


class RoadNetwork:
    """Minimal DRM reader + A* over node coordinates."""

    def __init__(self, tsv: Path, bbox=None):
        self.adj = defaultdict(list)       # node -> [(node, cost_s, )]
        self.xy = {}                       # node -> (lon, lat)
        self._grid = defaultdict(list)
        self.load(tsv, bbox)

    def load(self, tsv: Path, bbox):
        n = 0
        with tsv.open() as f:
            for line in f:
                p = line.rstrip("\n").split("\t")
                if len(p) < 11:
                    continue
                a, b = p[1], p[2]
                try:
                    ax, ay, bx, by = float(p[8]), float(p[9]), float(p[10 - 0]), float(p[11 - 0])
                except (ValueError, IndexError):
                    continue
                if bbox and not (bbox[0] <= ax <= bbox[2] and bbox[1] <= ay <= bbox[3]):
                    continue
                d = km(ax, ay, bx, by)
                t = d / BUS_SPEED_KMH * 3600   # average bus running speed
                self.adj[a].append((b, t))
                self.adj[b].append((a, t))
                self.xy[a] = (ax, ay)
                self.xy[b] = (bx, by)
                n += 1
        for nd, (x, y) in self.xy.items():
            self._grid[(int(x * 100), int(y * 100))].append(nd)
        self.links = n

    def nearest(self, lon, lat, max_km=1.5):
        best, bd = None, max_km
        gx, gy = int(lon * 100), int(lat * 100)
        for r in range(0, 4):
            for i in range(gx - r, gx + r + 1):
                for j in range(gy - r, gy + r + 1):
                    for nd in self._grid.get((i, j), ()):
                        x, y = self.xy[nd]
                        d = km(lon, lat, x, y)
                        if d < bd:
                            best, bd = nd, d
            if best:
                return best
        return best

    def astar(self, s, g, limit=20000):
        import heapq
        if s == g:
            return [s]
        gx, gy = self.xy[g]
        h = lambda n: km(*self.xy[n], gx, gy) / 20.0 * 3600
        open_h = [(h(s), 0.0, s)]
        best = {s: 0.0}
        came = {}
        seen = 0
        while open_h:
            _, c, n = heapq.heappop(open_h)
            if n == g:
                path = [n]
                while n in came:
                    n = came[n]; path.append(n)
                return path[::-1]
            if c > best.get(n, 1e18):
                continue
            seen += 1
            if seen > limit:
                return None
            for m, w in self.adj[n]:
                nc = c + w
                if nc < best.get(m, 1e18):
                    best[m] = nc; came[m] = n
                    heapq.heappush(open_h, (nc + h(m), nc, m))
        return None


def collect_bus_legs(trip: Path):
    """person -> [(dep, olon, olat, dlon, dlat, purpose)] and all leg dep times."""
    legs = defaultdict(list); alldeps = defaultdict(list)
    with trip.open() as f:
        for line in f:
            c = line.rstrip("\n").split(",")
            if len(c) < 12:
                continue
            alldeps[c[0]].append(int(c[1]))
            if int(c[6]) == BUS:
                legs[c[0]].append((int(c[1]), float(c[2]), float(c[3]),
                                   float(c[4]), float(c[5]), int(c[7])))
    return legs, alldeps


NET = None   # set in the parent, inherited by forked workers


def process_city(args):
    city, trip, traj, out, base_date, limit = args
    trip, traj, out = Path(trip), Path(traj), Path(out)
    t0 = time.time()
    legs, alldeps = collect_bus_legs(trip)
    if limit:
        keep = set(list(legs)[:limit])
        legs = {k: v for k, v in legs.items() if k in keep}
    nleg = sum(len(v) for v in legs.values())
    if nleg == 0:
        return {"city": city, "bus_legs": 0, "skipped": "no bus legs"}

    pairs = {(l[1], l[2], l[3], l[4]) for v in legs.values() for l in v}
    cache = {}; miss = 0
    for key in pairs:
        s_ = NET.nearest(key[0], key[1]); g_ = NET.nearest(key[2], key[3])
        path = NET.astar(s_, g_) if (s_ and g_) else None
        if path is None:
            miss += 1; cache[key] = None
        else:
            cache[key] = [NET.xy[n] for n in path]

    import datetime
    base = datetime.datetime.strptime(base_date, "%Y-%m-%d")
    base_ms = int(base.timestamp() * 1000)

    # --- Option A anchoring -------------------------------------------------
    # The trip file's dep_time and the trajectory's own timing disagree: for
    # 15.6% of bus legs in city 11237 the preceding leg's trajectory is still
    # in motion at the declared departure (median 62s, p95 219s, max 298s of
    # overrun). Trusting dep_time therefore drops bus points on top of a
    # traveller who is still somewhere else, which is what produced the
    # bus<->train ping-pong jumps. So anchor each bus leg to when the existing
    # trajectory actually stops moving, and derive its duration from the route
    # length rather than from the declared gap.
    RUN_GAP = 300          # points closer than this are one continuous movement
    MAX_SHIFT = 300        # never push a leg further than the measured overrun
                           # (median 62s, p95 219s, max 298s in city 11237);
                           # without this the walk below runs to the end of the
                           # day, because trajectory points are seconds apart.
    existing = defaultdict(list)
    with traj.open("rb") as f:
        for line in f:
            c = line.split(b",", 3)
            pid = c[0].decode()
            if pid in legs:
                existing[pid].append((int(c[1]) - base_ms) // 1000)
    for v in existing.values():
        v.sort()

    def anchor(pid, dep):
        """First instant at/after dep when the traveller is not mid-movement."""
        ts = existing.get(pid)
        if not ts:
            return dep
        i = bisect.bisect_left(ts, dep)
        if i == 0 or i >= len(ts):
            return dep
        limit = dep + MAX_SHIFT
        t = dep
        while (i < len(ts) and ts[i] <= limit
               and ts[i] - ts[i - 1] < RUN_GAP and ts[i] > t):
            t = ts[i]; i += 1
        return t

    newpts = defaultdict(list)
    shifted = 0
    for pid, ls in legs.items():
        for dep, ox, oy, dx, dy, purpose in ls:
            pts = cache[(ox, oy, dx, dy)]
            if not pts or len(pts) < 2:
                continue
            start = anchor(pid, dep)
            if start > dep:
                shifted += 1
            dist = sum(km(pts[i][0], pts[i][1], pts[i + 1][0], pts[i + 1][1])
                       for i in range(len(pts) - 1))
            span = max(60.0, dist / BUS_SPEED_KMH * 3600)
            for k, (x, y) in enumerate(pts):
                tsec = start + span * k / (len(pts) - 1)
                ms = base_ms + int(tsec * 1000)
                dt = (base + datetime.timedelta(seconds=tsec)).strftime("%Y-%m-%d %H:%M:%S")
                newpts[pid].append((ms, dt, x, y, purpose))
    existing.clear()

    written = kept = added = 0
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_suffix(out.suffix + ".part")

    def eol_of(line):
        return b"\r\n" if line.endswith(b"\r\n") else (b"\n" if line.endswith(b"\n") else b"")

    with traj.open("rb") as src, tmp.open("wb") as dst:
        cur = None; buf = []
        def flush(pid, buf):
            nonlocal written, kept, added
            pts = sorted(newpts.get(pid, ()), key=lambda r: r[0])
            kept += len(buf)
            if not pts:
                for l in buf:
                    dst.write(l); written += 1
                return
            eol = eol_of(buf[0]) if buf else b"\r\n"
            occ = buf[0].split(b",")[7].decode() if buf else "WORKER"
            k = 0
            for l in buf:
                ms = int(l.split(b",", 2)[1])
                while k < len(pts) and pts[k][0] <= ms:
                    pp = pts[k]
                    dst.write(f"{pid},{pp[0]},{pp[1]},{pp[2]:.6f},{pp[3]:.6f},{BUS},{pp[4]},{occ},".encode() + eol)
                    written += 1; added += 1; k += 1
                dst.write(l); written += 1
            while k < len(pts):
                pp = pts[k]
                dst.write(f"{pid},{pp[0]},{pp[1]},{pp[2]:.6f},{pp[3]:.6f},{BUS},{pp[4]},{occ},".encode() + eol)
                written += 1; added += 1; k += 1
        for line in src:
            pid = line.split(b",", 1)[0].decode()
            if pid != cur:
                if cur is not None:
                    flush(cur, buf)
                cur = pid; buf = []
            buf.append(line)
        if cur is not None:
            flush(cur, buf)
    tmp.rename(out)
    return {"city": city, "bus_legs": nleg, "bus_persons": len(legs),
            "distinct_pairs": len(pairs), "unroutable_pairs": miss,
            "points_added": added, "rows_in": kept, "rows_out": written,
            "legs_time_shifted": shifted,
            "sec": round(time.time() - t0, 1)}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--pref", type=int, required=True, help="prefecture code 1-47")
    ap.add_argument("--root", type=Path, default=Path("/mnt/free/Pseudo-PFLOW-ver3"))
    ap.add_argument("--drm-dir", type=Path,
                    default=Path("/mnt/large/data/PseudoPFLOW/processing/network"))
    ap.add_argument("--out-root", type=Path, required=True)
    ap.add_argument("--cities", nargs="*", help="restrict to these city codes")
    ap.add_argument("--base-date", default="2020-10-01")
    ap.add_argument("--limit-persons", type=int, default=0)
    ap.add_argument("--jobs", type=int, default=4)
    ap.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()

    pdir = a.root / f"pref_{a.pref:02d}"
    tdir = next((d for d in pdir.rglob("trip") if d.is_dir()), None)
    jdir = next((d for d in pdir.rglob("trajectory") if d.is_dir()), None)
    if not tdir or not jdir:
        print(f"ERROR: trip/trajectory not found under {pdir}", file=sys.stderr)
        return 1

    tasks = []
    for t in sorted(tdir.rglob("trip_*.csv")):
        city = t.stem.replace("trip_", "")
        if a.cities and city not in a.cities:
            continue
        j = next((p for p in jdir.rglob(f"trajectory_{city}.csv")), None)
        if j is None:
            print(f"  WARN {city}: no trajectory, skipping", file=sys.stderr); continue
        out = a.out_root / f"pref_{a.pref:02d}" / f"trajectory_{city}.csv"
        tasks.append((city, str(t), str(j), str(out), a.base_date, a.limit_persons))

    print(f"prefecture {a.pref:02d}: {len(tasks)} cities")
    for c, t, j, o, *_ in tasks:
        print(f"  {c}  trip={Path(t).stat().st_size/2**20:.0f}MB  traj={Path(j).stat().st_size/2**30:.2f}GB")
    if a.dry_run or not tasks:
        return 0

    drm = a.drm_dir / f"drm_{a.pref:02d}.tsv"
    print(f"loading {drm} ...", flush=True)
    t0 = time.time()
    global NET
    NET = RoadNetwork(drm, None)
    print(f"  {NET.links:,} links / {len(NET.xy):,} nodes  ({time.time()-t0:.1f}s)", flush=True)

    results = []
    if a.jobs > 1 and len(tasks) > 1:
        with ProcessPoolExecutor(max_workers=a.jobs) as ex:
            futs = {ex.submit(process_city, t): t[0] for t in tasks}
            for i, f in enumerate(as_completed(futs), 1):
                r = f.result(); results.append(r)
                print(f"  [{i}/{len(tasks)}] {r['city']}  legs={r.get('bus_legs',0):,}  "
                      f"added={r.get('points_added',0):,}  miss={r.get('unroutable_pairs',0):,}  "
                      f"({r.get('sec','-')}s)", flush=True)
    else:
        for i, t in enumerate(tasks, 1):
            r = process_city(t); results.append(r)
            print(f"  [{i}/{len(tasks)}] {r['city']}  legs={r.get('bus_legs',0):,}  "
                  f"added={r.get('points_added',0):,}  miss={r.get('unroutable_pairs',0):,}  "
                  f"({r.get('sec','-')}s)", flush=True)

    a.out_root.mkdir(parents=True, exist_ok=True)
    rep = {"pref": a.pref, "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
           "cities": results,
           "total_points_added": sum(r.get("points_added", 0) for r in results),
           "total_unroutable": sum(r.get("unroutable_pairs", 0) for r in results),
           "elapsed_sec": round(time.time() - t0, 1)}
    (a.out_root / f"_report_pref{a.pref:02d}.json").write_text(
        json.dumps(rep, ensure_ascii=False, indent=2))
    print(f"\n追加 {rep['total_points_added']:,} 点 / 経路失敗 {rep['total_unroutable']:,} "
          f"/ {rep['elapsed_sec']/60:.1f} 分")
    return 0


if __name__ == "__main__":
    sys.exit(main())
