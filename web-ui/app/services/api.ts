import ky, { type Options, HTTPError } from "ky";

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

  constructor(message: string, code: number, confirmationId?: string) {
    super(message);
    this.name = "ApiError";
    this.code = code;
    this.confirmationId = confirmationId;
  }
}

const WEB_AUTH_STORAGE_KEY = "rikkahub:web-auth";
const WEB_AUTH_REQUIRED_EVENT = "rikkahub:web-auth-required";
const WEB_AUTH_EXPIRY_SKEW_MILLIS = 10_000;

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
    const isAuthTokenEndpoint = response.url.includes("/api/auth/token");
    if (code === 401 && !isAuthTokenEndpoint) {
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

/**
 * Audit 2026-10-18 P0.6.4 - destructive requests answer 428 with a confirmation id; the
 * phone shows an Approve/Deny notification and this helper polls until the user decides,
 * then replays the SAME request once with the single-use `X-Device-Confirmation` header.
 * A denial (or a two-minute timeout) surfaces as a normal 403 error to the caller.
 */
const DEVICE_CONFIRMATION_HEADER = "X-Device-Confirmation";

async function waitForDeviceConfirmation(confirmationId: string): Promise<boolean> {
  const deadline = Date.now() + 130_000;
  while (Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 1500));
    try {
      const status = await kyInstance
        .get(`device-confirmations/${confirmationId}`)
        .json<{ state: string }>();
      if (status.state === "approved") return true;
      if (status.state === "denied" || status.state === "unknown") return false;
    } catch {
      // Phone still deciding (or a transient error): keep polling until the deadline.
    }
  }
  return false;
}

async function withDeviceConfirmation<T>(
  exec: (headers?: Record<string, string>) => Promise<T>,
): Promise<T> {
  try {
    return await exec();
  } catch (error) {
    const apiError = await toApiError(error);
    if (apiError.code !== 428 || !apiError.confirmationId) throw apiError;
    const approved = await waitForDeviceConfirmation(apiError.confirmationId);
    if (!approved) throw new ApiError("The action was not approved on the phone", 403);
    return exec({ [DEVICE_CONFIRMATION_HEADER]: apiError.confirmationId });
  }
}

export function setWebAuthToken(token: string, expiresAt: number): void {
  if (!isBrowser()) return;
  window.localStorage.setItem(WEB_AUTH_STORAGE_KEY, JSON.stringify({ token, expiresAt }));
}

export function clearWebAuthToken(): void {
  if (!isBrowser()) return;
  window.localStorage.removeItem(WEB_AUTH_STORAGE_KEY);
}

/**
 * Audit 2026-10-18 P0.6.1 - real logout. The old "Clear web session" button only deleted
 * the localStorage token, while the server-issued HttpOnly cookie kept authorizing every
 * GET/media request for the rest of its 24h TTL. This asks the device to rotate its auth
 * salt (invalidating every outstanding bearer + cookie) and drops the local copy even if
 * the request fails (offline logout must still sign this browser out).
 *
 * Returns true when the server confirmed the revocation.
 */
export async function revokeWebSession(): Promise<boolean> {
  if (!isBrowser()) return false;
  try {
    await kyInstance.post("auth/revoke").json();
    return true;
  } catch {
    return false;
  } finally {
    clearWebAuthToken();
  }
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
    try {
      return await withDeviceConfirmation(async (extraHeaders) =>
        kyInstance
          .post(url, { ...withExtraHeaders(options, extraHeaders), body: formData })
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
  onError?: (error: Error) => void;
  onOpen?: () => void;
  onClose?: () => void;
  /** Fired before a reconnect attempt; the stream resumes with Last-Event-ID. */
  onReconnect?: (attempt: number, delayMs: number) => void;
}

export interface SSERetryOptions {
  /** Reconnect attempts after the first failure. Defaults to 5; 0 disables reconnect. */
  maxAttempts?: number;
  baseDelayMs?: number;
  maxDelayMs?: number;
}

function toError(value: unknown): Error {
  return value instanceof Error ? value : new Error(String(value));
}

function abortableDelay(ms: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    if (signal?.aborted) {
      resolve();
      return;
    }
    const timer = setTimeout(resolve, ms);
    signal?.addEventListener(
      "abort",
      () => {
        clearTimeout(timer);
        resolve();
      },
      { once: true },
    );
  });
}

/**
 * Create an SSE connection using ky (supports auth headers).
 *
 * Audit 2026-10-18 P0.6/P3 - a dropped stream used to stay dead: the helper's error path
 * reported once and the conversation view silently stopped updating. Transport failures now
 * reconnect with bounded exponential backoff and resume with `Last-Event-ID` so the server
 * can replay the gap. A clean server close (EOF) is treated as intentional and is NOT
 * reconnected; an aborted signal stops immediately.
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
  const signal = options?.signal;
  let lastEventId: string | undefined;

  const connectOnce = async (): Promise<void> => {
    const response = await kyInstance.get(url, {
      ...options,
      headers: {
        ...options?.headers,
        Accept: "text/event-stream",
        ...(lastEventId ? { "Last-Event-ID": lastEventId } : {}),
      },
      timeout: false,
    });

    callbacks.onOpen?.();

    const reader = response.body?.getReader();
    if (!reader) {
      throw new ApiError("Response body is not readable", 0);
    }

    try {
      const decoder = new TextDecoder();
      let buffer = "";
      let currentEvent = "message";
      let currentData = "";
      let currentId: string | undefined;

      while (true) {
        const { done, value } = await reader.read();
        if (done) break;

        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split("\n");
        buffer = lines.pop() ?? "";

        for (const line of lines) {
          const trimmedLine = line.replace(/\r$/, "");
          if (trimmedLine.startsWith("event:")) {
            currentEvent = trimmedLine.slice(6).trim();
          } else if (trimmedLine.startsWith("data:")) {
            currentData += (currentData ? "\n" : "") + trimmedLine.slice(5).trim();
          } else if (trimmedLine.startsWith("id:")) {
            currentId = trimmedLine.slice(3).trim();
          } else if (trimmedLine === "") {
            if (currentData) {
              try {
                const data = JSON.parse(currentData) as T;
                callbacks.onMessage({ event: currentEvent, data, id: currentId });
                if (currentId) lastEventId = currentId;
              } catch {
                // Ignore JSON parse error
              }
            }
            currentEvent = "message";
            currentData = "";
            currentId = undefined;
          }
        }
      }
    } finally {
      reader.releaseLock();
    }
  };

  try {
    for (let attempt = 0; ; attempt += 1) {
      try {
        await connectOnce();
        return; // clean EOF: the server closed the stream on purpose
      } catch (error) {
        if (error instanceof Error && error.name === "AbortError") return;
        if (signal?.aborted) return;

        let failure: Error;
        try {
          await handleError(error);
          failure = toError(error);
        } catch (handledError) {
          callbacks.onError?.(toError(handledError));
          return;
        }

        if (attempt >= maxAttempts) {
          callbacks.onError?.(failure);
          return;
        }

        const delayMs = Math.min(baseDelayMs * 2 ** attempt, maxDelayMs);
        callbacks.onReconnect?.(attempt + 1, delayMs);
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
