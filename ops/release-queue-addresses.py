#!/usr/bin/env python3
"""Validate Docker network attachments and Redis client endpoints for the release fence."""
import sys
from ipaddress import ip_address


def addresses(raw):
    result = {}
    for entry in raw.splitlines():
        network, ipv4, ipv6 = entry.split("|")
        if not network or network in result:
            raise ValueError
        result[network] = set()
        for version, ip in ((4, ipv4), (6, ipv6)):
            if ip in ("", "invalid IP"):
                continue
            parsed = ip_address(ip)
            if parsed.version != version:
                raise ValueError
            result[network].add(parsed)
    return result


def networks(worker_raw, redis_raw):
    worker, redis = map(addresses, (worker_raw, redis_raw))
    if not any({ip.version for ip in worker[net]} & {ip.version for ip in redis[net]}
               for net in worker.keys() & redis.keys()):
        raise ValueError
    print(" ".join(sorted(str(ip) for ips in worker.values() for ip in ips)))


def normalized(host):
    address = ip_address(host)
    return getattr(address, "ipv4_mapped", None) or address


def clients(worker_addresses):
    previous = {normalized(host) for host in worker_addresses.split()}
    for line in sys.stdin:
        if not line.strip():
            continue
        endpoint = next(field[5:] for field in line.split() if field.startswith("addr="))
        host, port = endpoint.rsplit(":", 1)
        if not port.isdecimal():
            raise ValueError
        if host.startswith("/") and port == "0":
            continue
        if normalized(host.strip("[]")) in previous:
            return 3
    return 0


def main():
    try:
        if sys.argv[1] == "networks" and len(sys.argv) == 4:
            networks(*sys.argv[2:])
            return 0
        if sys.argv[1] == "clients" and len(sys.argv) == 3:
            return clients(sys.argv[2])
        return 2
    except (ValueError, StopIteration, IndexError):
        return 2


if __name__ == "__main__":
    sys.exit(main())
