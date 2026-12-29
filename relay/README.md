# Relais MCP en ligne (Cloudflare Worker gratuit)

Ce relais expose votre serveur **SandboxMCP** Android en HTTPS, et ne répond **que lorsque vous appuyez sur Exécuter** dans l'application Android.

## Déploiement en 1 minute (gratuit)

1. Installer Wrangler (sur PC ou dans Termux) :
   ```bash
   npm install -g wrangler
   wrangler login
   ```
2. Déployer le relais depuis le dossier `relay/` :
   ```bash
   cd relay
   wrangler deploy
   ```
3. *(Recommandé)* Restreindre le relais à votre propre token via son hash SHA-256 :
   ```bash
   # Calculer le hash SHA-256 hex du token affiché dans l'app Android
   printf '%s' '<TOKEN>' | sha256sum
   wrangler secret put ALLOWED_TOKEN_HASHES
   ```
   Plusieurs hashes peuvent être séparés par des virgules.
4. *(Optionnel)* Autoriser une origine web précise pour CORS (par défaut aucun en-tête `Access-Control-Allow-Origin` n'est émis) :
   ```bash
   wrangler secret put ALLOWED_ORIGIN
   ```
5. Copier l'URL HTTPS affichée par Wrangler et la coller dans **SandboxMCP → Paramètres → MCP en ligne (Relais)** puis appuyer sur **OK**.

## Utilisation dans n'importe quel client MCP en ligne

- **Sans header (1 seule URL à coller)** : `<URL_DU_WORKER>/mcp/<TOKEN>`
- **Avec header Bearer (recommandé quand le client le supporte)** : `<URL_DU_WORKER>/mcp` + header `Authorization: Bearer <TOKEN>`
- **Format du token** : 32 à 64 caractères hexadécimaux (généré automatiquement en 256 bits par l'app Android).
- **WebSocket téléphone (`/ws`)** : authentifié uniquement par header `Authorization: Bearer <TOKEN>` (`?token=...` refusé).

## Tests locaux

```bash
node --check relay/src/index.js && node --test relay/test/index.test.mjs
```
