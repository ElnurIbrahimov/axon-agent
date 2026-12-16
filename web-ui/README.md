# Web companion (web-ui)

The browser client of the app's web server: the same chats as the phone, opened from a computer
or another phone on the same network. It is a single-page app (React 19, React Router 7 in SPA
mode, Vite, Tailwind, zustand, ky, streamdown) that talks only to the phone, over `/api`.

What it does, how it signs in and how it is secured: `docs/references/web-companion.md`.

## How the app serves it

- `pnpm build` runs `react-router build` and copies `build/client` into
  `../web/src/main/resources/static` (gitignored). The `:web` Gradle module packs that folder into
  the APK, and its Ktor server (`web/src/main/java/me/rerere/rikkahub/webserver/Entry.kt`) serves
  it, with the API routes from `app/src/main/java/me/rerere/rikkahub/web/` under `/api`.
- Every Gradle build of `:app` runs `pnpm install --frozen-lockfile` and `pnpm run build` here
  (`:web` tasks `installWebUiDeps` and `buildWebUi`), so you never build it by hand for an APK.
- Turn it on in the app: Settings → Web server. Open the address it shows; sign in with the web
  password or a pairing code from the same screen.

## Run it

pnpm is the package manager (the version is `packageManager` in `package.json`).

```
pnpm install
pnpm dev        # Vite dev server; /api goes to http://localhost:8080
```

To reach the phone's server on `localhost:8080`, use the app's "localhost only" mode and
`adb forward tcp:8080 tcp:8080`. Another address: `RIKKAHUB_API_ORIGIN=https://... pnpm dev`.

## Test it

```
pnpm typecheck                 # tsc (the Vite build does not typecheck)
pnpm exec oxlint app tests e2e # lint
pnpm test                      # unit tests: vitest + happy-dom + Testing Library, tests/
pnpm test:e2e                  # build, then the Playwright flows in e2e/ (Chromium)
```

`pnpm test:e2e` needs Chromium once: `pnpm exec playwright install chromium`. It starts two
servers and stops them when done: `e2e/mock-server.mjs`, a small stand-in for the phone's API
that serves the JSON in `e2e/fixtures/` and scripted event streams, and `vite preview`, which
serves the built app and proxies `/api` to the mock. The flows run one at a time against that
one mock; each resets it first.

Unit tests are in `tests/`; the mutation guard is `node scripts/check-mutation-errors.mjs`.
CI runs typecheck, lint, unit tests and the guard on every push (`.github/workflows/verify-fast.yml`)
and the Playwright flows nightly (`.github/workflows/verify-nightly.yml`).

## Where things are

- `app/routes/` - the pages (home and the chat, one layout).
- `app/components/` - the sidebar, the composer (`input/`), messages and their parts
  (`message/`), the sign-in gate, the page's own dialogs (`app-dialogs.tsx`), shadcn parts (`ui/`).
- `app/services/` - the API client (`api.ts`: auth, the phone-approval wait, event streams) and
  the shared `/api/events` connection (`events.ts`).
- `app/hooks/`, `app/stores/` - chat state and settings.
- `app/locales/` - en-US (the language the UI is written in, and the fallback) and zh-CN.
- `public/` - the PWA manifest and icons, the pass-through service worker, `preview.html`.
