# Security policy

Axon Agent is a sideloaded, local-first agent app that can read and act on your device. See
[docs/references/threat-model.md](docs/references/threat-model.md) for what it defends
against and what it explicitly does not.

## Reporting a vulnerability

Please **do not open a public issue** for security-sensitive reports. Open a private
security advisory on this repository (GitHub → Security → Advisories) or contact the
maintainer privately. Include:

- affected version / build (`Settings → About` shows version code and name),
- reproduction steps and the tool/feature involved,
- whether an approval prompt was shown before the impact,
- any logs (redact API keys and personal content).

We will acknowledge within 7 days and aim to ship a fix or a documented mitigation before
public disclosure. There is no bug bounty.

## Supported versions

Only the latest sideloaded build is supported. There is no silent auto-update: verify the
APK signature and the published SHA-256 before installing.

## Safe defaults

- Every tool is classified; side effects require approval; `NO_ALWAYS_ALLOW` tools prompt on
  every call.
- Backups are encrypted; API keys live in the Android Keystore-backed store.
- The LAN web server requires token auth and never exposes an unauthenticated endpoint.
