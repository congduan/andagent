#!/usr/bin/env node
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');

function loadPlaywright() {
  const candidates = [
    process.env.PLAYWRIGHT_PATH,
    'playwright',
    '/tmp/lume-playwright/node_modules/playwright',
  ].filter(Boolean);
  for (const mod of candidates) {
    try {
      return require(mod);
    } catch (_) {
      /* try next candidate */
    }
  }
  throw new Error('Playwright module not found; set PLAYWRIGHT_PATH or install playwright.');
}

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
};

function startStaticServer(rootDir) {
  return new Promise((resolve, reject) => {
    const server = http.createServer((req, res) => {
      const urlPath = (req.url || '/').split('?')[0];
      const rel = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
      const fullPath = path.resolve(rootDir, rel);
      if (!fullPath.startsWith(path.resolve(rootDir))) {
        res.writeHead(403);
        res.end('Forbidden');
        return;
      }
      fs.readFile(fullPath, (err, data) => {
        if (err) {
          res.writeHead(404);
          res.end('Not found: ' + rel);
          return;
        }
        const ext = path.extname(fullPath).toLowerCase();
        res.writeHead(200, {
          'Content-Type': MIME[ext] || 'application/octet-stream',
          'Cache-Control': 'no-store',
        });
        res.end(data);
      });
    });
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, baseUrl: `http://127.0.0.1:${addr.port}` });
    });
  });
}

