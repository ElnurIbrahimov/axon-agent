import ky, { type Options, HTTPError } from "ky";
import { toast } from "sonner";

interface ErrorResponse {
  error: string;
  code: number;
  /** Audit 2026-10-18 P0.6.4 - present on 428 device-confirmation responses. */
  confirmationId?: string;
}

interface WebAuthTokenResponse {
  token: string;
  expiresAt: number;
}

interface WebAuthRequiredEventDetail {
  message: string;
  code: number;
}

export class ApiError extends Error {
  code: number;
  /** P0.6.4 - the phone-side confirmation this request is waiting on. */
  confirmationId?: string;
  /** True when the user cancelled the request on this browser (nothing failed). */
  cancelled: boolean;

  constructor(message: string, code: number, confirmationId?: string, cancelled = false) {
    super(message);
    this.name = "ApiError";
    this.code = code;
    this.confirmationId = confirmationId;
    this.cancelled = cancelled;
  }
}

const WEB_AUTH_STORAGE_KEY = "rikkahub:web-auth";
const WEB_AUTH_REQUIRED_EVENT = "rikkahub:web-auth-required";
const WEB_AUTH_GRANTED_EVENT = "rikkahub:web-auth-granted";
const WEB_AUTH_CLEARED_EVENT = "rikkahub:web-auth-cleared";
const WEB_AUTH_EXPIRY_SKEW_MILLIS = 10_000;

/**
 * The sign-in routes answer a wrong password or pairing code with 401. That is an answer to show
 * on the sign-in form, not a sign that this browser's session ended: they must not clear the
 * token or reopen (and reset) the form.
 */
const SIGN_IN_PATHS = ["/api/auth/token", "/api/auth/pair"];

function isBrowser(): boolean {
  return typeof window !== "undefined";
}

function readStoredWebAuth(): WebAuthTokenResponse | null {
  if (!isBrowser()) return null;
  const raw = window.localStorage.getItem(WEB_AUTH_STORAGE_KEY);
  if (!raw) return null;

  try {
    const parsed = JSON.parse(raw) as Partial<WebAuthTokenResponse>;
    if (typeof parsed.token !== "string" || typeof parsed.expiresAt !== "number") {
      return null;
    }
    return { token: parsed.token, expiresAt: parsed.expiresAt };
  } catch {
    return null;
  }
}

function isWebAuthExpired(expiresAt: number): boolean {
  return Date.now() >= expiresAt - WEB_AUTH_EXPIRY_SKEW_MILLIS;
}

function getValidWebAuthToken(): string | null {
  const auth = readStoredWebAuth();
  if (!auth) return null;
  if (isWebAuthExpired(auth.expiresAt)) {
    clearWebAuthToken();
    return null;
  }
  return auth.token;
}

function dispatchWebAuthRequired(detail: WebAuthRequiredEventDetail) {
  if (!isBrowser()) return;
  window.dispatchEvent(new CustomEvent<WebAuthRequiredEventDetail>(WEB_AUTH_REQUIRED_EVENT, { detail }));
}

const kyInstance = ky.create({
  prefixUrl: "/api",
  timeout: 30000,
  hooks: {
    beforeRequest: [
      (request) => {
        const token = getValidWebAuthToken();
        if (!token || request.headers.has("Authorization")) return;
        request.headers.set("Authorization", `Bearer ${token}`);
      },
    ],
  },
});

function isSignInUrl(url: string): boolean {
  let path = url;
  try {
    path = new URL(url, "http://localhost").pathname;
  } catch {
    // Not a URL: compare the text as it is.
  }
  return SIGN_IN_PATHS.some((signInPath) => path === signInPath);
}

async function toApiError(error: unknown): Promise<ApiError> {
  if (error instanceof ApiError) return error;
  if (error instanceof HTTPError) {
    const { response } = error;
    let errorData: ErrorResponse | undefined;
    try {
      errorData = (await response.json()) as ErrorResponse;
    } catch {
      // Ignore JSON parse error
    }
    const code = errorData?.code ?? response.status;
    const message = errorData?.error ?? error.message;
    if (code === 401 && !isSignInUrl(error.request?.url || response.url)) {
      clearWebAuthToken();
      dispatchWebAuthRequired({ message, code });
    }
    return new ApiError(message, code, errorData?.confirmationId);
  }
  return new ApiError(error instanceof Error ? error.message : String(error), 0);
}

async function handleError(error: unknown): Promise<never> {
  throw await toApiError(error);
}

