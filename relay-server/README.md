# PrivateRemoteControl TCP Relay Server

A zero-dependency Python 3 `asyncio` TCP relay enabling end-to-end encrypted connections between **Controller** and **Agent** across cellular/NAT networks when both devices are not on the same Wi-Fi LAN.

## Security Model
- The relay never sees plaintext control gestures, H.264 screen frames, or pairing keys.
- All traffic bridged after `OK\n` remains protected by the Phase 1/2 Ed25519 + X25519 + ChaCha20-Poly1305 encrypted channel.

## Wire Protocol
1. **Live Relay:**
   - **Agent** opens outbound TCP to `<relay_host>:52443` and sends `AGENT:<32-hex-token>\n`.
   - **Controller** opens outbound TCP to `<relay_host>:52443` and sends `CTRL:<32-hex-token>\n`.
   - If the Agent is waiting, the relay sends `OK\n` to both sockets and bridges raw TCP bytes bidirectionally. Otherwise it sends `ERR_OFFLINE\n` and closes.
2. **Encrypted Failover Vault (stored in `RC_VAULT_DIR`, default `/var/lib/rc-relay/vault`):**
   - `VAULT_PUSH:<32-hex-token>:<filename>\n` -> Sends `OK\n` (or `ERR_DISK_FULL\n` if free VPS disk < 2 GB), then streams encrypted bytes into `<RC_VAULT_DIR>/<token>/<sanitized_filename>`. Enforces a `250 MB` per-token cap via FIFO eviction of oldest files and purges files older than 7 days.
   - `VAULT_LIST:<32-hex-token>\n` -> Returns JSON array `[{"name":..., "size":..., "mtime":...}]` + `\n`.
   - `VAULT_GET:<32-hex-token>:<filename>\n` -> Streams raw encrypted bytes and closes (or `ERR_NOT_FOUND\n`).
   - `VAULT_DEL:<32-hex-token>:<filename>\n` -> Deletes the stored file immediately and returns `OK\n`.

## VPS Deployment (Ubuntu / Debian)

```bash
sudo mkdir -p /opt/rc-relay /var/lib/rc-relay/vault
sudo cp relay.py /opt/rc-relay/relay.py
sudo chmod +x /opt/rc-relay/relay.py
sudo cp rc-relay.service /etc/systemd/system/rc-relay.service

# Allow relay port in firewall
sudo ufw allow 52443/tcp

# Enable and start service
sudo systemctl daemon-reload
sudo systemctl enable --now rc-relay.service

# Check status and logs
sudo systemctl status rc-relay.service
sudo journalctl -u rc-relay.service -f
```
