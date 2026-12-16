import { defineConfig, devices } from "@playwright/test";

// End-to-end flows in Chromium against the built app (`vite preview`, which proxies /api to the
// mock server in e2e/mock-server.mjs). Build first: `pnpm test:e2e` does both.
const API_PORT = Number(process.env.E2E_API_PORT ?? 4517);
const WEB_PORT = Number(process.env.E2E_WEB_PORT ?? 4173);

export default defineConfig({
  testDir: "e2e",
  // One mock server holds the state the flows drive: they run one at a time.
  workers: 1,
  fullyParallel: false,
  forbidOnly: Boolean(process.env.CI),
  retries: process.env.CI ? 1 : 0,
  timeout: 30_000,
  expect: { timeout: 8_000 },
  reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : "list",
  use: {
    baseURL: `http://127.0.0.1:${WEB_PORT}`,
    trace: "retain-on-failure",
  },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
  webServer: [
    {
      command: "node e2e/mock-server.mjs",
      url: `http://127.0.0.1:${API_PORT}/__e2e/requests`,
      env: { E2E_API_PORT: String(API_PORT) },
      reuseExistingServer: false,
    },
    {
      command: `pnpm exec vite preview --host 127.0.0.1 --port ${WEB_PORT} --strictPort`,
      url: `http://127.0.0.1:${WEB_PORT}`,
      env: { RIKKAHUB_API_ORIGIN: `http://127.0.0.1:${API_PORT}` },
      reuseExistingServer: false,
    },
  ],
});
