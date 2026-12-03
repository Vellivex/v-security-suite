# Existing-host call relay pilot

The Android calling preference allows an authenticated user to use a Vellivex media relay when a direct connection fails. Both flows use WebRTC media encryption. The relay receives client IPs and encrypted traffic. It uses neither a call database nor persistent coturn logs. Review the existing host, DNS and VPC logging settings independently.

## Approval and preflight

Obtain approval to publish the existing Stockholm instance IPv4 in a **DNS-only A** record for `turn.vellivex.com`. This reveals the Messenger origin address. The existing Cloudflare HTTP tunnel continues to serve the Matrix API. The relay needs direct UDP and TCP. Verify that the current security group is dedicated to this instance before changing it.

| IPv4 inbound rule | Purpose |
| --- | --- |
| UDP 3478 | Primary call setup |
| TCP 3478 | Call setup on networks that restrict UDP |
| UDP 49160–49191 | Relayed media allocations |
| TCP 5349, optional | TURN over TLS with an existing valid certificate for the relay hostname |

Mobile testers can change public addresses. Restrict sources to known tester IPv4 ranges where feasible, or obtain explicit approval for IPv4 internet sources. Record the exact new security-group rule IDs and DNS record ID. Keep the host's TCP 80/443, SSH, existing HTTPS tunnel and database unchanged. This pilot supports IPv4. Corporate networks requiring TLS on 443 remain a separate field case.

Verify the existing instance and IPv4, direct Internet gateway, absence of paid intermediary hops, instance CPU-credit terms, and available CPU/memory. Confirm in AWS Billing that the account is on the **Free plan** and the approval deadline falls within its remaining term. Before activation choose one of the two checks in step 5. Both reserve headroom for other workloads and use the same nonrenewable byte cap. The Free plan closes if its credits are exhausted. Stop the pilot before switching the account to a paid plan. See [AWS Free plan terms](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/free-tier-plans.html).

Inspect the host's existing IPv4 forwarding, Docker `DOCKER-USER` chain, interface, address, routes, port bindings, firewall/NAT policy, existing host logs, systemd `NetworkNamespacePath` and `LoadCredential` support. The host installer refuses address/subnet/port conflicts. Check the security group and existing NAT for conflicting rules as well. Reserve sufficient space for the existing Messenger operator's verified encrypted backup and complete its restore verification before the approved brief Synapse restart.

## Stage the host

Use the reviewed release on the existing host. The root commands below run only root-owned reviewed copies of `turn_budget.py` and `turn_network.py` installed in `/usr/local/lib/vellivex-turn/`. Use the running deployment’s original `manage.py` and Compose files for the unprivileged owner’s discovery operation. When running the separate four-file operator archive, set `PYTHONPATH=/opt/vellivex/v-security-suite/apps/messenger/server/deploy` and replace `apps/messenger/server/deploy/turn_stage.py` below with the absolute extracted script path. Populate the shell variables below from the verified deployment. Keep keys in mode-0600 files.

1. On an Ubuntu host, mask the distribution's generic `coturn.service` **before** installing coturn, iproute2, nftables and iptables. Keep it masked through reboot (`sudo systemctl mask coturn.service` on a previously unused service). If another service already owns coturn or those ports, stop here. Only the isolated pilot unit should bind a listener.
2. As the existing Messenger deployment owner, create a fresh private stage outside the project. For optional TLS, supply both `--tls-cert` and `--tls-key` with existing absolute certificate/key paths and add `--tls` to network setup. Enable port 5349 only for that configuration.

       python3 apps/messenger/server/deploy/turn_stage.py stage \
         --stage-dir "$turn_stage" --public-ip "$existing_public_ipv4"

3. Install `turn.conf` at `/etc/vellivex-turn-pilot/turn.conf` with a mode-0700 root-owned parent and mode 0600 file, and the matching `vellivex-turn-pilot.service` in `/etc/systemd/system/` with mode 0644. The service uses systemd credentials, a dynamic unprivileged user and fixed CPU, memory and concurrency limits. The reviewed file can be inspected privately for integrity. Never print the config, shared secret, Matrix access token or issued TURN password. Reload systemd, leaving the service stopped.
4. Establish the network. This creates a private namespace, a veth, dedicated NAT and marked Docker forwarding rules. The firewall inside the namespace initially denies all off-namespace traffic. It blocks private networks, reserved IPs, multicast and the EC2 metadata range.

       sudo python3 /usr/local/lib/vellivex-turn/turn_network.py up \
         --uplink "$existing_uplink" --private "$existing_private_ipv4" --public "$existing_public_ipv4"

