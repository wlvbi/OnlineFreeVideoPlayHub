// huangguo_fongmi.js
// OnlineFreeVideoPlayHub 内置 JS Spider（打进 jar，运行时不再从网络下载）
// 上游来源：_ext/huangguo/huangguo_fongmi.js（Yswag/xptv-extensions huangguo.js）
//
// 相对上游做的适配（OnlineFreeVideoPlayHub 用 Node 跑，不是 FongMi 的 QuickJS）：
//   1. 去掉 `import 'assets://js/lib/crypto-js.js'`——runner 的 import 本地化不认
//      assets:// 协议，原样交给 Node 会 "Cannot find module"。改用 Node 内置 crypto。
//   2. getProxy(true) 在 runner 里不存在，只有 getProxyUrl()（返回 /proxy 基地址，
//      不带 ?do=）。这里自己拼 ?do=<siteKey>。
//   3. req() 的返回值只有 {content, headers}，没有 code。原来判 Number(r.code)!==200
//      会永远为真，代理永远返回占位图。改成判 content 是否为空。
import crypto from 'node:crypto';

const SITE = 'https://huangguoai.com';
const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36';
const IMG_KEY = 'f5d965df75336270';
const IMG_IV = '97b60394abc2fbe1';
const EMPTY_IMAGE = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/lXcAAAAASUVORK5CYII=';

const HEADERS = {
  'User-Agent': UA,
  'Accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
  'Accept-Language': 'zh-CN,zh;q=0.9',
  'Referer': SITE + '/'
};

const CLASSES = [
  { type_id: 'ai-duanju',  type_name: '短剧' },
  { type_id: 'ai-manju',   type_name: '漫剧' },
  { type_id: 'ai-huanlian', type_name: '皮肤' },
  { type_id: 'ai-mogai',   type_name: '魔改' },
  { type_id: 'ranks/hot',  type_name: '排行榜' }
];

function fix(u) {
  if (!u) return '';
  u = String(u).replace(/&amp;/g, '&');
  if (u.indexOf('//') === 0) return 'https:' + u;
  if (u.indexOf('/') === 0) return SITE + u;
  return u;
}

// runner 只注入 getProxyUrl()（形如 http://127.0.0.1:18080/proxy），
// do= 后面跟的是 spider 名，Java 侧靠它反查回这个 JS 站点。
function proxyBase() {
  const base = typeof getProxyUrl === 'function' ? String(getProxyUrl() || '') : '';
  const key = typeof siteKey !== 'undefined' && siteKey ? String(siteKey) : 'huangguo';
  if (!base) return '';
  return base + (base.indexOf('?') === -1 ? '?' : '&') + 'do=' + encodeURIComponent(key);
}

