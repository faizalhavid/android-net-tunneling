#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONFIG_FILE="${CONFIG_FILE:-${SCRIPT_DIR}/config/hev-socks5-tunnel.yml}"
TUN_DEV="${TUN_DEV:-tun0}"
TUN_IP="${TUN_IP:-198.18.0.1}"
TUN_GW="${TUN_GW:-198.18.0.2}"
PROXY_PORT="${PROXY_PORT:-1080}"
ROUTE_TABLE="${ROUTE_TABLE:-100}"
RULE_PREF="${RULE_PREF:-10000}"

HEV_BIN="${HEV_BIN:-$(command -v hev-socks5-tunnel || true)}"
HEV_PID=""
WATCHDOG_PID=""
SHARE_MODE=0
NO_IPV6_LEAK=0

for arg in "$@"; do
    case "${arg}" in
        --share) SHARE_MODE=1 ;;
        --no-ipv6-leak) NO_IPV6_LEAK=1 ;;
        -h|--help)
            echo "Usage: sudo $0 [--share] [--no-ipv6-leak]"
            echo "  --share         Enable IP forwarding, NAT, and TCP MSS clamping for hotspot clients."
            echo "  --no-ipv6-leak  Block external IPv6 while tun0 is active so traffic stays in tunnel."
            exit 0
            ;;
        *)
            echo "Unknown option: ${arg}" >&2
            exit 1
            ;;
    esac
done

if [[ "${EUID}" -ne 0 ]]; then
    echo "Error: run with sudo so tun0 and ip policy routes can be configured." >&2
    exit 1
fi

if ! command -v adb >/dev/null 2>&1; then
    echo "Error: adb is not installed or not in PATH." >&2
    exit 1
fi

if [[ -z "${HEV_BIN}" ]]; then
    echo "Error: hev-socks5-tunnel not found in PATH." >&2
    echo "Install it or pass HEV_BIN=/path/to/hev-socks5-tunnel." >&2
    exit 1
fi

cleanup() {
    echo ""
    echo "[cleanup] Restoring routing table and stopping tunnel..."
    if [[ -n "${WATCHDOG_PID}" ]] && kill -0 "${WATCHDOG_PID}" 2>/dev/null; then
        kill "${WATCHDOG_PID}" 2>/dev/null || true
        wait "${WATCHDOG_PID}" 2>/dev/null || true
    fi
    if [[ -n "${HEV_PID}" ]] && kill -0 "${HEV_PID}" 2>/dev/null; then
        kill "${HEV_PID}" 2>/dev/null || true
        wait "${HEV_PID}" 2>/dev/null || true
    fi

    if [[ "${NO_IPV6_LEAK}" -eq 1 ]]; then
        ip -6 rule del unreachable pref "${RULE_PREF}" 2>/dev/null || true
    fi

    ip rule del pref "${RULE_PREF}" table "${ROUTE_TABLE}" 2>/dev/null || true
    ip rule del pref "$((RULE_PREF - 1))" lookup main 2>/dev/null || true
    ip route flush table "${ROUTE_TABLE}" 2>/dev/null || true

    # Remove RFC1918 bypass rules if added
    for net in 127.0.0.0/8 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16; do
        ip rule del to "${net}" lookup main pref "$((RULE_PREF - 10))" 2>/dev/null || true
    done

    if [[ "${SHARE_MODE}" -eq 1 ]]; then
        iptables -t nat -D POSTROUTING -o "${TUN_DEV}" -j MASQUERADE 2>/dev/null || true
        iptables -D FORWARD -i "${TUN_DEV}" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || true
        iptables -D FORWARD -o "${TUN_DEV}" -j ACCEPT 2>/dev/null || true
        iptables -t mangle -D FORWARD -o "${TUN_DEV}" -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || true
    fi

    ip link delete "${TUN_DEV}" 2>/dev/null || true

    if [[ -n "${SUDO_USER:-}" ]]; then
        su - "${SUDO_USER}" -c "adb forward --remove tcp:${PROXY_PORT}" 2>/dev/null || true
    else
        adb forward --remove "tcp:${PROXY_PORT}" 2>/dev/null || true
    fi
    echo "[cleanup] Done."
}

trap cleanup EXIT INT TERM

