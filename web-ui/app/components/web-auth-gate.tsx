import * as React from "react";
import { useTranslation } from "react-i18next";

import { extractErrorMessage } from "~/lib/error";
import {
  onWebAuthGranted,
  onWebAuthRequired,
  pairWebSession,
  requestWebAuthToken,
} from "~/services/api";
import { Button } from "~/components/ui/button";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "~/components/ui/card";
import { Input } from "~/components/ui/input";

/**
 * Audit 2026-10-18 P0.6.3 - two bootstrap paths: the access password, or the short pairing
 * code shown on the phone (exchanged for this browser's own named session, revocable in
 * Settings -> Web sessions like any other).
 */
export function WebAuthGate() {
  const { t } = useTranslation();
  const [open, setOpen] = React.useState(false);
  const [mode, setMode] = React.useState<"password" | "pair">("password");
  const [password, setPassword] = React.useState("");
  const [pairingCode, setPairingCode] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const inputRef = React.useRef<HTMLInputElement | null>(null);
  const openRef = React.useRef(false);
  /** This form is the one signing in (its own submit reloads the page). */
  const signingInRef = React.useRef(false);

  React.useEffect(() => {
    return onWebAuthRequired(() => {
      // Every request that meets the 401 reports it. Only the first opens (and clears) the form:
      // a later one, from a background request, used to wipe what was being typed.
      if (openRef.current) return;
      openRef.current = true;
      setOpen(true);
      setSubmitting(false);
      setError(null);
      setPassword("");
      setPairingCode("");
      setMode("password");
    });
  }, []);

  React.useEffect(() => {
    // Signed in from another tab: this form is not needed any more, and the page starts again
    // with the new sign-in, as after signing in here.
    return onWebAuthGranted(() => {
      if (!openRef.current || signingInRef.current) return;
      openRef.current = false;
      setOpen(false);
      window.location.reload();
    });
  }, []);

  React.useEffect(() => {
    if (!open) return;
    inputRef.current?.focus();
  }, [open, mode]);

  const onSubmit = React.useCallback(
    async (event: React.FormEvent<HTMLFormElement>) => {
      event.preventDefault();
      if (mode === "password" && password.length === 0) {
        setError(t("web_auth_gate.password_required"));
        return;
      }
      if (mode === "pair" && pairingCode.trim().length === 0) {
        setError(t("web_auth_gate.pair_code_required"));
        return;
      }

      setSubmitting(true);
      signingInRef.current = true;
      setError(null);
      try {
        if (mode === "password") {
          await requestWebAuthToken(password);
        } else {
          await pairWebSession(pairingCode.trim());
        }
        openRef.current = false;
        setOpen(false);
        window.location.reload();
      } catch (submitError) {
        setError(
          extractErrorMessage(
            submitError,
            mode === "password" ? t("web_auth_gate.unlock_failed") : t("web_auth_gate.pair_failed"),
          ),
        );
      } finally {
        setSubmitting(false);
        signingInRef.current = false;
      }
    },
    [mode, pairingCode, password, t],
  );

  if (!open) return null;

  const pairing = mode === "pair";

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4 backdrop-blur-[2px]">
      <Card className="w-full max-w-sm">
        <CardHeader>
          <CardTitle>{t("web_auth_gate.title")}</CardTitle>
          <CardDescription>{t("web_auth_gate.description")}</CardDescription>
        </CardHeader>
        <CardContent>
          <form className="space-y-3" onSubmit={onSubmit}>
            {pairing ? (
              <Input
                ref={inputRef}
                type="text"
                inputMode="numeric"
                autoComplete="one-time-code"
                value={pairingCode}
                onChange={(event) => setPairingCode(event.target.value.replace(/[^0-9]/g, "").slice(0, 6))}
                placeholder={t("web_auth_gate.pair_code_placeholder")}
                disabled={submitting}
              />
            ) : (
              <Input
                ref={inputRef}
                type="password"
                value={password}
                onChange={(event) => setPassword(event.target.value)}
                placeholder={t("web_auth_gate.password_placeholder")}
                autoComplete="current-password"
                disabled={submitting}
              />
            )}
            {pairing ? (
              <p className="text-xs text-muted-foreground">{t("web_auth_gate.pair_hint")}</p>
            ) : null}
            {error ? <p className="text-sm text-destructive">{error}</p> : null}
            <Button className="w-full" type="submit" disabled={submitting}>
              {submitting
                ? t(pairing ? "web_auth_gate.pairing" : "web_auth_gate.unlocking")
                : t(pairing ? "web_auth_gate.pair" : "web_auth_gate.unlock")}
            </Button>
            <Button
              className="w-full"
              type="button"
              variant="ghost"
              size="sm"
              disabled={submitting}
              onClick={() => {
                setMode(pairing ? "password" : "pair");
                setError(null);
              }}
            >
              {t(pairing ? "web_auth_gate.use_password" : "web_auth_gate.use_pairing_code")}
            </Button>
          </form>
        </CardContent>
      </Card>
    </div>
  );
}
