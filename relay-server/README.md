# PrivateRemoteControl TCP Relay Server

A zero-dependency Python 3 `asyncio` TCP relay enabling end-to-end encrypted connections between **Controller** and **Agent** across cellular/NAT networks when both devices are not on the same Wi-Fi LAN.

## Security Model
- The relay never sees plaintext control gestures, H.264 screen frames, or pairing keys.
- All traffic bridged after `OK\n` remains protected by the Phase 1/2 Ed25519 + X25519 + ChaCha20-Poly1305 encrypted channel.

## Wire Protocol
1. **Agent** opens outbound TCP to `<relay_host>:52443` and sends:
   `AGENT:<32-hex-token>\n`
2. **Controller** opens outbound TCP to `<relay_host>:52443` and sends:
   `CTRL:<32-hex-token>\n`
3. If the Agent is waiting, the relay sends `OK\n` to both sockets and bridges raw TCP bytes bidirectionally. Otherwise it sends `ERR_OFFLINE\n` and closes.

## VPS Deployment (Ubuntu / Debian)

```bash
sudo mkdir -p /opt/rc-relay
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
