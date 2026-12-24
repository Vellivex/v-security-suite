# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare the Hardened subscription issuer and rebuild billing references after restore."""
import argparse
import base64
import contextlib
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import subprocess
import sys
import tempfile

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from manage import (STOPPED_STATES, Stack, atomic_write, fsync_path, locked, private_directory,
                    private_read, write_config)

ISSUER = "hardened-issuer.pem"
CREDENTIAL = "hardened-stripe-key"
WEBHOOK_SECRET = "hardened-stripe-webhook-secret"
LIVE_ACCOUNT = "acct_1UUswZAIgl7aedg2"
LIVE_PRODUCT = "vellivex_messenger_hardened_monthly"
LIVE_PRICE = "price_1UibziAIgl7aedg2UAlYnWau"
WEBHOOK_PATH = "/_synapse/client/vellivex/hardened/stripe-events"
BILLING_EVENTS = {
    "checkout.session.completed", "checkout.session.expired", "checkout.session.async_payment_succeeded",
    "checkout.session.async_payment_failed", "invoice.paid", "invoice.payment_failed",
    "customer.subscription.updated", "customer.subscription.deleted",
}
FLAG = "hardened-restore-review"
SUBJECT = re.compile(r"[0-9a-f]{64}\Z")
ID = re.compile(r"[A-Za-z0-9_]{5,180}\Z")


def resource(value, prefix):
    if not isinstance(value, str) or not ID.fullmatch(value) or not value.startswith(prefix):
        raise ValueError("Unexpected provider resource identifier")
    return value


def options(directory):
    config = json.loads(private_read(directory / "homeserver.yaml"))
    entries = [item["config"] for item in config["modules"] if item["module"] == "vellivex_email_auth.EmailCodeModule"]
    if len(entries) != 1:
        raise ValueError("Expected one Messenger email module")
    return config, entries[0]


def private_key(pem):
    key = serialization.load_pem_private_key(pem, None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("Expected the original P-256 issuer")
    return key


def pin(key):
    return base64.b64encode(key.public_key().public_bytes(serialization.Encoding.DER,
                            serialization.PublicFormat.SubjectPublicKeyInfo)).decode("ascii")


def private_pem(key):
    return key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                             serialization.NoEncryption()).decode("ascii")


def publish_once(output, data):
    with tempfile.NamedTemporaryFile(dir=output.parent) as tmp:
        tmp.write(data)
        tmp.flush()
        os.fsync(tmp.fileno())
        os.link(tmp.name, output)
        fsync_path(output.parent, os.O_DIRECTORY)


def issuer(directory, public):
    path = directory / ISSUER
    if not path.exists():
        if public.exists() or options(directory)[1].get("hardened_billing") or (directory / FLAG).exists():
            raise ValueError("Restore the existing issuer using its published public key")
        atomic_write(path, private_pem(ec.generate_private_key(ec.SECP256R1())))
    value = pin(private_key(private_read(path).encode("ascii")))
    if public.exists():
        if public.read_text(encoding="ascii").strip() != value:
            raise ValueError("Published public key differs from this issuer")
    else:
        publish_once(public, (value + "\n").encode("ascii"))


def backup(directory, recipient, output):
    if not re.fullmatch("age1[a-z0-9]{58}", recipient):
        raise ValueError("Supply the owner's age X25519 public recipient")
    original = private_pem(private_key(private_read(directory / ISSUER).encode())).encode("ascii")
    result = subprocess.run(["age", "-r", recipient], input=original, capture_output=True, check=True)
    if not result.stdout.startswith(b"age-encryption.org/v1\n"):
        raise ValueError("Invalid encrypted backup")
    publish_once(output, result.stdout)


def verified_backup(encrypted, identity, public):
    pem = subprocess.run(["age", "-d", "-i", str(identity), str(encrypted)],
                         stdin=subprocess.DEVNULL, capture_output=True, check=True).stdout
    candidate = private_key(pem)
    expected = public.read_text(encoding="ascii").strip()
    if pin(candidate) != expected:
        raise ValueError("Backup differs from the published issuer")
    return candidate


def restore_issuer(directory, encrypted, identity, public):
    candidate = verified_backup(encrypted, identity, public)
    path = directory / ISSUER
    if path.exists():
        if pin(private_key(private_read(path).encode())) != pin(candidate):
            raise ValueError("Existing issuer differs from the backup")
    else:
        atomic_write(path, private_pem(candidate))


