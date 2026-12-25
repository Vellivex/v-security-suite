# Monitor the Vellivex key log

Use a Linux machine and account you control independently of the messaging service. The monitor reads the whole public log over HTTPS. It checks the operator signature, recomputes the Merkle tree and checks the previously saved prefix. It signs a local receipt after each successful check. It sends no receipt, Matrix credentials, contact ID or key lookup to Vellivex. The service can still see your IP address and request time.

## Set up once

Start in a trusted Android release checkout at the repository root. Use Python 3.10 or newer with the maintained `cryptography` package, Bash and curl. Verify the operator public key in that release through a separate trusted channel. Stop if it is blank, differs from your trusted copy or changes unexpectedly. Never use the sample keys from the tests.

```bash
set -eu
umask 077
state="$HOME/.vellivex-key-monitor"
source_file=apps/messenger/android/app/src/main/java/com/vellivex/messenger/MessengerSealedRoute.kt
pin=$(sed -n 's/^internal const val DIRECTORY_PIN[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$source_file")
case "$pin" in messenger.vellivex.com/keys/v1+*) printf '%s\n' "$pin" ;; *) exit 1 ;; esac
```

After checking the displayed key, run the following in the same shell. Give the monitor a unique name under your own domain. The last command prints the monitor's public verification key.

```bash
read -r -p 'Monitor name (your domain followed by /vellivex): ' name
mkdir -m 700 "$state"
python3 -B apps/messenger/server/vellivex_witness.py init-monitor "$state" \
  --operator "$pin" --name "$name"
```

## Check the log

Run from the same checkout and operating system account. Repeat periodically, for example once an hour. The POST below is a read-only request with an empty JSON object.

```bash
set -eu
umask 077
state="$HOME/.vellivex-key-monitor"
sample=$(mktemp -d "$state/check.XXXXXXXX")
curl --disable --proto '=https' --fail --silent --show-error --max-time 20 \
  --max-filesize 131072 --header 'Content-Type: application/json' --data-binary '{}' \
  https://messenger.vellivex.com/_synapse/client/vellivex/transparency/v1/log \
  --output "$sample/log.json"
python3 -B apps/messenger/server/vellivex_witness.py observe "$state" \
  < "$sample/log.json" > "$sample/receipt"
python3 - "$sample/log.json" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as fp:
    name, size, root = json.load(fp)["checkpoint"].split("\n")[:3]
print("Accepted", name, "entries", size, "root", root)
PY
```

Compare the entry count and root with another independent reader or a phone's **Sealed texts** key log. At the same count the roots must match. Different counts may reflect a recent change. Check again and compare at the same count.

On failure, keep the last good state and the failed sample. Check connectivity, the local clock and the pinned operator key. Never reset or roll back the monitor to clear an alert. Protect `monitor/witness.key` and `monitor/monitor.db` together. Successful `check.*` samples can be archived or removed according to your retention policy. The samples contain public, linkable account commitments.

A single monitor only checks the history it receives. It cannot establish account ownership, identify a frozen first view or guarantee that every other reader received that history. Local receipts do not enable independent witness enforcement in the app.

## Verify a published witness signature without a signing key

Use this check when a separate operator has agreed to witness the log and you have authenticated their public key independently. It checks the signatures served to readers. A receipt kept only by the witness cannot satisfy it. A service publishing only the operator signature will fail this check.

On a computer you control, use the verified operator key `$pin` from the first setup block above. Initialise an empty private directory once. This step creates no signing key and contacts no service.

```bash
set -euo pipefail
umask 077
watch_dir="$HOME/.vellivex-public-watch"
read -r -p 'Verified witness public key: ' witness_pin
mkdir -m 700 "$watch_dir"
python3 -B apps/messenger/server/vellivex_witness.py init-watch "$watch_dir" \
  --operator "$pin" --witness-key "$witness_pin"
```

Use the same directory for every check. The following request reads the public log without account credentials or a saved copy of the account commitments. The network edge can see the requesting address and time.

```bash
set -euo pipefail
watch_dir="$HOME/.vellivex-public-watch"
curl --disable --proto '=https' --fail --silent --show-error --max-time 20 \
  --max-filesize 131072 --header 'Content-Type: application/json' --data-binary '{}' \
  https://messenger.vellivex.com/_synapse/client/vellivex/transparency/v1/log |
  python3 -B apps/messenger/server/vellivex_witness.py check-published "$watch_dir"
```

Success prints the log size and witness timestamp. The checker remembers the public pins, last signed checkpoint and check time in `watch.db`. It requires a nonempty log, a valid history from the previous checkpoint and a signature at most 24 hours old and no more than five minutes ahead. It rejects a decreasing witness timestamp or local clock. On failure, keep the database, investigate the clock, connectivity and witness status, and hold any release that depends on this check. An append may briefly precede its new witness signature.

The first check establishes a local baseline. Repeated checks cannot prove that all readers saw the same view or that the two key holders operate independently. A fresh signature can still cover an unchanged tree. Keep comparing receipts across independent readers. This tool cannot enrol a witness or enable enforcement on a phone.

## Compare a separate operator’s receipt

A monitor can cross-check its view against a second operator who controls their own computer, network and key. Confirm the second operator’s public key over a trusted channel separate from Vellivex. A different key by itself cannot establish that the operator is independent.

Request only the single signed line in that monitor’s `receipt` file. Never request their private key, database or a list of account commitments. Save the line in `$sample/peer-receipt`. After fetching your own sample as above, check it without creating a monitor or needing either private key.

```bash
read -r -p 'Trusted external monitor public key: ' peer_pin
python3 -B apps/messenger/server/vellivex_witness.py verify-peer \
  --operator "$pin" --peer-key "$peer_pin" --peer-receipt "$sample/peer-receipt" \
  < "$sample/log.json"
```

This command makes no network calls. It prints the entry count and receipt time in Unix seconds only on success. It checks a single snapshot. It fails on an empty log, an invalid signature, a receipt for a different snapshot, a receipt more than 24 hours old or a clock more than five minutes ahead. A mismatch may reflect an ordinary append between two checks. Recheck both views at the same size and keep the original evidence.

### Require agreement on every observation

For a new, separate monitor, pin the external key during initialisation. Keep your previous monitor running and compare the current sample against that history before relying on any new monitor. Use a distinct name for this monitor. The existing peer should continue signing its own observations independently.

```bash
paired="$HOME/.vellivex-paired-monitor"
mkdir -m 700 "$paired"
read -r -p 'New monitor name: ' paired_name
python3 -B apps/messenger/server/vellivex_witness.py init-monitor "$paired" \
  --operator "$pin" --name "$paired_name" --peer-key "$peer_pin"
python3 -B apps/messenger/server/vellivex_witness.py observe "$paired" \
  --peer-receipt "$sample/peer-receipt" < "$sample/log.json" > "$sample/paired-receipt"
```

Subsequent observations require a separate receipt matching the pinned peer. The monitor checks both the previous history and the peer receipt time before committing. A failure leaves the last accepted view in place. Do not switch to an unpaired monitor after a failure.

The second signature confirms only that the two monitors observed the same log snapshot within the accepted time window. The log covers participating accounts. Neither monitor authenticates the person behind an account or activates witness enforcement on any phone.