function coverUrl(u) {
  u = fix(u).replace(/\?.*$/, '');
  if (!/^https?:\/\//i.test(u)) return '';
  const base = proxyBase();
  if (!base) return u;
  return base + '&url=' + encodeURIComponent(u);
}

function imageType(b64) {
  if (b64.indexOf('/9j/') === 0) return 'image/jpeg';
  if (b64.indexOf('iVBOR') === 0) return 'image/png';
  if (b64.indexOf('UklGR') === 0) return 'image/webp';
  if (b64.indexOf('R0lGOD') === 0) return 'image/gif';
  return '';
}

// 原来走 CryptoJS.AES.decrypt + NoPadding，这里换成 Node 的 aes-128-cbc 且关掉自动填充，
// 好让末尾的 PKCS 填充字节留到下面自己剥——顺序和上游保持一致。
function decryptCover(b64) {
  if (imageType(b64)) return b64;
  const ciphertext = Buffer.from(String(b64), 'base64');
  if (!ciphertext.length || ciphertext.length % 16) return '';
  let plaintext;
  try {
    const decipher = crypto.createDecipheriv(
      'aes-128-cbc',
      Buffer.from(IMG_KEY, 'utf8'),
      Buffer.from(IMG_IV, 'utf8')
    );
    decipher.setAutoPadding(false);
    plaintext = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
  } catch (e) {
    return '';
  }
  let hex = plaintext.toString('hex').toLowerCase();
  if (!/^(ffd8|89504e470d0a1a0a|52494646|47494638)/.test(hex)) return '';
  const pad = parseInt(hex.slice(-2), 16);
  if (pad > 0 && pad <= 16 && hex.slice(-2 * pad) === pad.toString(16).padStart(2, '0').repeat(pad)) {
    hex = hex.slice(0, -2 * pad);
  }
  let end = hex.lastIndexOf('ffd9');
  if (hex.indexOf('ffd8') === 0 && end >= 0) hex = hex.slice(0, end + 4);
  end = hex.lastIndexOf('49454e44ae426082');
  if (hex.indexOf('89504e47') === 0 && end >= 0) hex = hex.slice(0, end + 16);
  const out = Buffer.from(hex, 'hex').toString('base64');
  return imageType(out) ? out : '';
}

function stripTags(s) {
  return String(s || '')
    .replace(/<script[\s\S]*?<\/script>/gi, '')
    .replace(/<style[\s\S]*?<\/style>/gi, '')
    .replace(/<[^>]*>/g, '')
    .replace(/&nbsp;/g, ' ')
    .replace(/&amp;/g, '&')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .trim();
}

function getHtml(url, referer) {
  const headers = Object.assign({}, HEADERS);
  if (referer) headers.Referer = referer;
  const r = req(url, { method: 'get', headers: headers, timeout: 15000 });
  if (!r) return '';
  return typeof r.content === 'string' ? r.content : '';
}

function gridSlices(html, allGrids) {
  const re = /<div\s+class="[^"]*\bhg-card-grid\b[^"]*"[^>]*>/g;
  const starts = [];
  let m;
  while ((m = re.exec(html)) !== null) starts.push(m.index + m[0].length);
  if (!starts.length) return [html];
  const slices = [];
  const n = allGrids ? starts.length : 1;
  for (let i = 0; i < n; i++) {
    const to = i + 1 < starts.length ? starts[i + 1] : html.length;
    slices.push(html.slice(starts[i], to));
  }
  return slices;
}

function cardBlocks(slice) {
  const re = /<div\s+class="[^"]*\bhg-drama-card\b[^"]*"[^>]*>/g;
  const starts = [];
  let m;
  while ((m = re.exec(slice)) !== null) starts.push(m.index + m[0].length);
  const blocks = [];
  for (let i = 0; i < starts.length; i++) {
    const to = i + 1 < starts.length ? starts[i + 1] : slice.length;
    blocks.push(slice.slice(starts[i], to));
  }
  return blocks;
}

function parseCardBlock(block) {
  // New site uses /video/ID/ ; old source used /detail/ID/
  const a = block.match(/href="[^"]*\/(?:detail|video)\/(\d+)\/[^"]*"/);
  if (!a) return null;
  const vid = a[1];

  const imgM = block.match(/data-src="([^"]+)"/) || block.match(/src="([^"]+)"/);
  let title = '';

  const t = block.match(/hg-drama-card__title[^>]*>([\s\S]*?)<\/a>/);
  if (t) title = stripTags(t[1]);

  if (!title) {
    const tt = block.match(/<a[^>]+href="[^"]*\/(?:detail|video)\/\d+\/[^"]*"[^>]*>([\s\S]*?)<\/a>/);
    if (tt) title = stripTags(tt[1]);
  }
  if (!title) return null;

  const ep = block.match(/hg-drama-card__episode[^>]*>([\s\S]*?)<\/span>/);
  const score = block.match(/hg-drama-card__score[^>]*>([\s\S]*?)<\/span>/);
  const rem = ep ? stripTags(ep[1]) : '';
  const sc = score ? stripTags(score[1]) : '';

  return {
    vod_id: vid,
    vod_name: title,
    vod_pic: coverUrl(imgM ? imgM[1] : ''),
    vod_remarks: rem && sc ? rem + ' · ' + sc : (rem || sc)
  };
}

function parseGridCards(html, allGrids) {
  if (!html) return [];
  const list = [];
  const seen = {};
  const slices = gridSlices(html, allGrids);

  for (let si = 0; si < slices.length; si++) {
    const blocks = cardBlocks(slices[si]);
    for (let bi = 0; bi < blocks.length; bi++) {
      try {
        const item = parseCardBlock(blocks[bi]);
        if (!item || seen[item.vod_id]) continue;
        seen[item.vod_id] = true;
        list.push(item);
      } catch (e) {}
    }
  }

  // Fallback for site layout changes: parse links around /video/ID/
  if (!list.length) {
    const re = /<a\b[^>]*href="([^"]*\/video\/(\d+)\/)[^"]*"[^>]*>([\s\S]*?)<\/a>/g;
    let m;
    while ((m = re.exec(html)) !== null) {
      const id = m[2];
      if (seen[id]) continue;
      let name = stripTags(m[3]);
      name = name.replace(/全集在线观看\s*$/g, '').trim();
      if (!name || /^\d+$/.test(name)) continue;
      seen[id] = true;
      list.push({ vod_id: id, vod_name: name, vod_pic: '', vod_remarks: '' });
    }
  }

  return list;
}