def provider(credential, mode):
    from vellivex_stripe_api import Stripe
    key = private_read(credential)
    result = Stripe(key)
    if result.live != (mode == "live"):
        raise ValueError("Restricted key belongs to another mode")
    return result


def verified_price(api, price):
    from vellivex_stripe_api import check_price
    value = api.api("GET", "/v1/prices/" + price)
    check_price(value, price, api.live)
    return value


def verify_checkout_resources(api, account, product, price, portal, endpoint, domain):
    if api.api("GET", "/v1/account").get("id") != account:
        raise ValueError("The restricted key belongs to a different merchant")
    item = verified_price(api, price)
    recurring = item.get("recurring") or {}
    if (item.get("active") is not True or item.get("product") != product or item.get("type") != "recurring"
            or item.get("billing_scheme") != "per_unit" or item.get("transform_quantity") is not None
            or recurring.get("usage_type") != "licensed" or item.get("custom_unit_amount") is not None):
        raise ValueError("Expected the dedicated fixed-price Hardened subscription")
    product_data = api.api("GET", "/v1/products/" + product)
    if product_data.get("id") != product or product_data.get("active") is not True or product_data.get("livemode") is not api.live:
        raise ValueError("The selected Hardened product is unavailable in this merchant and mode")
    config = api.api("GET", "/v1/billing_portal/configurations/" + portal)
    features = config.get("features", {})
    cancel = features.get("subscription_cancel", {})
    if (config.get("id") != portal or config.get("active") is not True or config.get("livemode") is not api.live
            or config.get("is_default") is not False or cancel.get("enabled") is not True
            or cancel.get("mode") != "at_period_end" or features.get("invoice_history", {}).get("enabled") is not True
            or features.get("payment_method_update", {}).get("enabled") is not True
            or features.get("subscription_update", {}).get("enabled") is not False):
        raise ValueError("Dedicated billing portal settings do not match the Hardened plan")
    hook = api.api("GET", "/v1/webhook_endpoints/" + endpoint)
    if (hook.get("id") != endpoint or hook.get("livemode") is not api.live or hook.get("status") != "enabled"
            or hook.get("url") != "https://" + domain + WEBHOOK_PATH or set(hook.get("enabled_events", [])) != BILLING_EVENTS):
        raise ValueError("The signed billing endpoint has the wrong route, mode, status or events")


def configure(directory, price, credential, mode, public, *, account, product, portal, endpoint, webhook, review_key=None):
    resource(account, "acct_")
    resource(price, "price_")
    resource(portal, "bpc_")
    resource(endpoint, "we_")
    if not ID.fullmatch(product):
        raise ValueError("Unexpected product identifier")
    if mode == "live" and (account, product, price) != (LIVE_ACCOUNT, LIVE_PRODUCT, LIVE_PRICE):
        raise ValueError("Use Vellivex's dedicated live account, product and price")
    config, block = options(directory)
    domain = config["server_name"]
    if (mode == "live") != (domain == "messenger.vellivex.com"):
        raise ValueError("Vellivex production and the isolated sandbox must use separate hostnames and state")
    expected = pin(private_key(private_read(directory / ISSUER).encode()))
    if public.read_text(encoding="ascii").strip() != expected:
        raise ValueError("The Android release and issuer public keys differ")
    secret = private_read(webhook)
    if not re.fullmatch(r"whsec_[A-Za-z0-9_=-]{16,255}", secret):
        raise ValueError("Expected a dedicated Stripe endpoint signing secret")
    settings = {"price_id": price, "issuer_key_file": "/data/" + ISSUER,
                "stripe_restricted_key_file": "/data/" + CREDENTIAL,
                "portal_configuration_id": portal, "stripe_webhook_secret_file": "/data/" + WEBHOOK_SECRET}
    existing = block.get("hardened_billing", {})
    if any(key in existing and existing[key] != value for key, value in settings.items()):
        raise ValueError("Existing installation uses different billing settings")
    installed_key = directory / CREDENTIAL
    if installed_key.exists():
        provider(installed_key, mode)
    api = provider(credential, mode)
    review_api = provider(review_key, mode) if review_key else api
    if review_key:
        if api.api("GET", "/v1/account").get("id") != account or verified_price(api, price).get("product") != product:
            raise ValueError("The service key cannot access this merchant and Hardened price")
    verify_checkout_resources(review_api, account, product, price, portal, endpoint, domain)
    for source, destination, contents in ((credential, installed_key, api.key), (webhook, directory / WEBHOOK_SECRET, secret)):
        if source.resolve() != destination.resolve() and (not destination.exists() or private_read(destination) != contents):
            atomic_write(destination, contents)
    if any(existing.get(key) != value for key, value in settings.items()):
        block["hardened_billing"] = {**existing, **settings}
        write_config(directory / "homeserver.yaml", config)


