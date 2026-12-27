#!/usr/bin/env python3
"""
Offline analyzer for exported NetTunnel `usage_reports.json`.

Usage:
    python3 client-linux/analyze-report.py path/to/usage_reports.json
    python3 client-linux/analyze-report.py --sample
"""
import argparse
import json
import sys
from collections import defaultdict
from datetime import datetime


def fmt_bytes(b: int) -> str:
    val = float(b)
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if val < 1024.0 or unit == "TB":
            return f"{val:.2f} {unit}" if unit != "B" else f"{int(val)} B"
        val /= 1024.0
    return f"{b} B"


def fmt_dur(sec: int) -> str:
    h, rem = divmod(int(sec), 3600)
    m, s = divmod(rem, 60)
    if h:
        return f"{h}h {m:02d}m"
    if m:
        return f"{m}m {s:02d}s"
    return f"{s}s"


SAMPLE_DATA = [
    {
        "startedAtMs": 1798299000000,
        "durationSec": 1800,
        "networkLabel": "Cellular (rmnet)",
        "transportHint": "WiFi Direct (5 GHz (5745 MHz))",
        "txBytes": 42000000,
        "rxBytes": 3100000000,
        "avgRxMbps": 13.78,
        "peakRxMbps": 26.2,
        "totalTcpSessions": 420,
        "totalUdpSessions": 880,
        "maxConcurrentTcp": 38,
        "maxConcurrentUdp": 124,
        "failedConnects": 4,
        "networkLostEvents": 0,
        "throttlingSuspected": False,
        "batteryTempStartC": 33.5,
        "batteryTempMaxC": 39.8,
    },
    {
        "startedAtMs": 1798290000000,
        "durationSec": 900,
        "networkLabel": "Cellular (rmnet)",
        "transportHint": "USB / LAN",
        "txBytes": 12000000,
        "rxBytes": 240000000,
        "avgRxMbps": 2.13,
        "peakRxMbps": 18.6,
        "totalTcpSessions": 190,
        "totalUdpSessions": 310,
        "maxConcurrentTcp": 34,
        "maxConcurrentUdp": 57,
        "failedConnects": 11,
        "networkLostEvents": 1,
        "throttlingSuspected": True,
        "batteryTempStartC": 37.0,
        "batteryTempMaxC": 43.4,
    },
]


def is_throttling_suspected(
    r: dict,
    low_peak_mbps: float = 1.0,
    min_dur_sec: int = 300,
    fail_ratio: float = 0.3,
) -> bool:
    if r.get("throttlingSuspected"):
        return True
    dur = int(r.get("durationSec", 0))
    peak = float(r.get("peakRxMbps", 0.0))
    avg = float(r.get("avgRxMbps", 0.0))
    total_tcp = int(r.get("totalTcpSessions", 0))
    fails = int(r.get("failedConnects", 0))
    mid_drop = dur >= 60 and peak >= 5.0 and avg < peak * 0.3
    already_low = dur >= min_dur_sec and peak < low_peak_mbps and total_tcp > 0 and fails > total_tcp * fail_ratio
    return mid_drop or already_low


