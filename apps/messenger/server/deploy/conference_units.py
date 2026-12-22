# SPDX-License-Identifier: GPL-3.0-or-later
"""Render units without installing them. Caddy and Synapse each mount only their own directory."""

HARDENING = """NetworkNamespacePath=/run/netns/vx-sfu
DynamicUser=yes
NoNewPrivileges=yes
CapabilityBoundingSet=
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
RestrictAddressFamilies=AF_INET AF_UNIX AF_NETLINK
UMask=0077
Restart=no
StandardOutput=null
StandardError=null
"""


def render(uid):
    if type(uid) is not int or not 0 < uid < 2**31:
        raise ValueError("A non-root Synapse service UID is required.")
    units = {"vellivex-sfu.service": """[Unit]
Description=Isolated Vellivex conference service
ConditionPathExists=/run/netns/vx-sfu
[Service]
""" + HARDENING + """LoadCredential=livekit.yaml:/etc/vellivex-sfu/livekit.yaml
LoadCredential=conference-livekit-keys:/etc/vellivex-sfu/conference-livekit-keys
BindReadOnlyPaths=%d/conference-livekit-keys:/run/secrets/conference-livekit-keys
ExecStart=/usr/local/lib/vellivex-sfu/livekit-server --config %d/livekit.yaml
MemoryMax=512M
CPUQuota=100%
TasksMax=128
"""}
    for route, user in (("control", uid), ("signal", 0)):
        name = "vellivex-sfu-" + route
        units[name + ".socket"] = f"""[Unit]
BindsTo=vellivex-sfu.service
After=vellivex-sfu.service
[Socket]
ListenStream=/run/vellivex-sfu/{route}/{route}.sock
SocketUser={user}
SocketMode=0600
DirectoryMode=0711
RemoveOnStop=yes
"""
        units[name + ".service"] = """[Unit]
BindsTo=vellivex-sfu.service
After=vellivex-sfu.service
[Service]
""" + HARDENING + """ExecStart=/lib/systemd/systemd-socket-proxyd 127.0.0.1:7880
MemoryMax=32M
TasksMax=16
"""
    return units