def pages(api, path, **filters):
    seen = set()
    while True:
        page = api.api("GET", path, {**filters, "limit": 100})
        if not isinstance(page.get("data"), list) or type(page.get("has_more")) is not bool:
            raise ValueError("Incomplete provider list")
        yield from page["data"]
        if not page["has_more"]:
            return
        cursor = page["data"][-1]["id"] if page["data"] else None
        if not cursor or cursor in seen:
            raise ValueError("Provider pagination did not advance")
        seen.add(cursor)
        filters["starting_after"] = cursor


def remember_session(result, session, owner, api):
    if (not isinstance(owner, str) or not SUBJECT.fullmatch(owner) or session.get("client_reference_id") != owner
            or session.get("mode") != "subscription" or session.get("livemode") is not api.live
            or type(session.get("created")) is not int or session["created"] <= 0):
        raise ValueError("Missing or inconsistent subscription ownership")
    record = (resource(session["id"], "cs_"), session["created"])
    if result.setdefault(owner, record) != record:
        raise ValueError("Multiple payable records refer to one account; review them at the provider")


def remote_records(api, price):
    result = {}
    # List open sessions first: a purchase completing during the scan is covered by either pass.
    for session in pages(api, "/v1/checkout/sessions", status="open"):
        if session.get("mode") != "subscription":
            continue
        sid = resource(session["id"], "cs_")
        items = list(pages(api, "/v1/checkout/sessions/" + sid + "/line_items"))
        if not any(item["price"]["id"] == price for item in items):
            continue
        if len(items) != 1 or items[0]["quantity"] != 1 or session.get("status") != "open":
            raise ValueError("Unexpected Hardened checkout terms")
        remember_session(result, session, session.get("client_reference_id"), api)
    for sub in pages(api, "/v1/subscriptions", price=price, status="all"):
        if sub["status"] in ("canceled", "incomplete_expired"):
            continue
        items = sub["items"]
        if (sub.get("livemode") is not api.live or items["has_more"] or len(items["data"]) != 1 or
                items["data"][0]["price"]["id"] != price or items["data"][0]["quantity"] != 1):
            raise ValueError("Unexpected Hardened subscription terms")
        sub_id = resource(sub["id"], "sub_")
        sessions = list(pages(api, "/v1/checkout/sessions", subscription=sub_id))
        if (len(sessions) != 1 or sessions[0].get("subscription") != sub_id or sessions[0].get("status") != "complete"
                or not sub["customer"] or sessions[0].get("customer") != sub["customer"]):
            raise ValueError("Could not establish a unique matching Checkout Session")
        remember_session(result, sessions[0], sub.get("metadata", {}).get("vellivex_binding"), api)
    return result



