"""AVN-198. Verify the isolated HTTPS demo using synthetic contract fixtures."""
import argparse
import json
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

FIXTURES = Path(__file__).resolve().parents[1] / "contracts" / "fixtures" / "api"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def fetch(url, payload=None):
    req = Request(url, data=payload, headers={"Content-Type": "application/json"})
    with build_opener(NoRedirect).open(req, timeout=6) as response:
        if response.status != 200:
            raise ValueError("unexpected status")
        return json.loads(response.read(65536))


def check(origin, get=fetch, health_only=False):
    parts = urlsplit(origin)
    if (parts.scheme != "https" or not parts.hostname or parts.username is not None
            or parts.path not in ("", "/") or parts.query or parts.fragment):
        raise ValueError("expected HTTPS origin")
    base = origin.rstrip("/")

    def data(result):
        if result.get("ok") is not True or result.get("fallback") is not False:
            raise ValueError("unexpected envelope")
        return result["data"]

    health = data(get(base + "/health"))
    if health.get("status") != "ok" or health.get("mock_mode") is not True:
        raise ValueError("not a healthy mock deployment")
    if health_only:
        return
    payload = (FIXTURES / "intent.request.json").read_bytes()
    expected = json.loads((FIXTURES / "intent.ok.json").read_bytes())
    if data(get(base + "/intent", payload)) != expected["data"]:
        raise ValueError("mock intent differs from contract")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("origin")
    parser.add_argument("--health-only", action="store_true")
    args = parser.parse_args()
    try:
        check(args.origin, health_only=args.health_only)
    except (OSError, ValueError, KeyError, AttributeError, TypeError) as exc:
        raise SystemExit("FAIL " + type(exc).__name__) from None
    print("PASS HTTPS mock health" if args.health_only else "PASS HTTPS mock health and intent")
