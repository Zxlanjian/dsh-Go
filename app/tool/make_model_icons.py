#!/usr/bin/env python3
"""Generates lib/ui/chat/model_icons.g.dart from the SVG masters in assets/model_icons/.

Run from app/:

    python3 tool/make_model_icons.py

The masters are lobe-icons' monochrome marks (@lobehub/icons-static-svg, MIT, see
assets/model_icons/LICENSE): a 24 x 24 viewBox, `fill="currentColor"`, even-odd fill,
one or more `<path d=...>`, some with `fill-opacity`. Every path command (absolute and
relative M L H V C S Q T A Z) is rewritten as absolute moveTo / lineTo / cubicTo, arcs
as cubics, so the widget paints them with the theme's colour. Pure Python, no
dependencies.
"""
import math
import os
import re

APP = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(APP, 'assets', 'model_icons')
OUT = os.path.join(APP, 'lib', 'ui', 'chat', 'model_icons.g.dart')

# master file -> Dart name, in the order the enum lists them.
ICONS = [
    ('deepseek', 'deepseek'),
    ('openai', 'openai'),
    ('claude', 'claude'),
    ('gemini', 'gemini'),
    ('qwen', 'qwen'),
    ('zhipu', 'zhipu'),
    ('kimi', 'kimi'),
    ('doubao', 'doubao'),
    ('minimax', 'minimax'),
    ('grok', 'grok'),
    ('meta', 'meta'),
    ('mistral', 'mistral'),
]

NUM = re.compile(r'[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?')


class Tokens:
    def __init__(self, d):
        self.d, self.i = d, 0

    def skip(self):
        while self.i < len(self.d) and self.d[self.i] in ' ,\t\r\n':
            self.i += 1

    def command(self):
        self.skip()
        if self.i < len(self.d) and self.d[self.i].isalpha():
            self.i += 1
            return self.d[self.i - 1]
        return None

    def more(self):
        self.skip()
        return self.i < len(self.d) and not self.d[self.i].isalpha()

    def num(self):
        self.skip()
        m = NUM.match(self.d, self.i)
        if not m:
            raise ValueError(f'number expected at {self.i}: {self.d[self.i:self.i + 12]!r}')
        self.i = m.end()
        return float(m.group())

    def flag(self):
        self.skip()
        c = self.d[self.i]
        if c not in '01':
            raise ValueError(f'arc flag expected at {self.i}')
        self.i += 1
        return c == '1'


