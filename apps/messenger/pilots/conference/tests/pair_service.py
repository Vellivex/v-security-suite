"""Generate local Olm test pairs. Each input makes one encrypted, authenticated round trip."""
import json
import sys
import olm
from itertools import combinations

devices = [olm.Account() for _ in range(21)]
sessions = {}
for i, j in combinations(range(len(devices)), 2):
    source, destination = devices[i], devices[j]
    destination.generate_one_time_keys(1)
    otk = next(iter(destination.one_time_keys["curve25519"].values()))
    destination.mark_keys_as_published()
    outgoing = olm.OutboundSession(source, destination.identity_keys['curve25519'], otk)
    start = outgoing.encrypt('start')
    incoming = olm.InboundSession(destination, start, source.identity_keys['curve25519'])
    assert incoming.decrypt(start) == 'start'
    destination.remove_one_time_keys(incoming)
    assert outgoing.decrypt(incoming.encrypt('ready')) == 'ready'
    sessions[i, j] = outgoing
    sessions[j, i] = incoming
assert len(sessions) == 420
print("ready", flush=True)
for line in sys.stdin:
    row = json.loads(line)
    i, j = row[0], row[1]
    assert i != j and i in range(21) and j in range(21)
    outgoing = sessions[i, j].encrypt(line)
    recovered = sessions[j, i].decrypt(outgoing)
    assert recovered == line and row[3] not in outgoing.ciphertext
    sys.stdout.write(recovered)
    sys.stdout.flush()
