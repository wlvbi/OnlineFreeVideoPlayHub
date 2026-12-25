import subprocess, urllib.parse, re, glob, concurrent.futures as cf

UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36'
FILES = ['cn.m3u', 'zh.m3u'] + glob.glob('src_*')


def fetch(u, rng=None, ref=None):
    a = ['curl', '-sSL', '-m', '9', '-A', UA]
    if rng:
        a += ['-r', rng]
    if ref:
        a += ['-e', ref]
    a += ['-o', '-', '-w', '\n%{http_code}', u]
    try:
        p = subprocess.run(a, capture_output=True, timeout=15)
    except Exception:
        return '?', b''
    o = p.stdout.rsplit(b'\n', 1)
    return (o[-1].decode() if len(o) > 1 else '?'), o[0]


def clean(n):
    n = re.sub(r'^\s*\d+\s+', '', n).strip()
    n = re.sub(r'\s*\(\d+p\)', '', n)
    return n


def check(item):
    name, u = item
    try:
        c, body = fetch(u)
        txt = body.decode('utf-8', 'replace')
        if not txt.lstrip().startswith('#EXTM3U'):
            return None
        segs = [l for l in txt.splitlines() if l and not l.startswith('#')]
        if not segs:
            return None
        for idx in (len(segs) - 1, len(segs) // 2, 0):
            if 0 <= idx < len(segs):
                s = urllib.parse.urljoin(u, segs[idx])
                c2, data = fetch(s, rng='0-4096', ref=u)
                if data[:1] == b'G':
                    return (name, u)
        return None
    except Exception:
        return None


pool = []
seen = set()
for f in FILES:
    try:
        d = open(f, 'rb').read().decode('utf-8', 'replace').splitlines()
    except Exception:
        continue
    for i, l in enumerate(d):
        if l.startswith('#EXTINF'):
            name = clean(l.split(',')[-1])
            u = d[i + 1].strip() if i + 1 < len(d) else ''
            if not u.startswith('http') or '[' in u or '.m3u8' not in u.lower():
                continue
            if not re.search(r'CCTV|CGTN|卫视', name, re.I):
                continue
            if u in seen:
                continue
            seen.add(u)
            pool.append((name, u))

print('pool', len(pool))
ok = []
with cf.ThreadPoolExecutor(16) as ex:
    for r in ex.map(check, pool):
        if r:
            ok.append(r)

byname = {}
for name, u in ok:
    if name not in byname:
        byname[name] = u

out = ['#EXTM3U']
for name, u in byname.items():
    grp = 'CCTV' if re.search(r'CCTV|CGTN', name, re.I) else '卫视'
    out.append('#EXTINF:-1 group-title="%s",%s' % (grp, name))
    out.append(u)
open('playhub-live.m3u', 'w', encoding='utf-8').write('\n'.join(out) + '\n')
print('verified', len(byname))
for name, u in byname.items():
    print('  %s -> %s' % (name, u))