function isAbortError(error: unknown): boolean {
  return (
    typeof error === "object" &&
    error !== null &&
    (error as { name?: unknown }).name === "AbortError"
  );
}

/**
 * Waits [ms], or less when [signal] aborts first. Its abort listener goes away either way: a
 * stream that retries for hours used to pile one listener per backoff onto the same signal.
 */
function abortableDelay(ms: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    if (signal?.aborted) {
      resolve();
      return;
    }
    const onAbort = () => {
      clearTimeout(timer);
      resolve();
    };
    const timer = setTimeout(() => {
      signal?.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    signal?.addEventListener("abort", onAbort, { once: true });
  });
}

/**
 * Audit 2026-10-18 P0.6.4 - destructive requests answer 428 with a confirmation id; the
 * phone shows an Approve/Deny notification and this helper polls until the user decides,
 * then replays the SAME request once with the single-use `X-Device-Confirmation` header.
 * A denial (or a two-minute timeout) surfaces as a normal 403 error to the caller.
 *
 * While it waits, a toast says "Approve on your phone…" and offers Cancel: the wait used to be
 * silent, so a click looked dead for up to two minutes. Cancel stops the wait and rejects with a
 * cancelled ApiError, which the action handlers show as nothing.
 */
const DEVICE_CONFIRMATION_HEADER = "X-Device-Confirmation";
export const DEVICE_CONFIRMATION_POLL_MS = 1500;
const DEVICE_CONFIRMATION_WAIT_MS = 130_000;

type DeviceConfirmationOutcome = "approved" | "denied" | "cancelled";

async function waitForDeviceConfirmation(confirmationId: string): Promise<DeviceConfirmationOutcome> {
  const cancel = new AbortController();
  const toastId = toast.loading("Approve on your phone…", {
    description: "This action waits for your tap on the phone's notification.",
    duration: Number.POSITIVE_INFINITY,
    action: { label: "Cancel", onClick: () => cancel.abort() },
  });
  try {
    const deadline = Date.now() + DEVICE_CONFIRMATION_WAIT_MS;
    while (Date.now() < deadline) {
      await abortableDelay(DEVICE_CONFIRMATION_POLL_MS, cancel.signal);
      if (cancel.signal.aborted) return "cancelled";
      try {
        const status = await kyInstance
          .get(`device-confirmations/${confirmationId}`, { signal: cancel.signal })
          .json<{ state: string }>();
        if (status.state === "approved") return "approved";
        if (status.state === "denied" || status.state === "unknown") return "denied";
      } catch (error) {
        if (cancel.signal.aborted) return "cancelled";
        const apiError = await toApiError(error);
        // Signed out while waiting: the replay could not be sent either.
        if (apiError.code === 401) throw apiError;
        // Phone still deciding (or a transient error): keep polling until the deadline.
      }
    }
    return "denied";
  } finally {
    toast.dismiss(toastId);
  }
}

async function withDeviceConfirmation<T>(
  exec: (headers?: Record<string, string>) => Promise<T>,
): Promise<T> {
  try {
    return await exec();
  } catch (error) {
    const apiError = await toApiError(error);
    if (apiError.code !== 428 || !apiError.confirmationId) throw apiError;
    const outcome = await waitForDeviceConfirmation(apiError.confirmationId);
    if (outcome === "cancelled") throw new ApiError("Cancelled", 0, undefined, true);
    if (outcome !== "approved") throw new ApiError("The action was not approved on the phone", 403);
    return exec({ [DEVICE_CONFIRMATION_HEADER]: apiError.confirmationId });
  }
}

export function setWebAuthToken(token: string, expiresAt: number): void {
  if (!isBrowser()) return;
  window.localStorage.setItem(WEB_AUTH_STORAGE_KEY, JSON.stringify({ token, expiresAt }));
  window.dispatchEvent(new CustomEvent(WEB_AUTH_GRANTED_EVENT));
}

export function clearWebAuthToken(): void {
  if (!isBrowser()) return;
  window.localStorage.removeItem(WEB_AUTH_STORAGE_KEY);
  window.dispatchEvent(new CustomEvent(WEB_AUTH_CLEARED_EVENT));
}

/**
 * Fires when this browser's sign-in is dropped (signed out, refused, expired), in this tab or in
 * another one: the tab holding the shared events connection stops it, as for a 401.
 */
