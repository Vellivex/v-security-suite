# Optional monthly call budgets for Stockholm

This is a separate, opt-in deployment for the existing pinned Stockholm host. Staging, installing files and reserving months leave the network closed. The controller never creates cloud resources, changes ingress or DNS, buys capacity, starts a media server, or queries billing. It requires prior verification of a no-charge Free plan. A human operator remains responsible for the account, other workloads and the remaining credit balance.

## Existing trial deployments

Keep the December and January reservations, counters, closures and deployment-specific retirement controls intact. The first eligible UTC month is February 2027. A one-use deployment may remove its namespaces, sockets or proxy overlay on retirement. These units cannot reverse that retirement. Use a separately reviewed transition or a clean, closed deployment with the layouts below. Never run two issuers for the same namespace or count a legacy grant as unused. The controller expects the exact two stock gates and receipts. An empty enabled set and a functioning service in the original namespace are required before a new grant.

## Prepare a closed deployment

1. Confirm the existing IPv4 association, direct networking, CPU and memory headroom, current no-charge terms and reserve for other workloads. Verify a recoverable backup, a quiet maintenance window and the existing private socket ownership. Use the [TURN deployment](TURN-PILOT.md) and [conference isolation procedure](../../pilots/conference/README.md#stockholm-trial-staging) for their service and network layouts only. Keep the existing pinned hostname, relay TCP/UDP 3478 and UDP 49160–49191, and conference UDP 7882. Do not add a second host, TLS listener, DNS record, paid intermediary or new cloud rule.
2. Use root-owned reviewed copies of `call_months.py`, `conference_gate.py`, `turn_budget.py` and `turn_stage.py` in `/usr/local/lib/vellivex-calls/`. Retain the original private root-owned journals at `/var/lib/vellivex-turn-budget` and `/var/lib/vellivex-conference-budget`, mode 0700. Create the directories only for a genuinely new installation. A missing journal on an established host is a reason to stop. Keep both on the original persistent volume.
3. To prepare private candidates offline, use `turn_stage.py stage --stockholm-monthly` and `stage_conference.py --monthly` with the usual private paths and verified host arguments. Preserve existing secrets, membership checks and the one-room, twenty-participant limit. The conference candidate is for a clean stack. Never overwrite an existing private-invitation configuration with a staging fragment. Verify the installed versions and private socket mounts independently.
4. Reserve only fully covered UTC months. Enter current verified figures, including a positive reserve for other use and a conservative maximum direct regional transfer rate in whole US cents per decimal GB. The controller reserves twice the combined ceilings across all approved months and rounds the total up to a whole cent. The example ends in April and requires the verified Free plan deadline to cover the entire month. Use a shorter interval or smaller limits when necessary.

```sh
sudo /usr/bin/python3 -B -E -s /usr/local/lib/vellivex-calls/call_months.py approve \
  --public "$approved_ipv4" --first 2027-02 --last 2027-04 \
  --relay-bytes 1073741824 --conference-bytes 402653184 \
  --verified-account-plan free --free-plan-until "$verified_free_plan_deadline" \
  --available-credit-cents "$available_credit_cents" \
  --other-use-reserve-cents "$other_workload_credit_cents" \
  --maximum-usd-cents-per-gb "$verified_regional_rate_cents"
```

Use an ISO 8601 deadline including its time zone. The software accepts at most twelve months per approval. It cannot confirm that a credit balance is still available. Stop early if the approved conditions change, credits run low, an account upgrade is planned or the monitoring evidence is lost. Monthly renewals end at the last approved month. Each subsequent period requires a fresh check and explicit approval after the previous period has ended.

## Activate after verification

During an approved month use the reviewed `turn_network.py up` and `conference_network.py up --monthly` operations only if the closed networks need creation. The latter requires the reviewed monthly controller and its imports in the same deployment directory. Confirm root-only network receipts under `/run`, the existing drop policies, no old active grant or competing issuer, service namespace membership, synchronized UTC and working kernel time expressions. Verify the isolated TURN and SFU services and both socket bridges. Keep operating controls for the broader host and external traffic.

Review both unit templates and install them under `/etc/systemd/system/` without the final `.txt` extension. Reload systemd before first use. The optional timer checks at boot and hourly when explicitly enabled. A manual `issue relay`, `issue conference` or `issue both` spends the corresponding full monthly grant. Run only for an approved activation.

```sh
sudo install -m 0644 deploy/vellivex-call-months.service.txt /etc/systemd/system/vellivex-call-months.service
sudo install -m 0644 deploy/vellivex-call-months.timer.txt /etc/systemd/system/vellivex-call-months.timer
sudo systemctl daemon-reload
sudo systemctl start vellivex-call-months.service
sudo systemctl enable --now vellivex-call-months.timer
```

For a clean stack, publish pinned authenticated TURN discovery as the deployment owner only after validating the active gate. Use the original private stage, `--stockholm-ip "$approved_ipv4"` and `--approved-month "$verified_utc_month"` with the existing publish procedure. Discovery alone cannot pass traffic. Check anonymous rejection, authenticated setup, media from separate networks and a healthy original stack. Check the installed client separately for date restrictions.

A normal worker or media-process restart retains the existing counters. The two mirrored month journals debit each service once before its kernel write. A lost response, crash after debit, early closure, destroyed namespace or reboot forfeits the unused portion until the next approved UTC month. No grant carries forward. Partial or inconsistent writes stop issuance. Never restore either journal from a snapshot or delete spent records. The controller cannot detect a rollback of both complete copies on the same volume. If the volume or clock is untrusted, keep the service closed.

Each service has one combined ingress and egress quota. TURN counts traffic at its namespace edge. The SFU also counts TCP loopback signalling and control. Absolute UTC checks and a relative kernel timeout stop traffic by 23:50 UTC on the final day, even if the worker is unavailable. A closed or exhausted service may still appear in discovery. External tunnel overhead, the rest of Matrix, unmatched traffic and other workloads need separate monitoring. The separate Synapse module revision reduces clean idle SFU polling to once every five minutes, rechecks rooms before admission and continues the four-second checks for active calls.

## Stop and verify

First disable the timer and stop an in-flight worker, then run both emergency closures. Stopping the timer alone leaves any current kernel grants in place.

```sh
sudo systemctl disable --now vellivex-call-months.timer
sudo systemctl stop vellivex-call-months.service
sudo /usr/bin/python3 -B -E -s /usr/local/lib/vellivex-calls/turn_budget.py close
sudo /usr/bin/python3 -B -E -s /usr/local/lib/vellivex-calls/conference_gate.py close
```

Verify both gates, withdraw affected discovery and proxy routes, and use the reviewed service withdrawal procedures. Keep all reservations. A premature close never authorizes another grant.

Run the offline tests from `apps/messenger/server` with the pinned Synapse environment. The two packet checks require a disposable privileged Linux test runner with nftables and iproute2. They create isolated namespaces with no external routes.

```sh
PYTHONPATH=.:tests python3 -B -m unittest test_call_months test_turn_budget test_conference_stage test_group_calls_conference test_group_calls_private
units=$(mktemp -d)
for ext in timer service; do
  cp "deploy/vellivex-call-months.$ext.txt" "$units/vellivex-call-months.$ext"
done
systemd-analyze verify "$units/vellivex-call-months.service" "$units/vellivex-call-months.timer"
rm -- "$units/vellivex-call-months.service" "$units/vellivex-call-months.timer"
rmdir "$units"
sudo python3 -B tests/test_turn_budget_netns.py
sudo python3 -B tests/test_conference_netns.py
```
