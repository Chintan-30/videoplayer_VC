# Watch Together — Oracle Cloud VPS Server & Companion PWA

This folder (`vps-server/`) deploys your self-hosted signaling server, VPS video folder streamer, password-protected video upload endpoint, shared diagnostics timeline merger, and the zero-install **Companion PWA** (so the second person can join from any mobile or desktop browser without installing the Android app).

## Fixing `sslip.io` SSL Handshake Errors on Oracle Cloud VPS

When using an auto-generated `*.sslip.io` URL (such as Coolify / Dokploy / Traefik generating `https://watch-together-ai.<ip>.sslip.io`), SSL handshakes fail for two common reasons:

1. **Let's Encrypt Rate-Limits `sslip.io` (Traefik Serves Untrusted Default Cert or Aborts TLS)**:
   - Because `sslip.io` is shared globally, Let's Encrypt's 50-certs/week limit on `sslip.io` is frequently exhausted, so Traefik falls back to `TRAEFIK DEFAULT CERT` (self-signed) or leaves port `443` without a valid cert.
   - **Android App Fix (Built-In)**: The Android app includes host-scoped **SHA-256 Trust-On-First-Use (TOFU) Certificate Pinning** (*Pair & VPS Setup → Trust Self-Signed / sslip.io Certificate*), which pins your VPS proxy certificate on first connect across REST, WebSocket (`wss://`), and Media3 movie streaming.
   - **Browser Companion PWA Fix (Valid Trusted HTTPS)**: Browsers require a CA-trusted HTTPS certificate for WebRTC camera & mic (`getUserMedia`). Either:
     - **If using Coolify / Dokploy**: Change the domain suffix in your app settings from `.sslip.io` to **`.traefik.me`** or **`.nip.io`** (e.g., `https://watch-together-ai.<dashed-ip>.traefik.me`) and click **Save / Redeploy** so Let's Encrypt issues a real certificate without hitting `sslip.io`'s rate limit, **OR** configure Coolify/Traefik to use **ZeroSSL** / a free Cloudflare Tunnel.
     - **If deploying directly with Docker Compose (no Coolify on 80/443)**: Use the included ZeroSSL Caddy overlay (`Caddyfile` uses ZeroSSL, which does **not** rate-limit `sslip.io`):
       ```bash
       cp .env.example .env
       # Edit .env: set UPLOAD_PASSWORD, VPS_DOMAIN, and ACME_EMAIL
       docker compose -f docker-compose.yml -f docker-compose.https.yml up -d --build
       ```

2. **Oracle Cloud Two-Layer Firewall (VCN Security List + Ubuntu `iptables`)**:
   - Even after opening ports `80` and `443` in the **Oracle Cloud VCN Ingress Rules**, Oracle Ubuntu images block `80` and `443` by default in host `iptables`. Run on your Oracle VPS:
     ```bash
     sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 80 -j ACCEPT
     sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 443 -j ACCEPT
     sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 3478 -j ACCEPT
     sudo iptables -I INPUT 6 -m state --state NEW -p udp --dport 3478 -j ACCEPT
     sudo iptables -I INPUT 6 -m state --state NEW -p udp --dport 49160:49200 -j ACCEPT
     sudo netfilter-persistent save
     ```
