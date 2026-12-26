#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TEMPLATE="${SCRIPT_DIR}/config/hev-socks5-tunnel-direct.yml"
TUN_DEV="${TUN_DEV:-tun0}"
TUN_IP="${TUN_IP:-198.18.0.1}"
TUN_GW="${TUN_GW:-198.18.0.2}"
ROUTE_TABLE="${ROUTE_TABLE:-100}"
RULE_PREF="${RULE_PREF:-10000}"

HEV_BIN="${HEV_BIN:-$(command -v hev-socks5-tunnel || true)}"
HEV_PID=""
TMP_CONFIG=""
PHONE_IP=""
SHARE_MODE=0
NO_IPV6_LEAK=0

for arg in "$@"; do
    case "${arg}" in
        --share) SHARE_MODE=1 ;;
        --no-ipv6-leak) NO_IPV6_LEAK=1 ;;
        -h|--help)
            echo "Usage: sudo $0 <PHONE_IP> [--share] [--no-ipv6-leak]"
            echo "  Direct IP / WiFi Direct mode (native UDP ASSOCIATE, no adb forward overhead)."
            exit 0
            ;;
        -*)
            echo "Unknown option: ${arg}" >&2
            exit 1
            ;;
        *)
            PHONE_IP="${arg}"
            ;;
    esac
done

if [[ "${EUID}" -ne 0 ]]; then
    echo "Error: run with sudo." >&2
    exit 1
fi

if [[ -z "${PHONE_IP}" ]]; then
    echo "Error: specify the Android device IP (e.g. sudo $0 192.168.49.1 [--share])." >&2
    exit 1
fi

if [[ -z "${HEV_BIN}" ]]; then
    echo "Error: hev-socks5-tunnel not found in PATH." >&2
    exit 1
fi

TMP_CONFIG="$(mktemp /tmp/hev-socks5-direct.XXXXXX.yml)"
sed "s/__PHONE_IP__/${PHONE_IP}/g" "${TEMPLATE}" > "${TMP_CONFIG}"

cleanup() {
    echo ""
    echo "[cleanup] Restoring routing table and stopping direct tunnel..."
    if [[ -n "${HEV_PID}" ]] && kill -0 "${HEV_PID}" 2>/dev/null; then
        kill "${HEV_PID}" 2>/dev/null || true
        wait "${HEV_PID}" 2>/dev/null || true
    fi

    ip rule del pref "${RULE_PREF}" table "${ROUTE_TABLE}" 2>/dev/null || true
    ip rule del to "${PHONE_IP}/32" lookup main pref "$((RULE_PREF - 20))" 2>/dev/null || true
    ip route flush table "${ROUTE_TABLE}" 2>/dev/null || true

    for net in 127.0.0.0/8 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16; do
        ip rule del to "${net}" lookup main pref "$((RULE_PREF - 10))" 2>/dev/null || true
    done

    if [[ "${NO_IPV6_LEAK}" -eq 1 ]]; then
        ip -6 rule del unreachable pref "${RULE_PREF}" 2>/dev/null || true
    fi

    if [[ "${SHARE_MODE}" -eq 1 ]]; then
        iptables -t nat -D POSTROUTING -o "${TUN_DEV}" -j MASQUERADE 2>/dev/null || true
        iptables -D FORWARD -i "${TUN_DEV}" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || true
        iptables -D FORWARD -o "${TUN_DEV}" -j ACCEPT 2>/dev/null || true
        iptables -t mangle -D FORWARD -o "${TUN_DEV}" -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || true
    fi

    ip link delete "${TUN_DEV}" 2>/dev/null || true
    [[ -n "${TMP_CONFIG}" ]] && rm -f "${TMP_CONFIG}"
    echo "[cleanup] Done."
}

trap cleanup EXIT INT TERM

echo "[1/3] Starting hev-socks5-tunnel (direct IP ${PHONE_IP}:1080, native UDP mode)..."
"${HEV_BIN}" "${TMP_CONFIG}" &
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

echo "[2/3] Configuring ${TUN_DEV} and policy routing (bypassing ${PHONE_IP}/32)..."
ip addr replace "${TUN_IP}/15" dev "${TUN_DEV}"
ip link set "${TUN_DEV}" up

ip rule add to "${PHONE_IP}/32" lookup main pref "$((RULE_PREF - 20))" 2>/dev/null || true
for net in 127.0.0.0/8 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16; do
    ip rule add to "${net}" lookup main pref "$((RULE_PREF - 10))" 2>/dev/null || true
done

ip route replace default via "${TUN_GW}" dev "${TUN_DEV}" table "${ROUTE_TABLE}"
ip rule add pref "${RULE_PREF}" table "${ROUTE_TABLE}"

if [[ "${NO_IPV6_LEAK}" -eq 1 ]]; then
    echo "[2a/3] Blocking external IPv6 leak while tunnel is active..."
    ip -6 rule add unreachable pref "${RULE_PREF}" 2>/dev/null || true
fi

if [[ "${SHARE_MODE}" -eq 1 ]]; then
    echo "[2b/3] Enabling NAT sharing + TCP MSS clamping via ${TUN_DEV}..."
    sysctl -w net.ipv4.ip_forward=1 >/dev/null
    iptables -t nat -I POSTROUTING 1 -o "${TUN_DEV}" -j MASQUERADE
    iptables -I FORWARD 1 -i "${TUN_DEV}" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT
    iptables -I FORWARD 1 -o "${TUN_DEV}" -j ACCEPT
    iptables -t mangle -I FORWARD 1 -o "${TUN_DEV}" -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
fi

echo "[3/3] Direct tunnel active! TCP + native UDP now bypass adb forward."
echo "      Test with: curl -4 https://ifconfig.me"
echo "      Press Ctrl+C to stop and cleanly restore routing."
wait "${HEV_PID}"
