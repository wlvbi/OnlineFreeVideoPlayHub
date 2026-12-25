import subprocess, urllib.parse, re, concurrent.futures as cf

UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36'


def fetch(u, rng=None, ref=None):
    a = ['curl', '-sSL', '-m', '10', '-A', UA]
    if rng:
        a += ['-r', rng]
    if ref:
        a += ['-e', ref]
    a += ['-o', '-', '-w', '\n%{http_code}', u]
    try:
        p = subprocess.run(a, capture_output=True, timeout=16)
    except Exception:
        return '?', b''
    o = p.stdout.rsplit(b'\n', 1)
    code = o[-1].decode() if len(o) > 1 else '?'
    return code, o[0]


def check(item):
    name, grp, u = item
    try:
        c, body = fetch(u)
        txt = body.decode('utf-8', 'replace')
        if not txt.lstrip().startswith('#EXTM3U'):
            return None
        segs = [l for l in txt.splitlines() if l and not l.startswith('#')]
        if not segs:
            return None
        # try newest first, then oldest, then middle
        order = [len(segs) - 1, 0, len(segs) // 2]
        for idx in order:
            if idx < 0 or idx >= len(segs):
                continue
            s = urllib.parse.urljoin(u, segs[idx])
            c2, data = fetch(s, rng='0-4096', ref=u)
            if data[:1] == b'G':
                return (name, grp, u)
        return None
    except Exception:
        return None


items = []
lines = open('playhub-live.m3u', encoding='utf-8').read().splitlines()
i = 0
while i < len(lines):
    if lines[i].startswith('#EXTINF'):
        m = re.search(r'group-title="([^"]+)",(.*)$', lines[i])
        grp = m.group(1) if m else 'Other'
        name = m.group(2) if m else lines[i]
        items.append((name, grp, lines[i + 1]))
        i += 2
    else:
        i += 1

ok = []
with cf.ThreadPoolExecutor(12) as ex:
    for r in ex.map(check, items):
        if r:
            ok.append(r)

out = ['#EXTM3U']
for name, grp, u in ok:
    out.append('#EXTINF:-1 group-title="%s",%s' % (grp, name))
    out.append(u)
open('playhub-live.m3u', 'w', encoding='utf-8').write('\n'.join(out) + '\n')
print('total %d -> verified %d' % (len(items), len(ok)))
for name, grp, u in ok:
    print('  [%s] %s' % (grp, name))
