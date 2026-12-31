"""One size for depth that a network worked out in overlapping groups of pictures.

Every window has its own unknown size. The recorded camera path gives it for windows
that moved enough, and the pictures two windows share tie the sizes together. Needs NumPy.
"""

import math

# A network size beyond this is broken, not a scale.
MAX_LOG_SIZE = math.log(1e6)


def spans(count, window, overlap, start=0):
    """Consecutive windows over `count` pictures. The last one overlaps more if it has to."""
    if not 0 < overlap < window:
        raise ValueError("The overlap must be smaller than the window")
    if count <= window:
        return [range(start, start + count)]
    starts = [*range(0, count - window, window - overlap), count - window]
    return [range(start + first, start + first + window) for first in starts]


def links(windows, depths):
    """Log size of each window against each later one that shares pictures: the median of
    each picture first, so that a picture counts once however many pixels it has.
    The windows must be in order."""
    import numpy as np

    found = []
    pairs = []
    for i, window in enumerate(windows):
        for j in range(i + 1, len(windows)):
            if windows[j].start >= window.stop:
                break
            pairs.append((i, j))
    for i, j in pairs:
        logs, pixels = [], 0
        for picture in range(windows[j].start, windows[i].stop):
            a = depths[i][picture - windows[i].start]
            b = depths[j][picture - windows[j].start]
            both = (a > 0) & (b > 0)
            if both.any():
                logs.append(
                    float(np.median(np.log(a[both].astype(float)) - np.log(b[both].astype(float))))
                )
                pixels += int(both.sum())
        if logs:
            found.append(
                dict(
                    windows=[i, j],
                    log_ratio=float(np.median(logs)),
                    spread_between_pictures=max(logs) - min(logs),
                    pictures=len(logs),
                    pixels=pixels,
                )
            )
    return found


def solve(paths, links):
    """Log size of each window by least squares with equal weights, None if no path reaches it.

    `paths` has the log size from the recorded path, or None. A chain with one path fits
    exactly even if a link in it is wrong, so a small remainder proves nothing there.
    A window with a broken size gets None and passes no size on to others.
    """
    import numpy as np

    def usable(size):
        return size is not None and abs(size) <= MAX_LOG_SIZE

    paths = [path if usable(path) else None for path in paths]
    reached = {i for i, path in enumerate(paths) if path is not None}
    for _ in paths:
        for link in links:
            if reached & set(link["windows"]):
                reached |= set(link["windows"])
    if not reached:
        return [None] * len(paths)
    order = {window: column for column, window in enumerate(sorted(reached))}
    rows, values = [], []
    for i, path in enumerate(paths):
        if path is not None:
            rows.append({order[i]: 1})
            values.append(path)
    for link in links:
        i, j = link["windows"]
        if i in reached:
            rows.append({order[i]: 1, order[j]: -1})
            values.append(link["log_ratio"])
    matrix = np.zeros((len(rows), len(order)))
    for row, entries in zip(matrix, rows):
        for column, value in entries.items():
            row[column] = value
    sizes = np.linalg.lstsq(matrix, np.array(values), rcond=None)[0]
    result = [float(sizes[order[i]]) if i in order else None for i in range(len(paths))]
    broken = {i for i in reached if not usable(result[i])}
    if broken:
        return solve(
            [None if i in broken else path for i, path in enumerate(paths)],
            [link for link in links if not broken & set(link["windows"])],
        )
    return result


def owners(windows, sizes, count):
    """The one window each picture's depth comes from: with a size, and the picture as far
    from its ends as possible. None if no window with a size has the picture."""

    def inside(window, picture):
        return min(picture - window.start, window.stop - 1 - picture)

    result = []
    for picture in range(count):
        fit = [
            (inside(window, picture), -i)
            for i, window in enumerate(windows)
            if picture in window and sizes[i] is not None
        ]
        result.append(-max(fit)[1] if fit else None)
    return result


def combine(windows, depths, paths, count):
    """Depth in metres for each picture, or None, and how the sizes were found."""
    found = links(windows, depths)
    sizes = solve(paths, found)
    chosen = owners(windows, sizes, count)
    metric = [
        None
        if i is None
        else depths[i][picture - windows[i].start].astype(float) / math.exp(sizes[i])
        for picture, i in enumerate(chosen)
    ]
    for link in found:
        i, j = link["windows"]
        link["left_over"] = (
            None if None in (sizes[i], sizes[j]) else link["log_ratio"] - sizes[i] + sizes[j]
        )
    report = [
        dict(
            first=window.start,
            last=window.stop - 1,
            pictures_used=chosen.count(i),
            path_log_size=paths[i],
            log_size=sizes[i],
        )
        for i, window in enumerate(windows)
    ]
    return metric, dict(windows=report, links=found)
