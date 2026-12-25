import re, glob, subprocess, urllib.parse, concurrent.futures as cf, time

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


def cctv_name(n):
    n = re.sub(r'^\s*\d+\s+', '', n).strip()
    n = re.sub(r'\s*\(\d+p\)', '', n)
    m = re.search(r'CCTV[-\s]?(\d+\+?)', n, re.I)
    if m:
        return 'CCTV-' + m.group(1)
    if re.search(r'CGTN', n, re.I):
        return 'CGTN'
    return None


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
        # 取最新和最旧两条：直播边缘最容易 502
        for idx in (len(segs) - 1, 0, len(segs) // 2):
            if not (0 <= idx < len(segs)):
                continue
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
        if not l.startswith('#EXTINF'):
            continue
        raw = l.split(',')[-1]
        name = cctv_name(raw)
        u = d[i + 1].strip() if i + 1 < len(d) else ''
        if not name or not u.startswith('http') or '[' in u or '.m3u8' not in u.lower():
            continue
        if 'jdshipin' in u or u in seen:
            continue
        seen.add(u)
        pool.append((name, u))

# 已知中转站的固定命名，源文件里未必收录
for host in ['http://74.91.26.218:82/live/', 'http://107.150.60.122/live/',
             'http://192.151.150.154/live/']:
    for i in list(range(1, 18)) + [5]:
        key = 'cctv%dhd' % i if i != 5 else 'cctv5phd'
        u = host + key + '.m3u8'
        if u not in seen:
            seen.add(u)
            pool.append(('CCTV-%d' % i if i != 5 else 'CCTV-5+', u))
for i in list(range(1, 18)):
    u = 'http://63.141.230.178:82/gslb/zbdq5.m3u8?id=cctv%dhd' % i
    if u not in seen:
        seen.add(u)
        pool.append(('CCTV-%d' % i, u))

print('pool', len(pool))
ok = []
with cf.ThreadPoolExecutor(12) as ex:
    for r in ex.map(check, pool):
        if r:
            ok.append(r)

by = {}
for name, u in ok:
    by.setdefault(name, [])
    if u not in by[name]:
        by[name].append(u)

print('channels with >=1 source:', len(by))
for name in sorted(by, key=lambda x: (x != 'CCTV-1', x)):
    print('  %-10s %d  %s' % (name, len(by[name]), by[name][0][:80]))

import json
json.dump(by, open('cctv_sources.json', 'w'), ensure_ascii=False, indent=1)
