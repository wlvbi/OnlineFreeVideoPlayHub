import subprocess, urllib.parse, re

URLS = [
    'http://107.150.60.122/live/cctv1hd.m3u8',
    'http://63.141.230.178:82/gslb/zbdq5.m3u8?id=cctv1hd',
    'http://38.75.136.137:98/gslb/dsdqbv/cctv16hd.m3u8?auth=test20251009',
    'http://192.151.150.154/live/cctv11hd.m3u8',
    'https://liveplay-srs.voc.com.cn/hls/tv/134_180adf.m3u8',
    'https://news.cgtn.com/resource/live/english/cgtn.m3u8',
    'http://74.91.26.218:82/live/cctv1hd.m3u8',
    'http://112.27.5.218:9901/tsfile/live/0111_1.m3u8?key=txiptv&playlive=1&authid=0',
]


def fetch(u, rng=None, referer=None):
    a = ['curl', '-sSL', '-m', '12']
    if rng:
        a += ['-r', rng]
    if referer:
        a += ['-e', referer]
    a += ['-o', '-', '-w', '\n%{http_code}', u]
    p = subprocess.run(a, capture_output=True, timeout=18)
    o = p.stdout.rsplit(b'\n', 1)
    code = o[-1].decode() if len(o) > 1 else '?'
    return code, o[0]


for u in URLS:
    try:
        c, body = fetch(u)
        txt = body.decode('utf-8', 'replace')
        if not txt.lstrip().startswith('#EXTM3U'):
            print('%-60s manifest=%s NOT_M3U %s' % (u[:58], c, txt[:40].replace('\n', ' ')))
            continue
        segs = [l for l in txt.splitlines() if l and not l.startswith('#')]
        if not segs:
            print('%-60s manifest=%s NO_SEGMENTS' % (u[:58], c))
            continue
        s = urllib.parse.urljoin(u, segs[0])
        c2, data = fetch(s, rng='0-4096', referer=u)
        magic = data[:4].hex()
        ok = data[:1] == b'G'
        print('%-60s man=%s seg=%s bytes=%d ts=%s %s' % (u[:58], c, c2, len(data), ok, s[:70]))
    except Exception as e:
        print('%-60s EXC %s' % (u[:58], str(e)[:60]))
