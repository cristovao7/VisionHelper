# VisionHelper — analyse visuelle en temps réel (PUBG Mobile)

Application Android native (Kotlin) qui capture l'écran avec **MediaProjection**, analyse les images avec le modèle **YOLO26n** fourni (`fps_player_detector_yolo26n_320.tflite`) et dessine en surimpression un **cadre rouge + une croix cyan** sur chaque tête détectée, avec les statistiques (détections, confiance, FPS, temps d'inférence).

> **Voie vision uniquement.** L'application « voit » l'écran via l'API officielle Android (MediaProjection), sans root, sans lecture de la mémoire du jeu et sans modification de PUBG Mobile. Elle n'injecte aucun code, n'automatise ni les tirs ni les déplacements, ne fournit aucune visée assistée et ne contourne aucune protection. Elle se contente d'afficher des informations ; le joueur vise lui-même avec ses doigts.

---

## 1. Ce que fait l'application

- **Capture d'écran** via `MediaProjection` + `ImageReader`, dans un service de premier plan avec notification persistante et action **Arrêter** (Android 13 / API 33 compatible, minSdk 26).
- **Adaptation à la rotation** : quand l'écran bascule portrait ↔ paysage (passage du tableau de bord au jeu), le `VirtualDisplay` et l'`ImageReader` sont redimensionnés automatiquement pour garder des coordonnées de boîtes exactes.
- **Analyse temps réel** sur un thread worker dédié (jamais sur le thread d'interface), une seule image traitée à la fois.
- **Détection** des classes `head` (tête) et `person` (joueur) du modèle, avec NMS par classe ; l'overlay dessine uniquement les têtes (cadre rouge + croix cyan), les joueurs alimentent les statistiques.
- **Interface moderne** (Material 3, thème sombre) :
  - boutons **DÉMARRER** et **ARRÊTER** ;
  - état de la capture ;
  - nombre de détections (têtes / joueurs) ;
  - niveau de confiance maximal ;
  - FPS d'analyse et temps d'inférence en ms ;
  - seuil de confiance réglable (0,05 à 0,95) appliqué en direct ;
  - mode économie de batterie (~6 images/s au lieu de ~20 max) ;
  - overlay flottant activable/désactivable ;
  - accélérateur GPU optionnel (expérimental, repli automatique sur CPU) ;
  - historique des statistiques (30 dernières secondes, effaçable).
- **Overlay flottant** (`SYSTEM_ALERT_WINDOW`) : cadre rouge + croix cyan sur chaque tête détectée, avec étiquette de confiance, plus un panneau compact (FPS, têtes, joueurs, confiance, inférence, moteur). Les joueurs restent comptés dans les statistiques mais ne sont pas encadrés dans l'overlay. L'overlay est non tactile et son opacité est plafonnée à 0,79 pour qu'Android 12+ laisse les appuis traverser vers le jeu.
- **Libération propre des ressources** : arrêt de la projection, fermeture de l'`ImageReader`, du `VirtualDisplay`, de l'interpréteur TFLite et du thread worker.

---

## 2. Modèle fourni — caractéristiques vérifiées

Le fichier utilisé est exactement le modèle fourni, placé dans `app/src/main/assets/fps_player_detector_yolo26n_320.tflite` (9 752 501 octets, SHA-256 `ca0ddc2bfa867377cd3c3a1e88f0460eb547aecc5d6d467f19f482e3fafb8614`).

Il a été inspecté directement dans le flatbuffer TFLite :

| Élément | Valeur vérifiée |
| --- | --- |
| Entrée | `[1, 3, 320, 320]`, `FLOAT32`, valeurs `0..1` |
| Layout d'entrée | **NCHW** (plan R, plan G, plan B) — le graphe transpose `[0,2,3,1]` en interne |
| Prétraitement | redimensionnement **letterbox** (fond gris 114/255) puis normalisation `/255` |
| Sortie | `[1, 13, 2100]`, `FLOAT32` |
| Canaux 0..3 | `cx, cy, w, h` normalisés `0..1` (format centre, relatifs à l'entrée 320×320) |
| Canaux 4..12 | 9 probabilités de classes, **déjà passées par sigmoid** |
| Classes | `0 ADS, 1 car, 2 crosshair, 3 gun, 4 head, 5 nameplate, 6 parachute, 7 person, 8 wounded` |
| NMS | **non intégré** au modèle : l'application applique un NMS par classe (IoU 0,45) |
| Classes ciblées | `head` (canal 8) et `person` (canal 11), conformément au sidecar officiel du modèle |

Le modèle est `fps_player_detector_yolo26n_320.tflite` (base Ultralytics YOLO26n, entraîné sur 1501 images PUBG-like, 9 classes). Provenance : dépôt `alhsryahmd266-jpg/aim-models`, release `fps-player-detector`. Licence des poids : **AGPL-3.0** (héritée d'Ultralytics) ; dataset `aipubg/pubg-lmzib` sous **CC BY 4.0**.

---

## 3. Chaîne de traitement

```
MediaProjection (service de premier plan)
        │
        ▼
ImageReader (RGBA_8888, pleine résolution écran)
        │  callback sur HandlerThread "VisionHelperWorker"
        ▼
Detector.detect(Image)
  ├─ letterbox 320×320 (fond 114), lecture directe du buffer RGBA (rowStride/pixelStride)
  ├─ remplissage du ByteBuffer réutilisé : NCHW, float32, 0..1
  ├─ Interpreter.run()  (CPU 4 threads, ou GPU délégué si activé)
  ├─ lecture des canaux 0..3 (boîte) + 8 (head) + 11 (person)
  └─ NMS par classe (IoU 0,45)
        │
        ▼
Remappage letterbox → coordonnées écran
        │
        ├─► OverlayView (cadre rouge + croix cyan sur les têtes + panneau de stats, si overlay activé)
        └─► AnalysisState (dashboard de l'application + historique)

Rotation de l'écran (onConfigurationChanged)
  └─► nouveau ImageReader + VirtualDisplay.resize() + nouveau surface
```

---

## 4. Structure du projet

```
VisionHelper/
├── .github/workflows/build.yml      # compilation cloud + artefact APK
├── app/
│   ├── build.gradle                 # dépendances (Material 3, TFLite, GPU délégué)
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/fps_player_detector_yolo26n_320.tflite
│       ├── java/com/visionhelper/
│       │   ├── MainActivity.kt          # interface, réglages, démarrage/arrêt
│       │   ├── ScreenCaptureService.kt  # capture, inférence, overlay, stats
│       │   ├── Detector.kt              # prétraitement + TFLite + NMS
│       │   ├── OverlayView.kt           # dessin cadres + croix cyan + panneau flottant
│       │   ├── OverlayController.kt     # fenêtre SYSTEM_ALERT_WINDOW
│       │   ├── AnalysisState.kt         # état partagé + historique
│       │   └── Prefs.kt                 # préférences (seuil, batterie, overlay, GPU)
│       └── res/
│           ├── layout/activity_main.xml
│           ├── values/{colors,themes,strings}.xml
│           ├── drawable/…               # icônes, pastille, puce
│           └── mipmap-anydpi-v26/…      # icône adaptative
├── build.gradle
├── settings.gradle
├── gradle.properties
└── README.md
```

---

## 5. Compiler depuis le téléphone (sans ordinateur)

Le téléphone est en ARM64 : AAPT2 (le compilateur de ressources Android) ne s'exécute pas dans l'environnement Termux. La compilation se fait donc **dans le cloud via GitHub Actions** (déjà configuré dans `.github/workflows/build.yml`).

### Option A — via Termux et GitHub CLI (recommandé)

```bash
pkg install git gh unzip
gh auth login          # suivre les instructions (code affiché à coller dans le navigateur)
git clone https://github.com/cristovao7/VisionHelper.git
cd VisionHelper
# (si tu modifies le code) git add -A && git commit -m "..." && git push
gh run list --limit 3
gh run watch           # attendre la fin du build (≈ 2 min)
gh run download --name VisionHelper-APK -D dist_latest
# L'APK se trouve directement dans dist_latest/app-release.apk
```

Pour télécharger l'artefact d'un build précis (par exemple si un run plus récent a échoué), utilise son identifiant :

```bash
gh run download <run-id> --name VisionHelper-APK -D dist_latest
```

Puis installe l'APK depuis le gestionnaire de fichiers (autoriser « Installer des applications inconnues » pour l'application utilisée), ou :

```bash
termux-open dist_latest/app-release.apk
```

### Option B — via le navigateur du téléphone

1. Va sur `https://github.com/cristovao7/VisionHelper/actions`.
2. Ouvre le dernier workflow **Build VisionHelper APK** (déclenché à chaque `push` sur `main`, ou manuellement via **Run workflow**).
3. Dans la section **Artifacts**, télécharge `VisionHelper-APK` (fichier ZIP).
4. Extrais le ZIP avec le gestionnaire de fichiers et installe `app-release.apk`.

### Recompiler après une modification

Tout `push` sur `main` relance automatiquement le build. L'APK est signé avec la clé de debug (installation directe sur le téléphone, pas de publication Play Store).

---

## 6. Utilisation sur le téléphone

1. Ouvre **VisionHelper**.
2. Autorise les notifications (Android 13) — utile pour la notification de capture.
3. Laisse **Overlay flottant** activé : au premier démarrage, l'application demande l'autorisation « Afficher par-dessus les autres applications » ; accepte-la puis reviens dans VisionHelper (si la capture tourne déjà, l'overlay s'affiche automatiquement au retour).
4. Appuie sur **DÉMARRER**.
5. Dans la boîte de dialogue Android « Démarrer l'enregistrement ou la diffusion ? », choisis **Écran entier** puis **Démarrer maintenant**.
6. Lance PUBG Mobile : l'écran passe en paysage, la capture se redimensionne automatiquement et l'overlay affiche le panneau de statistiques ainsi qu'un cadre rouge + une croix cyan sur les têtes détectées en temps réel.
7. Pour arrêter : reviens dans VisionHelper et appuie sur **ARRÊTER**, ou utilise l'action **Arrêter** de la notification, ou arrête la diffusion depuis la barre d'état.

### Réglages

| Réglage | Effet |
| --- | --- |
| **Seuil de confiance** | Filtre les détections (0,05 à 0,95). Appliqué immédiatement, même en cours de capture. Plus haut = moins de faux positifs. |
| **Mode économie de batterie** | Limite l'analyse à ~6 images/s (au lieu de 20 max), réduit la chauffe. Appliqué immédiatement. |
| **Overlay flottant** | Affiche ou masque les cadres/croix et le panneau en surimpression. Appliqué immédiatement. |
| **Accélérateur GPU** | Utilise le délégué GPU TFLite (expérimental). Une inference de test est faite au chargement et le moteur repasse automatiquement sur CPU (4 threads) si le GPU refuse le modèle ou échoue en cours de capture. Pris en compte au prochain démarrage de la capture. |

---

## 7. Dépannage

- **L'overlay n'apparaît pas** : vérifie l'autorisation « Afficher par-dessus les autres applications » (Réglages Android → Applications → VisionHelper → Afficher par-dessus les autres applications), puis reviens dans l'application ou désactive/réactive le switch Overlay. Certains jeux demandent à Android de masquer les overlays des autres applications (`hideOverlayWindows`) : dans ce cas l'overlay ne peut pas s'afficher pendant le jeu, mais la capture et les statistiques restent disponibles dans VisionHelper.
- **Les cadres ne sont pas alignés après être passé en paysage** : la capture se redimensionne automatiquement à la rotation ; si le jeu impose une résolution différente, reviens dans VisionHelper puis relance **DÉMARRER** pour recréer la session.
- **La capture s'arrête seule** : Android arrête la projection si tu révoques la diffusion d'écran depuis la barre d'état ; relance DÉMARRER.
- **GPU ne démarre pas** : le mode GPU est expérimental ; l'application revient automatiquement sur CPU. Le moteur utilisé est affiché dans le panneau de statistiques (`Moteur : CPU (4 threads)`, `CPU (4 threads, repli GPU)` ou `GPU (delegue TFLite)`).
- **Performances** : le temps d'inférence dépend du téléphone ; en mode normal l'analyse est plafonnée à 20 images/s. Le mode économie de batterie réduit la cadence.
- **Détections imprécises** : le modèle 320 px est optimisé pour la vitesse ; ajuste le seuil de confiance et vérifie que le jeu est bien en plein écran.

---

## 8. Limites connues

- Application prévue pour Android 8.0+ (minSdk 26), optimisée pour Android 13.
- La capture analyse l'écran entier ; les éléments d'interface du jeu peuvent parfois être détectés comme `person`/`head` selon le seuil.
- Le modèle ne fournit pas de NMS : le NMS par classe est appliqué côté application.
- L'overlay étant affiché à l'écran, il fait partie de l'image capturée par MediaProjection (ses traits fins et son petit panneau peuvent apparaître dans l'analyse, sans effet notable en pratique).
- Le délégué GPU TFLite est optionnel et expérimental : le modèle fourni a une entrée NCHW que tous les GPU ne prennent pas en charge, d'où le repli CPU automatique.
- Aucun test d'exécution sur appareil n'est automatisé dans ce dépôt ; la compilation est vérifiée à chaque push par GitHub Actions. Les fonctionnalités runtime (capture, overlay, rotation, inférence) doivent être validées sur le téléphone.

---

## 9. Crédits

- Modèle : `fps_player_detector_yolo26n_320.tflite` — Ultralytics YOLO26n (AGPL-3.0), poids publiés par `alhsryahmd266-jpg/aim-models` (release `fps-player-detector`), entraînés sur le dataset `aipubg/pubg-lmzib` (Roboflow Universe, CC BY 4.0).
- Runtime : TensorFlow Lite 2.14.0 (CPU + délégué GPU).
- Interface : Material Components for Android 1.12.0 (Material 3).
