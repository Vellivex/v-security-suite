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
