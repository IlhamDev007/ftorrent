#!/bin/sh
set -eu

network=ftorrent-hosted
bridge=br-ftorrent
chain=FTORRENT_EGRESS
label=org.ftorrent.purpose=hosted-downloads

if ! iptables -w -S DOCKER-USER >/dev/null 2>&1; then
    echo "Docker's iptables firewall backend and DOCKER-USER chain are required." >&2
    exit 1
fi

if ! docker network inspect "$network" >/dev/null 2>&1; then
    docker network create --driver bridge --ipv6=false --label "$label" \
        --opt "com.docker.network.bridge.name=$bridge" "$network" >/dev/null
fi
actual=$(docker network inspect --format '{{.Driver}} {{.EnableIPv6}} {{index .Options "com.docker.network.bridge.name"}} {{index .Labels "org.ftorrent.purpose"}}' "$network")
if [ "$actual" != "bridge false $bridge hosted-downloads" ]; then
    echo "The existing Docker network $network does not match the Ftorrent egress configuration." >&2
    exit 1
fi

if ! iptables -w -S "$chain" >/dev/null 2>&1; then
    iptables -w -N "$chain"
fi
for range in \
    0.0.0.0/8 10.0.0.0/8 100.64.0.0/10 127.0.0.0/8 169.254.0.0/16 \
    172.16.0.0/12 192.0.0.0/24 192.0.2.0/24 192.88.99.0/24 192.168.0.0/16 \
    198.18.0.0/15 198.51.100.0/24 203.0.113.0/24 224.0.0.0/3
do
    if ! iptables -w -C "$chain" -d "$range" -j DROP 2>/dev/null; then
        iptables -w -I "$chain" 1 -d "$range" -j DROP
    fi
done

# Replies to connections initiated by the host or public API ingress still work.
if ! iptables -w -C DOCKER-USER -i "$bridge" -m conntrack --ctstate NEW -j "$chain" 2>/dev/null; then
    iptables -w -I DOCKER-USER 1 -i "$bridge" -m conntrack --ctstate NEW -j "$chain"
fi
if ! iptables -w -C INPUT -i "$bridge" -m conntrack --ctstate NEW -j DROP 2>/dev/null; then
    iptables -w -I INPUT 1 -i "$bridge" -m conntrack --ctstate NEW -j DROP
fi
