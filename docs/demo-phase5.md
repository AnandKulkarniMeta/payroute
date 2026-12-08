# Phase 5 Resolver and Failover Demo

The demo starts an isolated Compose project with its own PostgreSQL volume and
host ports. It does not stop or remove the regular PayRoute Compose project.
On exit, it removes only the isolated demo containers and volume.

## Requirements

- Docker with Compose, Git Bash for Windows (or another Bash), Python 3, and curl.
- Copy `.env.example` to `.env`; the example contains insecure development-only
  keys and webhook secrets.
- Set the development API key, JWT signing secret, and both simulator webhook
  secrets in `.env`.

## Run

```bash
PAYROUTE_PORT=18090 ./scripts/demo-phase5.sh
```

In Windows PowerShell, run `.\scripts\demo-phase5.ps1` from the repository
root. The demo uses its own Compose project and a fresh database volume, with
short resolver timings so its checks finish promptly; normal Compose defaults
are unchanged.

## Checks

The script validates that:

1. A silent authorization is resolved from the original provider's status
   endpoint even when the simulator drops its webhook.
2. A before-processing timeout is retried with the stored idempotency key
   only after a structured `not_found` response and the configured grace age.
3. A silent capture is resolved from the original provider and the OPS health
   endpoint reports both providers.
4. A connection refusal from the first provider is persisted as a definite
   rejection and authorization proceeds through the second provider.

The script exits non-zero when a required response, state, or health check
does not match. The captured output from the verified run is available in
[demo-output-phase5.txt](./demo-output-phase5.txt).
