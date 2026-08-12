/**
 * 市调链接抓图（开品创意素材库用）。
 *
 * 用法：
 *   node pdd_grab.js --login                首次手动登录买家号（headed，扫码/短信，登完自动存 profile）
 *   node pdd_grab.js --url "<商品链接>"      抓图，结果以 GRAB_RESULT=<json> 打到 stdout
 *
 * 取图规则（用户定的严格两级，不兜底主图）：
 *   1) 详情图最后一张（通常是尺寸图）
 *   2) 没有详情图 → 第一张 SKU 图
 *   3) 两者都没有 → 报错，不静默塞别的图
 *
 * 登录态：独立买家 profile（pdd_buyer_profile），与上新用的商家 profile
 * (pdd_browser_profile) 物理隔开——买家域与 mms 商家域 cookie 不通，混用会互相踢。
 */
const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');
const os = require('os');

const PROFILE_DIR = path.join(__dirname, 'pdd_buyer_profile');
// 桌面 Chrome UA，与 pdd_listing.js 保持一致。
// 踩过的坑：用 pddApp webview UA 登录页一片白——PDD 以为在 App 内，不渲染网页登录表单。
const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36';

const CTX_OPTS = {
  headless: false,                 // 拼多多防检测，始终有界面
  args: ['--no-sandbox', '--disable-blink-features=AutomationControlled'],
  userAgent: UA,
  viewport: { width: 1440, height: 900 },
  locale: 'zh-CN',
  timezoneId: 'Asia/Shanghai',
};

function log(...a) { console.log('[抓图]', ...a); }

/** 起浏览器：优先 Edge（用户环境 Chromium 渲染异常时的替代），失败回退内置 chromium。 */
async function launch() {
  try {
    fs.mkdirSync(PROFILE_DIR, { recursive: true });
  } catch (e) { /* 已存在 */ }
  const channels = process.argv.includes('--chromium') ? [undefined] : ['msedge', 'chrome', undefined];
  let lastErr;
  for (const channel of channels) {
    try {
      const ctx = await chromium.launchPersistentContext(PROFILE_DIR, channel ? { ...CTX_OPTS, channel } : CTX_OPTS);
      log('浏览器:', channel || '内置 chromium');
      return ctx;
    } catch (e) { lastErr = e; log(`启动 ${channel || '内置 chromium'} 失败，换下一个: ${e.message.slice(0, 80)}`); }
  }
  throw lastErr;
}

