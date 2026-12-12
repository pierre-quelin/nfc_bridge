# NFC Bridge

NFC Bridge (Android ↔ MQTT APDU Proxy)

Application Android permettant d'utiliser un smartphone comme lecteur de cartes sans contact (IsoDep / ISO 14443-4) déporté pour un module de validation de transport en commun.
L'application agit comme un pont transparent bidirectionnel entre le contrôleur NFC du téléphone et un broker MQTT sécurisé (TLS).

1. Architecture & Topics MQTT

Par défaut, le topic de base configuré dans l'application est foundation/nfc/tag (modifiable depuis l'interface).

Sens	Topic	Rôle
Android → Pile C++
	<baseTopic>	Événements de présence/retrait de carte (card_present, card_removed).
Pile C++ → Android
	<baseTopic>/cmd	Envoi des commandes APDU (unitaires ou batch) et contrôle de l'interface (bannière, vibreur, ping).
Android → Pile C++
	<baseTopic>/apdu	Réponses R-APDU retournées par la carte sans contact.
Android → Pile C++
	<baseTopic>/status	Réponses aux requêtes de santé (pong).


2. Messages émis par Android (Événements NFC)

Publiés sur <baseTopic> avec QoS 1.

Détection d'une carte (card_present)

Émis dès qu'une carte compatible IsoDep (Type A ou Type B / Calypso) entre dans le champ et que la session est ouverte.
json
{
  "event": "card_present",
  "uid": "04A2B1C3D4E5F6",
  "atr": "80318065B0850300EF120FFE829000",
  "techs": ["IsoDep", "NfcB"],
  "timestamp": 1734035000123
}
Utilisez le code avec précaution.
• uid : Identifiant matériel en hexadécimal (peut être aléatoire selon la carte).
• atr : Historical Bytes (NFC-A) ou Higher Layer Response (NFC-B) en hexadécimal.

Retrait de la carte (card_removed)

Émis dès que la carte quitte le champ NFC ou en cas de perte de connexion radio.
json
{
  "event": "card_removed",
  "uid": "04A2B1C3D4E5F6",
  "timestamp": 1734035001450
}
Utilisez le code avec précaution.

3. Commandes envoyées par la Pile C++

À publier sur <baseTopic>/cmd avec QoS 1.

A. Commande APDU unitaire (apdu)

Exécute une seule commande C-APDU sur la carte active.
Requête (<baseTopic>/cmd) :
json
{
  "cmd": "apdu",
  "id": "tx-01",
  "apdu": "00A4040007315449432E494341"
}
Utilisez le code avec précaution.
Réponse nominale (<baseTopic>/apdu) :
json
{
  "id": "tx-01",
  "rapdu": "6F198407315449432E494341A50EBF0C0BC70800000000123456789000",
  "timestamp": 1734035000210
}
Utilisez le code avec précaution.

B. Commande APDU par lot (apdu_batch)

Exécute séquentiellement une liste de C-APDU en un seul aller-retour réseau afin de réduire la latence de validation.
Requête (<baseTopic>/cmd) :
json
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
Utilisez le code avec précaution.
• stopOnError (booléen, défaut true) : Interrompt l'exécution du lot dès qu'une réponse ne se termine pas par le statut ISO-7816 9000 ou en cas d'erreur de communication.
Réponse nominale (<baseTopic>/apdu) :
json
{
  "id": "batch-42",
  "rapdus": [
    "6F198407315449432E4943419000",
    "01020304059000",
    "0A0B0C0D0E9000"
  ],
  "timestamp": 1734035000350
}
Utilisez le code avec précaution.
Réponse en cas d'erreur en cours de lot (<baseTopic>/apdu) :
Le tableau rapdus contient les réponses obtenues jusqu'à l'étape en échec.
json
{
  "id": "batch-42",
  "rapdus": [
    "6F198407315449432E4943419000",
    "6A82"
  ],
  "error": "SW_ERROR_AT_INDEX_1",
  "timestamp": 1734035000350
}
Utilisez le code avec précaution.

C. Contrôle de l'interface & Diagnostic


Afficher un résultat de validation (banner)

Met à jour le bandeau d'état visuel du terminal.
json
{
  "cmd": "banner",
  "text": "TITRE VALIDE - BON VOYAGE",
  "color": "#2E7D32"
}
Utilisez le code avec précaution.
(Couleurs recommandées : #2E7D32 pour valide, #B00020 pour refusé, #1565C0 pour information).

Déclencher un retour haptique (vibrate)

Fait vibrer le téléphone (durée bornée entre 20 et 2000 ms).
json
{
  "cmd": "vibrate",
  "ms": 250
}
Utilisez le code avec précaution.

Test de connectivité (ping / pong)

Requête (<baseTopic>/cmd) :
json
{
  "cmd": "ping"
}
Utilisez le code avec précaution.
Réponse (<baseTopic>/status) :
json
{
  "status": "pong",
  "clientId": "android-a10-nfc",
  "timestamp": 1734035005000
}
Utilisez le code avec précaution.

4. Codes d'erreur APDU

En cas d'échec, le champ "error" est ajouté à la réponse JSON sur <baseTopic>/apdu :

Code d'erreur	Signification
NO_CARD_PRESENT
	Aucune carte n'est actuellement posée sur le lecteur au moment de la réception de la commande.
EMPTY_BATCH
	Le tableau apdus envoyé dans une commande apdu_batch est vide ou absent.
SW_ERROR_AT_INDEX_<N>
	La carte a répondu avec un statut différent de 9000 à l'index N (et stopOnError est à true).
TRANSCEIVE_ERROR / TRANSCEIVE_ERROR_AT_INDEX_<N>
	Perte de communication NFC (carte retirée trop vite) ou délai d'attente dépassé (timeout fixé à 2000 ms).


5. Configuration TLS (ca.crt)

• Le certificat racine du broker MQTT doit être placé dans app/src/main/res/raw/ca.crt au format PEM (-----BEGIN CERTIFICATE-----).
• Si ce fichier est laissé vide (par exemple sur un dépôt Git public ou en intégration continue), l'application bascule automatiquement en mode TLS permissif pour permettre les tests.