async function runSuite(browser, baseUrl, opts) {
  const { name, contextOptions, withMockBridge, outDir, prefix } = opts;
  const context = await browser.newContext(contextOptions);
  const page = await context.newPage();

  const pageErrors = [];
  const consoleErrors = [];
  const httpErrors = [];

  page.on('pageerror', err => pageErrors.push(String(err && err.stack ? err.stack : err)));
  page.on('console', msg => {
    if (msg.type() === 'error') consoleErrors.push(msg.text());
  });
  page.on('response', res => {
    if (res.status() >= 400) {
      httpErrors.push(`${res.status()} ${res.url()}`);
    }
  });

  if (withMockBridge) {
    await page.addInitScript(() => {
      window.__mockVibrateCalls = [];
      window.LumeBridge = {
        ping() {
          return JSON.stringify({ ok: true, bridge: 'lume', version: 1 });
        },
        getBatteryLevel() {
          return 84;
        },
        vibrate(ms) {
          window.__mockVibrateCalls.push({ ms: Number(ms), ts: Date.now() });
          return true;
        },
      };
    });
  }

  await page.goto(`${baseUrl}/index.html`, { waitUntil: 'networkidle' });
  await page.waitForSelector('#app-list .app-item');
  await page.waitForSelector('#device .lume-node');

  const initial = await page.evaluate(() => {
    const items = [...document.querySelectorAll('#app-list .app-item')];
    const heights = items.map(el => el.getBoundingClientRect().height);
    const wrap = document.querySelector('.device-wrap');
    const wrapRect = wrap.getBoundingClientRect();
    const badge = document.querySelector('#bridge-badge');
    return {
      appCount: items.length,
      sourcesCount: Object.keys(window.LUME_SOURCES || {}).length,
      minItemHeight: Math.min(...heights),
      scrollWidth: document.documentElement.scrollWidth,
      viewportWidth: window.innerWidth,
      wrapWidth: wrapRect.width,
      wrapHeight: wrapRect.height,
      state: window.__lumeMobileState(),
      deviceText: document.querySelector('#device').innerText,
      badgeHidden: badge.hidden,
      badgeText: badge.textContent,
    };
  });

  assert.equal(initial.appCount, initial.sourcesCount, `${name}: app list count must match LUME_SOURCES`);
  assert.ok(initial.appCount >= 74, `${name}: expected >= 74 apps, got ${initial.appCount}`);
  assert.ok(initial.minItemHeight >= 48, `${name}: expected touch target >= 48px, got ${initial.minItemHeight}`);
  assert.ok(
    initial.scrollWidth <= initial.viewportWidth,
    `${name}: horizontal overflow (${initial.scrollWidth} > ${initial.viewportWidth})`
  );
  assert.equal(initial.state.current, 'counter', `${name}: initial app should be counter`);
  assert.equal(initial.state.shape, 'square', `${name}: counter should start in square mode`);
  assert.deepEqual(initial.state.logicalScreen, { w: 480, h: 480 }, `${name}: square logical screen`);
  assert.ok(
    Math.abs(initial.state.scale - initial.wrapWidth / 480) < 0.01,
    `${name}: scale mismatch (${initial.state.scale} vs ${initial.wrapWidth / 480})`
  );
  assert.ok(initial.deviceText.includes('TOTAL TAPS'), `${name}: counter UI rendered`);
  assert.ok(initial.deviceText.includes('Add one'), `${name}: counter button rendered`);

  if (withMockBridge) {
    assert.equal(initial.badgeHidden, false, `${name}: bridge badge visible when LumeBridge attached`);
    assert.ok(initial.badgeText.includes('84%'), `${name}: bridge badge shows battery level`);
    assert.equal(initial.state.bridge.available, true, `${name}: bridge detected`);
    assert.equal(initial.state.bridge.batteryLevel, 84, `${name}: bridge battery level`);
  } else {
    assert.equal(initial.badgeHidden, true, `${name}: bridge badge hidden without native bridge`);
  }

  // Tap Counter "Add one" button using touch tap()
  const addButton = page.locator('#device .pressable', { hasText: 'Add one' });
  await addButton.waitFor({ state: 'visible' });
  await addButton.tap();
  await page.waitForTimeout(100);
  await addButton.tap();
  await page.waitForTimeout(100);

  const afterTap = await page.evaluate(() => ({
    deviceText: document.querySelector('#device').innerText,
    state: window.__lumeMobileState(),
    mockVibrates: window.__mockVibrateCalls || [],
  }));
  assert.ok(
    /\b2\b/.test(afterTap.deviceText),
    `${name}: counter should increment to 2 after two taps, got: ${JSON.stringify(afterTap.deviceText)}`
  );

  if (withMockBridge) {
    assert.ok(
      afterTap.mockVibrates.length >= 2,
      `${name}: expected >= 2 LumeBridge.vibrate calls, got ${afterTap.mockVibrates.length}`
    );
    assert.equal(afterTap.mockVibrates[0].ms, 15, `${name}: vibrate pulse should be 15ms`);
    assert.ok(afterTap.state.bridge.vibrateCalls >= 2, `${name}: page state recorded vibrate calls`);
  }

  const counterShot = path.join(outDir, `${prefix}-counter.png`);
  await page.screenshot({ path: counterShot, fullPage: false });

  // Tap "watchface" in list -> verify r226 auto-switch to round screen (466x466)
  const watchfaceBtn = page.locator('#app-list button.app-item[data-app="watchface"]');
  await watchfaceBtn.scrollIntoViewIfNeeded();
  await watchfaceBtn.tap();
  await page.waitForFunction(() => {
    const s = window.__lumeMobileState && window.__lumeMobileState();
    return s && s.current === 'watchface' && s.shape === 'round';
  });
  await page.waitForTimeout(250);

  const watchface = await page.evaluate(() => {
    const wrap = document.querySelector('.device-wrap');
    const wrapRect = wrap.getBoundingClientRect();
    const roundBtn = document.querySelector('[data-screen-shape="round"]');
    const squareBtn = document.querySelector('[data-screen-shape="square"]');
    const safeToggle = document.querySelector('#safe-area-toggle');
    return {
      hasRoundClass: wrap.classList.contains('round'),
      roundPressed: roundBtn.getAttribute('aria-pressed'),
      squarePressed: squareBtn.getAttribute('aria-pressed'),
      safeToggleHidden: safeToggle.hidden,
      titleText: document.querySelector('#app-title').textContent,
      wrapWidth: wrapRect.width,
      state: window.__lumeMobileState(),
      nodeCount: document.querySelectorAll('#device .lume-node').length,
      deviceText: document.querySelector('#device').innerText,
    };
  });

  assert.equal(watchface.hasRoundClass, true, `${name}: watchface must toggle .device-wrap.round`);
  assert.equal(watchface.roundPressed, 'true', `${name}: round shape button pressed`);
  assert.equal(watchface.squarePressed, 'false', `${name}: square shape button unpressed`);
  assert.equal(watchface.safeToggleHidden, false, `${name}: safe-area toggle visible in round mode`);
  assert.deepEqual(watchface.state.logicalScreen, { w: 466, h: 466 }, `${name}: round logical screen 466x466`);
  assert.ok(
    Math.abs(watchface.state.scale - watchface.wrapWidth / 466) < 0.01,
    `${name}: round scale mismatch (${watchface.state.scale} vs ${watchface.wrapWidth / 466})`
  );
  assert.ok(watchface.nodeCount > 5, `${name}: watchface rendered UI nodes (${watchface.nodeCount})`);
  assert.ok(watchface.deviceText.includes('LUME'), `${name}: watchface text rendered`);

  await page.evaluate(() => window.scrollTo(0, 0));
  await page.waitForTimeout(150);
  const watchfaceShot = path.join(outDir, `${prefix}-watchface-round.png`);
  await page.screenshot({ path: watchfaceShot, fullPage: false });

  // Verify bilingual toggle in Suite A
  if (withMockBridge) {
    await page.locator('#lang-toggle').tap();
    await page.waitForTimeout(50);
    const zhLang = await page.evaluate(() => ({
      lang: document.documentElement.lang,
      title: document.querySelector('#app-title').textContent,
      toggleLabel: document.querySelector('#lang-toggle').textContent,
    }));
    assert.equal(zhLang.lang, 'zh', `${name}: lang switched to zh`);
    assert.equal(zhLang.toggleLabel, 'EN', `${name}: toggle label switched to EN`);
    assert.ok(zhLang.title.length > 0 && zhLang.title !== 'Watchface', `${name}: Chinese app title applied`);
    await page.locator('#lang-toggle').tap();
  }

  assert.deepEqual(pageErrors, [], `${name}: unexpected pageerror(s): ${pageErrors.join('; ')}`);
  assert.deepEqual(consoleErrors, [], `${name}: unexpected console.error(s): ${consoleErrors.join('; ')}`);
  assert.deepEqual(httpErrors, [], `${name}: unexpected HTTP errors: ${httpErrors.join('; ')}`);

  await context.close();

  return {
    suite: name,
    viewport: contextOptions.viewport,
    appCount: initial.appCount,
    minItemHeightPx: Number(initial.minItemHeight.toFixed(1)),
    squareWrapWidthPx: Number(initial.wrapWidth.toFixed(2)),
    squareScale: Number(initial.state.scale.toFixed(4)),
    roundWrapWidthPx: Number(watchface.wrapWidth.toFixed(2)),
    roundScale: Number(watchface.state.scale.toFixed(4)),
    counterAfterTwoTaps: 2,
    watchfaceAutoRound: watchface.hasRoundClass,
    bridgeVerified: withMockBridge
      ? {
          ping: afterTap.state.bridge.ping,
          batteryLevel: afterTap.state.bridge.batteryLevel,
          vibrateCalls: afterTap.mockVibrates.length,
        }
      : null,
    screenshots: [path.basename(counterShot), path.basename(watchfaceShot)],
    pageErrors: pageErrors.length,
    httpErrors: httpErrors.length,
  };
}