def verify_accounts(stack, directory, records):
    if not records:
        return
    from vellivex_profile_state import verified_profiles
    secret = bytes.fromhex(private_read(directory / "identity-secret"))
    profiles = verified_profiles(directory, secret)
    # Only local opaque Matrix IDs are read. An account missing from the restored snapshot needs review.
    response = stack.compose("exec", "-T", "database", "psql", "-U", "postgres", "-d", "messenger", "-XAt",
                             "-v", "ON_ERROR_STOP=1", "-c", "SELECT name FROM users WHERE deactivated=0",
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    domain = ":" + stack.meta["domain"]
    def binding(user):
        return hmac.digest(secret, b"billing-v1\0" + user.encode("utf-8"), "sha256").hex()
    accounts = {binding(user) for user in response.stdout.decode("utf-8").splitlines()
                if user.startswith("@") and user.endswith(domain)}
    originals = {current: root for root, (_, current, _) in profiles.items()}
    for root, (_, current, _) in profiles.items():
        active = binding("@" + current + domain)
        original = binding("@" + root + domain)
        if original in accounts:
            raise ValueError("A retired billing profile is active on the Matrix server")
        if active in accounts:
            accounts.remove(active)
            accounts.add(original)
    # A pending closure has already deactivated Matrix before asking Stripe to stop billing.
    journal = directory / "email.sqlite"
    with contextlib.closing(sqlite3.connect(journal.as_uri() + "?mode=ro", uri=True)) as db:
        for localpart, state in db.execute("SELECT localpart,state FROM erasure_authorizations "
                                           "WHERE state IN ('complete','pending')"):
            account = binding("@" + originals.get(localpart, localpart) + domain)
            if state == "pending":
                accounts.add(account)
            else:
                accounts.discard(account)
    if records.keys() - accounts:
        raise ValueError("Active payment belongs to a missing or closed account; resolve it with the provider")


def verify_snapshot(directory, api, price, records):
    path = directory / "hardened.sqlite"
    if not path.exists():
        return
    with contextlib.closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as db:
        for owner, sid in db.execute("SELECT owner,session FROM purchases WHERE session IS NOT NULL"):
            sid = resource(sid, "cs_")
            checkout_path = "/v1/checkout/sessions/" + sid
            session = api.api("GET", checkout_path, {"expand[0]": "subscription"})
            if (session.get("id") != sid or session.get("client_reference_id") != owner or
                    session.get("livemode") is not api.live or session.get("mode") != "subscription"):
                raise ValueError("Restored billing row has different provider ownership")
            items = list(pages(api, checkout_path + "/line_items"))
            if len(items) != 1 or items[0]["price"]["id"] != price or items[0]["quantity"] != 1:
                raise ValueError("Restored billing row uses a different price")
            sub = session.get("subscription")
            if (session["status"] == "open" or sub and sub["status"] not in ("canceled", "incomplete_expired")):
                if records.get(owner, (None,))[0] != sid:
                    raise ValueError("Restored billing row conflicts with the provider inventory")

def verify_free_install(directory):
    if options(directory)[1].get("hardened_billing") or (directory / CREDENTIAL).exists() or (directory / WEBHOOK_SECRET).exists():
        raise ValueError("An installed billing configuration requires reconciliation by price")
    dbpath = directory / "hardened.sqlite"
    if dbpath.exists():
        with contextlib.closing(sqlite3.connect(dbpath.as_uri() + "?mode=ro", uri=True)) as db:
            if db.execute("SELECT 1 FROM purchases LIMIT 1").fetchone():
                raise ValueError("Historical billing references require reconciliation by price")


def verify_empty(directory, api):
    verify_free_install(directory)
    for sub in pages(api, "/v1/subscriptions", status="all"):
        if sub.get("metadata", {}).get("vellivex_binding"):
            raise ValueError("The provider has a Messenger billing history; reconcile by price")
    for session in pages(api, "/v1/checkout/sessions", status="open"):
        if session.get("mode") == "subscription" and SUBJECT.fullmatch(session.get("client_reference_id") or ""):
            raise ValueError("Open Messenger Checkout Sessions require reconciliation by price")


def apply_records(directory, records):
    if records:
        path = directory / "hardened.sqlite"
        with contextlib.closing(sqlite3.connect(path)) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS purchases "
                       "(owner TEXT PRIMARY KEY, nonce TEXT NOT NULL, created INTEGER NOT NULL, session TEXT)")
            for owner, (sid, created) in records.items():
                db.execute("INSERT INTO purchases VALUES (?, ?, ?, ?) ON CONFLICT(owner) DO UPDATE "
                           "SET session=excluded.session, created=excluded.created, nonce=excluded.nonce "
                           "WHERE purchases.session IS NOT excluded.session",
                           (owner, secrets.token_hex(24), created, sid))
        fsync_path(path)
    (directory / FLAG).unlink()
    fsync_path(directory, os.O_DIRECTORY)