export function onWebAuthCleared(listener: () => void): () => void {
  if (!isBrowser()) return () => {};
  const onStorage = (event: StorageEvent) => {
    if (event.key === WEB_AUTH_STORAGE_KEY && event.newValue === null) listener();
  };
  window.addEventListener(WEB_AUTH_CLEARED_EVENT, listener);
  window.addEventListener("storage", onStorage);
  return () => {
    window.removeEventListener(WEB_AUTH_CLEARED_EVENT, listener);
    window.removeEventListener("storage", onStorage);
  };
}

/**
 * A short fingerprint of the sign-in this browser holds now ("" for none), so tabs can tell they
 * are on the same one without passing the token around.
 */
export function webAuthSessionKey(): string {
  const token = readStoredWebAuth()?.token;
  if (!token) return "";
  let hash = 0x811c9dc5;
  for (let index = 0; index < token.length; index += 1) {
    hash ^= token.charCodeAt(index);
    hash = Math.imul(hash, 0x01000193);
  }
  return (hash >>> 0).toString(36);
}

/**
 * Signing out must not hang on a phone that does not answer: after this long the browser signs
 * out locally (and says the phone did not confirm).
 */
export const SIGN_OUT_TIMEOUT_MS = 5_000;
const SIGN_OUT_REQUEST = { timeout: SIGN_OUT_TIMEOUT_MS, retry: 0 } satisfies Options;

/**
 * Audit 2026-10-18 P0.6.1 - "Sign out everywhere". The old "Clear web session" button only
 * deleted the localStorage token, while the server-issued HttpOnly cookie kept authorizing every
 * GET/media request for the rest of its 24h TTL. This asks the device to rotate its auth
 * salt (invalidating every outstanding bearer + cookie, every browser) and drops the local copy
 * even if the request fails (offline logout must still sign this browser out).
 *
 * Returns true when the server confirmed the revocation.
 */
export async function revokeWebSession(): Promise<boolean> {
  if (!isBrowser()) return false;
  try {
    await kyInstance.post("auth/revoke", SIGN_OUT_REQUEST).json();
    return true;
  } catch {
    return false;
  } finally {
    clearWebAuthToken();
  }
}

/**
 * How "Sign out" went on the phone: `ended` (this browser's session is over), `not_ended` (the
 * sign-in predates per-browser sessions: the phone cannot end it alone, so it stays valid until it
 * expires or every browser is signed out) or `unconfirmed` (the phone did not answer).
 */
export type SignOutOutcome = "ended" | "not_ended" | "unconfirmed";

/**
 * "Sign out" of this browser only: the server ends this browser's own session (its token stops
 * working, its cookie expires) and every other signed-in browser keeps working. The local token
 * goes even when the request fails.
 */
export async function signOutWebSession(): Promise<SignOutOutcome> {
  if (!isBrowser()) return "unconfirmed";
  try {
    const answer = await kyInstance
      .post("auth/logout", SIGN_OUT_REQUEST)
      .json<{ sessionEnded?: boolean }>();
    return answer.sessionEnded === false ? "not_ended" : "ended";
  } catch {
    return "unconfirmed";
  } finally {
    clearWebAuthToken();
  }
}

export interface WebSessionInfo {
  id: string;
  name: string;
  createdAt: number;
  lastSeenAt: number;
  /** True for the session this browser is signed in with. */
  current: boolean;
}

export function onWebAuthRequired(
  listener: (detail: WebAuthRequiredEventDetail) => void,
): () => void {
  if (!isBrowser()) return () => {};

  const handler = (event: Event) => {
    const customEvent = event as CustomEvent<WebAuthRequiredEventDetail>;
    listener(customEvent.detail);
  };
  window.addEventListener(WEB_AUTH_REQUIRED_EVENT, handler);

  return () => {
    window.removeEventListener(WEB_AUTH_REQUIRED_EVENT, handler);
  };
}

/** Fires when this browser signs in (a new token is stored), in this tab or in another one. */
export function onWebAuthGranted(listener: () => void): () => void {
  if (!isBrowser()) return () => {};
  // Another tab's sign-in reaches this one as a storage event: the tab that holds the shared
  // events connection may not be the one the password was typed in.
  const onStorage = (event: StorageEvent) => {
    if (event.key === WEB_AUTH_STORAGE_KEY && event.newValue) listener();
  };
  window.addEventListener(WEB_AUTH_GRANTED_EVENT, listener);
  window.addEventListener("storage", onStorage);
  return () => {
    window.removeEventListener(WEB_AUTH_GRANTED_EVENT, listener);
    window.removeEventListener("storage", onStorage);
  };
}

