import { expect, test } from '@playwright/test';
import { existsSync } from 'node:fs';
import { join, resolve } from 'node:path';

const site = 'https://terminal.test';
const dist = resolve(process.env.QUANT_TEST_DIST || 'dist');
const owner = 'test-user';

async function mockApp(page, { authenticated = false } = {}) {
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  await page.context().route('**/*', async (route) => {
    const request = route.request();
    const { origin, pathname } = new URL(request.url());
    if (origin !== site) {
      errors.push('Unexpected external request ' + origin);
      return route.abort();
    }
    if (pathname === '/' || /^\/(?:assets\/[\w.-]+|favicon\.svg)$/.test(pathname)) {
      const path = join(dist, pathname === '/' ? 'index.html' : pathname);
      if (existsSync(path)) return route.fulfill({ path });
      errors.push('Missing build asset ' + pathname);
      return route.abort();
    }
    const match = pathname.match(/^\/api\/(?:peer\/)?quant\/(.+)$/);
    if (!match) return route.fulfill({ status: 404, json: {} });
    const api = match[1];
    const send = (json, status = 200) =>
      route.fulfill({ json, status, headers: { 'X-Quant-Environment': 'DEMO' } });
    if (api === 'auth/registration-config') return send({ registrationEnabled: true, inviteCodeRequired: false });
    if (api === 'auth/session') return send({ authenticated: true, username: owner, role: 'USER', token: 'fixture-DEMO' });
    if (api === 'terminal') return send({ username: owner, mode: 'DEMO', engine: 'READY', paired: true, bound: true, alerts: [], running: 2, holding: 1, pending: 0 });
    if (api === 'system/runtime-status') return send({ tradingMode: 'DEMO', okxRest: 'CONNECTED', tradingEngine: 'READY', publicWebSocket: 'CONNECTED', privateWebSocket: 'CONNECTED', strategyEngine: 'AUTO_RUNNING' });
    if (api === 'risk/status') return send({ passed: true, riskLevel: 'LOW', adjustedLeverage: 10, maxLossAmount: 25, createdAt: '2026-12-25T06:00:00Z' });
    if (api === 'account/summary') return send({ mode: 'OKX_DEMO', equity: 12480.55, availableBalance: 9820.12, message: 'OK' });
    if (api === 'auto-trade/profit/summary') return send({ grossRealizedPnlUsdt: 640.25, tradingFeesUsdt: -18.4, fundingUsdt: -3.12, budgetRoiPct: 6.18 });
    if (api === 'auto-trade/profit/settled') {
      return send({
        today: '2026-12-25',
        todayNetUsdt: 148.62,
        totalNetUsdt: 618.73,
        awaitingSettlement: 0,
        dailyNetUsdt: { '2026-12-25': 148.62, '2026-12-24': 470.11 },
      });
    }
    if (api === 'contract/candidates') {
      return send([
        { instId: 'BTC-USDT-SWAP', lastPrice: 96420.5, changePercent24h: 2.48, score: 86, suggestedLeverage: 10 },
        { instId: 'ETH-USDT-SWAP', lastPrice: 3418.2, changePercent24h: -1.12, score: 79, suggestedLeverage: 8 },
        { instId: 'SOL-USDT-SWAP', lastPrice: 214.65, changePercent24h: 4.12, score: 84, suggestedLeverage: 10 },
        { instId: 'DOGE-USDT-SWAP', lastPrice: 0.3842, changePercent24h: -0.84, score: 72, suggestedLeverage: 5 },
      ]);
    }
    if (api === 'orders/pending') return send([]);
    if (api === 'account/positions') {
      return send([
        {
          instId: 'BTC-USDT-SWAP',
          posSide: 'long',
          size: '0.5',
          avgPrice: '95200',
          markPrice: '96420.5',
          unrealizedPnl: '610.25',
          unrealizedPnlRatio: '0.128',
          leverage: '10',
          marginMode: 'isolated',
          notionalUsd: '48210.25',
        },
      ]);
    }
    if (api === 'system/fx-rate') return send({ rate: 7.25, source: 'ECB', updatedAt: '2026-12-25T00:00:00Z' });
    if (api === 'account/binding-status') return send({ bound: true });
    if (api === 'llm/profiles/status') return send({ configured: true });
    return send({});
  });

  if (authenticated) {
    await page.addInitScript((user) => {
      localStorage.setItem('quant.auth.user', user);
      localStorage.setItem('quant.auth.token', 'fixture-DEMO');
      localStorage.setItem('quant.auth.sessionId', 'session-1');
    }, owner);
  }
  return errors;
}

