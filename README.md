# Body Battery

Estimation d'une **batterie corporelle 0-100 %** à partir d'une montre Wear OS,
affichée sur la montre et sur le téléphone.

Le principe : la jauge se **vide** quand l'organisme travaille (mouvement,
contrainte cardiaque) et se **recharge** quand il récupère (sommeil). Le calcul
tourne sur le téléphone ; la montre ne fait que mesurer et transmettre.

Aucune donnée personnelle n'est requise : la fréquence cardiaque maximale est
estimée à partir de l'âge et la fréquence cardiaque de repos est **apprise** à
partir des mesures. L'app est utilisable dès l'installation, sans configuration.

| Téléphone | Montre |
|---|---|
| Batterie, état, qualité de la nuit, bilan du jour, paramètres | Batterie, état, démarrage de la mesure |

---

## Sommaire

- [Architecture](#architecture)
- [Le modèle](#le-modèle)
- [Communication montre ↔ téléphone](#communication-montre--téléphone)
- [Ce que la montre peut mesurer](#ce-que-la-montre-peut-mesurer)
- [Consommation de la montre](#consommation-de-la-montre)
- [Interface](#interface)
- [Compiler](#compiler)
- [Installer](#installer)
- [Régler la jauge](#régler-la-jauge)
- [Limites connues](#limites-connues)

---

## Architecture

```
app/
├── core/        algorithme + protocole — Kotlin pur, sans Android, testé
│   ├── Reglages.kt              toutes les constantes du modèle
│   ├── MoteurBodyBattery.kt     intégration charge/décharge, qualité de nuit
│   ├── Mesure.kt                paquet échangé + état exposé
│   └── Protocole.kt             sérialisation JSON, chemins, type DNS-SD
├── mobile/      app téléphone
│   ├── ui/BatterieView.kt       batterie dessinée à la main
│   ├── ui/ParametresActivity.kt profil, thème, préférences
│   ├── Preferences.kt           stockage des réglages
│   ├── AnnonceNsd.kt            annonce DNS-SD du serveur
│   ├── ServeurMesures.kt        serveur HTTP local
│   ├── BatteryService.kt        service de fond : réception, relecture, adresse
│   ├── EtatPartage.kt           état partagé, persisté sur disque
│   └── MainActivity.kt
└── wear/        app montre
    ├── Capteurs.kt              Health Services + rafales d'accéléromètre
    ├── DecouverteTelephone.kt   recherche DNS-SD du téléphone
    ├── CollecteService.kt       agrégation, envoi HTTP ou Data Layer
    ├── BatterieWearView.kt      batterie pour écran rond
    └── WatchActivity.kt
```

Le module `:core` ne dépend d'aucune API Android : il se teste seul avec
`gradle :core:test`. Le modèle est donc modifiable sans appareil.

---

## Le modèle

À chaque mesure (une par minute), le moteur calcule deux flux et intègre :

```
contrainte = max( mouvement , cœur ) × modulation_VFC     (0-100)
décharge   = dechargeParHeure × contrainte / contrainteReference
recharge   = sommeil ? chargeSommeil × qualité × courbe_circadienne
                      : repos_passif_de_fin_de_journée
niveau    += (recharge − décharge) × durée
```

**La contrainte de mouvement est un écart-type d'accélération**, jamais une
moyenne : celle d'une montre immobile vaut ~9,8 m/s² (la gravité) et saturerait
la contrainte en permanence. Une marche correspond à environ 1,5 m/s².

### Aucun étalonnage n'est nécessaire

L'app fonctionne dès l'installation, sans que personne n'ait à connaître ses
chiffres :

| Grandeur | Sans configuration | Si la personne la saisit |
|---|---|---|
| FC maximale | estimée par `220 − âge` | valeur prise telle quelle |
| FC de repos | **apprise** des mesures (le minimum observé : descente rapide, remontée quasi nulle) | valeur figée |

L'âge lui-même a une valeur neutre par défaut. `AutoCalibrationTest` verrouille
cette propriété : les réglages par défaut ne contiennent **aucune** valeur
personnelle, la FC de repos s'apprend, une mesure aberrante (capteur qui
décroche) est ignorée, et la jauge reste exploitable au repos comme à l'effort
sans aucun étalonnage.

### Le niveau au réveil reflète la qualité de la nuit

C'est une exigence du modèle, couverte par `QualiteSommeilTest` :

| Nuit | Niveau au réveil (en partant de 30 %) |
|---|---|
| 9 h, bonne récupération | ~97 % |
| 8 h | ~89 % |
| 7 h | ~80 % |
| 6 h | ~72 % |
| 5 h | ~64 % |
| 4 h | ~56 % |
| 3 h | ~48 % |

La qualité combine **durée 55 %**, **VFC 30 %**, **température cutanée 15 %**.
Elle agit de deux façons :

- sur le **débit** de recharge ;
- sur le **plafond** atteignable pendant la nuit (`qualité × 100`, borné par
  `plafondNuitMin`).

Sans ce plafond, une nuit assez longue finissait toujours par saturer à 100 : la
jauge ne distinguait plus une bonne d'une mauvaise nuit. C'était le défaut de la
première version.

### Détection du sommeil

Trois conditions simultanées, tenues dans la durée :

1. écart-type d'accélération **< 0,12 m/s²** (une personne assise éveillée est à
   0,1-0,4 : elle reste au-dessus du seuil) ;
2. fréquence cardiaque **< 62 bpm** ;
3. pendant au moins **30 minutes** d'affilée.

Le réveil est déclenché par un mouvement franc ou une remontée de la FC.

---

## Communication montre ↔ téléphone

**C'est la partie délicate du projet.**

La voie normale entre Wear OS et un téléphone est le *Data Layer* (Play
Services). Sur ce couple d'appareils, elle **ne livre pas** : les journaux de
Play Services disent explicitement

```
W/WearableService: Failed to deliver message to AppKey[...];
   Event[onMessageReceived, action=/bodybattery/..., source=c7a5774a]
```

alors que la télémétrie montre que les données partent bien sur le câble
Bluetooth (`DataItem SET` s'incrémente). La couche de livraison vers les apps
lâche, et aucun code applicatif ne peut corriger cela.

La montre essaie donc **deux canaux dans l'ordre** :

```
1. HTTP sur le réseau local
   montre ──POST /mesure──> serveur du téléphone :8080
          <──200 + état JSON──
2. Data Layer (Bluetooth) en repli, si aucun POST n'aboutit
```

**Aucune adresse n'est configurée nulle part.** La montre trouve le téléphone
toute seule grâce à une annonce DNS-SD : le téléphone publie un service
`_bodybattery._tcp` (`AnnonceNsd`), la montre le cherche et le résout
(`DecouverteTelephone`). Cela fonctionne sur n'importe quel réseau, et résiste à
un changement d'adresse ou de réseau.

- Le téléphone ouvre un petit serveur HTTP (`ServeurMesures`), annonce le
  service, et affiche son adresse à l'écran pour le diagnostic.
- La montre résout le service puis poste chaque mesure. **La réponse HTTP porte
  l'état de la jauge** : c'est ce qui remplace un message de retour.
- Le téléphone relit le Data Layer **toutes les 10 s**, ce qui rend le repli
  Bluetooth réellement utilisable.
- Hors Wi-Fi (5G, déplacement), la montre bascule sur le Data Layer : les
  mesures restent en file et repartent en HTTP au retour sur le réseau.
- Si le Data Layer ne livre pas non plus, les mesures restent en file sur la
  montre — rien n'est perdu.

Le serveur n'accepte que `POST /mesure` et `GET /etat`, et ne renvoie rien
d'autre que l'état de la jauge. On peut donc le tester depuis un ordinateur du
même réseau :

```bash
curl http://<IP_DU_TELEPHONE>:8080/etat
# {"v":1,"niveau":66.06,"pourcentage":66,"contrainte":4.27,"phase":"SOMMEIL",...}
```

---

## Ce que la montre peut mesurer

Vérifié dans les sources de `health-services-client` 1.1.0 : Wear OS expose
**33 types de données mesurables**. Voici ceux qui servent ici.

| Donnée | Source | Cadence | Usage |
|---|---|---|---|
| **Mouvement** | accéléromètre Android (écart-type de la norme) | rafales de 40 s toutes les 10 min | **porte la décharge** |
| **Fréquence cardiaque** | Health Services `HEART_RATE_BPM` | ~1 s | rehausse la contrainte |
| **Pas** | Health Services `STEPS` | — | **non supporté** par la Watch 7 |

### Deux pièges de Wear OS 5

1. **Permissions Health Services dédiées.** `BODY_SENSORS` ne suffit plus : sans
   `android.permission.health.READ_HEART_RATE` — déclarée **et** accordée à
   l'exécution — la FC est refusée avec
   `Missing permissions: [android.permission.health.READ_HEART_RATE]`.
2. **`DataType.STEPS` n'est pas mesurable** sur cette montre
   (`Unable to measure unsupported data type`). L'app le tolère et continue.

### Ce qui n'est pas accessible

- **La VFC (rmssd)** : absente de l'API Wear OS publique. Samsung la calcule
  dans son app et ne la partage pas. Le moteur n'en dépend pas — il utilise une
  référence lente de la variabilité disponible.
- **Les stades de sommeil** : propriétaires également. Le sommeil est donc
  déduit du mouvement et de la FC.

---

## Consommation de la montre

La première version vidait la batterie de la montre. Quatre causes, corrigées :

| Cause | Avant | Après |
|---|---|---|
| Accéléromètre | ~50 Hz **en continu** | **rafales de 40 s / 10 min**, capteur **coupé** entre deux |
| Wake lock | `PARTIAL_WAKE_LOCK` de **12 h** | **aucun** |
| Notification | réécrite toutes les 10 s | une fois par envoi (60 s) |
| Écran montre | rafraîchi toutes les 3 s | toutes les 30 s |

L'accéléromètre était de loin le plus coûteux : le passer en rafales divise sa
consommation par plus de 70. Les réglages sont dans `CollecteService.kt` :

- `DUREE_RAFALE_S = 40` — durée d'une rafale ;
- `CADENCE_RAFALE_S = 600` — écart entre deux rafales ;
- `PERIODE_ENVOI_S = 60` — écart entre deux envois.

Un POST de quelques dizaines d'octets coûte infiniment moins qu'un capteur :
c'est le capteur qu'il fallait espacer, pas l'envoi. Pour réduire encore, monte
`CADENCE_RAFALE_S` à 900.

---

## Interface

- **Batterie** dessinée (boîtier, plot positif, remplissage proportionnel) avec
  le pourcentage **à l'intérieur**, sur le téléphone comme sur la montre ;
- couleur selon le niveau ; **violet pendant le sommeil** ;
- **thème sombre / clair / automatique** dans Paramètres, ainsi qu'un réglage
  pour afficher les détails techniques ;
- la montre reste volontairement minimale : batterie, état, un bouton.

---

## Compiler

```powershell
cd app
.\build.ps1                 # tests + les deux APK
.\build.ps1 -Tests          # tests seulement
.\build.ps1 -Install        # compile, installe et accorde les permissions
```

Le script trouve seul le JDK d'Android Studio et le Gradle déjà présent sur la
machine. Il n'y a pas de wrapper Gradle dans ce dépôt : ouvrir le projet dans
Android Studio le générera si tu préfères cette voie.

Versions : AGP 9.0.1, Kotlin 2.2.20 (intégré à AGP 9), JDK 21, `compileSdk` 36,
`minSdk` 30.

---

## Installer

```powershell
# Téléphone
adb install -r app\mobile\build\outputs\apk\debug\mobile-debug.apk

# Montre (débogage Wi-Fi : Paramètres > Options développeur > Débogage Wi-Fi)
adb connect <IP_DE_LA_MONTRE>:5555
adb -s <IP_DE_LA_MONTRE>:5555 install -r app\wear\build\outputs\apk\debug\wear-debug.apk

# Indispensable : permissions Health Services
adb -s <IP_DE_LA_MONTRE>:5555 shell pm grant com.bodybattery.wear android.permission.health.READ_HEART_RATE
adb -s <IP_DE_LA_MONTRE>:5555 shell pm grant com.bodybattery.wear android.permission.BODY_SENSORS
adb -s <IP_DE_LA_MONTRE>:5555 shell pm grant com.bodybattery.wear android.permission.ACTIVITY_RECOGNITION
```

`build.ps1 -Install` fait tout cela.

### Mode d'emploi

1. **Téléphone** : ouvrir *Body Battery*, accepter les notifications.
2. **Montre** : ouvrir *Body Battery*, accepter les permissions, appuyer sur
   **« Démarrer la mesure »**. Laisser l'app ouverte une fois : la collecte
   devient un service de fond.
3. Sous ~15 s, le pourcentage apparaît des deux côtés.

`diagnostic.ps1` (PowerShell) et `diagnostic.sh` (Git Bash) affichent l'état des
appareils et les traces utiles.

---

## Régler la jauge

Toutes les constantes sont dans `core/src/main/kotlin/com/bodybattery/core/Reglages.kt` :

| Paramètre | Effet |
|---|---|
| `dechargeParHeure` | vitesse de décharge sur une journée ordinaire |
| `chargeSommeil` | débit de recharge pendant le sommeil |
| `activiteReference` | écart-type d'accélération valant « contrainte 100 » (1,5 ≈ marche) |
| `qualiteNuitMin`, `plafondNuitMin` | bornes basses de la qualité de nuit |
| `seuilSommeilActivite`, `seuilSommeilFc`, `dureeSommeilMin` | détection du sommeil |

Les paramètres **cardiaques** ne sont pas dans cette liste : ils viennent du
profil (`Preferences.reglages()`), donc de Paramètres si la personne les saisit,
sinon de l'auto-calibration.

Après modification, `.\build.ps1 -Tests` rejoue les 22 tests de comportement :
la jauge monte la nuit, descend le jour, ne sature pas, ne dérive pas, distingue
une bonne d'une mauvaise nuit, et fonctionne sans aucun étalonnage.

---

## Limites connues

- **Le Data Layer ne livre pas** sur le couple d'appareils où le projet a été
  mis au point. Tout passe donc par le réseau local, **avec repli Bluetooth** —
  mais la fraîcheur hors Wi-Fi dépend d'une couche qui a montré des faiblesses.
  C'est le point à surveiller en déplacement. Sur d'autres appareils, le Data
  Layer peut très bien fonctionner et rendre le repli transparent.
- **Pas de VFC ni de stades de sommeil** : ces données sont propriétaires et
  n'existent pas dans l'API Wear OS publique. La recharge est un débit unique,
  modulé par une courbe circadienne et par la qualité estimée.
- **Montre sur son chargeur** : immobile et FC absente, donc vue comme du
  sommeil. La jauge monte pendant la charge.
- **La jauge démarre à 65 %** à la première installation, puis converge en une
  nuit. L'état est ensuite conservé sur disque.
- **Un trou de plus de 5 minutes** (montre retirée) n'est compté que comme
  2 minutes : la jauge ne se vide pas pendant que la montre est posée.
- **Les constantes de débit** (`dechargeParHeure`, `chargeSommeil`,
  `activiteReference`) sont calibrées sur une personne. Ce sont les trois
  leviers à ajuster si la jauge se vide trop vite ou pas assez. Les paramètres
  cardiaques, eux, sont soit appris, soit saisis dans Paramètres — rien n'est
  codé en dur.

---

## Licence

À définir avant publication (MIT ou Apache-2.0 conviennent pour ce type de
projet). Les icônes sont des tracés vectoriels écrits pour ce projet.