/** Merges the single-use confirmation header into any caller-supplied headers. */
function withExtraHeaders(
  options: Options | undefined,
  extra?: Record<string, string>,
): Options | undefined {
  if (!extra) return options;
  const merged: Record<string, string> = {};
  const base = options?.headers;
  if (base instanceof Headers) {
    base.forEach((value, key) => {
      merged[key] = value;
    });
  } else if (Array.isArray(base)) {
    base.forEach(([key, value]) => {
      merged[key] = value;
    });
  } else if (base) {
    Object.assign(merged, base as Record<string, string>);
  }
  return { ...options, headers: { ...merged, ...extra } };
}

/** The phone takes files up to 20 MB each (FilesRoutes.kt); a bigger one is refused before it is sent. */
export const MAX_UPLOAD_FILE_BYTES = 20 * 1024 * 1024;
/** ...and up to 64 MB in one upload. */
export const MAX_UPLOAD_TOTAL_BYTES = 64 * 1024 * 1024;

/**
 * How long an upload may take: a minute, plus 10 s for every started megabyte (about 100 KB/s, a
 * phone on a busy Wi-Fi).
 */
export function uploadTimeoutMs(totalBytes: number): number {
  return 60_000 + Math.ceil(Math.max(0, totalBytes) / (1024 * 1024)) * 10_000;
}

function formDataBytes(formData: FormData): number {
  let total = 0;
  formData.forEach((value) => {
    if (typeof value !== "string") total += value.size;
  });
  return total;
}

/**
 * API client with unwrapped response data
 */
const api = {
  async get<T>(url: string, options?: Options): Promise<T> {
    try {
      return await kyInstance.get(url, options).json<T>();
    } catch (error) {
      return handleError(error);
    }
  },
  async post<T>(url: string, data?: unknown, options?: Options): Promise<T> {
    try {
      return await withDeviceConfirmation(async (extraHeaders) =>
        kyInstance
          .post(url, { ...withExtraHeaders(options, extraHeaders), json: data })
          .json<T>(),
      );
    } catch (error) {
      return handleError(error);
    }
  },
  async postMultipart<T>(url: string, formData: FormData, options?: Options): Promise<T> {
    // The 30 s every other request gets cut a large upload off midway.
    const timeout = options?.timeout ?? uploadTimeoutMs(formDataBytes(formData));
    try {
      return await withDeviceConfirmation(async (extraHeaders) =>
        kyInstance
          .post(url, { ...withExtraHeaders(options, extraHeaders), body: formData, timeout })
          .json<T>(),
      );
    } catch (error) {
      return handleError(error);
    }
  },
  async put<T>(url: string, data?: unknown, options?: Options): Promise<T> {
    try {
      return await withDeviceConfirmation(async (extraHeaders) =>
        kyInstance
          .put(url, { ...withExtraHeaders(options, extraHeaders), json: data })
          .json<T>(),
      );
    } catch (error) {
      return handleError(error);
    }
  },
  async patch<T>(url: string, data?: unknown, options?: Options): Promise<T> {
    try {
      return await withDeviceConfirmation(async (extraHeaders) =>
        kyInstance
          .patch(url, { ...withExtraHeaders(options, extraHeaders), json: data })
          .json<T>(),
      );
    } catch (error) {
      return handleError(error);
    }
  },
  async delete<T>(url: string, options?: Options): Promise<T> {
    try {
      return await withDeviceConfirmation(async (extraHeaders) =>
        kyInstance.delete(url, withExtraHeaders(options, extraHeaders)).json<T>(),
      );
    } catch (error) {
      return handleError(error);
    }
  },
};

export async function requestWebAuthToken(password: string): Promise<WebAuthTokenResponse> {
  const response = await api.post<WebAuthTokenResponse>("auth/token", { password });
  setWebAuthToken(response.token, response.expiresAt);
  return response;
}

/**
 * Audit 2026-10-18 P0.6.3 - pairing bootstrap: the phone displays a short single-use code,
 * the browser exchanges it for its own named session token (no password typed here).
 */
export async function pairWebSession(code: string): Promise<WebAuthTokenResponse> {
  const response = await api.post<WebAuthTokenResponse>("auth/pair", { code });
  setWebAuthToken(response.token, response.expiresAt);
  return response;
}

export interface SSEEvent<T> {
  event: string;
  data: T;
  id?: string;
}

