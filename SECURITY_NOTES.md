# CapCraft Security & Relay Architecture Notes

## Overview
All three online AI capabilities (**AI Images**, **Auto Captions / Auto Lyrics / Transcript**, and **Text to Speech / Voiceover**) connect exclusively to the single Relay backend configured at build time. No direct `api.x.ai` endpoints, client API keys, `Authorization` headers, or third-party AI SDKs are used in the Android application.

## 1. Honest Threat Model (Client-Side Deterrent vs. Cryptographic Secrecy)
Any Android app running on a user-controlled device must resolve the backend endpoint in order to open an HTTPS socket. Consequently, **no client-side encryption or obfuscation can provide true cryptographic secrecy** against a determined attacker with a rooted device, runtime instrumentation (e.g., Frida), memory dumping, or local MITM proxy inspection when unpinned.

The protections below are designed as a **layered static-analysis deterrent** combined with **transport hardening and credit-spending safeguards**.

## 2. Build-Time Endpoint Vault (`relay.properties` -> AES-256-GCM + HKDF)
1. **Gitignored Source**: The Relay base URL lives only in root `/relay.properties` (ignored via `.gitignore`). Never commit `relay.properties`, and never place the URL in `strings.xml`, `BuildConfig`, or source literals.
2. **Build-Time Encryption (`EncryptRelayUrlTask` in `app/build.gradle.kts`)**:
   - Reads `relay.url` during the Gradle build. Fails immediately if `relay.properties` is missing or invalid.
   - Generates a fresh 12-byte random IV (`SecureRandom`) per build and encrypts the UTF-8 URL using **AES-256-GCM** with `packageName` (`com.aistudio.capcraft.kqwmzx`) bound as **AAD** (`cipher.updateAAD(pkgBytes)`).
   - Derives the 256-bit AES key via **HKDF-SHA256** (`HMAC(salt = SHA256(packageName || optionalCertSha256), ikm)` -> `HMAC(prk, info)`), matching 4 scattered 8-byte key-material shards across unrelated runtime modules (`DecodeDiagnostics.kt`, `Media.kt`, `Theme.kt`, `ProjectStore.kt`).
   - Writes only the encrypted ciphertext, IV, and cert-binding flag into generated `RelayVaultBlob.kt` inside `app/build/generated/relayVault/`.
3. **Zeroing Temporary Buffers**: Inside `RelayClient.openEndpoint()`, decrypted plaintext bytes, derived PRK/AES key arrays, salt digests, and shard buffers are wiped (`fill(0)`) inside a `finally` block immediately after constructing `HttpURLConnection`.
4. **Release Hardening**:
   - R8 full mode (`android.enableR8.fullMode=true`) + `isMinifyEnabled = true` + `isShrinkResources = true` in release builds.
   - `app/proguard-rules.pro` strips `android.util.Log` calls in release builds.
   - `res/xml/network_security_config.xml` sets `cleartextTrafficPermitted="false"`, blocking plaintext HTTP traffic.
   - `AndroidManifest.xml` keeps `android:allowBackup="false"` and explicitly enforces `@xml/network_security_config`.

## 3. Credit-Spending & Cost-Control Guards
- **Explicit User Tap Only**: Zero network calls on screen open, project load, typing, or slider changes (`Caption size` regroups locally from `<project>/captions/<sourceId>.json` with 0 API calls).
- **No Automatic Retries**: Network or credit failures immediately show the parsed server `{"ok":false,"error":"..."}` message in the UI; the user chooses whether to retry. (Audio decode fallback `M4A -> WAV` runs at most once on chunk 0 only when Relay explicitly rejects container format/codec.)
- **Global Concurrency & Cooldown (`RelayClient`)**:
  - `inFlight` mutex rejects overlapping Relay requests.
  - Per-feature `3s` cooldown (`COOLDOWN_MS = 3_000L`) enforced both in code and visibly in button states.
- **Chunk & Text Limits**:
  - Audio extraction (`AudioExtractRenderer`) encodes 16 kHz mono AAC M4A (~48 kbps) and splits at quiet RMS energy pauses below `3.5 MB` (strictly under Relay's `4 MB` limit). Multi-chunk uploads and multi-line voiceovers require explicit user confirmation (`"uses AI credits"`).
  - Prompts (`AI Images`) and Text-to-Speech inputs enforce the `< 600` character cap in both UI and client preflight.
- **Daily Device Cap (`AppSettings` in `ProjectStore.kt` & Me tab in `HomeScreen.kt`)**:
  - Client-side daily request cap defaulting to **60 AI requests/day** (user-configurable on the Me tab, displaying today's count and remaining cap).

## 4. Production Recommendations Beyond Client Hardening
If distributing publicly:
1. Enable **release signing certificate SHA-256 binding** in `EncryptRelayUrlTask` (`bindSigningCert = true` with your upload/Play-App-Signing certificate hash) so repackaging the APK under another certificate breaks key derivation.
2. Add **Play Integrity API** verification and per-user/device rate limiting on the Relay server itself—because true abuse prevention and quota enforcement belong on the backend.
