import { defineConfig } from '@playwright/test';
import { tmpdir } from 'node:os';
import { mkdtempSync } from 'node:fs';
import { join } from 'node:path';

export default defineConfig({
  testDir: '.',
  testMatch: '*.spec.mjs',
  workers: 1,
  timeout: 30000,
  reporter: [['list']],
  outputDir: mkdtempSync(join(tmpdir(),'okx-browser-')),
  use: {
    viewport: { width: 1440,height: 930 },
    locale: 'zh-CN',
    timezoneId: 'Asia/Tokyo',
    serviceWorkers: 'block',
    launchOptions: {executablePath:process.env.CHROME_PATH || undefined},
  },
});