def review(stack, directory, args):
    if not (directory / FLAG).is_file():
        raise ValueError("No outstanding restore review")
    if args.apply and stack.service_states("synapse") - STOPPED_STATES:
        raise ValueError("Stop Synapse before applying the reconciliation")
    if args.action == "reconcile-never-enabled":
        if not args.confirm_never_enabled:
            raise ValueError("Confirm this installation never offered paid checkout in any account")
        verify_free_install(directory)
        evidence = args.deployment_evidence.read_bytes()
        if not evidence or len(evidence) > 512 * 1024:
            raise ValueError("Supply the operator's dated deployment evidence")
        if args.apply:
            atomic_write(directory / "hardened-never-enabled-review",
                         "Owner verified no billing was ever enabled. Evidence SHA-256 "
                         + hashlib.sha256(evidence).hexdigest() + "\n")
        records = {}
    elif args.action == "reconcile-empty":
        if args.mode != "live" or not args.confirm_only_billing_account:
            raise ValueError("Identify the sole live Stripe account used for this installation")
        records = {}
        verify_empty(directory, provider(args.restricted_key_file, args.mode))
    else:
        existing = options(directory)[1].get("hardened_billing", {})
        price = resource(args.price_id or existing.get("price_id"), "price_")
        if existing and price != existing["price_id"]:
            raise ValueError("Selected price differs from the installed billing configuration")
        api = provider(args.restricted_key_file or directory / CREDENTIAL, args.mode)
        verified_price(api, price)
        records = remote_records(api, price)
        verify_snapshot(directory, api, price, records)
        verify_accounts(stack, directory, records)
    if args.apply:
        apply_records(directory, records)
    description = ("Operator recorded a never-enabled installation." if args.action == "reconcile-never-enabled"
                   else f"Provider review verified {len(records)} payable account reference(s).")
    print(description, "Restore hold cleared." if args.apply else "Dry run completed.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state-dir", type=Path)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("issuer").add_argument("--public-output", type=Path, required=True)
    save = commands.add_parser("backup-issuer")
    save.add_argument("--recipient", required=True)
    save.add_argument("--output", type=Path, required=True)
    for action in ("restore-issuer", "verify-backup"):
        cmd = commands.add_parser(action)
        for opt in ("backup", "identity", "public-key"):
            cmd.add_argument("--" + opt, type=Path, required=True)
    free = commands.add_parser("reconcile-never-enabled")
    free.add_argument("--deployment-evidence", type=Path, required=True)
    free.add_argument("--confirm-never-enabled", action="store_true")
    free.add_argument("--apply", action="store_true")
    for action in ("configure", "reconcile", "reconcile-empty"):
        cmd = commands.add_parser(action)
        cmd.add_argument("--mode", choices=("test", "live"), default="live" if action == "reconcile-empty" else "test")
        cmd.add_argument("--restricted-key-file", type=Path, required=action != "reconcile")
        if action != "reconcile-empty":
            cmd.add_argument("--price-id", required=action == "configure")
        if action == "configure":
            cmd.add_argument("--public-key", type=Path, required=True)
            cmd.add_argument("--account-id", required=True)
            cmd.add_argument("--product-id", required=True)
            cmd.add_argument("--portal-configuration-id", required=True)
            cmd.add_argument("--webhook-endpoint-id", required=True)
            cmd.add_argument("--webhook-secret-file", type=Path, required=True)
            cmd.add_argument("--review-key-file", type=Path)
        else:
            cmd.add_argument("--apply", action="store_true")
        if action == "reconcile-empty":
            cmd.add_argument("--confirm-only-billing-account", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    if args.action == "verify-backup":
        verified_backup(args.backup, args.identity, args.public_key)
        print("Encrypted backup verified against the public issuer.")
        return
    if not args.state_dir:
        parser.error("--state-dir is required for deployment operations")
    state = args.state_dir.absolute()
    stack = Stack(state)
    directory = state / "synapse"
    with locked(state):
        private_directory(directory)
        match args.action:
            case "issuer":
                issuer(directory, args.public_output)
            case "backup-issuer":
                backup(directory, args.recipient, args.output)
            case "restore-issuer":
                restore_issuer(directory, args.backup, args.identity, args.public_key)
            case "configure":
                configure(directory, args.price_id, args.restricted_key_file, args.mode, args.public_key,
                          account=args.account_id, product=args.product_id, portal=args.portal_configuration_id,
                          endpoint=args.webhook_endpoint_id, webhook=args.webhook_secret_file, review_key=args.review_key_file)
            case _:
                review(stack, directory, args)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, RuntimeError, OSError, KeyError, TypeError, sqlite3.Error, subprocess.SubprocessError) as error:
        # Never print provider payloads, identifiers, key material or private directory contents.
        print("Billing operation stopped. " + (str(error) if type(error) in (ValueError, RuntimeError)
                                               else "Check the supplied files, permissions, tools and provider access."),
              file=sys.stderr)
        sys.exit(1)
