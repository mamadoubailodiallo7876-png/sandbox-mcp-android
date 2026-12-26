# SandboxMCP (Android — V1 avec Shizuku)

Application Android qui crée un **écran virtuel caché en arrière-plan** et expose un **serveur MCP local** (`http://127.0.0.1:8080/mcp`) pour permettre à **Claude Code** (dans Termux, sur le **même téléphone**) de lancer et manipuler des applications sans toucher à ton écran principal.

## Prérequis (100 % sur le téléphone, sans PC ni root)
- Android 11 ou plus récent
- Application **Shizuku** installée et démarrée via **Débogage sans fil**
- **Termux** avec **Claude Code**

## Installation & Démarrage
1. Compiler l'APK :
   ```bash
   gradle assembleDebug
   ```
   L'APK se trouve dans `app/build/outputs/apk/debug/app-debug.apk`.
2. Installer l'APK sur le téléphone.
3. Activer le **Débogage sans fil** dans *Options pour les développeurs* et appairer **Shizuku** (une seule fois).
4. Ouvrir **SandboxMCP** :
   - Appuyer sur **Autoriser / Connecter Shizuku**
   - Appuyer sur **Démarrer** (lance l'écran virtuel caché et le serveur MCP dans un service persistant)
   - *(Optionnel)* Activer **Notifications** pour permettre la lecture et la réponse en arrière-plan
5. Appuyer sur **Copier la commande** et la coller dans **Termux** :
   ```bash
   claude mcp add --transport http sandbox-mcp http://127.0.0.1:8080/mcp --header "Authorization: Bearer <TOKEN>"
   ```

## Outils MCP exposés
| Outil | Description |
| --- | --- |
| `list_apps` | Liste les applications installées |
| `launch_app` | Lance une application sur l'écran virtuel caché |
| `stop_app` | Arrête une application |
| `get_ui_tree` | Lit les éléments UI visibles (texte, boutons, coordonnées) |
| `get_screenshot` | Capture PNG de l'écran virtuel caché |
| `tap` | Clic aux coordonnées `(x, y)` sur l'écran caché |
| `swipe` | Glissement / scroll sur l'écran caché |
| `type_text` | Saisie de texte sur l'écran caché |
| `press_key` | Touche système (`back`, `home`, `enter`, etc.) |
| `list_notifications` | Liste les notifications actives |
| `reply_notification` | Répond directement à une notification en arrière-plan |

## Limites connues
- Après un redémarrage du téléphone, il faut réactiver le **Débogage sans fil** (avec Wi-Fi actif) et relancer **Shizuku**.
- Certaines applications avec protection écran (`FLAG_SECURE`, banques, DRM) peuvent apparaître noires sur les captures.
- Les données/comptes utilisés sont ceux du téléphone (V2 pourra ajouter un **Work Profile** pour les séparer).
