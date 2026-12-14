# NFC Bridge

Android application turning a smartphone into a remote contactless card reader (**IsoDep / ISO 14443-4**) for `tvm-driver-contactless` (`HalGhost`).

## 0. Available Transport Modes

| Mode | Use Case | Requirements |
| --- | --- | --- |
| **`LAN TLS (NDJSON v1)`** *(default)* | PC and phone on the **same Wi-Fi** (PC hotspot or router). Direct point-to-point TCP+TLS + mDNS advertisement (`_nfcbridge._tcp.`). | No broker, no `ca.crt`: auto-generated **`AndroidKeyStore`** self-signed certificate + SHA-256 fingerprint (`PinnedFingerprint`) + 6-digit pairing code displayed on screen. |
| **`USB AOA 2.0 (sans root)`** | Direct **USB cable** connection to the PC (`libusb-1.0` AOA 2.0). | No network, no broker, **no root**, no certificates. |
| **`MQTT TLS (Legacy)`** | **Separated networks / NAT / firewall**, central message bus, or multi-subscriber supervision via a Mosquitto broker. | MQTT broker required (and optional `ca.crt`). |

### Quick Start (LAN TLS)

1. Connect the PC and Android phone to the same Wi-Fi network (PC mobile hotspot or router).
2. Launch **NFC Bridge** and select **`LAN TLS (NDJSON v1)`** (port `9443`).
3. Note the **IP LAN**, **6-digit pairing code**, and **SHA-256** fingerprint displayed under the banner.
4. Set `"Host"` and `"PinnedFingerprint"` in `cfg/hal_ghost/main.json` on the PC (`rtm::driver::HalGhost`), then start the PC application.

---

## 1. Architecture & MQTT Topics (Legacy Mode)

By default, the base topic configured in the app is `foundation/nfc/tag` (editable from the UI).

| Direction | Topic | Role |
| --- | --- | --- |
| Android → C++ stack | `<baseTopic>` | Card presence/removal events (`card_present`, `card_removed`). |
| C++ stack → Android | `<baseTopic>/cmd` | APDU commands (single or batch) and UI control (banner, vibrate, ping). |
| Android → C++ stack | `<baseTopic>/apdu` | R-APDU responses returned by the contactless card. |
| Android → C++ stack | `<baseTopic>/status` | Health check replies (`pong`). |

---

## 2. Messages Emitted by Android (NFC Events)

Published on `<baseTopic>` with QoS 1.

### Card Detected (`card_present`)

Emitted as soon as an IsoDep-compatible card (Type A or Type B / Calypso) enters the field and the session opens.

```json
{
  "event": "card_present",
  "uid": "04A2B1C3D4E5F6",
  "atr": "80318065B0850300EF120FFE829000",
  "techs": ["IsoDep", "NfcB"],
  "timestamp": 1734035000123
}
```

- `uid`: Hardware identifier in hex (may be random depending on the card).
- `atr`: Historical Bytes (NFC-A) or Higher Layer Response (NFC-B) in hex.

### Card Removed (`card_removed`)

Emitted as soon as the card leaves the NFC field or on RF link loss.

```json
{
  "event": "card_removed",
  "uid": "04A2B1C3D4E5F6",
  "timestamp": 1734035001450
}
```

---

## 3. Commands Sent by the C++ Stack

Published on `<baseTopic>/cmd` with QoS 1.

### A. Single APDU Command (`apdu`)

Executes a single C-APDU on the active card.

Request (`<baseTopic>/cmd`):

```json
{
  "cmd": "apdu",
  "id": "tx-01",
  "apdu": "00A4040007315449432E494341"
}
```

Nominal response (`<baseTopic>/apdu`):

```json
{
  "id": "tx-01",
  "rapdu": "6F198407315449432E494341A50EBF0C0BC70800000000123456789000",
  "timestamp": 1734035000210
}
```

### B. Batch APDU Command (`apdu_batch`)

Sequentially executes a list of C-APDUs in a single network round-trip to reduce validation latency.

Request (`<baseTopic>/cmd`):

```json
{
  "cmd": "apdu_batch",
  "id": "batch-42",
  "stopOnError": true,
  "apdus": [
    "00A4040007315449432E494341",
    "00B2010C1D",
    "00B2020C1D"
  ]
}
```

- `stopOnError` (boolean, default `true`): stops the batch as soon as a response does not end with ISO-7816 status `9000` or on communication error.

Nominal response (`<baseTopic>/apdu`):

```json
{
  "id": "batch-42",
  "rapdus": [
    "6F198407315449432E4943419000",
    "01020304059000",
    "0A0B0C0D0E9000"
  ],
  "timestamp": 1734035000350
}
```

Mid-batch error response (`<baseTopic>/apdu`):

```json
{
  "id": "batch-42",
  "rapdus": [
    "6F198407315449432E4943419000",
    "6A82"
  ],
  "error": "SW_ERROR_AT_INDEX_1",
  "timestamp": 1734035000350
}
```

### C. UI Control & Diagnostics

#### Display validation result (`banner`)

```json
{
  "cmd": "banner",
  "text": "TITRE VALIDE - BON VOYAGE",
  "color": "#2E7D32"
}
```

Recommended colors: `#2E7D32` (valid), `#B00020` (refused), `#1565C0` (info).

#### Trigger haptic feedback (`vibrate`)

Duration clamped between `20` and `2000` ms.

```json
{
  "cmd": "vibrate",
  "ms": 250
}
```

#### Connectivity check (`ping` / `pong`)

Request (`<baseTopic>/cmd`):

```json
{
  "cmd": "ping"
}
```

Response (`<baseTopic>/status`):

```json
{
  "status": "pong",
  "clientId": "android-a10-nfc",
  "timestamp": 1734035005000
}
```

---

## 4. APDU Error Codes

On failure, the `"error"` field is added to the JSON response on `<baseTopic>/apdu`:

| Error Code | Meaning |
| --- | --- |
| `NO_CARD_PRESENT` | No card is currently on the reader when the command is received. |
| `EMPTY_BATCH` | The `apdus` array in an `apdu_batch` command is empty or missing. |
| `SW_ERROR_AT_INDEX_<N>` | The card replied with a status other than `9000` at index `N` (when `stopOnError` is `true`). |
| `TRANSCEIVE_ERROR` / `TRANSCEIVE_ERROR_AT_INDEX_<N>` | NFC link lost (card removed too early) or timeout (`2000` ms). |

---

## 5. MQTT TLS Configuration (`ca.crt`)

- The MQTT broker root certificate can be placed in `app/src/main/res/raw/ca.crt` in PEM format (`-----BEGIN CERTIFICATE-----`), or imported from the UI (`Importer ca.crt`).
- If left empty, the app falls back to permissive TLS mode for testing.

---

## 6. Build & Unit Tests

```powershell
.\Build.ps1 testDebugUnitTest
.\Build.ps1 assembleDebug
```
