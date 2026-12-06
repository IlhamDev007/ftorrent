# Deploy Ftorrent on Oracle Cloud Always Free

This setup runs the existing Ftorrent API on an Ubuntu VM while Vercel serves the frontend. A small free VM can handle multiple visitors with the conservative limits in `oci.env.example`. Treat it as a small service with a shared capacity limit.

## Use only Always Free resources

Create an Ubuntu 24.04 ARM64 instance in the home region of an **unupgraded** Oracle Cloud Free Tier account. In the console, choose an **Always Free eligible** `VM.Standard.A1.Flex` shape with **1 OCPU and 6 GB RAM**, an eligible default boot volume, and a public IPv4 address on a public subnet. Check the console estimate and the remaining account-wide quotas before creating anything. Use an availability domain with free capacity. Oracle can reclaim idle instances. [Oracle Always Free resources](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm) · [Free Tier FAQ](https://www.oracle.com/cloud/free/faq/)

Allow TCP 80 and 443 in the cloud security rules and host firewall. Restrict SSH access to your administration address. Keep port 8080 private. Use an HTTPS hostname you control, such as a hostname from a free DNS service. Point its A record at the VM and leave IPv6 DNS unset for this setup.

## Install and start

Install upstream Docker Engine on the VM using its **iptables** firewall backend and install Caddy as a host service. Choose a current Docker version. Use the host's local SSD boot disk only for system software and container images. Torrent files go to a memory-backed temporary mount with a size limit. [Docker Engine on Ubuntu](https://docs.docker.com/engine/install/ubuntu/) · [Caddy installation](https://caddyserver.com/docs/install)

```sh
sudo git clone --branch feature/hosted-downloads https://github.com/IlhamDev007/ftorrent.git /opt/ftorrent
cd /opt/ftorrent
sudo cp deploy/oci.env.example deploy/oci.env
sudo docker build -t ftorrent-api:current .
sudo install -m 0644 deploy/ftorrent.service /etc/systemd/system/ftorrent.service
sudo systemctl daemon-reload
sudo systemctl enable --now ftorrent.service
curl --fail http://127.0.0.1:8080/api/health
```

After the branch is merged, use `main` for a fresh checkout. Edit `deploy/oci.env` when the production or preview origin differs from `https://ftorrent.vercel.app`. Separate allowed origins with a comma. Keep the Vercel origin exact and omit path components.

The service installs its Docker bridge and outbound firewall rules before starting. The container uses an IPv4-only bridge. It filters new outbound connections to private and special-use networks and blocks new connections from that bridge to the host itself. It also runs as a non-root user with a read-only root filesystem. Before opening public traffic, verify that the firewall denies the tenancy's metadata and private services and add any tenancy-specific address ranges. [Docker and iptables](https://docs.docker.com/engine/network/firewall-iptables/)

## Enable HTTPS and connect Vercel

Replace `api.example.org` in the example below with your chosen hostname. Put this block in `/etc/caddy/Caddyfile`, validate it, and reload Caddy. Caddy terminates HTTPS and proxies streaming responses and WebSockets. Avoid logging attachment query strings, which contain short-lived download tickets. [Caddy HTTPS](https://caddyserver.com/docs/automatic-https) · [Caddy reverse proxy](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy)

```caddyfile
api.example.org {
    reverse_proxy 127.0.0.1:8080
}
```

```sh
sudo caddy validate --config /etc/caddy/Caddyfile
sudo systemctl reload caddy
curl --fail https://api.example.org/api/health
curl --fail --include --request OPTIONS https://api.example.org/api/session \
  --header 'Origin: https://ftorrent.vercel.app' \
  --header 'Access-Control-Request-Method: POST' \
  --header 'Access-Control-Request-Headers: x-ftorrent-client'
```

The health check should return `{"status":"ok","mode":"hosted"}`. The preflight should return the exact Vercel origin in `Access-Control-Allow-Origin`. Set Vercel's `VITE_API_BASE` to the actual HTTPS backend origin without an `/api` suffix, then build the Vite frontend from `frontend` and deploy. Check **Engine connected**, then test downloading a small legally shareable file from two separate browser sessions. Use the same backend container with one replica so HTTP and WebSocket requests see the same temporary session state.

This profile caps concurrent engines, transfer sizes, and temporary space. In-progress downloads and visitor sessions expire when the VM or container restarts. Automatically reclaimed VMs or saturated free capacity will cause downtime. Keep the project within Oracle's free limits, including its outbound data-transfer allowance for your region. [Oracle networking pricing](https://www.oracle.com/cloud/networking/pricing/)
