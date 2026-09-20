# Private Remote Control System (Android-to-Android)

A secure, private, 1-to-1 Android-to-Android remote control system designed with strict mutual cryptographic authentication, zero-knowledge transport, and a permission-minimal architecture.

---

## 🏛️ System Architecture

- **Controller App (`:app-controller`):** Modern Android device (Phone A) used to securely discover, authenticate, and control the Agent.
- **Agent App (`:app-agent`):** Legacy/secondary Android device (Phone B) hosting the secure background receiver and accessibility service.

```
+───────────────────────────+
│       CONTROLLER          │
│     (app-controller)      │
+─────────────┬─────────────+
              │
   Mutual Cryptographic Auth
   (Noise_IKpsk2 + X25519)
              │
              ▼
+───────────────────────────+
│        AGENT APP          │
│       (app-agent)         │
+───────────────────────────+
```

---

## 🔒 Security & Cryptographic Blueprint

- **Mutual Authentication & Key Agreement:** Noise Protocol Framework (`Noise_IKpsk2`) over X25519 (RFC 7748).
- **Authenticated Encryption (AEAD):** ChaCha20-Poly1305 (RFC 8439) with 256-bit keys and 16-byte Poly1305 MAC tags.
- **Digital Signatures:** Ed25519 (RFC 8032) for initial pairing transcripts and emergency kill switch authorization.
- **Anti-Replay Protection:** 64-bit monotonic sequence numbers with a 128-bit sliding-window filter.
- **Strict 1-to-1 Trust Pinning:** Anchored in hardware-backed KeyStore and Jetpack `EncryptedSharedPreferences`. Zero trust in IP, SSID, or network topography.
- **Two-Tier Authenticated Kill Switch:** Controller can cryptographically sign an emergency kill payload to instantly wipe keys, terminate active sessions, and quarantine the Agent.

---

## 📦 Modular Project Structure

```
mobile-app/
├── core-crypto/        # Noise Protocol engine, ChaCha20-Poly1305, X25519, Ed25519, HKDF-SHA256
├── core-protocol/      # 24-byte binary framing codec, anti-replay sliding window, validators
├── core-storage/       # TrustStore (EncryptedSharedPreferences), SecurityAuditLogger
├── core-network/       # Android NSD (mDNS) discovery, non-blocking TCP socket engine, SAS pairing
├── app-agent/          # Foreground agent service & Jetpack Compose status/pairing UI
└── app-controller/     # Session coordinator, Jetpack Compose controller UI & emergency kill switch
```

---

## 🚀 Building & Running

### Requirements
- Android Studio Hedgehog (2023.1.1) or newer
- JDK 17+
- Android SDK 24+ (Agent supports Android 7.0+, Controller supports Android 8.0+)