function parseRanks(html) {
  if (!html) return [];
  const list = [];
  const seen = {};

  const listM = html.match(/<div\s+class="[^"]*\bhg-rank-list\b[^"]*"[^>]*>/);
  const slice = html.slice(listM ? listM.index + listM[0].length : 0);
  const re = /<div\s+class="[^"]*\bhg-rank-item\b[^"]*"[^>]*>/g;
  const starts = [];
  let m;
  while ((m = re.exec(slice)) !== null) starts.push(m.index + m[0].length);

  for (let i = 0; i < starts.length; i++) {
    const to = i + 1 < starts.length ? starts[i + 1] : slice.length;
    const block = slice.slice(starts[i], to);
    const a = block.match(/href="[^"]*\/(?:detail|video)\/(\d+)\/[^"]*"/);
    if (!a || seen[a[1]]) continue;

    const id = a[1];
    const imgM = block.match(/data-src="([^"]+)"/) || block.match(/src="([^"]+)"/);
    let title = '';
    const t = block.match(/hg-rank-item__title[^>]*>([\s\S]*?)<\/h2>/);
    if (t) title = stripTags(t[1]);
    if (!title) {
      const tt = block.match(/<a[^>]+href="[^"]*\/(?:detail|video)\/\d+\/[^"]*"[^>]*>([\s\S]*?)<\/a>/);
      if (tt) title = stripTags(tt[1]);
    }
    if (!title) continue;

    const tags = block.match(/hg-rank-item__tags[^>]*>([\s\S]*?)<\/div>/);
    seen[id] = true;
    list.push({
      vod_id: id,
      vod_name: title,
      vod_pic: coverUrl(imgM ? imgM[1] : ''),
      vod_remarks: tags ? stripTags(tags[1]) : ''
    });
  }

  return list.length ? list : parseGridCards(html, true);
}

function parseTitle(html, fallback) {
  const h1 = html.match(/<h1\b[^>]*>([\s\S]*?)<\/h1>/i);
  if (h1) return stripTags(h1[1]);
  const title = html.match(/<title\b[^>]*>([\s\S]*?)<\/title>/i);
  if (title) return stripTags(title[1]).replace(/\s*[-|｜].*$/, '').trim();
  return fallback || '';
}

function parsePic(html) {
  const data = html.match(/id=["']videoInitialData["'][^>]*>([\s\S]*?)<\/script>/i);
  if (data) {
    try {
      const pic = JSON.parse(data[1]).coverSrc;
      if (pic) return coverUrl(pic);
    } catch (e) {}
  }
  const og = html.match(/<meta\b[^>]*(?:property|name)="og:image"[^>]*content="([^"]+)"[^>]*>/i) ||
             html.match(/<meta\b[^>]*content="([^"]+)"[^>]*(?:property|name)="og:image"[^>]*>/i);
  if (og) return coverUrl(og[1]);
  const pic = html.match(/<img\b[^>]*(?:class="[^"]*hg-web-detail[^\"]*"[^>]*)?(?:data-src|src)="([^"]+)"/i);
  return coverUrl(pic ? pic[1] : '');
}

