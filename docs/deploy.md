# AVN-198 · WS22-10 · HTTPS demo

Use an approved dedicated Docker host with Compose v2, a DNS record pointing to it and inbound TCP 80/443. This public demo exposes only health and a synthetic intent fixture. It has no provider credentials or production data. Keep mock mode enabled. Never submit user commands. Use a separate authenticated deployment for real traffic.

## Deploy from a reviewed main revision

From a clean checkout containing this change, record the current revision for rollback and run the following on the host. Set AVN_DOMAIN in the host environment to the approved hostname, without a scheme. Keep credentials outside the checkout in the hosting secret store. No API key is needed for mock mode.

```sh
git fetch origin main
git switch --detach origin/main
git rev-parse HEAD
docker compose -p avn-g2 -f deploy/g2.compose.yaml config --quiet
docker compose -p avn-g2 -f deploy/g2.compose.yaml up -d --build --wait
python3 scripts/g2_smoke.py "https://$AVN_DOMAIN"
```

Caddy needs DNS propagation and time to issue its certificate. The API port stays private. Verify an unrelated path returns 404. Record the public URL, revision, timestamp and smoke exit code in the task. Repeat from main for a redeploy. If verification fails, switch back to the recorded good revision and repeat the Compose and smoke commands. Keep certificate volumes.

## Monitor

Configure the approved external monitor to run the smoke command with --health-only every minute. Alert the service owner after two consecutive failures. Keep only timestamp and result. Investigate DNS, TLS, Compose health and fixture mounts. Stop with `docker compose -p avn-g2 -f deploy/g2.compose.yaml down` when the demonstration ends.