echo "[1/4] Setting up USB bridge (adb forward tcp:${PROXY_PORT} tcp:${PROXY_PORT})..."
if [[ -n "${SUDO_USER:-}" ]]; then
    su - "${SUDO_USER}" -c "adb forward tcp:${PROXY_PORT} tcp:${PROXY_PORT}"
else
    adb forward "tcp:${PROXY_PORT}" "tcp:${PROXY_PORT}"
fi

echo "[2/4] Starting hev-socks5-tunnel (UDP-in-TCP mode)..."
"${HEV_BIN}" "${CONFIG_FILE}" &
HEV_PID=$!

for _ in $(seq 1 30); do
    if ip link show "${TUN_DEV}" >/dev/null 2>&1; then
        break
    fi
    sleep 0.1
done

if ! ip link show "${TUN_DEV}" >/dev/null 2>&1; then
    echo "Error: ${TUN_DEV} did not come up." >&2
    exit 1
fi

echo "[3/4] Configuring ${TUN_DEV} and policy routing (table ${ROUTE_TABLE})..."
ip addr replace "${TUN_IP}/15" dev "${TUN_DEV}"
ip link set "${TUN_DEV}" up

# Keep loopback and LAN/VM/Docker subnets on the main routing table.
for net in 127.0.0.0/8 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16; do
    ip rule add to "${net}" lookup main pref "$((RULE_PREF - 10))" 2>/dev/null || true
done

ip route replace default via "${TUN_GW}" dev "${TUN_DEV}" table "${ROUTE_TABLE}"
ip rule add pref "${RULE_PREF}" table "${ROUTE_TABLE}"

if [[ "${NO_IPV6_LEAK}" -eq 1 ]]; then
    echo "[3a/4] Blocking external IPv6 leak while tunnel is active..."
    ip -6 rule add unreachable pref "${RULE_PREF}" 2>/dev/null || true
fi

if [[ "${SHARE_MODE}" -eq 1 ]]; then
    echo "[3b/4] Enabling NAT sharing + TCP MSS clamping via ${TUN_DEV}..."
    sysctl -w net.ipv4.ip_forward=1 >/dev/null
    iptables -t nat -I POSTROUTING 1 -o "${TUN_DEV}" -j MASQUERADE
    iptables -I FORWARD 1 -i "${TUN_DEV}" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT
    iptables -I FORWARD 1 -o "${TUN_DEV}" -j ACCEPT
    iptables -t mangle -I FORWARD 1 -o "${TUN_DEV}" -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
fi

# Auto-reconnect watchdog: restores `adb forward` if USB briefly disconnects.
(
    while true; do
        sleep 3
        if [[ -n "${SUDO_USER:-}" ]]; then
            fwd_list="$(su - "${SUDO_USER}" -c "adb forward --list" 2>/dev/null || true)"
            if [[ "${fwd_list}" != *"tcp:${PROXY_PORT} tcp:${PROXY_PORT}"* ]]; then
                su - "${SUDO_USER}" -c "adb forward tcp:${PROXY_PORT} tcp:${PROXY_PORT}" >/dev/null 2>&1 || true
            fi
        else
            fwd_list="$(adb forward --list 2>/dev/null || true)"
            if [[ "${fwd_list}" != *"tcp:${PROXY_PORT} tcp:${PROXY_PORT}"* ]]; then
                adb forward "tcp:${PROXY_PORT}" "tcp:${PROXY_PORT}" >/dev/null 2>&1 || true
            fi
        fi
    done
) &
WATCHDOG_PID=$!

echo "[4/4] Tunnel active! All external TCP + UDP traffic now routes via Android."
echo "      ADB auto-reconnect watchdog active (every 3s)."
if [[ "${SHARE_MODE}" -eq 1 ]]; then
    echo "      NAT sharing enabled for hotspot/LAN clients via ${TUN_DEV}."
fi
if [[ "${NO_IPV6_LEAK}" -eq 1 ]]; then
    echo "      IPv6 leak guard enabled."
fi
echo "      Test with: curl -4 https://ifconfig.me   (note: ICMP/ping is not supported by SOCKS5)"
echo "      Press Ctrl+C to stop and cleanly restore routing."
wait "${HEV_PID}"
