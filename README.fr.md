# NFC Bridge

Application Android permettant d'utiliser un smartphone comme lecteur de cartes sans contact (**IsoDep / ISO 14443-4**) déporté pour `tvm-driver-contactless` (`HalGhost`).

## 0. Modes de transport disponibles

| Mode | Cas d'utilisation | Prérequis |
| --- | --- | --- |
| **`LAN TLS (NDJSON v1)`** *(défaut)* | PC et téléphone sur le **même Wi-Fi** (hotspot PC ou box). Liaison directe point-à-point TCP+TLS + annonce mDNS (`_nfcbridge._tcp.`). | Zéro broker, zéro `ca.crt` : certificat auto-signé **`AndroidKeyStore`** + empreinte SHA-256 (`PinnedFingerprint`) + code à 6 chiffres affichés à l'écran. |
| **`USB AOA 2.0 (sans root)`** | Liaison directe par **câble USB** vers le PC (`libusb-1.0` AOA 2.0). | Zéro réseau, zéro broker, **sans root**, zéro certificat. |
| **`MQTT TLS (Legacy)`** | **Réseaux séparés / NAT / pare-feu**, bus centralisé ou supervision multi-abonnés via un broker Mosquitto. | Broker MQTT requis (et `ca.crt` optionnel). |

### Démarrage rapide (LAN TLS)

1. Connecter le PC et le téléphone Android au même Wi-Fi (hotspot du PC ou box).
2. Lancer **NFC Bridge** et sélectionner **`LAN TLS (NDJSON v1)`** (port `9443`).
3. Relever l'**IP LAN**, le **code d'appairage** à 6 chiffres et l'empreinte **SHA-256** affichés sous la bannière.
4. Renseigner `"Host"` et `"PinnedFingerprint"` dans `cfg/hal_ghost/main.json` côté PC (`rtm::driver::HalGhost`), puis démarrer l'application PC.

---

## 1. Architecture & Topics MQTT (Mode Legacy)

Par défaut, le topic de base configuré dans l'application est `foundation/nfc/tag` (modifiable depuis l'interface).

| Sens | Topic | Rôle |
| --- | --- | --- |
| Android → Pile C++ | `<baseTopic>` | Événements de présence/retrait de carte (`card_present`, `card_removed`). |
| Pile C++ → Android | `<baseTopic>/cmd` | Envoi des commandes APDU (unitaires ou batch) et contrôle de l'interface (bannière, vibreur, ping). |
| Android → Pile C++ | `<baseTopic>/apdu` | Réponses R-APDU retournées par la carte sans contact. |
| Android → Pile C++ | `<baseTopic>/status` | Réponses aux requêtes de santé (`pong`). |

---

## 2. Messages émis par Android (Événements NFC)

Publiés sur `<baseTopic>` avec QoS 1.

### Détection d'une carte (`card_present`)

Émis dès qu'une carte compatible IsoDep (Type A ou Type B / Calypso) entre dans le champ et que la session est ouverte.

```json
{
  "event": "card_present",
  "uid": "04A2B1C3D4E5F6",
  "atr": "80318065B0850300EF120FFE829000",
  "techs": ["IsoDep", "NfcB"],
  "timestamp": 1734035000123
}
```

- `uid` : identifiant matériel en hexadécimal (peut être aléatoire selon la carte).
- `atr` : Historical Bytes (NFC-A) ou Higher Layer Response (NFC-B) en hexadécimal.

### Retrait de la carte (`card_removed`)

Émis dès que la carte quitte le champ NFC ou en cas de perte de connexion radio.

```json
{
  "event": "card_removed",
  "uid": "04A2B1C3D4E5F6",
  "timestamp": 1734035001450
}
```

---

## 3. Commandes envoyées par la Pile C++

À publier sur `<baseTopic>/cmd` avec QoS 1.

### A. Commande APDU unitaire (`apdu`)

Exécute une seule commande C-APDU sur la carte active.

Requête (`<baseTopic>/cmd`) :

```json
{
  "cmd": "apdu",
  "id": "tx-01",
  "apdu": "00A4040007315449432E494341"
}
```

Réponse nominale (`<baseTopic>/apdu`) :

```json
{
  "id": "tx-01",
  "rapdu": "6F198407315449432E494341A50EBF0C0BC70800000000123456789000",
  "timestamp": 1734035000210
}
```

### B. Commande APDU par lot (`apdu_batch`)

Exécute séquentiellement une liste de C-APDU en un seul aller-retour réseau afin de réduire la latence de validation.

Requête (`<baseTopic>/cmd`) :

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

- `stopOnError` (booléen, défaut `true`) : interrompt l'exécution du lot dès qu'une réponse ne se termine pas par le statut ISO-7816 `9000` ou en cas d'erreur de communication.

Réponse nominale (`<baseTopic>/apdu`) :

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

Réponse en cas d'erreur en cours de lot (`<baseTopic>/apdu`) :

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

### C. Contrôle de l'interface & Diagnostic

#### Afficher un résultat de validation (`banner`)

```json
{
  "cmd": "banner",
  "text": "TITRE VALIDE - BON VOYAGE",
  "color": "#2E7D32"
}
```

Couleurs recommandées : `#2E7D32` pour valide, `#B00020` pour refusé, `#1565C0` pour information.

#### Déclencher un retour haptique (`vibrate`)

Durée bornée entre `20` et `2000` ms.

```json
{
  "cmd": "vibrate",
  "ms": 250
}
```

#### Test de connectivité (`ping` / `pong`)

Requête (`<baseTopic>/cmd`) :

```json
{
  "cmd": "ping"
}
```

Réponse (`<baseTopic>/status`) :

```json
{
  "status": "pong",
  "clientId": "android-a10-nfc",
  "timestamp": 1734035005000
}
```

---

## 4. Codes d'erreur APDU

En cas d'échec, le champ `"error"` est ajouté à la réponse JSON sur `<baseTopic>/apdu` :

| Code d'erreur | Signification |
| --- | --- |
| `NO_CARD_PRESENT` | Aucune carte n'est actuellement posée sur le lecteur au moment de la réception de la commande. |
| `EMPTY_BATCH` | Le tableau `apdus` envoyé dans une commande `apdu_batch` est vide ou absent. |
| `SW_ERROR_AT_INDEX_<N>` | La carte a répondu avec un statut différent de `9000` à l'index `N` (et `stopOnError` est à `true`). |
| `TRANSCEIVE_ERROR` / `TRANSCEIVE_ERROR_AT_INDEX_<N>` | Perte de communication NFC (carte retirée trop vite) ou délai d'attente dépassé (`2000` ms). |

---

## 5. Configuration TLS MQTT (`ca.crt`)

- Le certificat racine du broker MQTT peut être placé dans `app/src/main/res/raw/ca.crt` au format PEM (`-----BEGIN CERTIFICATE-----`), ou importé depuis l'interface (`Importer ca.crt`).
- S'il est laissé vide, l'application bascule en mode TLS permissif pour les tests.

---

## 6. Compilation & Tests unitaires

```powershell
.\Build.ps1 testDebugUnitTest
.\Build.ps1 assembleDebug
```