def analyze(
    reports: list[dict],
    low_peak_mbps: float = 1.0,
    min_dur_sec: int = 300,
    fail_ratio: float = 0.3,
) -> None:
    if not reports:
        print("No session reports found.")
        return

    total_tx = sum(r.get("txBytes", 0) for r in reports)
    total_rx = sum(r.get("rxBytes", 0) for r in reports)
    total_dur = sum(r.get("durationSec", 0) for r in reports)
    peak_rx = max(r.get("peakRxMbps", 0.0) for r in reports)
    max_tcp = max(r.get("maxConcurrentTcp", 0) for r in reports)
    max_udp = max(r.get("maxConcurrentUdp", 0) for r in reports)
    total_fail = sum(r.get("failedConnects", 0) for r in reports)
    total_cap_rej = sum(r.get("capRejects", 0) for r in reports)
    total_lost = sum(r.get("networkLostEvents", 0) for r in reports)
    suspects = [
        r for r in reports
        if is_throttling_suspected(r, low_peak_mbps, min_dur_sec, fail_ratio)
    ]

    print("=== NetTunnel Offline Usage Report ===")
    print(f"Sessions          : {len(reports)}")
    print(f"Total Duration    : {fmt_dur(total_dur)}")
    print(f"Total TX / RX     : {fmt_bytes(total_tx)} / {fmt_bytes(total_rx)}")
    print(f"Highest Peak RX   : {peak_rx:.2f} Mbps")
    print(f"Max Concurrent    : TCP {max_tcp} | UDP {max_udp}")
    print(f"Failed Connects   : {total_fail}")
    print(f"Cap Rejects       : {total_cap_rej}")
    print(f"Network Lost Evts : {total_lost}")
    print(f"Drop Suspected    : {len(suspects)} session(s)")
    if total_fail >= 500 or total_cap_rej >= 100:
        print()
        print("[!] High connect failures / cap rejects detected (retry storm risk).")
        print("    Raise MAX_TCP/MAX_UDP or keep idle reapers active to prevent reconnect storms.")
    print()

    by_transport: dict[str, list[dict]] = defaultdict(list)
    for r in reports:
        by_transport[r.get("transportHint", "Unknown")].append(r)

    print("=== Breakdown by Transport ===")
    for transport, items in sorted(by_transport.items()):
        avg_mbps = sum(i.get("avgRxMbps", 0.0) for i in items) / len(items)
        t_peak = max(i.get("peakRxMbps", 0.0) for i in items)
        t_rx = sum(i.get("rxBytes", 0) for i in items)
        print(f"- {transport}: {len(items)} sesi | RX {fmt_bytes(t_rx)} | Avg {avg_mbps:.2f} Mbps | Peak {t_peak:.2f} Mbps")
    print()

    print("=== Battery Temp vs Avg RX Speed ===")
    buckets: dict[str, list[float]] = {"< 38°C": [], "38–41.9°C": [], ">= 42°C": []}
    for r in reports:
        t = float(r.get("batteryTempMaxC", 0.0))
        if t <= 0:
            continue
        spd = float(r.get("avgRxMbps", 0.0))
        if t < 38.0:
            buckets["< 38°C"].append(spd)
        elif t < 42.0:
            buckets["38–41.9°C"].append(spd)
        else:
            buckets[">= 42°C"].append(spd)
    for label, vals in buckets.items():
        if vals:
            print(f"- {label:10s}: {len(vals)} sesi | Avg {sum(vals)/len(vals):.2f} Mbps")
        else:
            print(f"- {label:10s}: 0 sesi")

    if suspects:
        print()
        print("=== Sessions Flagged throttlingSuspected ===")
        for r in suspects:
            ts = datetime.fromtimestamp(r.get("startedAtMs", 0) / 1000.0).strftime("%Y-%m-%d %H:%M")
            print(
                f"• {ts} | {r.get('transportHint')} | Avg {r.get('avgRxMbps', 0):.2f} Mbps "
                f"(Peak {r.get('peakRxMbps', 0):.2f}) | NetLost {r.get('networkLostEvents', 0)} "
                f"| MaxTemp {r.get('batteryTempMaxC', 0):.1f}°C"
            )


def main() -> int:
    parser = argparse.ArgumentParser(description="Analyze NetTunnel usage_reports.json")
    parser.add_argument("file", nargs="?", help="Path to exported usage_reports.json")
    parser.add_argument("--sample", action="store_true", help="Run with built-in sample data")
    parser.add_argument("--low-peak-mbps", type=float, default=1.0, help="Custom threshold for pre-throttled peak RX Mbps (default: 1.0)")
    parser.add_argument("--min-duration-sec", type=int, default=300, help="Custom minimum session duration in seconds (default: 300)")
    parser.add_argument("--fail-ratio", type=float, default=0.3, help="Custom failedConnects/totalTcpSessions ratio (default: 0.3)")
    args = parser.parse_args()

    if args.sample:
        analyze(SAMPLE_DATA, args.low_peak_mbps, args.min_duration_sec, args.fail_ratio)
        return 0
    if not args.file:
        parser.print_help()
        return 1

    with open(args.file, "r", encoding="utf-8") as f:
        data = json.load(f)
    if not isinstance(data, list):
        print("Error: expected JSON array of session reports.", file=sys.stderr)
        return 1
    analyze(data, args.low_peak_mbps, args.min_duration_sec, args.fail_ratio)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