export interface SSECallbacks<T> {
  onMessage: (event: SSEEvent<T>) => void;
  /** The stream gave up: a non-retryable answer (401 included) or the attempts ran out. */
  onError?: (error: ApiError) => void;
  onOpen?: () => void;
  onClose?: () => void;
  /** Fired before a reconnect attempt, with the backoff it waits first. */
  onReconnect?: (attempt: number, delayMs: number) => void;
}

export interface SSERetryOptions {
  /** Reconnect attempts after a failure. Defaults to 5; 0 disables reconnect. */
  maxAttempts?: number;
  baseDelayMs?: number;
  maxDelayMs?: number;
  /**
   * A connection that brings nothing for this long (not even a heartbeat) is dropped and counts as
   * a network failure, so it reconnects. A half-dead connection (Wi-Fi gone, laptop asleep) neither
   * errors nor ends, and the page used to wait on it forever. 0 (the default) turns it off; set it
   * to a few of the server's heartbeat periods.
   */
  idleTimeoutMs?: number;
}

/**
 * The server ends a stream with this event when the token it was opened with stops being accepted
 * (this browser signed out or revoked, every browser signed out, or the password changed).
 */
export const SIGNED_OUT_EVENT = "signed_out";

/**
 * Clears the token and opens this page's sign-in form, as a 401 does. A tab whose shared events
 * connection lives in another tab learns it was signed out from that tab and opens its form here.
 */
export function requireWebSignIn(message = "Signed out"): void {
  clearWebAuthToken();
  dispatchWebAuthRequired({ message, code: 401 });
}

/** Clears the token and opens the sign-in form, as any other 401 does. */
function signedOut(): ApiError {
  const error = new ApiError("Signed out", 401);
  clearWebAuthToken();
  dispatchWebAuthRequired({ message: error.message, code: 401 });
  return error;
}

export interface SSEParser {
  /** Feeds the next decoded piece of the stream, split anywhere. */
  push(text: string): void;
}

/**
 * Incremental `text/event-stream` parser. Lines end in LF or CRLF (a CRLF may be split across
 * two chunks); `:` lines are comments (the server's heartbeats); the `data:` lines of one event
 * are joined with "\n"; at the blank line that ends an event its data is parsed as JSON and
 * handed on with its `event:` name (default "message") and `id:`. Data that is not JSON is
 * dropped, and so is an unfinished event when the stream ends.
 */
export function createSseParser<T>(onEvent: (event: SSEEvent<T>) => void): SSEParser {
  let buffer = "";
  let eventName = "";
  let dataLines: string[] = [];
  let id: string | undefined;

  const reset = () => {
    eventName = "";
    dataLines = [];
    id = undefined;
  };

  const dispatch = () => {
    if (dataLines.length === 0) {
      reset();
      return;
    }
    const raw = dataLines.join("\n");
    const name = eventName || "message";
    const eventId = id;
    reset();
    let data: T;
    try {
      data = JSON.parse(raw) as T;
    } catch {
      return;
    }
    onEvent({ event: name, data, id: eventId });
  };

  const handleLine = (line: string) => {
    if (line === "") {
      dispatch();
      return;
    }
    if (line.startsWith(":")) return;
    const colon = line.indexOf(":");
    const field = colon < 0 ? line : line.slice(0, colon);
    let value = colon < 0 ? "" : line.slice(colon + 1);
    if (value.startsWith(" ")) value = value.slice(1);
    if (field === "event") eventName = value;
    else if (field === "data") dataLines.push(value);
    else if (field === "id" && !value.includes("\u0000")) id = value;
  };

  return {
    push(text: string) {
      buffer += text;
      let newline = buffer.indexOf("\n");
      while (newline >= 0) {
        const line = buffer.slice(0, newline);
        buffer = buffer.slice(newline + 1);
        handleLine(line.endsWith("\r") ? line.slice(0, -1) : line);
        newline = buffer.indexOf("\n");
      }
    },
  };
}

/**
 * Worth another try: the network or the phone's server failed, or asked us to wait. A 401 (signed
 * out), 403 or 404 will answer the same way again.
 */
export function isRetryableStreamError(error: ApiError): boolean {
  return error.code === 0 || error.code === 408 || error.code === 429 || error.code >= 500;
}

