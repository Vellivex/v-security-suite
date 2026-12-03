# SPDX-License-Identifier: GPL-3.0-or-later
"""Upgrade the authenticated Alpha21 pilot while its existing payment settings stay under owner control."""
import json
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import release_broker as broker
from release_alpha21 import Alpha21Profile, GROUP_MODULE, GROUP_ROUTES, SSO, probe

EVENT_PATH = broker.PREFIX + "hardened/stripe-events"


class BillingProfile(Alpha21Profile):
    names = ("vellivex_group_calls.py", "vellivex_hardened.py", "vellivex_stripe_api.py", "vellivex_stripe_events.py",
             "deploy/manage.py", "deploy/hardened_billing.py")
    saved_name = "alpha21-stripe-rollback"

    def configuration(self, original, groups):
        config = json.loads(original)
        enabled = any(m.get("module") == GROUP_MODULE for m in config["modules"])
        if config["server_name"] != broker.DOMAIN or config.get("max_upload_size") != "12M" or enabled != groups:
            raise ValueError("Use the existing Alpha21 configuration and its installed group option")
        return original

    def home_matches(self, original, current, groups):
        # Subsequent billing activation updates only the existing email module's billing block.
        expected = json.loads(self.configuration(original, groups))
        found = json.loads(self.configuration(current, groups))
        for cfg in (expected, found):
            matches = [m for m in cfg["modules"] if m["module"] == "vellivex_email_auth.EmailCodeModule"]
            if len(matches) != 1:
                return False
            matches[0]["config"].pop("hardened_billing", None)
        return expected == found

    def proxy(self, original, groups):
        previous = [*broker.OLD_ROUTES, *broker.NEW_ROUTES, broker.PREFIX+SSO]
        if groups:
            previous.extend(broker.PREFIX+p for p in GROUP_ROUTES)
        lines = original.decode().splitlines(keepends=True)
        rows = [i for i,row in enumerate(lines) if row.lstrip().startswith("@matrix path ")]
        if len(rows)!=1 or lines[rows[0]].split()[2:] != previous or EVENT_PATH in original.decode():
            raise ValueError("Existing Alpha21 ingress differs")
        i = rows[0]
        newline = "\r\n" if lines[i].endswith("\r\n") else "\n"
        lines[i] = lines[i].rstrip("\r\n")+" "+EVENT_PATH+newline
        return "".join(lines).encode()

    def health(self, enabled, groups):
        probe(True, groups)
        req = Request("https://"+broker.DOMAIN+EVENT_PATH, data=b"{}",
                      headers={"Content-Type":"application/json", "User-Agent":"VellivexMessenger-Operator/1.0"})
        try:
            with urlopen(req, timeout=15) as response:
                code, body = response.status, response.read(2048)
        except HTTPError as err:
            code, body = err.code, err.read(2048)
        if not enabled and code == 404:
            return
        if enabled and code in (400,503):
            message = json.loads(body).get("error")
            if (code,message) in ((400,"Invalid signed billing event."),(503,"Billing events are disabled.")):
                return
        raise ValueError("Unexpected public Stripe notification verification response")