def arc_to_cubics(p0, rx, ry, phi, large, sweep, p1):
    """SVG arc (implementation notes F.6) as cubic segments."""
    x0, y0 = p0
    x1, y1 = p1
    if (x0, y0) == (x1, y1):
        return []
    rx, ry = abs(rx), abs(ry)
    if rx == 0 or ry == 0:
        return [(p0, p1, p1)]
    cp, sp = math.cos(math.radians(phi)), math.sin(math.radians(phi))
    dx, dy = (x0 - x1) / 2, (y0 - y1) / 2
    x1p, y1p = cp * dx + sp * dy, -sp * dx + cp * dy
    lam = (x1p / rx) ** 2 + (y1p / ry) ** 2
    if lam > 1:
        rx, ry = rx * math.sqrt(lam), ry * math.sqrt(lam)
    num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
    den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
    co = math.sqrt(max(0.0, num / den))
    if large == sweep:
        co = -co
    cxp, cyp = co * rx * y1p / ry, -co * ry * x1p / rx
    cx = cp * cxp - sp * cyp + (x0 + x1) / 2
    cy = sp * cxp + cp * cyp + (y0 + y1) / 2

    def angle(ux, uy, vx, vy):
        a = math.atan2(ux * vy - uy * vx, ux * vx + uy * vy)
        return a

    t1 = angle(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry)
    dt = angle((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
    if not sweep and dt > 0:
        dt -= 2 * math.pi
    elif sweep and dt < 0:
        dt += 2 * math.pi
    n = max(1, math.ceil(abs(dt) / (math.pi / 2) - 1e-9))
    step = dt / n
    k = 4 / 3 * math.tan(step / 4)

    def point(t):
        x, y = rx * math.cos(t), ry * math.sin(t)
        return (cp * x - sp * y + cx, sp * x + cp * y + cy)

    def deriv(t):
        x, y = -rx * math.sin(t), ry * math.cos(t)
        return (cp * x - sp * y, sp * x + cp * y)

    out, t = [], t1
    for _ in range(n):
        a, b = point(t), point(t + step)
        da, db = deriv(t), deriv(t + step)
        out.append(((a[0] + k * da[0], a[1] + k * da[1]), (b[0] - k * db[0], b[1] - k * db[1]), b))
        t += step
    # Land exactly on the end point the master names.
    c1, c2, _ = out[-1]
    out[-1] = (c1, c2, (x1, y1))
    return out


def parse(d):
    """[('M', (x, y)) | ('L', (x, y)) | ('C', c1, c2, p) | ('Z',)] in absolute coordinates."""
    t = Tokens(d)
    ops = []
    cur = start = (0.0, 0.0)
    last_c = last_q = None  # reflected control points for S / T
    cmd = None
    while True:
        c = t.command()
        if c is None:
            if not t.more():
                break
            if cmd is None:
                raise ValueError('path must start with a command')
            c = cmd
        cmd = c
        rel = c.islower()
        C = c.upper()
        if C == 'Z':
            ops.append(('Z',))
            cur = start
            last_c = last_q = None
            continue

        def pt():
            x, y = t.num(), t.num()
            return (cur[0] + x, cur[1] + y) if rel else (x, y)

        first = True
        while first or t.more():
            first = False
            nc = nq = None
            if C == 'M':
                cur = start = pt()
                ops.append(('M', cur))
                C = 'L'  # further pairs are line-tos
                cmd = 'l' if rel else 'L'
            elif C == 'L':
                cur = pt()
                ops.append(('L', cur))
            elif C == 'H':
                x = t.num()
                cur = (cur[0] + x if rel else x, cur[1])
                ops.append(('L', cur))
            elif C == 'V':
                y = t.num()
                cur = (cur[0], cur[1] + y if rel else y)
                ops.append(('L', cur))
            elif C == 'C':
                c1, c2, p = pt(), pt(), pt()
                ops.append(('C', c1, c2, p))
                cur, nc = p, c2
            elif C == 'S':
                c1 = (2 * cur[0] - last_c[0], 2 * cur[1] - last_c[1]) if last_c else cur
                c2, p = pt(), pt()
                ops.append(('C', c1, c2, p))
                cur, nc = p, c2
            elif C in 'QT':
                if C == 'Q':
                    q = pt()
                else:
                    q = (2 * cur[0] - last_q[0], 2 * cur[1] - last_q[1]) if last_q else cur
                p = pt()
                c1 = (cur[0] + 2 / 3 * (q[0] - cur[0]), cur[1] + 2 / 3 * (q[1] - cur[1]))
                c2 = (p[0] + 2 / 3 * (q[0] - p[0]), p[1] + 2 / 3 * (q[1] - p[1]))
                ops.append(('C', c1, c2, p))
                cur, nq = p, q
            elif C == 'A':
                rx, ry, phi = t.num(), t.num(), t.num()
                large, sweep = t.flag(), t.flag()
                p = pt()
                for c1, c2, q in arc_to_cubics(cur, rx, ry, phi, large, sweep, p):
                    ops.append(('C', c1, c2, q))
                cur = p
            else:
                raise ValueError(f'unsupported command {c!r}')
            last_c, last_q = nc, nq
    return ops


def f(v):
    s = f'{v:.3f}'.rstrip('0').rstrip('.')
    return '0' if s in ('-0', '') else s


def dart_path(ops, pad='        '):
    lines = ['Path()', f'{pad}..fillType = PathFillType.evenOdd']
    for op in ops:
        if op[0] == 'M':
            lines.append(f'{pad}..moveTo({f(op[1][0])}, {f(op[1][1])})')
        elif op[0] == 'L':
            lines.append(f'{pad}..lineTo({f(op[1][0])}, {f(op[1][1])})')
        elif op[0] == 'C':
            (a, b), (c, d), (e, g) = op[1:]
            lines.append(f'{pad}..cubicTo({f(a)}, {f(b)}, {f(c)}, {f(d)}, {f(e)}, {f(g)})')
        else:
            lines.append(f'{pad}..close()')
    return '\n'.join(lines)


def layers(svg):
    if 'viewBox="0 0 24 24"' not in svg:
        raise ValueError('expected a 24 x 24 viewBox')
    out = []
    for m in re.finditer(r'<path\b([^>]*)>', svg):
        attrs = dict(re.findall(r'([\w-]+)="([^"]*)"', m.group(1)))
        out.append((parse(attrs['d']), float(attrs.get('fill-opacity', '1'))))
    return out


def main():
    body = []
    for file, name in ICONS:
        svg = open(os.path.join(SRC, f'{file}.svg'), encoding='utf-8').read()
        title = re.search(r'<title>([^<]*)</title>', svg).group(1)
        items = []
        for ops, opacity in layers(svg):
            items.append(f'    ModelIconLayer(\n      {dart_path(ops)},\n      {f(opacity)},\n    ),')
        body.append(f'  /// {title} (`assets/model_icons/{file}.svg`).\n'
                    f'  static final {name} = <ModelIconLayer>[\n' + '\n'.join(items) + '\n  ];')
    out = (
        '// GENERATED by tool/make_model_icons.py from assets/model_icons/*.svg.\n'
        '// Do not edit; change the masters and run the tool.\n'
        '//\n'
        '// SPDX-FileCopyrightText: 2023 LobeHub\n'
        '// SPDX-License-Identifier: MIT\n'
        '// lobe-icons (@lobehub/icons-static-svg 1.107.0); see THIRD_PARTY_NOTICES.md.\n'
        '\n'
        '// dart format off\n'
        "import 'dart:ui' show Path, PathFillType;\n"
        '\n'
        '/// One filled shape of a mark in its 24 x 24 grid, at [opacity] of the ink.\n'
        'class ModelIconLayer {\n'
        '  const ModelIconLayer(this.path, this.opacity);\n'
        '  final Path path;\n'
        '  final double opacity;\n'
        '}\n'
        '\n'
        '/// The vendors\' monochrome marks, as filled layers in a 24 x 24 grid.\n'
        'abstract final class ModelIconPaths {\n'
        + '\n\n'.join(body) +
        '\n}\n'
    )
    with open(OUT, 'w', encoding='utf-8', newline='\n') as fh:
        fh.write(out)
    print(f'wrote {os.path.relpath(OUT, APP)} ({len(ICONS)} marks)')


if __name__ == '__main__':
    main()
