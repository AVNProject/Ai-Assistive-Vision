import json
import unittest
from unittest.mock import Mock

from scripts.g2_smoke import FIXTURES, check


def fixture(name):
    return json.loads((FIXTURES / (name + ".ok.json")).read_bytes())


class SmokeTest(unittest.TestCase):
    def test_contract(self):
        get = Mock(side_effect=[fixture("health"), fixture("intent")])
        check("https://example.invalid/", get)
        get.assert_called_with("https://example.invalid/intent", (FIXTURES / "intent.request.json").read_bytes())

    def test_fail_closed(self):
        for url in ["http://example.invalid", "https://user@example.invalid", "https://example.invalid/path"]:
            with self.assertRaises(ValueError):
                check(url, Mock())

    def test_real_mode_stops_before_post(self):
        health = fixture("health")
        health["data"]["mock_mode"] = False
        get = Mock(return_value=health)
        with self.assertRaises(ValueError):
            check("https://example.invalid", get)
        get.assert_called_once()

    def test_fallback_rejected(self):
        get = Mock(side_effect=[fixture("health"), {"ok": True, "fallback": True}])
        with self.assertRaises(ValueError):
            check("https://example.invalid", get)
