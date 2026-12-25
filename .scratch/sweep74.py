import subprocess, urllib.parse, concurrent.futures as cf

UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36'
HOST = 'http://74.91.26.218:82/live/'

CCTV = ['cctv%dhd' % i for i in range(1, 18)] + ['cctv5plus', 'cctv5phd', 'cctv17hd', 'cgtnhd', 'cctv4k']
WS = ['dfwshd', 'bjwshd', 'tjwshd', 'lnwshd', 'jlwshd', 'hljwshd', 'sdwshd', 'jswshd', 'ahwshd',
      'dnwshd', 'jxwshd', 'gdwshd', 'gxwshd', 'cqwshd', 'scwshd', 'gzwshd', 'ynwshd', 'gswshd',
      'szwshd', 'hnwshd', 'zjwshd', 'hbwshd', 'snwshd', 'hnws', 'haws', 'hebws', 'nmgws', 'nxws',
      'xjws', 'qhws', 'sxwshd', 'jxws', 'gzws', 'twsws', 'hainanws', 'saws', 'swws', 'henaws']

NAMES = {}
for n in CCTV:
    num = n.replace('cctv', '').replace('hd', '')
    NAMES[n] = 'CCTV-' + num
NAMES['cctv5plus'] = 'CCTV-5+'
NAMES['cctv5phd'] = 'CCTV-5+'
NAMES['cgtnhd'] = 'CGTN'
NAMES['cctv4k'] = 'CCTV-4K'
WSNAME = {
    'dfwshd': '东方卫视', 'bjwshd': '北京卫视', 'tjwshd': '天津卫视', 'lnwshd': '辽宁卫视',
    'jlwshd': '吉林卫视', 'hljwshd': '黑龙江卫视', 'sdwshd': '山东卫视', 'jswshd': '江苏卫视',
    'ahwshd': '安徽卫视', 'dnwshd': '东南卫视', 'jxwshd': '江西卫视', 'gdwshd': '广东卫视',
    'gxwshd': '广西卫视', 'cqwshd': '重庆卫视', 'scwshd': '四川卫视', 'gzwshd': '贵州卫视',
    'ynwshd': '云南卫视', 'gswshd': '甘肃卫视', 'szwshd': '深圳卫视', 'hnwshd': '湖南卫视',
    'zjwshd': '浙江卫视', 'hbwshd': '湖北卫视', 'snwshd': '陕西卫视', 'hnws': '河南卫视',
    'haws': '海南卫视', 'hebws': '河北卫视', 'nmgws': '内蒙古卫视', 'nxws': '宁夏卫视',
    'xjws': '新疆卫视', 'qhws': '青海卫视', 'sxwshd': '山西卫视', 'saws': '山西卫视2',
    'hainanws': '海南卫视2', 'swws': '陕西卫视2', 'henaws': '河南卫视2',
}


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
    return (o[-1].decode() if len(o) > 1 else '?'), o[0]


def check(key):
    u = HOST + key + '.m3u8'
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
                name = WSNAME.get(key) or NAMES.get(key) or key
                grp = 'CCTV' if key.startswith('cctv') or key.startswith('cgt') else '卫视'
                return (name, grp, u)
    return None


keys = CCTV + WS
ok = []
with cf.ThreadPoolExecutor(12) as ex:
    for r in ex.map(check, keys):
        if r:
            ok.append(r)

print('swept %d -> ok %d' % (len(keys), len(ok)))
for name, grp, u in ok:
    print('  [%s] %s -> %s' % (grp, name, u))
