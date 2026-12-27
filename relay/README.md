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
3. Copier l'URL affichée par Wrangler et la coller dans **SandboxMCP → Paramètres → MCP en ligne (Relais)** puis appuyer sur **Enregistrer**.

## Utilisation dans n'importe quel client MCP en ligne
- **Sans header (1 seule URL à coller)** : `<URL_DU_WORKER>/mcp/<TOKEN>`
- **Avec header Bearer** : URL `<URL_DU_WORKER>/mcp` + header `Authorization: Bearer <TOKEN>`