async function assertNoOverflow(page) {
  await expect
    .poll(() => page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth))
    .toBeLessThanOrEqual(1);
}

async function maybeCapture(page, name) {
  if (process.env.QUANT_TEST_SCREENSHOTS) {
    await page.evaluate(() => document.fonts.ready);
    await page.screenshot({ path: join(process.env.QUANT_TEST_SCREENSHOTS, `${name}.png`), animations: 'disabled' });
  }
}

test('defaults to dark obsidian trading theme on landing and dashboard, and supports toggling to light mode', async ({ page }) => {
  const errors = await mockApp(page, { authenticated: false });
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto(site + '/');
  await expect(page.getByRole('heading', { name: 'Vektor 量化交易终端' })).toBeVisible();
  await expect(page.getByText('演示数据 · 非实时行情', { exact: true })).toBeVisible();
  await expect(page.getByText('执行流程示例', { exact: true })).toBeVisible();
  await expect(page.getByText(/ENGINE READY|PRE-TRADE\s*<\s*500ms|^PASS$/)).toHaveCount(0);
  const isDark = await page.evaluate(() => document.documentElement.classList.contains('dark'));
  expect(isDark).toBe(true);
  const bg = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
  expect(bg).toBe('rgb(11, 14, 17)');
  const fontFamily = await page.evaluate(() => getComputedStyle(document.body).fontFamily);
  expect(fontFamily).toContain('IBM Plex Sans');
  await assertNoOverflow(page);
  await maybeCapture(page, 'landing-desktop-dark');

  // Switch contract tab in landing terminal showcase
  await page.getByRole('button', { name: /SOL \+4\.12%/ }).click();
  await expect(page.getByRole('img', { name: 'SOL-USDT-SWAP 15M preview' })).toBeVisible();

  await page.getByRole('button', { name: '登录控制台' }).click();
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible();
  await assertNoOverflow(page);
  await maybeCapture(page, 'login-desktop-dark');

  // Typing then switching theme must not unmount LoginPage or clear form state, and light mode persists across reload
  const userInput = page.locator('input[name="username"]');
  await userInput.fill('trader-keep');
  await page.getByRole('button', { name: '切换外观' }).click();
  await expect.poll(() => page.evaluate(() => document.documentElement.classList.contains('dark'))).toBe(false);
  await expect.poll(() => page.evaluate(() => localStorage.getItem('quant-desk.theme'))).toBe('light');
  await expect(userInput).toHaveValue('trader-keep');
  await page.reload();
  await expect.poll(() => page.evaluate(() => document.documentElement.classList.contains('dark'))).toBe(false);
  await page.getByRole('button', { name: '切换外观' }).click();
  await expect.poll(() => page.evaluate(() => document.documentElement.classList.contains('dark'))).toBe(true);
  expect(errors).toEqual([]);
});

for (const viewport of [
  { name: 'desktop', width: 1440, height: 900 },
  { name: 'ipad-portrait', width: 768, height: 1024 },
  { name: 'ipad-landscape', width: 1024, height: 768 },
  { name: 'mobile', width: 390, height: 844 },
]) {
  test(`landing, login and dashboard fit without horizontal overflow on ${viewport.name}`, async ({ page }) => {
    const landingErrors = await mockApp(page, { authenticated: false });
    await page.setViewportSize({ width: viewport.width, height: viewport.height });
    await page.goto(site + '/');
    await expect(page.getByRole('heading', { name: 'Vektor 量化交易终端' })).toBeVisible();
    await assertNoOverflow(page);
    if (viewport.name !== 'desktop') {
      await maybeCapture(page, `landing-${viewport.name}-dark`);
    }
    await page.getByRole('button', { name: '登录控制台' }).click();
    await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible();
    await assertNoOverflow(page);
    expect(landingErrors).toEqual([]);

    const errors = await mockApp(page, { authenticated: true });
    await page.evaluate((user) => {
      localStorage.setItem('quant.auth.user', user);
      localStorage.setItem('quant.auth.token', 'fixture-DEMO');
      localStorage.setItem('quant.auth.sessionId', 'session-1');
    }, owner);
    await page.goto(site + '/#/');
    await page.reload();
    await expect(page.getByRole('heading', { name: '总览' })).toBeVisible();
    await expect(page.locator('text=BTC-USDT-SWAP >> visible=true').first()).toBeVisible();
    const isDark = await page.evaluate(() => document.documentElement.classList.contains('dark'));
    expect(isDark).toBe(true);
    await assertNoOverflow(page);
    await maybeCapture(page, `dashboard-${viewport.name}-dark`);
    expect(errors).toEqual([]);
  });
}
