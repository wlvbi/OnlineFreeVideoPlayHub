import subprocess, urllib.parse, re

UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36'


def fetch(u, rng=None, ua=UA, referer=None):
    a = ['curl', '-sSL', '-m', '10']
    if rng:
        a += ['-r', rng]
    if ua:
        a += ['-A', ua]
    if referer:
        a += ['-e', referer]
    a += ['-o', '-', '-w', '\n%{http_code}', u]
    p = subprocess.run(a, capture_output=True, timeout=16)
    o = p.stdout.rsplit(b'\n', 1)
    code = o[-1].decode() if len(o) > 1 else '?'
    return code, o[0]


print('=== segment with browser UA ===')
for u in ['http://107.150.60.122/live/cctv1hd.m3u8',
          'http://63.141.230.178:82/gslb/zbdq5.m3u8?id=cctv1hd',
          'https://liveplay-srs.voc.com.cn/hls/tv/134_180adf.m3u8']:
    try:
        c, body = fetch(u)
        txt = body.decode('utf-8', 'replace')
        segs = [l for l in txt.splitlines() if l and not l.startswith('#')]
        if not segs:
            print('no segs', u)
            continue
        s = urllib.parse.urljoin(u, segs[-1])
        c2, data = fetch(s, rng='0-4096', referer=u)
        print('%-50s seg=%s n=%d ts=%s' % (u[:48], c2, len(data), data[:1] == b'G'))
    except Exception as e:
        print('EXC', u, e)


print('=== txiptv channel sweep ===')
found = []
for i in list(range(1, 40)):
    cid = '%04d_1' % i
    u = 'http://112.27.5.218:9901/tsfile/live/%s.m3u8?key=txiptv' % cid
    c, body = fetch(u, rng='0-300')
    txt = body.decode('utf-8', 'replace')
    if txt.lstrip().startswith('#EXTM3U'):
        name = ''
        for l in txt.splitlines():
            if l.startswith('#EXTINF'):
                name = l.split(',')[-1]
                break
        found.append((cid, name))
print('found', len(found))
for c, n in found[:40]:
    print(' ', c, n)
