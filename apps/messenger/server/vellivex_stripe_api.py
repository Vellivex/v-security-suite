# SPDX-License-Identifier: GPL-3.0-or-later
"""Provider transport shared by the host operator and the Messenger service."""
import json
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

STRIPE_VERSION = "2025-03-31.basil"


def checked_url(value, host):
    url = urlsplit(value)
    if url.scheme != "https" or url.netloc != host or not url.path.startswith("/"):
        raise ValueError("Unexpected provider URL")
    return value


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def check_price(price, expected_id, live):
    recurring = price.get("recurring") or {}
    if not (price["id"] == expected_id and price["currency"] == "gbp" and price["unit_amount"] == 499
            and recurring.get("interval") == "month" and recurring.get("interval_count") == 1
            and price.get("livemode") is live):
        raise ValueError("Hardened price must be GBP 4.99 per month in the configured account")


class Stripe:
    def __init__(self, key):
        if not key.startswith(("rk_test_", "rk_live_")):
            raise ValueError("Supply a restricted Stripe key")
        self.key = key
        self.live = key.startswith("rk_live_")
        self.http = build_opener(NoRedirect())

    def api(self, method, path, fields=None, nonce=None):
        if not path.startswith("/v1/") or "://" in path:
            raise ValueError("Invalid provider resource")
        data = urlencode(fields or {}).encode("ascii")
        url = "https://api.stripe.com" + path
        if method == "GET" and data:
            url += "?" + data.decode("ascii")
        headers = {"Authorization": "Bearer " + self.key, "Stripe-Version": STRIPE_VERSION}
        if nonce is not None:
            headers["Idempotency-Key"] = nonce
        req = Request(url, data=data if method == "POST" else None, headers=headers, method=method)
        try:
            with self.http.open(req, timeout=10) as response:
                data = response.read(512 * 1024 + 1)
        except HTTPError:
            # Provider bodies may contain account, checkout or payment information.
            raise RuntimeError("Billing provider rejected the request") from None
        if len(data) > 512 * 1024:
            raise ValueError("Unexpectedly large provider response")
        return json.loads(data)