function parseEpisodes(html, id) {
  const eps = [];
  const seen = {};

  // First try the dedicated episode grid used by the original site source.
  const gridM = html.match(/<div\s+class="[^"]*\bhg-web-detail__ep-grid\b[^"]*"[^>]*>([\s\S]*?)<\/div>/);
  const scope = gridM ? gridM[1] : html;
  const are = /<a\b[^>]*>[\s\S]*?<\/a>/g;
  let m;
  while ((m = are.exec(scope)) !== null) {
    const tag = m[0];
    const hrefM = tag.match(/href="([^"]+)"/);
    if (!hrefM) continue;
    const href = fix(hrefM[1]);
    if (href.indexOf('/video/' + id + '/') === -1 && href.indexOf('/detail/' + id + '/') === -1) continue;

    let ep = '';
    const eidM = tag.match(/data-ep-id="([^"]*)"/);
    if (eidM && eidM[1]) ep = eidM[1];
    if (!ep) {
      const p = href.match(/\/ep-(\d+)\/?/);
      if (p) ep = p[1];
    }
    if (!ep) {
      const tx = stripTags(tag).match(/(\d+)/);
      if (tx) ep = String(parseInt(tx[1], 10));
    }
    if (!ep) ep = '1';
    if (seen[ep]) continue;
    seen[ep] = true;
    eps.push({ ep: ep, url: href });
  }

  // If the grid selector changed, search the full page for /video/ID/ep-N/ links.
  const vre = new RegExp('href="([^"]*/video/' + id + '/(?:ep-(\\d+)/)?)"', 'g');
  while ((m = vre.exec(html)) !== null) {
    const ep = m[2] || '1';
    if (seen[ep]) continue;
    seen[ep] = true;
    eps.push({ ep: ep, url: fix(m[1]) });
  }

  if (!eps.length) eps.push({ ep: '1', url: SITE + '/video/' + id + '/' });
  eps.sort(function (a, b) { return parseInt(a.ep, 10) - parseInt(b.ep, 10); });
  return eps;
}