/** 页面内深搜：在 window 全局对象树里找详情图数组和 SKU 图数组。 */
function extractInPage() {
  const isImg = (s) => typeof s === 'string' && /^https?:\/\/[^ "]+\.(jpg|jpeg|png|webp)/i.test(s);
  const DETAIL_KEY = /^(detailGallery|detail_gallery|detailImages|decoration)$/i;
  const SKU_KEY = /^(skus|sku_list|skuList)$/i;

  const found = { detail: [], sku: [], goodsName: '' };
  const seen = new Set();

  const pullUrls = (node, out, depth) => {
    if (!node || depth > 6) return;
    if (isImg(node)) { out.push(node); return; }
    if (Array.isArray(node)) { node.forEach((v) => pullUrls(v, out, depth + 1)); return; }
    if (typeof node === 'object') {
      for (const k of ['url', 'imgUrl', 'image', 'thumbUrl', 'thumb_url', 'hd_thumb_url', 'hdThumbUrl']) {
        if (isImg(node[k])) { out.push(node[k]); return; }
      }
      Object.values(node).forEach((v) => pullUrls(v, out, depth + 1));
    }
  };

  const walk = (node, depth) => {
    if (!node || typeof node !== 'object' || depth > 9) return;
    if (seen.has(node)) return;
    seen.add(node);
    for (const [k, v] of Object.entries(node)) {
      if (v == null) continue;
      if (DETAIL_KEY.test(k) && !found.detail.length) pullUrls(v, found.detail, 0);
      else if (SKU_KEY.test(k) && !found.sku.length) pullUrls(v, found.sku, 0);
      else if (/^(goodsName|goods_name)$/i.test(k) && typeof v === 'string' && !found.goodsName) found.goodsName = v;
      if (typeof v === 'object') walk(v, depth + 1);
    }
  };

  for (const key of Object.keys(window)) {
    if (!/^(rawData|__NEXT_DATA__|__INITIAL|_pddData|pageData)/i.test(key)) continue;
    try { walk(window[key], 0); } catch (e) { /* 跨域属性，跳过 */ }
  }
  // 全局里没找到就全窗口扫一遍大对象（页面版本变了也不至于直接哑掉）
  if (!found.detail.length && !found.sku.length) {
    for (const key of Object.keys(window)) {
      try {
        const v = window[key];
        if (v && typeof v === 'object' && !(v instanceof Node)) walk(v, 7);
      } catch (e) { /* ignore */ }
    }
  }
  return found;
}

/** DOM 兜底：全局对象拿不到时，从渲染出来的详情区按 DOM 顺序取图。 */
function extractFromDom() {
  const urls = [];
  document.querySelectorAll('img').forEach((im) => {
    const s = im.currentSrc || im.src || '';
    if (!/^https?:/.test(s)) return;
    if (!/pddpic|pinduoduo/.test(s)) return;
    if (/share_logo|iconfont|avatar|\/base\//.test(s)) return;
    const w = im.naturalWidth || 0;
    if (w && w < 200) return;          // 图标、小头像
    urls.push(s);
  });
  return [...new Set(urls)];
}

/** 滚到底触发详情图懒加载。 */
async function scrollAll(page) {
  let last = 0;
  for (let i = 0; i < 25; i++) {
    await page.mouse.wheel(0, 1400);
    await page.waitForTimeout(650);
    const h = await page.evaluate(() => document.body.scrollHeight).catch(() => 0);
    if (h === last && i > 6) break;
    last = h;
  }
  await page.waitForTimeout(1500);
}

/** 打开 SKU 弹层（点规格/立即购买），让 SKU 图渲染出来。仅在需要 SKU 兜底时调。 */
async function openSkuPanel(page) {
  const cands = ['text=选择', 'text=规格', 'text=立即购买', 'text=马上抢', 'text=单独购买'];
  for (const sel of cands) {
    try {
      const el = page.locator(sel).first();
      if (await el.count() && await el.isVisible()) {
        await el.click({ timeout: 3000 });
        await page.waitForTimeout(2500);
        return true;
      }
    } catch (e) { /* 试下一个 */ }
  }
  return false;
}

/** 下载图片到临时目录，返回本地路径。 */
async function download(page, url) {
  const resp = await page.request.get(url, { headers: { referer: 'https://mobile.yangkeduo.com/' }, timeout: 60000 });
  if (!resp.ok()) throw new Error(`下载失败 HTTP ${resp.status()}`);
  const buf = await resp.body();
  if (buf.length < 2048) throw new Error(`下载内容过小 ${buf.length}B，疑似占位图`);
  const clean = url.split('?')[0].toLowerCase();
  const ext = clean.endsWith('.png') ? '.png' : clean.endsWith('.webp') ? '.webp' : '.jpg';
  const file = path.join(os.tmpdir(), `grab_${Date.now()}_${Math.random().toString(36).slice(2, 8)}${ext}`);
  fs.writeFileSync(file, buf);
  return file;
}

(async () => {
  const args = process.argv.slice(2);
  const loginOnly = args.includes('--login');
  const urlIdx = args.indexOf('--url');
  const target = urlIdx >= 0 ? args[urlIdx + 1] : null;

  if (!loginOnly && !target) {
    console.error('用法: node pdd_grab.js --login  |  node pdd_grab.js --url "<链接>"');
    process.exit(2);
  }

  const ctx = await launch();
  const page = ctx.pages()[0] || await ctx.newPage();

  try {
    if (loginOnly) {
      log('打开登录页，请用买家号完成登录（短信或扫码），登录后本窗口会自动关闭。');
      await page.goto('https://mobile.yangkeduo.com/login.html', { waitUntil: 'domcontentloaded', timeout: 60000 });
      // 轮询等登录完成：登录成功后 PDD 会跳走 login.html
      for (let i = 0; i < 300; i++) {          // 最长等 5 分钟
        await page.waitForTimeout(1000);
        const href = await page.url();
        if (!/login\.html|connect\/oauth2/.test(href)) {
          await page.waitForTimeout(3000);
          log('LOGIN_OK 登录态已保存到', PROFILE_DIR);
          console.log('GRAB_RESULT=' + JSON.stringify({ ok: true, loggedIn: true }));
          return;
        }
      }
      throw new Error('等待登录超时（5分钟）');
    }

    log('打开链接:', target.slice(0, 100));
    await page.goto(target, { waitUntil: 'domcontentloaded', timeout: 60000 });
    await page.waitForTimeout(5000);

    if (/login\.html|connect\/oauth2/.test(page.url())) {
      throw new Error('NEED_LOGIN 买家登录态失效，请先执行「登录买家号」');
    }

    await scrollAll(page);

    let found = await page.evaluate(extractInPage);
    log(`全局对象: 详情图${found.detail.length}张, SKU图${found.sku.length}张`);
    // 诊断：把两级候选各自的首/末张打出来，页面结构变了时靠这行定位（不然只看"选中哪张"看不出取错级）
    log(`候选: 详情末张=${found.detail[found.detail.length - 1] || '无'}`);
    log(`候选: SKU首张=${found.sku[0] || '无'}`);

    // SKU 为空且详情图也为空时，开 SKU 弹层再取一次
    if (!found.detail.length && !found.sku.length) {
      log('全局对象无图，尝试打开 SKU 弹层');
      await openSkuPanel(page);
      found = await page.evaluate(extractInPage);
      log(`重取: 详情图${found.detail.length}张, SKU图${found.sku.length}张`);
    }

    let domUrls = [];
    if (!found.detail.length && !found.sku.length) {
      domUrls = await page.evaluate(extractFromDom);
      log(`DOM 兜底: ${domUrls.length}张`);
    }

    // 严格两级：详情图末张 → 第一张 SKU 图 → 报错
    let pickUrl = null, source = null;
    if (found.detail.length) {
      pickUrl = found.detail[found.detail.length - 1];
      source = 'detail_last';
    } else if (found.sku.length) {
      pickUrl = found.sku[0];
      source = 'sku_first';
    } else if (domUrls.length) {
      pickUrl = domUrls[domUrls.length - 1];
      source = 'dom_last';
    }

    await page.screenshot({ path: path.join(os.tmpdir(), 'grab_last_page.png') }).catch(() => {});

    if (!pickUrl) throw new Error('页面里没找到详情图，也没找到 SKU 图（可能是链接失效或页面结构变了）');

    log(`选中[${source}]:`, pickUrl.slice(0, 110));
    const file = await download(page, pickUrl);

    console.log('GRAB_RESULT=' + JSON.stringify({
      ok: true,
      source,
      imageUrl: pickUrl,
      localPath: file,
      goodsName: found.goodsName || '',
      detailCount: found.detail.length,
      skuCount: found.sku.length,
      finalUrl: page.url(),
    }));
  } catch (e) {
    log('失败:', e.message);
    console.log('GRAB_RESULT=' + JSON.stringify({ ok: false, error: e.message }));
    process.exitCode = 1;
  } finally {
    await page.waitForTimeout(800);
    await ctx.close().catch(() => {});
  }
})();
