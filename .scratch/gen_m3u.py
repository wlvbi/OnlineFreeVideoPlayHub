import re, glob, subprocess, concurrent.futures as cf

cands = []
for f in glob.glob('src_*'):
    d = open(f, 'rb').read().decode('utf-8', 'replace').splitlines()
    for i, l in enumerate(d):
        if l.startswith('#EXTINF'):
            n = l.split(',')[-1].strip()
            u = d[i + 1].strip() if i + 1 < len(d) else ''
            if u.startswith('http') and '[' not in u:
                cands.append((n, u))

seen = set()
pick = []
for t in cands:
    if t[1] in seen:
        continue
    seen.add(t[1])
    if re.search(r'CCTV|CGTN|卫视', t[0], re.I):
        pick.append(t)


def probe(t):
    n, u = t
    try:
        r = subprocess.run(
            ['curl', '-sSL', '-m', '8', '-r', '0-200', '-o', '-', '-w', '\n%{http_code}', u],
            capture_output=True, timeout=12)
        o = r.stdout.rsplit(b'\n', 1)
        d = o[0]
        if d.lstrip().startswith(b'#EXTM3U') or d[:1] == b'G':
            return (n, u)
    except Exception:
        pass
    return None


ok = []
with cf.ThreadPoolExecutor(24) as ex:
    for r in ex.map(probe, pick):
        if r:
            ok.append(r)


def clean(n):
    n = re.sub(r'^\s*\d+\s+', '', n).strip()
    n = re.sub(r'\s*\(\d+p\)', '', n)
    return n


seen = set()
lines = ['#EXTM3U']
for n, u in ok:
    n = clean(n)
    if n in seen:
        continue
    seen.add(n)
    grp = 'CCTV' if re.search(r'CCTV|CGTN', n, re.I) else '卫视'
    lines.append('#EXTINF:-1 group-title="%s",%s' % (grp, n))
    lines.append(u)

open('playhub-live.m3u', 'w', encoding='utf-8').write('\n'.join(lines) + '\n')
print('channels:', len(seen))