/**
 * Create an SSE connection using ky (supports auth headers).
 *
 * A failed connection reconnects with bounded exponential backoff (base, 2x base, ... capped at
 * maxDelay; the count starts again once a reconnected stream has delivered an event). Each attempt
 * has its own abort controller, so the idle watchdog (`idleTimeoutMs`) can drop a connection that
 * went quiet without ending the whole stream. The server answers every (re)connect with a fresh
 * `snapshot`, so nothing is lost while the stream was down; its events carry `id:` and the last
 * one is sent back as `Last-Event-ID`. A 401, or the server's `signed_out` event, stops at once
 * (the sign-in form opens); so does any other answer a retry cannot change. A clean server close
 * (EOF) is treated as intentional and is not reconnected; an aborted signal stops immediately.
 * onClose always runs last.
 */
async function sse<T>(
  url: string,
  callbacks: SSECallbacks<T>,
  options?: Options & { signal?: AbortSignal },
  retry: SSERetryOptions = {},
): Promise<void> {
  const maxAttempts = Math.max(0, retry.maxAttempts ?? 5);
  const baseDelayMs = Math.max(50, retry.baseDelayMs ?? 500);
  const maxDelayMs = Math.max(baseDelayMs, retry.maxDelayMs ?? 8_000);
  const idleTimeoutMs = Math.max(0, retry.idleTimeoutMs ?? 0);
  const signal = options?.signal;
  let lastEventId: string | undefined;
  let attempt = 0;

  const connectOnce = async (): Promise<void> => {
    const attemptController = new AbortController();
    const abortAttempt = () => attemptController.abort();
    signal?.addEventListener("abort", abortAttempt, { once: true });
    let idleTimer: ReturnType<typeof setTimeout> | undefined;
    let wentQuiet = false;
    const stillAlive = () => {
      if (idleTimeoutMs === 0) return;
      clearTimeout(idleTimer);
      idleTimer = setTimeout(() => {
        wentQuiet = true;
        attemptController.abort();
      }, idleTimeoutMs);
    };

    let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
    // The sign-in this attempt goes out with: a `signed_out` for it must not drop a newer one.
    const openedWith = webAuthSessionKey();
    try {
      stillAlive();
      const response = await kyInstance.get(url, {
        ...options,
        signal: attemptController.signal,
        headers: {
          ...options?.headers,
          Accept: "text/event-stream",
          ...(lastEventId ? { "Last-Event-ID": lastEventId } : {}),
        },
        timeout: false,
        // The backoff below is the only retry: ky's own would add unseen waits before it.
        retry: 0,
      });
      stillAlive();

      callbacks.onOpen?.();

      reader = response.body?.getReader();
      if (!reader) {
        throw new ApiError("Response body is not readable", 0);
      }

      const decoder = new TextDecoder();
      const parser = createSseParser<T>((event) => {
        if (event.event === SIGNED_OUT_EVENT) {
          // Signed in again meanwhile (here or in another tab): only this stream's sign-in ended.
          // Reconnect with the new one instead of clearing it and asking for a sign-in.
          if (webAuthSessionKey() !== openedWith) throw new ApiError("Signed in again", 0);
          throw signedOut();
        }
        if (event.id) lastEventId = event.id;
        callbacks.onMessage(event);
        // Only a delivered event proves the stream works again.
        attempt = 0;
      });
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        stillAlive();
        parser.push(decoder.decode(value, { stream: true }));
      }
    } catch (error) {
      // Stop the body too: releasing the lock alone left the connection open.
      await reader?.cancel().catch(() => undefined);
      if (wentQuiet && !signal?.aborted) {
        throw new ApiError("No data from the phone for a while", 0);
      }
      throw error;
    } finally {
      clearTimeout(idleTimer);
      signal?.removeEventListener("abort", abortAttempt);
      reader?.releaseLock();
    }
  };

  try {
    while (true) {
      try {
        await connectOnce();
        return; // clean EOF: the server closed the stream on purpose
      } catch (error) {
        if (signal?.aborted || isAbortError(error)) return;
        const failure = await toApiError(error);
        if (!isRetryableStreamError(failure) || attempt >= maxAttempts) {
          callbacks.onError?.(failure);
          return;
        }
        attempt += 1;
        const delayMs = Math.min(baseDelayMs * 2 ** (attempt - 1), maxDelayMs);
        callbacks.onReconnect?.(attempt, delayMs);
        await abortableDelay(delayMs, signal);
        if (signal?.aborted) return;
      }
    }
  } finally {
    callbacks.onClose?.();
  }
}
export { sse };
export default api;
