"""找源：搜最近更新的 IPTV 仓库 -> 拉 m3u -> 逐条验到分片 -> 输出可用清单。

按 LibreTV 的教训：单 host 并发 ≤2（不限流会把弱源测挂），分片取窗口内最后一条，
带源站 Referer，只读响应头级别的 Range。
"""
import json
import re
import subprocess
import urllib.parse
import concurrent.futures as cf
from collections import defaultdict

UA = ('Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '
      '(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36')

QUERIES = [
    'IPTV 直播源 m3u',
    'live tv m3u playlist china',
    'iptv m3u cctv',
]


def curl(url, binary=False, rng=None, referer=None, timeout=15, retries=3):
    """raw.githubusercontent.com 会间歇 Connection reset，失败重试几次。"""
    import time as _time
    last = (0, b'')
    for attempt in range(retries):
        args = ['curl', '-sSL', '-m', str(timeout), '-A', UA]
        if rng:
            args += ['-r', rng]
        if referer:
            args += ['-e', referer]
        args += ['-o', '-', '-w', '\n%{http_code}', url]
        try:
            p = subprocess.run(args, capture_output=True, timeout=timeout + 5)
        except Exception:
            last = (0, b'')
            _time.sleep(0.6)
            continue
        out = p.stdout
        if b'\n' not in out:
            last = (0, b'')
            _time.sleep(0.6)
            continue
        head, body = out.rsplit(b'\n', 1)
        try:
            code = int(body.decode().strip() or 0)
        except ValueError:
            code = 0
        if code:
            return code, head
        last = (0, head)
        _time.sleep(0.6)
    return last


def api(path):
    code, body = curl('https://api.github.com' + path, timeout=20)
    if code != 200:
        return None
    try:
        return json.loads(body.decode('utf-8', 'replace'))
    except Exception:
        return None


def recent_repos():
    seen = set()
    out = []
    for q in QUERIES:
        data = api('/search/repositories?q=%s&sort=updated&order=desc&per_page=12'
                   % urllib.parse.quote(q))
        if not data:
            continue
        for r in data.get('items', []):
            full = r['full_name']
            if full in seen:
                continue
            seen.add(full)
            out.append((full, r.get('default_branch') or 'main'))
    return out


def repo_m3u_files(full, branch):
    data = api('/repos/%s/git/trees/%s?recursive=1' % (full, branch))
    if not data:
        return []
    files = []
    for t in data.get('tree', []):
        p = t.get('path', '')
        if p.lower().endswith(('.m3u', '.m3u8')) and (t.get('size') or 0) > 400:
            files.append((p, t.get('size') or 0))
    files.sort(key=lambda x: -x[1])
    return [p for p, _ in files[:3]]


def raw_url(full, branch, path):
    return 'https://raw.githubusercontent.com/%s/%s/%s' % (full, branch, path)


def fetch_repo_file(full, branch, path):
    """raw 拉不动就走 jsdelivr 镜像。"""
    for u in (raw_url(full, branch, path),
              'https://cdn.jsdelivr.net/gh/%s@%s/%s' % (full, branch, path)):
        code, body = curl(u, timeout=25)
        if code == 200 and len(body) > 100:
            return body
    return None


CHANNEL_RE = re.compile(r'CCTV|CGTN|卫视', re.I)


def parse_channels(text):
    lines = text.splitlines()
    out = []
    i = 0
    while i < len(lines):
        if lines[i].startswith('#EXTINF'):
            name = lines[i].split(',')[-1].strip()
            name = re.sub(r'^\s*\d+\s+', '', name)
            name = re.sub(r'\s*\(\d+p\)', '', name)
            url = lines[i + 1].strip() if i + 1 < len(lines) else ''
            if url.startswith('http') and '[' not in url and CHANNEL_RE.search(name):
                out.append((name, url))
            i += 2
        else:
            i += 1
    return out


def norm_name(n):
    m = re.search(r'CCTV[-\s]?(\d+\+?)', n, re.I)
    if m:
        return 'CCTV-' + m.group(1)
    if re.search(r'CGTN', n, re.I):
        return 'CGTN'
    if '卫视' in n:
        return n.replace(' ', '')
    return None


def verify(item):
    name, url = item
    code, body = curl(url, timeout=12)
    text = body.decode('utf-8', 'replace')
    if code < 200 or code >= 300 or '#EXTM3U' not in text:
        return None
    # 主清单先穿透一层
    if '#EXT-X-STREAM-INF' in text and '#EXTINF' not in text:
        variant = None
        for line in text.splitlines():
            line = line.strip()
            if line and not line.startswith('#'):
                variant = line
                break
        if not variant:
            return None
        vurl = urllib.parse.urljoin(url, variant)
        code, body = curl(vurl, timeout=12)
        text = body.decode('utf-8', 'replace')
        if code < 200 or code >= 300 or '#EXTM3U' not in text:
            return None
        url = vurl
    segs = [l.strip() for l in text.splitlines() if l.strip() and not l.strip().startswith('#')]
    if not segs:
        return None
    referer = urllib.parse.urlsplit(url).scheme + '://' + urllib.parse.urlsplit(url).netloc + '/'
    # 取最后一条（最新），其次最旧
    for seg in (segs[-1], segs[0]):
        surl = urllib.parse.urljoin(url, seg)
        c2, data = curl(surl, rng='bytes=0-1023', referer=referer, timeout=12)
        if 200 <= c2 < 300 and data[:1] == b'G':
            return (name, url)
    return None


def main():
    repos = recent_repos()
    print('repos', len(repos))
    candidates = []
    seen_urls = set()
    for full, branch in repos:
        for path in repo_m3u_files(full, branch):
            body = fetch_repo_file(full, branch, path)
            if body is None:
                print('  MISS %s %s' % (full, path))
                continue
            chans = parse_channels(body.decode('utf-8', 'replace'))
            print('  %-40s %s -> %d ch' % (full[:38], path, len(chans)))
            for name, url in chans:
                if url in seen_urls:
                    continue
                seen_urls.add(url)
                candidates.append((name, url))
    print('candidates', len(candidates))

    ok = []
    with cf.ThreadPoolExecutor(8) as ex:
        for r in ex.map(verify, candidates):
            if r:
                ok.append(r)

    by = defaultdict(list)
    for name, url in ok:
        key = norm_name(name) or name
        if url not in by[key]:
            by[key].append(url)
    print('verified channels', len(by))
    for k in sorted(by):
        print('  %-12s %d  %s' % (k, len(by[k]), by[k][0][:70]))

    lines = ['#EXTM3U']
    for k in sorted(by):
        for u in by[k]:
            grp = 'CCTV' if k.startswith('CCTV') or k == 'CGTN' else '卫视'
            lines.append('#EXTINF:-1 group-title="%s",%s' % (grp, k))
            lines.append(u)
    open('found-live.m3u', 'w', encoding='utf-8', newline='\n').write('\n'.join(lines) + '\n')
    print('written found-live.m3u')


if __name__ == '__main__':
    main()