async function main() {
  const { chromium, devices } = loadPlaywright();
  const repoRoot = path.resolve(__dirname, '..');
  const assetsDir = path.join(repoRoot, 'app/src/main/assets/lume');
  const outDir = path.join(repoRoot, 'artifacts/r234');
  fs.mkdirSync(outDir, { recursive: true });

  const { server, baseUrl } = await startStaticServer(assetsDir);
  const browser = await chromium.launch({ headless: true });

  try {
    const pixel7 = {
      ...devices['Pixel 7'],
      viewport: { width: 412, height: 915 },
    };
    const compactMobile = {
      ...devices['Pixel 7'],
      viewport: { width: 375, height: 812 },
    };

    const results = [];
    results.push(
      await runSuite(browser, baseUrl, {
        name: 'Pixel 7 (412x915) + Mock LumeBridge',
        contextOptions: pixel7,
        withMockBridge: true,
        outDir,
        prefix: 'mobile-412x915',
      })
    );
    results.push(
      await runSuite(browser, baseUrl, {
        name: 'Compact Mobile (375x812) Browser Fallback',
        contextOptions: compactMobile,
        withMockBridge: false,
        outDir,
        prefix: 'mobile-375x812',
      })
    );

    const summary = {
      status: 'PASS',
      testedAt: new Date().toISOString(),
      results,
    };
    const summaryText = JSON.stringify(summary, null, 2) + '\n';
    fs.writeFileSync(path.join(outDir, 'playwright-verify.json'), summaryText, 'utf8');
    console.log(summaryText);
  } finally {
    await browser.close();
    await new Promise(resolve => server.close(resolve));
  }
}

main().catch(err => {
  console.error('FAIL:', err && err.stack ? err.stack : err);
  process.exit(1);
});
