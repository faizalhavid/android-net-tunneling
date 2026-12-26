#!/usr/bin/env bash
set -euo pipefail

TUN_DEV="${TUN_DEV:-tun0}"
PROXY_PORT="${PROXY_PORT:-1080}"
ROUTE_TABLE="${ROUTE_TABLE:-100}"
RULE_PREF="${RULE_PREF:-10000}"

if [[ "${EUID}" -ne 0 ]]; then
    echo "Error: run with sudo." >&2
    exit 1
fi

pkill -f hev-socks5-tunnel 2>/dev/null || true
ip rule del pref "${RULE_PREF}" table "${ROUTE_TABLE}" 2>/dev/null || true
ip route flush table "${ROUTE_TABLE}" 2>/dev/null || true

for net in 127.0.0.0/8 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16; do
    ip rule del to "${net}" lookup main pref "$((RULE_PREF - 10))" 2>/dev/null || true
done

ip link delete "${TUN_DEV}" 2>/dev/null || true

if [[ -n "${SUDO_USER:-}" ]]; then
    su - "${SUDO_USER}" -c "adb forward --remove tcp:${PROXY_PORT}" 2>/dev/null || true
else
    adb forward --remove "tcp:${PROXY_PORT}" 2>/dev/null || true
fi

echo "NetTunnel Linux cleanup complete."