5. Record the one-time maximum for the current UTC month. The example ceiling is **1 GiB aggregate**, counting ingress and egress together. An existing month's journal cannot be overwritten. The deadline must include an explicit time zone. For a pilot using the measured shared free transfer allowance, reserve twice the pilot ceiling after deducting the other workloads' expected bytes.

       sudo python3 /usr/local/lib/vellivex-turn/turn_budget.py approve \
         --month "$verified_utc_month" --ceiling-bytes 1073741824 \
         --verified-free-bytes "$verified_remaining_transfer_bytes" \
         --other-use-reserve-bytes "$reserved_other_transfer_bytes" \
         --free-plan-until "$verified_free_plan_deadline"

   When AWS Billing confirms the no-charge Free plan and shows the remaining credit balance, the following alternative works without an account-wide free-transfer usage figure. Check the official [Stockholm AWS Data Transfer Price List](https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AWSDataTransfer/current/eu-north-1/index.json) for `EUN1-DataTransfer-Out-Bytes`, direct outbound to `External`. Take the highest on-demand USD/GB tier and round up to whole cents. At $0.09/GB the operator reserves 20 cents for 1 GiB. This uses twice the IP-byte ceiling at decimal GB pricing even if all shared free transfer has been spent. Enter the current credit balance and reserve in whole US cents. The additional credit headroom covers this pilot's metered internet transfer. Other instances and workloads use their own share of the balance.

       sudo python3 /usr/local/lib/vellivex-turn/turn_budget.py approve-free-plan \
         --month "$verified_utc_month" --ceiling-bytes 1073741824 --verified-account-plan free \
         --available-credit-cents "$available_credit_cents" --other-use-reserve-cents "$other_workload_credit_cents" \
         --maximum-usd-cents-per-gb "$verified_regional_rate_cents" --free-plan-until "$verified_free_plan_deadline"

6. Apply the approved DNS record and limited inbound rules, then start the isolated service (`sudo systemctl daemon-reload` and `sudo systemctl start vellivex-turn-pilot.service`). It has no automatic restart or boot activation. Use `systemctl is-active` to check its process. Ensure systemd did not activate the distribution coturn service.
7. As the deployment owner, publish the authenticated discovery settings and reload Synapse on the existing compose project. This uses its deployment lock and refuses to replace an unrelated TURN configuration. The only new settings are TURN URLs, a private file-backed secret, 1-hour credentials and disabled guest issuance.

       python3 apps/messenger/server/deploy/turn_stage.py publish-discovery \
         --stage-dir "$turn_stage" --state-dir /srv/vellivex-messenger --reload-synapse

8. Issue only the bytes needed for a test window. This example grants **64 MiB for up to 30 minutes**. Its time limit also respects UTC month end and the original free-plan deadline. Check system UTC time first. For an approved phone-test window spanning several days, specify the full test duration up to 31 days and its approved byte grant once. The kernel still expires it at the earlier UTC month end or verified free-plan deadline.

       sudo python3 /usr/local/lib/vellivex-turn/turn_budget.py grant --bytes 67108864 --seconds 1800

A grant is debited in full and synchronously committed on disk *before* the kernel can pass any traffic. Replacing or closing a partially used grant forfeits the rest. Grant expiry and exhaustion are enforced by the kernel. A reboot destroys live network grants. The protected journal in `/var/lib/vellivex-turn-budget` must persist on the original volume. Keep it across upgrades and do not restore an older copy. If journal integrity is in doubt, leave the relay closed for the remainder of that month. No component renews, resets or tops up a grant. The operator must check current account-wide headroom again before each one.

## Verification and closure

Check the existing homeserver health endpoint and the original account, messaging and direct-call functions. Verify the standard Matrix `/_matrix/client/v3/voip/turnServer` rejects a request without an access token and returns the expected host with a short TTL for a synthetic signed-in test user. Handle the response privately. In the Android phone test, enable **Help connect across networks** on both devices and try Wi-Fi to mobile data. Confirm two-way audio and video. Use WebRTC candidate statistics in synthetic QA to establish actual relay use, as an ordinary call may succeed directly.

The following checks are repeatable on an isolated Ubuntu test runner with iproute2, nftables and iptables:

    python3 -m unittest discover -s apps/messenger/server/tests -p test_turn_budget.py -v
    sudo python3 apps/messenger/server/tests/test_turn_budget_netns.py

For emergency closure run the first command immediately. Remove the specific new AWS ingress rules by recorded rule ID, then stop the dedicated service. Withdraw Matrix discovery and reload the existing Synapse project as its owner. Remove the bounded namespace/network rules, then remove the new DNS record after matching its ID, hostname and target. Leave the unrelated Messenger services running.

    sudo python3 /usr/local/lib/vellivex-turn/turn_budget.py close
    sudo systemctl stop vellivex-turn-pilot.service
    python3 apps/messenger/server/deploy/turn_stage.py withdraw-discovery \
      --stage-dir "$turn_stage" --state-dir /srv/vellivex-messenger --reload-synapse
    sudo python3 /usr/local/lib/vellivex-turn/turn_network.py down

Keep the independent billing journal. Dispose of the private staging key and root TURN configuration through the operator's normal secret-retirement procedure after the final withdrawal. A restored or rebuilt relay requires a new verified configuration. A restored historic journal is never evidence of unused capacity.