function normalizePlayUrl(u) {
  if (!u) return '';
  u = String(u)
    .replace(/\\u0026/g, '&')
    .replace(/\\\//g, '/')
    .replace(/&amp;/g, '&')
    .trim();
  if (u.indexOf('//') === 0) u = 'https:' + u;
  if (u.indexOf('/') === 0) u = SITE + u;
  return u;
}

/* ========================================================================= *
 * dx150-edge-v1 边缘接口加密通道
 *
 * 站点已经不再把播放地址写进 videoInitialData（epPlaySrcs / videoSrc 恒为空），
 * 改由 /api/playback/request 在一条加密通道里下发，协议实现在站点的
 * /static/web/js/edge-api-crypto.js，流程是：
 *
 *   1. 本地生成 P-256 临时密钥对，POST {v:1,type:'hello',client_pub}，
 *      换回 {server_pub, salt, kid, sid, site, server_time, expires_at}。
 *   2. shared = ECDH(d, server_pub)
 *      info   = 'dx150-edge-v1\n<scope>\n<site>\n<kid>\n<sid>'
 *      reqKey = HKDF-SHA256(shared, salt, info + '\nreq', 32)
 *      resKey = HKDF-SHA256(shared, salt, info + '\nres', 32)
 *   3. 业务请求装进 {request:{method,path,body,content_type}}，用 AES-256-GCM
 *      加密，POST {v:1,type:'call',kid,sid,seq,ts,ciphertext}。
 *      nonce 12 字节，前 8 字节为 0，后 4 字节是 seq 的大端表示；
 *      AAD = info + '\n<req|res>\n' + seq + '\n' + ts。
 *   4. 响应用 resKey 解密，得到 {status,headers,body}，body 是标准 base64。
 *
 * 会话在 600 秒内、16384 次调用内可复用，所以缓存在模块级，换集不用重新握手。
 * ========================================================================= */

const EDGE_ENDPOINT = SITE + '/api/playback/request';
const EDGE_PROTOCOL = 'dx150-edge-v1';
const EDGE_SCOPE = 'playback';
const EDGE_MAX_SEQUENCE = 16384;
// 播放接口的业务正文就是 '{}'，站点也只发一个空对象
const EMPTY_JSON_BODY = 'e30=';

const b64url = (buf) => Buffer.from(buf).toString('base64url');

let edgeSession = null;

function edgePost(body) {
  const headers = Object.assign({}, HEADERS);
  headers['Content-Type'] = 'application/json';
  headers['Accept'] = 'application/json';
  const r = req(EDGE_ENDPOINT, { method: 'post', headers: headers, data: JSON.stringify(body), timeout: 12000 });
  if (!r || typeof r.content !== 'string' || !r.content) return null;
  try {
    return JSON.parse(r.content);
  } catch (e) {
    return null;
  }
}

function edgeOpenSession() {
  const ecdh = crypto.createECDH('prime256v1');
  const hello = edgePost({ v: 1, type: 'hello', client_pub: b64url(ecdh.generateKeys()) });
  if (!hello || hello.v !== 1 || hello.type !== 'hello') return null;
  if (typeof hello.kid !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(hello.kid)) return null;
  if (typeof hello.sid !== 'string' || !/^[A-Za-z0-9_-]{16,128}$/.test(hello.sid)) return null;
  if (typeof hello.site !== 'string' || !/^[A-Za-z0-9.:[\]-]{1,256}$/.test(hello.site)) return null;
  if (!Number.isSafeInteger(hello.server_time) || !Number.isSafeInteger(hello.expires_at)) return null;
  if (hello.expires_at <= hello.server_time || hello.expires_at - hello.server_time > 600) return null;

  const salt = Buffer.from(String(hello.salt || ''), 'base64url');
  if (salt.length !== 32) return null;

  let shared;
  try {
    shared = ecdh.computeSecret(Buffer.from(String(hello.server_pub || ''), 'base64url'));
  } catch (e) {
    return null;
  }

  const info = [EDGE_PROTOCOL, EDGE_SCOPE, hello.site, hello.kid, hello.sid].join('\n');
  const derive = (direction) => Buffer.from(
    crypto.hkdfSync('sha256', shared, salt, Buffer.from(info + '\n' + direction, 'utf8'), 32)
  );

  const localTime = Math.floor(Date.now() / 1000);
  edgeSession = {
    info: info,
    kid: hello.kid,
    sid: hello.sid,
    clockOffset: hello.server_time - localTime,
    expiresAt: localTime + hello.expires_at - hello.server_time,
    sequence: 0,
    requestKey: derive('req'),
    responseKey: derive('res')
  };
  return edgeSession;
}

function edgeGetSession() {
  const now = Math.floor(Date.now() / 1000);
  if (edgeSession && edgeSession.expiresAt > now + 5 && edgeSession.sequence < EDGE_MAX_SEQUENCE) return edgeSession;
  return edgeOpenSession();
}

// request = {method,path,body,content_type}；返回 {status, headers, body} 或 null
function edgeCall(request) {
  const session = edgeGetSession();
  if (!session) return null;

  const sequence = ++session.sequence;
  if (sequence > EDGE_MAX_SEQUENCE) return null;
  const timestamp = Math.floor(Date.now() / 1000) + session.clockOffset;
  const iv = Buffer.alloc(12);
  iv.writeUInt32BE(sequence, 8);
  const aad = (direction) => Buffer.from([session.info, direction, sequence, timestamp].join('\n'), 'utf8');

  const cipher = crypto.createCipheriv('aes-256-gcm', session.requestKey, iv);
  cipher.setAAD(aad('req'));
  const sealed = Buffer.concat([
    cipher.update(Buffer.from(JSON.stringify({ request: request }), 'utf8')),
    cipher.final(),
    cipher.getAuthTag()
  ]);

  const result = edgePost({
    v: 1, type: 'call', kid: session.kid, sid: session.sid, seq: sequence, ts: timestamp,
    ciphertext: b64url(sealed)
  });
  if (!result || result.v !== 1 || result.type !== 'result') return null;
  if (result.sid !== session.sid || result.kid !== session.kid) return null;
  if (result.seq !== sequence || result.ts !== timestamp) return null;

  let inner;
  try {
    const raw = Buffer.from(String(result.ciphertext || ''), 'base64url');
    const decipher = crypto.createDecipheriv('aes-256-gcm', session.responseKey, iv);
    decipher.setAAD(aad('res'));
    decipher.setAuthTag(raw.subarray(raw.length - 16));
    const plain = Buffer.concat([decipher.update(raw.subarray(0, raw.length - 16)), decipher.final()]);
    inner = JSON.parse(plain.toString('utf8'));
  } catch (e) {
    // 密钥对不上就丢掉会话，下次重新握手
    edgeSession = null;
    return null;
  }
  if (!inner || typeof inner.status !== 'number' || inner.status < 200 || inner.status > 599) return null;
  if (!inner.headers || typeof inner.headers !== 'object' || Array.isArray(inner.headers)) return null;

  return {
    status: inner.status,
    headers: inner.headers,
    body: inner.body ? Buffer.from(String(inner.body), 'base64').toString('utf8') : ''
  };
}

// /video/17055/ep-2/ -> 17055
function videoIdFromUrl(u) {
  const m = String(u || '').match(/\/(?:video|detail)\/(\d+)/);
  return m ? m[1] : '';
}

function edgePlayback(vid, ep) {
  let res;
  try {
    res = edgeCall({
      method: 'POST',
      path: '/api/videos/' + vid + '/episodes/' + ep + '/playback',
      body: EMPTY_JSON_BODY,
      content_type: 'application/json'
    });
  } catch (e) {
    edgeSession = null;
    return '';
  }
  if (!res || res.status < 200 || res.status >= 300 || !res.body) return '';

  let payload;
  try {
    payload = JSON.parse(res.body);
  } catch (e) {
    return '';
  }
  const data = payload && payload.data;
  if (!data || !data.streams) return '';

  const play = normalizePlayUrl(data.streams.main || '');
  if (!/^https?:\/\//i.test(play)) return '';

  const header = { 'User-Agent': UA, 'Referer': SITE + '/' };
  const cdn = data.cdn || {};
  if (cdn.m3u8Enabled && cdn.authKey && cdn.authValue) header[String(cdn.authKey)] = String(cdn.authValue);
  return JSON.stringify({ parse: 0, url: play, header: header });
}

function extractPlay(html, ep) {
  let play = '';
  const m = html.match(/id=["']videoInitialData["'][^>]*>([\s\S]*?)<\/script>/i);
  if (m) {
    try {
      const data = JSON.parse(m[1]);
      const srcs = data && data.epPlaySrcs ? data.epPlaySrcs : {};
      play = srcs[String(ep || '1')] || (data && data.videoSrc) || '';
    } catch (e) {}
  }

  play = normalizePlayUrl(play);

  if (!/^https?:\/\//i.test(play)) {
    const direct = html.match(/https?:\\?\/\\?\/[^"]+?\.m3u8(?:\?[^"'<>\s]*)?/i) ||
                   html.match(/https?:\/\/[^"'<>\s]+?\.m3u8(?:\?[^"'<>\s]*)?/i);
    if (direct) play = normalizePlayUrl(direct[0]);
  }
  return play;
}

export default {
  init(ext) {
    this.ext = ext || {};
  },

  home(filter) {
    // 除了分类还要给一份首页列表：体检的 probePlay 是从 home 的 list 里挑片去探
    // 播放链的，只回 class 会被判成「首页无内容」，明明能播也标死。
    // 顺带也让首页少一次 category 兜底请求。
    try {
      const html = getHtml(SITE + '/');
      return JSON.stringify({ class: CLASSES, list: parseGridCards(html, true) });
    } catch (e) {
      return JSON.stringify({ class: CLASSES, list: [] });
    }
  },

  homeVod() {
    try {
      const html = getHtml(SITE + '/');
      return JSON.stringify({ list: parseGridCards(html, true) });
    } catch (e) {
      return JSON.stringify({ list: [] });
    }
  },

  category(tid, pg, filter, extend) {
    const page = Math.max(1, parseInt(pg || '1', 10) || 1);
    try {
      let url;
      if (tid === 'home') {
        url = SITE + '/';
      } else {
        const id = String(tid || '').replace(/^\/+|\/+$/g, '');
        url = SITE + '/' + id + '/' + (page > 1 ? page + '/' : '');
      }
      const html = getHtml(url);
      const list = String(tid).indexOf('rank') !== -1 ? parseRanks(html) : parseGridCards(html, false);
      return JSON.stringify({
        list: list,
        page: page,
        pagecount: list.length ? page + 1 : page,
        limit: list.length || 20,
        total: list.length ? (page + 1) * (list.length || 20) : page * 20
      });
    } catch (e) {
      return JSON.stringify({ list: [], page: page, pagecount: page });
    }
  },

  detail(id) {
    id = String(id || '').trim();
    if (!id) return JSON.stringify({ list: [] });
    try {
      const url = SITE + '/video/' + id + '/';
      const html = getHtml(url, SITE + '/');
      const eps = parseEpisodes(html, id);
      const playList = [];
      for (let i = 0; i < eps.length; i++) {
        const ep = eps[i];
        const name = '第' + ep.ep + '集';
        // 剧集 token 做成不透明串「vid|||ep」，别用「页面URL|||ep」：前端的
        // isProbeableUrl 会把 http 开头的 token 当成可直接播的地址，直接 fetch
        // 那其实是 HTML 播放页，必然失败，整条线就被藏掉、显示「取不到」。
        playList.push(name + '$' + id + '|||' + ep.ep);
      }

      const vod = {
        vod_id: id,
        vod_name: parseTitle(html, id),
        vod_pic: parsePic(html),
        vod_play_from: '黄果',
        vod_play_url: playList.join('#')
      };
      return JSON.stringify({ list: [vod] });
    } catch (e) {
      return JSON.stringify({ list: [] });
    }
  },

  search(wd, quick, pg) {
    const key = String(wd || '').trim();
    const page = Math.max(1, parseInt(pg || '1', 10) || 1);
    if (!key) return JSON.stringify({ list: [], page: page, pagecount: page });
    try {
      let url = SITE + '/search/video/' + encodeURIComponent(key) + '/';
      if (page > 1) url += page + '/';
      const html = getHtml(url, SITE + '/');
      const list = parseGridCards(html, false);
      return JSON.stringify({
        list: list,
        page: page,
        pagecount: list.length ? page + 1 : page,
        limit: list.length || 20,
        total: list.length ? (page + 1) * (list.length || 20) : page * 20
      });
    } catch (e) {
      return JSON.stringify({ list: [], page: page, pagecount: page });
    }
  },

  play(flag, id, vipFlags) {
    try {
      const raw = String(id || '');
      const parts = raw.split('|||');
      const head = String(parts[0] || '');
      const ep = parts.length > 1 ? parts[1] : '1';
      // 新 token 是「vid|||ep」，旧 token 是「页面URL|||ep」，两种都认，
      // 免得观看历史里存下来的老 token 失效。
      const vid = /^\d+$/.test(head) ? head : videoIdFromUrl(fix(head));
      const pageUrl = vid ? SITE + '/video/' + vid + '/' : fix(head);
      if (!pageUrl) return JSON.stringify({ parse: 0, url: '' });

      // 现在的取址路径：加密接口。握手结果和会话都缓存，换集不用重新握手。
      if (vid) {
        const resolved = edgePlayback(vid, ep);
        if (resolved) return resolved;
      }

      // 兜底：站点若回退到旧行为，地址还是会回到 videoInitialData 里。
      const html = getHtml(pageUrl, SITE + '/');
      const play = extractPlay(html, ep);
      if (!play) return JSON.stringify({ parse: 0, url: '' });

      return JSON.stringify({
        parse: 0,
        url: play,
        header: {
          'User-Agent': UA,
          'Referer': SITE + '/'
        }
      });
    } catch (e) {
      return JSON.stringify({ parse: 0, url: '' });
    }
  },

  // 返回 FongMi 约定的五元组：[status, contentType, body, headers, isBase64]
  // 第 5 位为 1 时 body 按 base64 解码，Java 侧 ScriptSpiderService.proxy 认这个约定。
  proxy(params) {
    const url = String((params && params.url) || '');
    const fallback = [200, 'image/png', EMPTY_IMAGE, {}, 1];
    if (!/^https?:\/\//i.test(url)) return fallback;
    let r;
    try {
      r = req(url, { method: 'get', headers: HEADERS, buffer: 2, timeout: 7000 });
    } catch (e) {
      return fallback;
    }
    // runner 的 req 不返回 code，只判 content
    if (!r || !r.content) return fallback;
    const image = decryptCover(String(r.content));
    if (!image) return fallback;
    return [200, imageType(image), image, { 'Cache-Control': 'public, max-age=3600' }, 1];
  }
};
