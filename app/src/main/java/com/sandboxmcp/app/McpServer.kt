package com.sandboxmcp.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * JSON-RPC 2.0 MCP tool engine invoked by RelayClient when online relay mode is active.
 */
class McpServer(private val context: Context) {

    private data class SessionInfo(val id: String, val label: String, val displayId: Int, val createdAtMs: Long, @Volatile var lastUsedMs: Long)
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, SessionInfo>()
    private val sessionMutex = Mutex()
    private val maxSessions = 4
    private val sessionIdleTimeoutMs = 10 * 60 * 1000L

    private val externalHttpClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = Dns.SYSTEM.lookup(hostname)
                if (addresses.isEmpty()) {
                    throw SecurityException("Impossible de résoudre l'hôte: $hostname")
                }
                for (addr in addresses) {
                    if (!SecurityValidators.isPublicIpAddress(addr)) {
                        throw SecurityException("Adresse IP non publique interdite pour '$hostname': ${addr.hostAddress}")
                    }
                }
                return addresses
            }
        })
        .build()

    @Volatile
    private var running: Boolean = false
    private val jsonFormat = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }

    val isRunning: Boolean
        get() = running

    suspend fun handleRawJsonRpc(rawBody: String): Pair<Int, String> {
        val body = try {
            jsonFormat.parseToJsonElement(rawBody).jsonObject
        } catch (t: Throwable) {
            val err = rpcError(null, -32700, "JSON invalide: ${t.message}")
            return 400 to jsonFormat.encodeToString(err)
        }

        val id = body["id"]
        val method = body["method"]?.jsonPrimitive?.contentOrNull
        val params = body["params"] as? JsonObject

        if (id == null && method?.startsWith("notifications/") == true) {
            return 202 to ""
        }

        val response: JsonObject? = when (method) {
            "initialize" -> buildJsonObject {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id)
                putJsonObject("result") {
                    put("protocolVersion", "2025-03-26")
                    putJsonObject("capabilities") {
                        putJsonObject("tools") {}
                    }
                    putJsonObject("serverInfo") {
                        put("name", "sandbox-mcp-android")
                        put("version", BuildConfig.VERSION_NAME)
                    }
                }
            }

            "notifications/initialized" -> null

            "ping" -> buildJsonObject {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id)
                putJsonObject("result") {}
            }

            "tools/list" -> buildJsonObject {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id)
                putJsonObject("result") {
                    put("tools", buildToolsList())
                }
            }

            "tools/call" -> handleToolCall(id, params)

            else -> rpcError(id, -32601, "Méthode non supportée: $method")
        }

        return if (response == null) {
            202 to ""
        } else {
            200 to jsonFormat.encodeToString(response)
        }
    }

    fun start() {
        if (running) return
        running = true
        AppLogs.log("Moteur MCP démarré")
    }

    fun stop() {
        val activeSessions = sessions.values.toList()
        sessions.clear()
        for (session in activeSessions) {
            ShizukuBridge.releaseSessionDisplaySync(session.displayId)
        }
        clearAllActivePackages()
        running = false
        AppLogs.log("Moteur MCP arrêté")
    }

    private fun buildToolsList(): JsonArray = buildJsonArray {
        add(toolDef("create_session", "Crée un écran virtuel isolé dédié à une session IA (max 4, expiration 10 min d'inactivité).", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("label") {
                    put("type", "string")
                    put("description", "Nom ou étiquette optionnel de la session.")
                }
            }
        }))

        add(toolDef("close_session", "Ferme et libère l'écran virtuel d'une session IA.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de la session à fermer.")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("session_id")) }
        }))

        add(toolDef("list_sessions", "Liste les sessions multi-écrans actives (après nettoyage des sessions expirées).", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {}
        }, readOnly = true))

        add(toolDef("list_apps", "Liste les applications épinglées dans le tiroir du sandbox.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("include_system") {
                    put("type", "boolean")
                    put("description", "Inclure les applications système épinglées dans le tiroir (défaut: false).")
                }
                putJsonObject("drawer_only") {
                    put("type", "boolean")
                    put("description", "Conservé pour compatibilité ; seules les applications du tiroir sont retournées (défaut: true).")
                }
            }
        }, readOnly = true))

        add(toolDef("launch_app", "Lance une application sur l'écran virtuel caché sans toucher à l'écran principal.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("package_name") {
                    put("type", "string")
                    put("description", "Nom du package Android (ex. com.android.chrome).")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("package_name")) }
        }))

        add(toolDef("stop_app", "Arrête de force une application en cours d'exécution.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("package_name") {
                    put("type", "string")
                    put("description", "Nom du package Android à arrêter.")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("package_name")) }
        }))

        add(toolDef("get_ui_tree", "Retourne les éléments visibles (texte, boutons, coordonnées centerX/centerY) de l'écran virtuel.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
            }
        }, readOnly = true))

        add(toolDef("get_screenshot", "Capture l'écran virtuel caché (image base64 + résumé).", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("include_base64") {
                    put("type", "boolean")
                    put("description", "Inclure les données base64 dans le bloc texte pour les clients MCP qui filtrent les blocs image (défaut: false).")
                }
            }
        }, readOnly = true))

        add(toolDef("tap", "Simule un clic sur l'écran virtuel caché aux coordonnées (x, y). Peut renvoyer directement le nouvel arbre UI si return_ui=true.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("x") { put("type", "integer") }
                putJsonObject("y") { put("type", "integer") }
                putJsonObject("return_ui") {
                    put("type", "boolean")
                    put("description", "Si true, attend wait_ms puis renvoie directement le nouvel arbre UI (évite un second appel).")
                }
                putJsonObject("wait_ms") {
                    put("type", "integer")
                    put("description", "Délai avant lecture UI quand return_ui=true (défaut: 400, 100..3000 ms).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("x"))
                add(JsonPrimitive("y"))
            }
        }))

        add(toolDef("long_press", "Effectue un appui long aux coordonnées (x, y) sur l'écran virtuel.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("x") { put("type", "integer") }
                putJsonObject("y") { put("type", "integer") }
                putJsonObject("duration_ms") {
                    put("type", "integer")
                    put("description", "Durée en millisecondes (défaut: 800, 300..5000).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("x"))
                add(JsonPrimitive("y"))
            }
        }))

        add(toolDef("tap_text", "Clique sur un élément visible de l'écran virtuel par texte, contentDesc ou resourceId. Peut renvoyer directement le nouvel arbre UI si return_ui=true.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("query") {
                    put("type", "string")
                    put("description", "Texte, contentDesc ou resourceId à rechercher.")
                }
                putJsonObject("exact") {
                    put("type", "boolean")
                    put("description", "Correspondance exacte (insensible à la casse) si true (défaut: false).")
                }
                putJsonObject("index") {
                    put("type", "integer")
                    put("description", "Index de l'élément à cliquer si plusieurs résultats (défaut: 0).")
                }
                putJsonObject("return_ui") {
                    put("type", "boolean")
                    put("description", "Si true, attend wait_ms puis renvoie directement le nouvel arbre UI (évite un second appel).")
                }
                putJsonObject("wait_ms") {
                    put("type", "integer")
                    put("description", "Délai avant lecture UI quand return_ui=true (défaut: 400, 100..3000 ms).")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("query")) }
        }))

        add(toolDef("wait_for", "Attend qu'un élément correspondant à query apparaisse (mode='appear') ou disparaisse (mode='disappear') sur l'écran virtuel.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("query") {
                    put("type", "string")
                    put("description", "Texte, contentDesc ou resourceId à surveiller.")
                }
                putJsonObject("mode") {
                    put("type", "string")
                    put("description", "'appear' (défaut) pour attendre l'apparition, ou 'disappear' pour attendre la disparition.")
                }
                putJsonObject("timeout_ms") {
                    put("type", "integer")
                    put("description", "Délai maximal d'attente en millisecondes (défaut: 5000, max: 60000).")
                }
                putJsonObject("exact") {
                    put("type", "boolean")
                    put("description", "Correspondance exacte (insensible à la casse) si true (défaut: false).")
                }
                putJsonObject("return_ui") {
                    put("type", "boolean")
                    put("description", "Si true, inclut l'arbre UI complet dès que la condition est remplie.")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("query")) }
        }, readOnly = true))

        add(toolDef("swipe", "Simule un glissement / scroll sur l'écran virtuel caché.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("x1") { put("type", "integer") }
                putJsonObject("y1") { put("type", "integer") }
                putJsonObject("x2") { put("type", "integer") }
                putJsonObject("y2") { put("type", "integer") }
                putJsonObject("duration_ms") {
                    put("type", "integer")
                    put("description", "Durée en millisecondes (défaut: 300).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("x1"))
                add(JsonPrimitive("y1"))
                add(JsonPrimitive("x2"))
                add(JsonPrimitive("y2"))
            }
        }))

        add(toolDef("type_text", "Saisit du texte dans le champ actif de l'écran virtuel caché.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("text") { put("type", "string") }
            }
            putJsonArray("required") { add(JsonPrimitive("text")) }
        }))

        add(toolDef("press_key", "Envoie une touche système sur l'écran virtuel (back, home, enter, del, tab, recents ou keycode numérique).", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("key") { put("type", "string") }
            }
            putJsonArray("required") { add(JsonPrimitive("key")) }
        }))

        add(toolDef("get_status", "Retourne l'état complet du sandbox (Shizuku, écran virtuel, notifications, tiroir d'applications et profil isolé).", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {}
        }, readOnly = true))

        add(toolDef("list_notifications", "Liste les notifications actives du téléphone (lecture en arrière-plan).", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {}
        }, readOnly = true))

        add(toolDef("reply_notification", "Répond directement à une notification compatible en arrière-plan.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("key") {
                    put("type", "string")
                    put("description", "Clé retournée par list_notifications.")
                }
                putJsonObject("text") {
                    put("type", "string")
                    put("description", "Texte de la réponse.")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("key"))
                add(JsonPrimitive("text"))
            }
        }))

        add(toolDef("run_batch", "Enchaîne plusieurs actions MCP (launch_app, stop_app, share_file_to_app, get_foreground_app, tap, tap_text, long_press, swipe, type_text, press_key, wait_for, get_ui_tree, sleep) localement en un seul appel sur l'écran virtuel.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel partagé par défaut avec les actions du lot (défaut: écran principal).")
                }
                putJsonObject("actions") {
                    put("type", "array")
                    put("description", "Liste ordonnée d'actions MCP à exécuter (max 25).")
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("tool") {
                                put("type", "string")
                                put("description", "Nom de l'outil MCP à appeler.")
                            }
                            putJsonObject("args") {
                                put("type", "object")
                                put("description", "Arguments JSON passés à l'outil.")
                            }
                        }
                        putJsonArray("required") { add(JsonPrimitive("tool")) }
                    }
                }
                putJsonObject("stop_on_error") {
                    put("type", "boolean")
                    put("description", "Arrêter immédiatement le lot au premier échec (défaut: true).")
                }
            }
            putJsonArray("required") { add(JsonPrimitive("actions")) }
        }))

        add(toolDef("push_file", "Dépose un fichier (audio, image, PDF, etc.) encodé en Base64 dans le stockage partagé du téléphone (/sdcard/Download, Music, Documents, Pictures, Movies ou DCIM) et l'indexe pour WhatsApp/Galerie.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("filename") {
                    put("type", "string")
                    put("description", "Nom du fichier (ex. \"message.mp3\", sans chemin).")
                }
                putJsonObject("content_base64") {
                    put("type", "string")
                    put("description", "Contenu binaire encodé en Base64 (max 5 Mo décodé).")
                }
                putJsonObject("folder") {
                    put("type", "string")
                    put("description", "Sous-dossier autorisé parmi \"Download\", \"Music\", \"Documents\", \"Pictures\", \"Movies\", \"DCIM\" (défaut: \"Download\").")
                }
                putJsonObject("scan_media") {
                    put("type", "boolean")
                    put("description", "Indexer le fichier dans MediaStore (défaut: true).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("filename"))
                add(JsonPrimitive("content_base64"))
            }
        }, readOnly = false))

        add(toolDef("push_file_from_url", "Télécharge un fichier (audio, image, PDF, etc.) depuis une URL HTTPS publique dans le stockage isolé du sandbox (Download, Music, Documents, Pictures, Movies ou DCIM) et l'indexe pour WhatsApp/Galerie.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("url") {
                    put("type", "string")
                    put("description", "URL HTTPS publique directe du fichier à télécharger (max 25 Mo, adresses locales/privées interdites).")
                }
                putJsonObject("filename") {
                    put("type", "string")
                    put("description", "Nom du fichier de destination (ex. \"vocal.mp3\", sans chemin).")
                }
                putJsonObject("folder") {
                    put("type", "string")
                    put("description", "Sous-dossier autorisé parmi \"Download\", \"Music\", \"Documents\", \"Pictures\", \"Movies\", \"DCIM\" (défaut: \"Download\").")
                }
                putJsonObject("scan_media") {
                    put("type", "boolean")
                    put("description", "Indexer le fichier dans MediaStore (défaut: true).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("url"))
                add(JsonPrimitive("filename"))
            }
        }, readOnly = false))
        add(toolDef("push_file_chunk", "Transfère un fichier par petits morceaux Base64 directement vers le téléphone (sans URL externe ni hébergeur tiers). Appeler avec finalize=true sur le dernier morceau.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("upload_id") {
                    put("type", "string")
                    put("description", "Identifiant unique du transfert (lettres, chiffres, - ou _).")
                }
                putJsonObject("chunk_base64") {
                    put("type", "string")
                    put("description", "Morceau binaire encodé en Base64.")
                }
                putJsonObject("append") {
                    put("type", "boolean")
                    put("description", "Ajouter au transfert existant (true) ou repartir de zéro (false, défaut).")
                }
                putJsonObject("finalize") {
                    put("type", "boolean")
                    put("description", "Si true, finalise et dépose le fichier dans le profil isolé (défaut: false).")
                }
                putJsonObject("filename") {
                    put("type", "string")
                    put("description", "Nom du fichier final (requis quand finalize=true).")
                }
                putJsonObject("folder") {
                    put("type", "string")
                    put("description", "Sous-dossier autorisé parmi \"Download\", \"Music\", \"Documents\", \"Pictures\", \"Movies\", \"DCIM\" (défaut: \"Download\").")
                }
                putJsonObject("scan_media") {
                    put("type", "boolean")
                    put("description", "Indexer le fichier dans MediaStore (défaut: true).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("upload_id"))
                add(JsonPrimitive("chunk_base64"))
            }
        }, readOnly = false))

        add(toolDef("list_sandbox_files", "Liste les fichiers présents dans le profil isolé (sandboxUserId) via MediaStore.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("folder") {
                    put("type", "string")
                    put("description", "Dossier parmi \"Download\", \"Music\", \"Documents\", \"Pictures\", \"Movies\", \"DCIM\", \"all\" (défaut: \"all\").")
                }
                putJsonObject("limit") {
                    put("type", "integer")
                    put("description", "Nombre maximal de fichiers à retourner (défaut: 30, max: 100).")
                }
            }
        }, readOnly = true))

        add(toolDef("list_app_media", "Liste les fichiers et médias (y compris dans les dossiers contenant .nomedia) dans /storage/emulated/<sandboxUserId>/Android/media/<packageName>/ pour les applications épinglées dans le tiroir.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("package_name") {
                    put("type", "string")
                    put("description", "Nom de paquet d'une application épinglée dans le tiroir (optionnel; si omis, scanne toutes les applications épinglées).")
                }
                putJsonObject("limit") {
                    put("type", "integer")
                    put("description", "Nombre maximal de fichiers à retourner (défaut: 40, max: 100).")
                }
            }
        }, readOnly = true))

        add(toolDef("pull_app_media_chunk", "Lit un morceau d'octets encodé en Base64 d'un fichier dans /storage/emulated/<sandboxUserId>/Android/media/<packageName>/ (y compris les médias cachés par .nomedia) pour les applications épinglées dans le tiroir.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") {
                    put("type", "string")
                    put("description", "Chemin absolu du fichier dans /storage/emulated/<sandboxUserId>/Android/media/<packageName>/.")
                }
                putJsonObject("offset") {
                    put("type", "integer")
                    put("description", "Décalage en octets à partir du début du fichier (défaut: 0).")
                }
                putJsonObject("length") {
                    put("type", "integer")
                    put("description", "Nombre d'octets à lire (défaut: 24576, max: 49152).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("path"))
            }
        }, readOnly = true))

        add(toolDef("pull_file_chunk", "Lit un morceau d'octets encodé en Base64 d'un fichier MediaStore (content://media/external/...) du profil isolé sans charger tout le fichier en mémoire.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("uri") {
                    put("type", "string")
                    put("description", "URI MediaStore du fichier (doit commencer par content://media/external/).")
                }
                putJsonObject("offset") {
                    put("type", "integer")
                    put("description", "Décalage en octets à partir du début du fichier (défaut: 0).")
                }
                putJsonObject("length") {
                    put("type", "integer")
                    put("description", "Nombre d'octets à lire (défaut: 24576, max: 49152).")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("uri"))
            }
        }, readOnly = true))

        add(toolDef("get_foreground_app", "Retourne le package et l'activité actuellement au premier plan sur l'écran virtuel du sandbox ainsi que l'état du clavier.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
            }
        }, readOnly = true))

        add(toolDef("share_file_to_app", "Partage directement un fichier MediaStore du sandbox (content://media/external/...) vers une application épinglée (ex. TikTok, YouTube, CapCut) via ACTION_SEND sur l'écran virtuel.", buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("session_id") {
                    put("type", "string")
                    put("description", "ID de session optionnel (défaut: écran principal).")
                }
                putJsonObject("uri") {
                    put("type", "string")
                    put("description", "URI MediaStore du fichier dans le sandbox (ex. content://media/external/video/media/123, obtenue via list_sandbox_files).")
                }
                putJsonObject("package_name") {
                    put("type", "string")
                    put("description", "Nom de package de l'application cible épinglée dans le tiroir (ex. com.zhiliaoapp.musically, com.google.android.youtube, com.lemon.lvoverseas).")
                }
                putJsonObject("mime_type") {
                    put("type", "string")
                    put("description", "Type MIME optionnel (ex. video/mp4, image/jpeg). Auto-détecté depuis MediaStore si omis.")
                }
            }
            putJsonArray("required") {
                add(JsonPrimitive("uri"))
                add(JsonPrimitive("package_name"))
            }
        }))
    }

    private suspend fun handleToolCall(id: JsonElement?, params: JsonObject?): JsonObject {
        val name = params?.get("name")?.jsonPrimitive?.contentOrNull
            ?: return rpcError(id, -32602, "Paramètre 'name' manquant")
        val args = params["arguments"]?.jsonObject ?: buildJsonObject {}

        AppLogs.log("MCP tool → $name")

        return try {
            val resultContent = when (name) {
                "create_session" -> {
                    cleanupExpiredSessions()
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    sessionMutex.withLock {
                        cleanupExpiredSessions()
                        if (sessions.size >= maxSessions) {
                            return toolError(id, "Limite atteinte ($maxSessions sessions actives max).")
                        }
                        val label = args["label"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val sid = "s" + java.util.UUID.randomUUID().toString().take(8)
                        val did = ShizukuBridge.createSessionDisplay("Sandbox-$sid")
                        if (did < 0) {
                            return toolError(id, "Impossible de créer l'écran virtuel de session.")
                        }
                        val now = System.currentTimeMillis()
                        sessions[sid] = SessionInfo(sid, label, did, now, now)
                        textResult(buildJsonObject {
                            put("session_id", sid)
                            put("label", label)
                            put("displayId", did)
                            put("activeSessions", sessions.size)
                        }.toString())
                    }
                }

                "close_session" -> {
                    val sid = args["session_id"]?.jsonPrimitive?.contentOrNull?.trim()
                    if (sid.isNullOrEmpty()) return rpcError(id, -32602, "session_id requis")
                    val removed = sessions.remove(sid)
                        ?: return toolError(id, "Session '$sid' introuvable ou expirée.")
                    ShizukuBridge.releaseSessionDisplay(removed.displayId)
                    clearDisplayActivePackage(removed.displayId)
                    textResult("Session '$sid' fermée (displayId=${removed.displayId}).")
                }

                "list_sessions" -> {
                    cleanupExpiredSessions()
                    val now = System.currentTimeMillis()
                    val activeList = sessions.values.map { s ->
                        buildJsonObject {
                            put("session_id", s.id)
                            put("label", s.label)
                            put("displayId", s.displayId)
                            put("idleSeconds", (now - s.lastUsedMs) / 1000L)
                        }
                    }
                    textResult(buildJsonObject {
                        put("defaultDisplayId", SandboxDisplayManager.displayId.value)
                        put("maxSessions", maxSessions)
                        put("sessions", JsonArray(activeList))
                    }.toString())
                }

                "list_apps" -> {
                    val includeSystem = args["include_system"]?.jsonPrimitive?.booleanOrNull ?: false
                    val drawerOnly = args["drawer_only"]?.jsonPrimitive?.booleanOrNull ?: false
                    val pinned = AppConfig.getPinnedApps(context)
                    val apps = ShizukuBridge.listApps(includeSystem || drawerOnly)
                        .filter { pinned.contains(it.packageName) }
                        .map {
                            buildJsonObject {
                                put("packageName", it.packageName)
                                put("label", it.label)
                                put("inDrawer", pinned.contains(it.packageName))
                            }
                        }
                    textResult(JsonArray(apps).toString())
                }

                "launch_app" -> {
                    val pkg = args["package_name"]?.jsonPrimitive?.contentOrNull
                        ?: return rpcError(id, -32602, "package_name requis")
                    val pinned = AppConfig.getPinnedApps(context)
                    if (!pinned.contains(pkg)) {
                        return toolError(id, "Accès refusé : '$pkg' n'est pas sélectionnée dans le tiroir d'applications.")
                    }
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val res = ShizukuBridge.launchApp(pkg, displayId)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    markDisplayActivePackage(displayId, pkg)
                    delay(450)
                    formatCommandSuccess(res, "Application '$pkg' lancée en arrière-plan sur displayId=$displayId")
                }

                "stop_app" -> {
                    val pkg = args["package_name"]?.jsonPrimitive?.contentOrNull
                        ?: return rpcError(id, -32602, "package_name requis")
                    val pinned = AppConfig.getPinnedApps(context)
                    if (!pinned.contains(pkg)) {
                        return toolError(id, "Accès refusé : '$pkg' n'est pas sélectionnée dans le tiroir d'applications.")
                    }
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val res = ShizukuBridge.stopApp(pkg)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    markPackageStopped(pkg)
                    formatCommandSuccess(res, "Application '$pkg' arrêtée.")
                }

                "get_ui_tree" -> {
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val raw = ShizukuBridge.dumpUiTree(displayId)
                    val obj = try {
                        JSONObject(raw)
                    } catch (_: Throwable) {
                        return toolError(id, "Réponse UI invalide pour displayId=$displayId.")
                    }
                    if (!obj.optBoolean("ok", false)) {
                        val err = obj.optString("error", "Erreur inconnue")
                        return toolError(id, "Impossible de lire l'arbre UI de l'écran virtuel (displayId=$displayId) : $err")
                    }
                    val elements = obj.optJSONArray("elements")
                    val compacted = if (elements != null) compactUiElements(elements) else null
                    if (compacted == null || compacted.length() == 0) {
                        textResult("Aucun élément visible sur l'écran virtuel (displayId=$displayId). Lance d'abord une application avec launch_app.")
                    } else {
                        textResult(compacted.toString())
                    }
                }

                "get_screenshot" -> {
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val includeBase64 = args["include_base64"]?.jsonPrimitive?.booleanOrNull ?: false
                    val shot = ShizukuBridge.captureScreenshot(displayId)
                        ?: return toolError(id, "Aucune capture disponible sur displayId=$displayId (lance d'abord une app ou vérifie FLAG_SECURE).")
                    val sizeKb = ((shot.base64.length * 3) / 4) / 1024
                    val dims = if (shot.width > 0 && shot.height > 0) ", ${shot.width}x${shot.height}" else ""
                    val summary = "Capture de l'écran virtuel réussie (displayId=$displayId$dims, ${sizeKb} Ko, ${shot.mimeType})."
                    val textPayload = if (includeBase64) {
                        "$summary\nDATA_URI=data:${shot.mimeType};base64,${shot.base64}"
                    } else {
                        "$summary Si votre client MCP ne transmet pas les blocs image, appelez get_screenshot avec include_base64=true ou utilisez get_ui_tree."
                    }
                    buildJsonArray {
                        add(buildJsonObject {
                            put("type", "image")
                            put("data", shot.base64)
                            put("mimeType", shot.mimeType)
                        })
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", textPayload)
                        })
                    }
                }

                "tap" -> {
                    val x = args["x"]?.jsonPrimitive?.intOrNull
                    val y = args["y"]?.jsonPrimitive?.intOrNull
                    if (x == null || y == null) return rpcError(id, -32602, "x et y requis")
                    val returnUi = args["return_ui"]?.jsonPrimitive?.booleanOrNull ?: false
                    val waitMs = (args["wait_ms"]?.jsonPrimitive?.intOrNull ?: 400).coerceIn(100, 3000)
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val res = ShizukuBridge.tap(x, y, displayId)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    if (returnUi) {
                        delay(waitMs.toLong())
                        val uiTree = dumpCompactUiTree(displayId)
                        textResult(buildJsonObject {
                            put("ok", true)
                            put("action", "Tap effectué à ($x, $y) sur displayId=$displayId")
                            put("displayId", displayId)
                            put("ui", uiTree)
                        }.toString())
                    } else {
                        formatCommandSuccess(res, "Tap effectué à ($x, $y) sur displayId=$displayId")
                    }
                }

                "long_press" -> {
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val x = args["x"]?.jsonPrimitive?.intOrNull
                    val y = args["y"]?.jsonPrimitive?.intOrNull
                    if (x == null || y == null) return rpcError(id, -32602, "x et y requis")
                    val durationMs = (args["duration_ms"]?.jsonPrimitive?.intOrNull ?: 800).coerceIn(300, 5000)
                    val res = ShizukuBridge.longPress(x, y, durationMs, displayId)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    formatCommandSuccess(res, "Appui long ($durationMs ms) effectué en ($x, $y).")
                }

                "tap_text" -> {
                    val query = args["query"]?.jsonPrimitive?.contentOrNull?.trim()
                    if (query.isNullOrEmpty()) return rpcError(id, -32602, "query requis")
                    val exact = args["exact"]?.jsonPrimitive?.booleanOrNull ?: false
                    val index = args["index"]?.jsonPrimitive?.intOrNull ?: 0
                    val returnUi = args["return_ui"]?.jsonPrimitive?.booleanOrNull ?: false
                    val waitMs = (args["wait_ms"]?.jsonPrimitive?.intOrNull ?: 400).coerceIn(100, 3000)
                    if (index < 0) return toolError(id, "index doit être >= 0.")
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val (matches, err) = findUiElements(displayId, query, exact)
                    if (err != null) return toolError(id, err)
                    if (matches.isEmpty()) {
                        return toolError(id, "Aucun élément trouvé pour '$query' sur displayId=$displayId.")
                    }
                    if (index >= matches.size) {
                        return toolError(id, "Index $index hors limites (${matches.size} élément(s) trouvé(s) pour '$query').")
                    }
                    val target = matches[index]
                    val x = target.optInt("centerX", -1)
                    val y = target.optInt("centerY", -1)
                    if (x < 0 || y < 0) {
                        return toolError(id, "Coordonnées invalides pour l'élément '$query'.")
                    }
                    val label = target.optString("text").ifBlank {
                        target.optString("contentDesc").ifBlank { target.optString("resourceId", query) }
                    }
                    val res = ShizukuBridge.tap(x, y, displayId)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    if (returnUi) {
                        delay(waitMs.toLong())
                        val uiTree = dumpCompactUiTree(displayId)
                        textResult(buildJsonObject {
                            put("ok", true)
                            put("action", "Tap effectué sur '$label' à ($x, $y) sur displayId=$displayId")
                            put("displayId", displayId)
                            put("ui", uiTree)
                        }.toString())
                    } else {
                        formatCommandSuccess(res, "Tap effectué sur '$label' à ($x, $y) sur displayId=$displayId")
                    }
                }

                "wait_for" -> {
                    val query = args["query"]?.jsonPrimitive?.contentOrNull?.trim()
                    if (query.isNullOrEmpty()) return rpcError(id, -32602, "query requis")
                    val mode = args["mode"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: "appear"
                    if (mode != "appear" && mode != "disappear") {
                        return rpcError(id, -32602, "mode doit être 'appear' ou 'disappear'")
                    }
                    val timeoutMs = (args["timeout_ms"]?.jsonPrimitive?.intOrNull ?: 5000).coerceIn(500, 60000)
                    val exact = args["exact"]?.jsonPrimitive?.booleanOrNull ?: false
                    val returnUi = args["return_ui"]?.jsonPrimitive?.booleanOrNull ?: false
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val startTime = System.currentTimeMillis()
                    var matchedEl: JSONObject? = null
                    var satisfied = false
                    var elapsedMs = 0L
                    while (true) {
                        val (matches, err) = findUiElements(displayId, query, exact)
                        elapsedMs = System.currentTimeMillis() - startTime
                        if (err != null) return toolError(id, err)
                        if (mode == "appear" && matches.isNotEmpty()) {
                            matchedEl = matches.first()
                            satisfied = true
                            break
                        }
                        if (mode == "disappear" && matches.isEmpty()) {
                            satisfied = true
                            break
                        }
                        if (elapsedMs >= timeoutMs) break
                        delay(600)
                    }
                    val uiTree = if (satisfied && returnUi) dumpCompactUiTree(displayId) else null
                    textResult(buildJsonObject {
                        put("ok", satisfied)
                        put("found", if (mode == "appear") satisfied else !satisfied)
                        put("mode", mode)
                        put("elapsedMs", elapsedMs)
                        put("query", query)
                        if (matchedEl != null) put("match", matchedEl.toString())
                        if (uiTree != null) put("ui", uiTree)
                    }.toString())
                }

                "swipe" -> {
                    val x1 = args["x1"]?.jsonPrimitive?.intOrNull
                    val y1 = args["y1"]?.jsonPrimitive?.intOrNull
                    val x2 = args["x2"]?.jsonPrimitive?.intOrNull
                    val y2 = args["y2"]?.jsonPrimitive?.intOrNull
                    val duration = args["duration_ms"]?.jsonPrimitive?.intOrNull ?: 300
                    if (x1 == null || y1 == null || x2 == null || y2 == null) {
                        return rpcError(id, -32602, "x1, y1, x2, y2 requis")
                    }
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val res = ShizukuBridge.swipe(x1, y1, x2, y2, duration, displayId)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    formatCommandSuccess(res, "Swipe ($x1,$y1) -> ($x2,$y2) effectué.")
                }

                "type_text" -> {
                    val text = args["text"]?.jsonPrimitive?.contentOrNull
                        ?: return rpcError(id, -32602, "text requis")
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val res = ShizukuBridge.typeText(text, displayId)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    formatCommandSuccess(res, "Texte saisi.")
                }

                "press_key" -> {
                    val key = args["key"]?.jsonPrimitive?.contentOrNull
                        ?: return rpcError(id, -32602, "key requis")
                    val validatedKey = SecurityValidators.validateKeyInput(key)
                        ?: return toolError(id, "Touche invalide: '$key'.")
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val res = ShizukuBridge.pressKey(validatedKey, displayId)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    formatCommandSuccess(res, "Touche '$key' envoyée.")
                }

                "get_status" -> {
                    val st = ShizukuBridge.status.value
                    textResult(buildJsonObject {
                        put("serverRunning", isRunning)
                        put("displayId", SandboxDisplayManager.displayId.value)
                        put("displayRunning", SandboxDisplayManager.isRunning)
                        putJsonObject("shizuku") {
                            put("binderAlive", st.binderAlive)
                            put("permissionGranted", st.permissionGranted)
                            put("serviceBound", st.serviceBound)
                            put("detail", st.detail)
                        }
                        put("notificationsConnected", SandboxNotificationListener.isConnected)
                        put("pinnedAppsCount", AppConfig.getPinnedApps(context).size)
                        put("isolationEnabled", AppConfig.isIsolationEnabled(context))
                        put("sandboxUserId", AppConfig.getSandboxUserId(context))
                    }.toString())
                }

                "list_notifications" -> {
                    if (!SandboxNotificationListener.isConnected) {
                        return toolError(id, "Accès aux notifications non activé dans les réglages Android.")
                    }
                    val pinned = AppConfig.getPinnedApps(context)
                    val notifs = SandboxNotificationListener.listNotifications()
                        .filter { pinned.contains(it.packageName) && (!AppConfig.isIsolationEnabled(context) || AppConfig.getSandboxUserId(context) <= 0 || it.userId == AppConfig.getSandboxUserId(context)) }
                    textResult(jsonFormat.encodeToString(notifs))
                }

                "reply_notification" -> {
                    val key = args["key"]?.jsonPrimitive?.contentOrNull
                        ?: return rpcError(id, -32602, "key requis")
                    val text = args["text"]?.jsonPrimitive?.contentOrNull
                        ?: return rpcError(id, -32602, "text requis")
                    if (!SandboxNotificationListener.isConnected) {
                        return toolError(id, "Accès aux notifications non activé.")
                    }
                    val pinned = AppConfig.getPinnedApps(context)
                    val targetNotif = SandboxNotificationListener.listNotifications().find { it.key == key }
                    if (targetNotif == null || !pinned.contains(targetNotif.packageName) || (AppConfig.isIsolationEnabled(context) && AppConfig.getSandboxUserId(context) > 0 && targetNotif.userId != AppConfig.getSandboxUserId(context))) {
                        return toolError(id, "Accès refusé : cette notification n'appartient pas à une application sélectionnée dans le tiroir.")
                    }
                    val ok = SandboxNotificationListener.replyToNotification(key, text)
                    if (!ok) {
                        return toolError(id, "Impossible de répondre à cette notification.")
                    }
                    textResult("Réponse envoyée.")
                }

                "run_batch" -> {
                    val actions = args["actions"] as? JsonArray
                        ?: return rpcError(id, -32602, "actions requis")
                    if (actions.isEmpty()) {
                        return toolError(id, "actions ne peut pas être vide.")
                    }
                    if (actions.size > 25) {
                        return toolError(id, "Maximum 25 actions par lot run_batch.")
                    }
                    val defaultSessionId = args["session_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    val stopOnError = args["stop_on_error"]?.jsonPrimitive?.booleanOrNull ?: true
                    val results = mutableListOf<JsonObject>()
                    var allOk = true
                    var completed = 0
                    for ((index, item) in actions.withIndex()) {
                        val actionObj = item as? JsonObject
                        val actionTool = actionObj?.get("tool")?.jsonPrimitive?.contentOrNull?.trim()
                        if (actionTool.isNullOrEmpty()) {
                            allOk = false
                            results.add(buildJsonObject {
                                put("index", index)
                                put("ok", false)
                                put("error", "Champ 'tool' manquant ou invalide.")
                            })
                            if (stopOnError) break
                            continue
                        }
                        if (actionTool == "run_batch") {
                            allOk = false
                            results.add(buildJsonObject {
                                put("index", index)
                                put("tool", actionTool)
                                put("ok", false)
                                put("error", "Récursion interdite : run_batch ne peut pas appeler run_batch.")
                            })
                            if (stopOnError) break
                            continue
                        }
                        if (actionTool == "sleep") {
                            val rawArgs = actionObj["args"] as? JsonObject ?: buildJsonObject {}
                            val ms = (rawArgs["ms"]?.jsonPrimitive?.intOrNull ?: 500).coerceIn(50, 15000)
                            delay(ms.toLong())
                            completed++
                            results.add(buildJsonObject {
                                put("index", index)
                                put("tool", "sleep")
                                put("ok", true)
                                put("output", "Pause de ${ms}ms effectuée.")
                            })
                            continue
                        }
                        val rawArgs = actionObj["args"] as? JsonObject ?: buildJsonObject {}
                        val mergedArgs = if (defaultSessionId != null && !rawArgs.containsKey("session_id")) {
                            buildJsonObject {
                                rawArgs.forEach { (k, v) -> put(k, v) }
                                put("session_id", defaultSessionId)
                            }
                        } else {
                            rawArgs
                        }
                        val response = handleToolCall(id, buildJsonObject {
                            put("name", actionTool)
                            put("arguments", mergedArgs)
                        })
                        val rpcErrorObj = response["error"] as? JsonObject
                        val resultObj = response["result"] as? JsonObject
                        val isErr = rpcErrorObj != null || (resultObj?.get("isError")?.jsonPrimitive?.booleanOrNull == true)
                        if (isErr) {
                            allOk = false
                            val errText = rpcErrorObj?.get("message")?.jsonPrimitive?.contentOrNull
                                ?: (resultObj?.get("content") as? JsonArray)?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                                ?: "Erreur inconnue"
                            results.add(buildJsonObject {
                                put("index", index)
                                put("tool", actionTool)
                                put("ok", false)
                                put("error", errText)
                            })
                            if (stopOnError) break
                        } else {
                            completed++
                            val contentSummary = (resultObj?.get("content") as? JsonArray)?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                            results.add(buildJsonObject {
                                put("index", index)
                                put("tool", actionTool)
                                put("ok", true)
                                if (contentSummary != null) put("output", contentSummary)
                            })
                        }
                    }
                    val summary = buildJsonObject {
                        put("ok", allOk)
                        put("completed", completed)
                        put("total", actions.size)
                        putJsonArray("results") {
                            results.forEach { add(it) }
                        }
                    }
                    textResult(jsonFormat.encodeToString(summary))
                }

                "push_file" -> {
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val rawName = args["filename"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val safeName = SecurityValidators.sanitizeFilename(rawName)
                        ?: return toolError(id, "Paramètre 'filename' invalide.")
                    val allowedFolders = setOf("Download", "Music", "Documents", "Pictures", "Movies", "DCIM")
                    val rawFolder = args["folder"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val safeFolder = if (rawFolder in allowedFolders) rawFolder else "Download"
                    val scanMedia = args["scan_media"]?.jsonPrimitive?.booleanOrNull ?: true
                    val b64 = args["content_base64"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val bytes = try {
                        android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    } catch (e: Exception) {
                        return toolError(id, "Paramètre 'content_base64' invalide: ${e.message}")
                    }
                    if (bytes.isEmpty() || bytes.size > 5 * 1024 * 1024) {
                        return toolError(id, "Taille du fichier invalide (vide ou > 5 Mo).")
                    }
                    val tmpDir = context.getExternalFilesDir(null) ?: context.externalCacheDir ?: context.cacheDir
                    val tmp = java.io.File(tmpDir, "push_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}_$safeName")
                    try {
                        withContext(Dispatchers.IO) {
                            tmp.writeBytes(bytes)
                        }
                        val (ok, destOrErr) = copyTempFileToDest(tmp, safeFolder, safeName, scanMedia)
                        if (!ok) {
                            return toolError(id, destOrErr)
                        }
                        val out = buildJsonObject {
                            put("ok", true)
                            put("path", destOrErr)
                            put("bytes", bytes.size)
                        }
                        textResult(jsonFormat.encodeToString(out))
                    } finally {
                        withContext(Dispatchers.IO) { tmp.delete() }
                    }
                }

                "push_file_from_url" -> {
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val rawUrl = args["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val rawName = args["filename"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val safeName = SecurityValidators.sanitizeFilename(rawName)
                        ?: return toolError(id, "Paramètre 'filename' invalide.")
                    val allowedFolders = setOf("Download", "Music", "Documents", "Pictures", "Movies", "DCIM")
                    val rawFolder = args["folder"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val safeFolder = if (rawFolder in allowedFolders) rawFolder else "Download"
                    val scanMedia = args["scan_media"]?.jsonPrimitive?.booleanOrNull ?: true
                    val maxBytes = 25L * 1024L * 1024L
                    val tmpDir = context.getExternalFilesDir(null) ?: context.externalCacheDir ?: context.cacheDir
                    val tmp = java.io.File(tmpDir, "pushurl_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}_$safeName")
                    try {
                        val (totalBytes, dlErr) = downloadHttpsFile(rawUrl, tmp, maxBytes)
                        if (totalBytes == null) {
                            return toolError(id, dlErr ?: "Erreur téléchargement HTTPS.")
                        }
                        if (totalBytes <= 0L) {
                            return toolError(id, "Fichier téléchargé vide.")
                        }
                        val (ok, destOrErr) = copyTempFileToDest(tmp, safeFolder, safeName, scanMedia)
                        if (!ok) {
                            return toolError(id, destOrErr)
                        }
                        val out = buildJsonObject {
                            put("ok", true)
                            put("path", destOrErr)
                            put("bytes", totalBytes)
                        }
                        textResult(jsonFormat.encodeToString(out))
                    } catch (e: Exception) {
                        return toolError(id, "Erreur push_file_from_url: ${e.message}")
                    } finally {
                        withContext(Dispatchers.IO) { tmp.delete() }
                    }
                }

                "push_file_chunk" -> {
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val rawUploadId = args["upload_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val safeUploadId = rawUploadId.replace(Regex("[^a-zA-Z0-9_-]"), "").take(48)
                    if (safeUploadId.isEmpty()) {
                        return toolError(id, "Paramètre 'upload_id' invalide.")
                    }
                    val append = args["append"]?.jsonPrimitive?.booleanOrNull ?: false
                    val finalize = args["finalize"]?.jsonPrimitive?.booleanOrNull ?: false
                    val b64 = args["chunk_base64"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val bytes = try {
                        if (b64.isEmpty()) ByteArray(0) else android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    } catch (e: Exception) {
                        return toolError(id, "Paramètre 'chunk_base64' invalide: ${e.message}")
                    }
                    val maxBytes = 25L * 1024L * 1024L
                    val tmpDir = context.getExternalFilesDir(null) ?: context.externalCacheDir ?: context.cacheDir
                    val partFile = java.io.File(tmpDir, "chunk_${safeUploadId}.part")
                    val writeRes = withContext(Dispatchers.IO) {
                        // Purge stale partial uploads older than 1 hour.
                        val staleCutoff = System.currentTimeMillis() - 60L * 60L * 1000L
                        tmpDir.listFiles { f -> f.isFile && f.name.startsWith("chunk_") && f.name.endsWith(".part") }
                            ?.forEach { stale ->
                                if (stale.lastModified() < staleCutoff && stale.absolutePath != partFile.absolutePath) {
                                    stale.delete()
                                }
                            }
                        if (!append && partFile.exists()) {
                            partFile.delete()
                        }
                        val newTotal = (if (partFile.exists()) partFile.length() else 0L) + bytes.size
                        if (newTotal > maxBytes) {
                            partFile.delete()
                            return@withContext -1L
                        }
                        if (bytes.isNotEmpty()) {
                            java.io.FileOutputStream(partFile, append).use { it.write(bytes) }
                        }
                        if (partFile.exists()) partFile.length() else 0L
                    }
                    if (writeRes < 0L) {
                        return toolError(id, "Fichier trop volumineux (> 25 Mo).")
                    }
                    if (!finalize) {
                        val out = buildJsonObject {
                            put("ok", true)
                            put("upload_id", safeUploadId)
                            put("bytesReceived", writeRes)
                            put("finalized", false)
                        }
                        textResult(jsonFormat.encodeToString(out))
                    } else {
                        try {
                            if (writeRes <= 0L) {
                                return toolError(id, "Aucun octet reçu pour upload_id='$safeUploadId'.")
                            }
                            val rawName = args["filename"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                            val safeName = SecurityValidators.sanitizeFilename(rawName)
                                ?: return toolError(id, "Paramètre 'filename' requis et invalide lors de finalize=true.")
                            val allowedFolders = setOf("Download", "Music", "Documents", "Pictures", "Movies", "DCIM")
                            val rawFolder = args["folder"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                            val safeFolder = if (rawFolder in allowedFolders) rawFolder else "Download"
                            val scanMedia = args["scan_media"]?.jsonPrimitive?.booleanOrNull ?: true
                            val (ok, destOrErr) = copyTempFileToDest(partFile, safeFolder, safeName, scanMedia)
                            if (!ok) return toolError(id, destOrErr)
                            val out = buildJsonObject {
                                put("ok", true)
                                put("path", destOrErr)
                                put("bytes", writeRes)
                                put("finalized", true)
                            }
                            textResult(jsonFormat.encodeToString(out))
                        } finally {
                            withContext(Dispatchers.IO) { partFile.delete() }
                        }
                    }
                }
                "list_sandbox_files" -> {
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val isolated = AppConfig.isIsolationEnabled(context)
                    val uid = AppConfig.getSandboxUserId(context)
                    if (!isolated || uid <= 0) {
                        return toolError(id, "Isolation sandbox inactive (sandboxUserId=$uid). Accès refusé hors profil isolé.")
                    }
                    val allowedFolders = setOf("Download", "Music", "Documents", "Pictures", "Movies", "DCIM", "all")
                    val rawFolder = args["folder"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val folder = if (rawFolder in allowedFolders) rawFolder else "all"
                    val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 30).coerceIn(1, 100)
                    val collections = when (folder) {
                        "Music" -> listOf("content://media/external/audio/media" to null)
                        "Pictures" -> listOf("content://media/external/images/media" to "relative_path LIKE 'Pictures/%'")
                        "Movies" -> listOf("content://media/external/video/media" to "relative_path LIKE 'Movies/%'")
                        "DCIM" -> listOf(
                            "content://media/external/images/media" to "relative_path LIKE 'DCIM/%'",
                            "content://media/external/video/media" to "relative_path LIKE 'DCIM/%'"
                        )
                        "Download" -> listOf("content://media/external/downloads" to null)
                        "Documents" -> listOf("content://media/external/file" to "relative_path LIKE 'Documents/%'")
                        else -> listOf(
                            "content://media/external/images/media" to null,
                            "content://media/external/video/media" to null,
                            "content://media/external/audio/media" to null,
                            "content://media/external/downloads" to null,
                            "content://media/external/file" to null
                        )
                    }
                    val seen = mutableSetOf<String>()
                    val items = mutableListOf<JsonObject>()
                    for ((col, whereClause) in collections) {
                        val wherePart = if (whereClause != null) " --where ${SecurityValidators.shellQuote(whereClause)}" else ""
                        val cmd = "content query --user $uid --uri ${SecurityValidators.shellQuote(col)} --projection _id:_display_name:_size:mime_type:date_modified:relative_path$wherePart --sort 'date_modified DESC'"
                        val res = ShizukuBridge.exec(cmd)
                        if (res.exitCode != 0) continue
                        for (line in res.stdout.lineSequence()) {
                            if (!line.startsWith("Row:")) continue
                            val rowId = Regex("\\b_id=(\\d+)").find(line)?.groupValues?.getOrNull(1) ?: continue
                            val dispName = Regex("_display_name=(.*?)(?=,\\s*(?:_size|mime_type|date_modified|relative_path)=|$)").find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                            if (dispName.isEmpty() || dispName == "NULL") continue
                            val size = Regex("\\b_size=(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                            val mime = Regex("mime_type=(.*?)(?=,\\s*(?:date_modified|relative_path)=|$)").find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                            val modified = Regex("\\bdate_modified=(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                            val relPath = Regex("relative_path=(.*)$").find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                            val dedupKey = "$relPath/$dispName:$size"
                            if (!seen.add(dedupKey)) continue
                            items.add(buildJsonObject {
                                put("contentUri", "$col/$rowId")
                                put("name", dispName)
                                put("size", size)
                                put("mimeType", if (mime == "NULL") "" else mime)
                                put("relativePath", if (relPath == "NULL") "" else relPath)
                                put("modified", modified)
                            })
                        }
                    }
                    val sorted = items.sortedByDescending { it["modified"]?.jsonPrimitive?.longOrNull ?: 0L }.take(limit)
                    val out = buildJsonObject {
                        put("ok", true)
                        put("userId", uid)
                        put("folder", folder)
                        put("count", sorted.size)
                        putJsonArray("files") { sorted.forEach { add(it) } }
                    }
                    textResult(jsonFormat.encodeToString(out))
                }

                "pull_file_chunk" -> {
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val isolated = AppConfig.isIsolationEnabled(context)
                    val uid = AppConfig.getSandboxUserId(context)
                    if (!isolated || uid <= 0) {
                        return toolError(id, "Isolation sandbox inactive (sandboxUserId=$uid). Accès refusé hors profil isolé.")
                    }
                    val uri = args["uri"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (!SecurityValidators.validateMediaStoreUri(uri)) {
                        return toolError(id, "Paramètre 'uri' invalide: URI MediaStore autorisée requise (ex. content://media/external/downloads/123).")
                    }
                    val qUri = SecurityValidators.shellQuote(uri)
                    val offset = (args["offset"]?.jsonPrimitive?.longOrNull ?: 0L).coerceAtLeast(0L)
                    val length = (args["length"]?.jsonPrimitive?.intOrNull ?: 24576).coerceIn(1, 49152)
                    val qRes = ShizukuBridge.exec("content query --user $uid --uri $qUri --projection _size")
                    if (qRes.exitCode != 0) {
                        val err = qRes.stderr.ifBlank { qRes.stdout }.trim()
                        return toolError(id, "Erreur content query (user $uid): $err")
                    }
                    val totalBytes = Regex("\\b_size=(\\d+)").find(qRes.stdout)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
                    if (totalBytes >= 0L && offset >= totalBytes) {
                        val out = buildJsonObject {
                            put("ok", true)
                            put("uri", uri)
                            put("totalBytes", totalBytes)
                            put("offset", offset)
                            put("bytesRead", 0)
                            put("nextOffset", offset)
                            put("done", true)
                            put("chunk_base64", "")
                        }
                        textResult(jsonFormat.encodeToString(out))
                    } else {
                        val readCmd = "content read --user $uid --uri $qUri | tail -c +${offset + 1} | head -c $length | base64"
                        val rRes = ShizukuBridge.exec(readCmd)
                        if (rRes.exitCode != 0) {
                            val err = rRes.stderr.ifBlank { rRes.stdout }.trim()
                            return toolError(id, "Erreur content read (user $uid): $err")
                        }
                        val cleanB64 = rRes.stdout.replace(Regex("\\s+"), "")
                        val bytesRead = try {
                            if (cleanB64.isEmpty()) 0 else android.util.Base64.decode(cleanB64, android.util.Base64.DEFAULT).size
                        } catch (_: Exception) {
                            0
                        }
                        val nextOffset = offset + bytesRead
                        val done = bytesRead < length || (totalBytes >= 0L && nextOffset >= totalBytes)
                        val out = buildJsonObject {
                            put("ok", true)
                            put("uri", uri)
                            put("totalBytes", totalBytes)
                            put("offset", offset)
                            put("bytesRead", bytesRead)
                            put("nextOffset", nextOffset)
                            put("done", done)
                            put("chunk_base64", cleanB64)
                        }
                        textResult(jsonFormat.encodeToString(out))
                    }
                }
                "list_app_media" -> {
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val isolated = AppConfig.isIsolationEnabled(context)
                    val uid = AppConfig.getSandboxUserId(context)
                    if (!isolated || uid <= 0) {
                        return toolError(id, "Isolation sandbox inactive (sandboxUserId=$uid). Accès refusé hors profil isolé.")
                    }
                    val pinned = AppConfig.getPinnedApps(context)
                    val pkgRegex = Regex("^[a-zA-Z0-9._]+$")
                    val requestedPkg = args["package_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val targetPkgs = if (requestedPkg.isNotEmpty()) {
                        if (!pkgRegex.matches(requestedPkg) || requestedPkg.contains("..") || requestedPkg !in pinned) {
                            return toolError(id, "Paquet '$requestedPkg' non autorisé ou absent du tiroir d'applications.")
                        }
                        listOf(requestedPkg)
                    } else {
                        pinned.filter { pkgRegex.matches(it) && !it.contains("..") }.sorted()
                    }
                    val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 40).coerceIn(1, 100)
                    val baseDir = "/storage/emulated/$uid/Android/media"
                    val filesJson = if (targetPkgs.isEmpty()) {
                        buildJsonArray {}
                    } else {
                        val subCmds = targetPkgs.joinToString("; ") { pkg ->
                            val qDir = SecurityValidators.shellQuote("$baseDir/$pkg")
                            "[ -d $qDir ] && find $qDir -type f ! -name '.*' -exec stat -c '%Y|%s|%n' {} + 2>/dev/null"
                        }
                        val cmd = "{ $subCmds; } | sort -t'|' -k1,1nr | head -n $limit"
                        val res = ShizukuBridge.exec(cmd)
                        val arr = mutableListOf<JsonObject>()
                        val prefix = "$baseDir/"
                        for (rawLine in res.stdout.lineSequence()) {
                            val line = rawLine.trim()
                            if (line.isEmpty()) continue
                            val parts = line.split("|", limit = 3)
                            if (parts.size < 3) continue
                            val modified = parts[0].toLongOrNull() ?: 0L
                            val size = parts[1].toLongOrNull() ?: 0L
                            val filePath = parts[2]
                            if (!filePath.startsWith(prefix)) continue
                            val rel = filePath.removePrefix(prefix)
                            val pkg = rel.substringBefore('/')
                            if (pkg !in pinned) continue
                            if (SecurityValidators.validateAppMediaPath(filePath, uid, pinned) == null) continue
                            val fileName = filePath.substringAfterLast('/')
                            arr.add(buildJsonObject {
                                put("path", filePath)
                                put("packageName", pkg)
                                put("name", fileName)
                                put("size", size)
                                put("modified", modified)
                            })
                        }
                        JsonArray(arr)
                    }
                    val out = buildJsonObject {
                        put("ok", true)
                        put("userId", uid)
                        put("packageName", if (requestedPkg.isEmpty()) null else requestedPkg)
                        put("count", filesJson.size)
                        put("files", filesJson)
                    }
                    textResult(jsonFormat.encodeToString(out))
                }
                "pull_app_media_chunk" -> {
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val isolated = AppConfig.isIsolationEnabled(context)
                    val uid = AppConfig.getSandboxUserId(context)
                    if (!isolated || uid <= 0) {
                        return toolError(id, "Isolation sandbox inactive (sandboxUserId=$uid). Accès refusé hors profil isolé.")
                    }
                    val path = args["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val pinned = AppConfig.getPinnedApps(context)
                    val (pkg, validatedPath) = SecurityValidators.validateAppMediaPath(path, uid, pinned)
                        ?: return toolError(id, "Paramètre 'path' invalide: chemin non autorisé, caché ou caractères interdits.")
                    val qPath = SecurityValidators.shellQuote(validatedPath)
                    val canonRes = ShizukuBridge.exec(
                        "if [ ! -L $qPath ] && [ -f $qPath ]; then (realpath -- $qPath 2>/dev/null || readlink -f -- $qPath); fi"
                    )
                    val canonicalPath = canonRes.stdout.lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.isNotEmpty() }
                        .orEmpty()
                    if (canonRes.exitCode != 0 ||
                        canonicalPath.isEmpty() ||
                        !SecurityValidators.isCanonicalPathUnderPackage(canonicalPath, uid, pkg)
                    ) {
                        return toolError(id, "Accès refusé : lien symbolique, fichier inexistant ou chemin hors du dossier média autorisé.")
                    }
                    val offset = (args["offset"]?.jsonPrimitive?.longOrNull ?: 0L).coerceAtLeast(0L)
                    val length = (args["length"]?.jsonPrimitive?.intOrNull ?: 24576).coerceIn(1, 49152)
                    val totalBytes = ShizukuBridge.getFileSize(canonicalPath)
                    if (totalBytes < 0L) {
                        return toolError(id, "Impossible de lire la taille du fichier: $validatedPath")
                    }
                    if (offset >= totalBytes) {
                        val out = buildJsonObject {
                            put("ok", true)
                            put("path", validatedPath)
                            put("packageName", pkg)
                            put("totalBytes", totalBytes)
                            put("offset", offset)
                            put("bytesRead", 0)
                            put("nextOffset", offset)
                            put("done", true)
                            put("chunk_base64", "")
                        }
                        textResult(jsonFormat.encodeToString(out))
                    } else {
                        val cleanB64 = ShizukuBridge.readFileBase64Chunk(canonicalPath, offset, length)
                        val bytesRead = try {
                            if (cleanB64.isEmpty()) 0 else android.util.Base64.decode(cleanB64, android.util.Base64.DEFAULT).size
                        } catch (_: Exception) {
                            0
                        }
                        if (bytesRead == 0 && offset < totalBytes) {
                            return toolError(id, "Erreur lecture média (user $uid) pour: $validatedPath")
                        }
                        val nextOffset = offset + bytesRead
                        val done = bytesRead < length || nextOffset >= totalBytes
                        val out = buildJsonObject {
                            put("ok", true)
                            put("path", validatedPath)
                            put("packageName", pkg)
                            put("totalBytes", totalBytes)
                            put("offset", offset)
                            put("bytesRead", bytesRead)
                            put("nextOffset", nextOffset)
                            put("done", done)
                            put("chunk_base64", cleanB64)
                        }
                        textResult(jsonFormat.encodeToString(out))
                    }
                }

                "get_foreground_app" -> {
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")
                    val uid = AppConfig.getSandboxUserId(context)
                    val actRes = ShizukuBridge.exec(
                        "dumpsys activity activities | grep -E 'Display #|topResumedActivity=|mResumedActivity:|ResumedActivity:'; " +
                            "echo '__IME__'; " +
                            "dumpsys input_method | grep -E 'mInputShown=|mIsInputViewShown=' | head -n 4"
                    )
                    var packageName = ""
                    var activity = ""
                    var keyboardVisible = false
                    if (actRes.exitCode == 0) {
                        val parts = actRes.stdout.split("__IME__", limit = 2)
                        val actOut = parts.getOrElse(0) { "" }
                        val imeOut = parts.getOrElse(1) { "" }
                        var inTargetDisplay = false
                        val compRegex = Regex("([a-zA-Z0-9._]+)/([a-zA-Z0-9.\$_]+)")
                        for (rawLine in actOut.lineSequence()) {
                            val trimmed = rawLine.trim()
                            if (trimmed.startsWith("Display #")) {
                                inTargetDisplay = trimmed.startsWith("Display #$displayId ") ||
                                    trimmed == "Display #$displayId" ||
                                    trimmed.startsWith("Display #$displayId:")
                                continue
                            }
                            if (inTargetDisplay && (
                                    trimmed.contains("topResumedActivity=") ||
                                        trimmed.contains("mResumedActivity:") ||
                                        trimmed.contains("ResumedActivity:")
                                )
                            ) {
                                val m = compRegex.find(trimmed)
                                if (m != null) {
                                    packageName = m.groupValues[1]
                                    activity = m.groupValues[2]
                                    break
                                }
                            }
                        }
                        keyboardVisible = imeOut.contains("mInputShown=true") ||
                            imeOut.contains("mIsInputViewShown=true")
                    }
                    val out = buildJsonObject {
                        put("ok", true)
                        put("displayId", displayId)
                        put("sandboxUserId", uid)
                        put("packageName", packageName)
                        put("activity", activity)
                        put("keyboardVisible", keyboardVisible)
                    }
                    textResult(jsonFormat.encodeToString(out))
                }

                "share_file_to_app" -> {
                    requireShizuku() ?: return toolError(id, "Shizuku non connecté.")
                    val isolated = AppConfig.isIsolationEnabled(context)
                    val uid = AppConfig.getSandboxUserId(context)
                    if (!isolated || uid <= 0) {
                        return toolError(id, "Isolation sandbox inactive (sandboxUserId=$uid). Partage refusé hors profil isolé.")
                    }
                    val uri = args["uri"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (!SecurityValidators.validateMediaStoreUri(uri)) {
                        return toolError(id, "Paramètre 'uri' invalide: URI MediaStore autorisée requise (ex. content://media/external/video/media/123).")
                    }
                    val pkg = args["package_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (pkg.isEmpty()) return rpcError(id, -32602, "package_name requis")
                    val pinned = AppConfig.getPinnedApps(context)
                    if (!pinned.contains(pkg)) {
                        return toolError(id, "Accès refusé : '$pkg' n'est pas sélectionnée dans le tiroir d'applications.")
                    }
                    val (displayId, displayErr) = resolveDisplayId(args)
                    if (displayId == null) return toolError(id, displayErr ?: "Écran virtuel inactif.")

                    val qUri = SecurityValidators.shellQuote(uri)
                    val requestedMime = args["mime_type"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val resolvedMime = if (requestedMime.isNotEmpty()) {
                        if (!Regex("""^[a-zA-Z0-9.+\-]+/[a-zA-Z0-9.+\-*]+$""").matches(requestedMime)) {
                            return toolError(id, "Paramètre 'mime_type' invalide: $requestedMime")
                        }
                        requestedMime
                    } else {
                        val mimeQuery = ShizukuBridge.exec("content query --user $uid --uri $qUri --projection mime_type")
                        val detected = Regex("""mime_type=([a-zA-Z0-9.+\-]+/[a-zA-Z0-9.+\-]+)""")
                            .find(mimeQuery.stdout)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                        detected.ifBlank {
                            when {
                                uri.contains("/video/") -> "video/*"
                                uri.contains("/images/") -> "image/*"
                                uri.contains("/audio/") -> "audio/*"
                                else -> "*/*"
                            }
                        }
                    }

                    val installRes = ShizukuBridge.installAppInProfile(pkg, uid)
                    if (installRes.exitCode != 0) {
                        val err = installRes.stderr.ifBlank { installRes.stdout }.trim()
                        return toolError(id, "Échec préparation de '$pkg' dans le sandbox (user $uid): $err")
                    }
                    if (AppConfig.isSandboxAudioMicMuted(context)) {
                        ShizukuBridge.applySandboxAudioMicPolicyForPackage(pkg, uid, muted = true)
                    }
                    if (AppConfig.isSandboxCameraDisabled(context)) {
                        ShizukuBridge.applySandboxCameraPolicyForPackage(pkg, uid, disabled = true)
                    }

                    val qPkg = SecurityValidators.shellQuote(pkg)
                    val qMime = SecurityValidators.shellQuote(resolvedMime)
                    val cmd = "am start --user $uid --display $displayId " +
                        "-a android.intent.action.SEND -t $qMime " +
                        "--eu android.intent.extra.STREAM $qUri " +
                        "-p $qPkg --grant-read-uri-permission -f 0x10000000"
                    val res = ShizukuBridge.exec(cmd)
                    if (res.exitCode != 0) {
                        return toolError(id, formatCommandError(res))
                    }
                    markDisplayActivePackage(displayId, pkg)
                    if (displayId == SandboxDisplayManager.displayId.value) {
                        SandboxDisplayManager.requestImmediateFrame()
                    }
                    delay(450)
                    textResult(buildJsonObject {
                        put("ok", true)
                        put("packageName", pkg)
                        put("uri", uri)
                        put("mimeType", resolvedMime)
                        put("displayId", displayId)
                        put("message", "Fichier partagé directement vers '$pkg' sur displayId=$displayId")
                    }.toString())
                }

                else -> return rpcError(id, -32601, "Tool inconnu: $name")
            }

            buildJsonObject {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id)
                putJsonObject("result") {
                    put("content", resultContent)
                }
            }
        } catch (t: Throwable) {
            AppLogs.log("Erreur tool $name: ${t.message}")
            toolError(id, t.message ?: "Erreur interne")
        }
    }

    private fun compactUiElements(elements: org.json.JSONArray): org.json.JSONArray {
        val out = org.json.JSONArray()
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val text = el.optString("text", "").trim()
            val desc = el.optString("contentDesc", "").trim()
            val resId = el.optString("resourceId", "").trim()
            val clickable = el.optBoolean("clickable", false)
            val editable = el.optBoolean("editable", false)
            val scrollable = el.optBoolean("scrollable", false)
            if (text.isEmpty() && desc.isEmpty() && !clickable && !editable && !scrollable) {
                continue
            }
            val compact = JSONObject()
            if (text.isNotEmpty()) compact.put("text", text)
            if (desc.isNotEmpty()) compact.put("contentDesc", desc)
            if (resId.isNotEmpty()) compact.put("resourceId", resId)
            if (el.has("centerX")) compact.put("centerX", el.optInt("centerX"))
            if (el.has("centerY")) compact.put("centerY", el.optInt("centerY"))
            if (el.has("bounds")) compact.put("bounds", el.optString("bounds"))
            if (clickable) compact.put("clickable", true)
            if (editable) compact.put("editable", true)
            if (scrollable) compact.put("scrollable", true)
            out.put(compact)
        }
        return out
    }

    private suspend fun dumpCompactUiTree(displayId: Int): String {
        val raw = ShizukuBridge.dumpUiTree(displayId)
        val obj = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return raw
        }
        if (!obj.optBoolean("ok", false)) return raw
        val elements = obj.optJSONArray("elements") ?: return "[]"
        return compactUiElements(elements).toString()
    }

    private suspend fun findUiElements(
        displayId: Int,
        query: String,
        exact: Boolean
    ): Pair<List<JSONObject>, String?> {
        val raw = ShizukuBridge.dumpUiTree(displayId)
        val obj = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return emptyList<JSONObject>() to "Réponse UI invalide pour displayId=$displayId."
        }
        if (!obj.optBoolean("ok", false)) {
            val err = obj.optString("error", "Erreur inconnue")
            return emptyList<JSONObject>() to "Impossible de lire l'arbre UI de l'écran virtuel (displayId=$displayId) : $err"
        }
        val elements = obj.optJSONArray("elements") ?: return emptyList<JSONObject>() to null
        val matches = mutableListOf<JSONObject>()
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            val text = el.optString("text", "")
            val contentDesc = el.optString("contentDesc", "")
            val resourceId = el.optString("resourceId", "")
            val matched = if (exact) {
                text.equals(query, ignoreCase = true) ||
                    contentDesc.equals(query, ignoreCase = true) ||
                    resourceId.equals(query, ignoreCase = true)
            } else {
                text.contains(query, ignoreCase = true) ||
                    contentDesc.contains(query, ignoreCase = true) ||
                    resourceId.contains(query, ignoreCase = true)
            }
            if (matched) matches.add(el)
        }
        matches.sortByDescending { it.optBoolean("clickable", false) }
        return matches to null
    }

    private suspend fun cleanupExpiredSessions() {
        val now = System.currentTimeMillis()
        val expiredIds = sessions.entries
            .filter { now - it.value.lastUsedMs > sessionIdleTimeoutMs }
            .map { it.key }
        for (sid in expiredIds) {
            val removed = sessions.remove(sid)
            if (removed != null) {
                ShizukuBridge.releaseSessionDisplay(removed.displayId)
                clearDisplayActivePackage(removed.displayId)
            }
        }
    }

    private suspend fun resolveDisplayId(args: JsonObject): Pair<Int?, String?> {
        cleanupExpiredSessions()
        val sid = args["session_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (sid.isEmpty()) {
            val id = requireReadyDisplayId()
            if (id != null) touchDisplayActivity(id)
            return id to "Écran virtuel inactif."
        }
        val s = sessions[sid] ?: return null to "Session '$sid' introuvable ou expirée."
        s.lastUsedMs = System.currentTimeMillis()
        touchDisplayActivity(s.displayId)
        return s.displayId to null
    }

    private fun requireReadyDisplayId(): Int? {
        if (!ShizukuBridge.status.value.serviceBound) return null
        val id = SandboxDisplayManager.displayId.value
        return if (id >= 0) id else null
    }

    private fun requireShizuku(): Boolean? {
        return if (ShizukuBridge.status.value.serviceBound) true else null
    }
    private fun guessMimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp3" -> "audio/mpeg"
            "ogg", "opus" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "wav" -> "audio/wav"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }
    }

    private suspend fun downloadHttpsFile(
        rawUrl: String,
        dest: java.io.File,
        maxBytes: Long
    ): Pair<Long?, String?> = withContext(Dispatchers.IO) {
        var currentUri: URI = SecurityValidators.validateHttpsExternalUri(rawUrl)
            .getOrElse { return@withContext null to (it.message ?: "URL invalide.") }
        var redirects = 0
        while (redirects <= 5) {
            val request = Request.Builder()
                .url(currentUri.toString())
                .get()
                .build()
            var nextRedirect: URI? = null
            var failureMessage: String? = null
            var totalBytes: Long? = null

            externalHttpClient.newCall(request).execute().use { response ->
                val code = response.code
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val location = response.header("Location")?.trim().orEmpty()
                    if (location.isEmpty()) {
                        failureMessage = "Redirection HTTP $code sans en-tête Location."
                    } else if (redirects >= 5) {
                        failureMessage = "Trop de redirections (max 5)."
                    } else {
                        val resolved = try {
                            currentUri.resolve(location).toString()
                        } catch (e: Exception) {
                            failureMessage = "URL de redirection invalide: ${e.message}"
                            null
                        }
                        if (resolved != null) {
                            SecurityValidators.validateHttpsExternalUri(resolved)
                                .onSuccess { nextRedirect = it }
                                .onFailure { failureMessage = "Redirection refusée: ${it.message}" }
                        }
                    }
                    return@use
                }
                if (!response.isSuccessful) {
                    failureMessage = "Échec téléchargement HTTP $code."
                    return@use
                }
                val body = response.body
                if (body == null) {
                    failureMessage = "Réponse vide."
                    return@use
                }
                val declaredLen = body.contentLength()
                if (declaredLen > maxBytes) {
                    failureMessage = "Fichier trop volumineux (> 25 Mo)."
                    return@use
                }
                var downloaded = 0L
                body.byteStream().use { input ->
                    java.io.FileOutputStream(dest).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            downloaded += read
                            if (downloaded > maxBytes) {
                                failureMessage = "Fichier trop volumineux (> 25 Mo)."
                                break
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (failureMessage == null) {
                    totalBytes = downloaded
                }
            }

            if (nextRedirect != null) {
                currentUri = nextRedirect!!
                redirects++
                continue
            }
            if (failureMessage != null) {
                return@withContext null to failureMessage
            }
            return@withContext totalBytes to null
        }
        null to "Trop de redirections (max 5)."
    }

    private fun resolveMediaCollection(folder: String, mime: String): String = when (folder) {
        "Download" -> "content://media/external/downloads"
        "Documents" -> "content://media/external/file"
        "Music" -> "content://media/external/audio/media"
        "Pictures" -> "content://media/external/images/media"
        "Movies" -> "content://media/external/video/media"
        "DCIM" -> if (mime.startsWith("video/")) {
            "content://media/external/video/media"
        } else {
            "content://media/external/images/media"
        }
        else -> "content://media/external/file"
    }

    private suspend fun copyTempFileToDest(
        tmp: java.io.File,
        safeFolder: String,
        safeName: String,
        @Suppress("UNUSED_PARAMETER") scanMedia: Boolean
    ): Pair<Boolean, String> {
        val (destDir, targetUserOrErr) = resolvePushDest(safeFolder)
        if (destDir == null) {
            return false to targetUserOrErr
        }
        val targetUser = targetUserOrErr.toInt()
        val dest = "$destDir/$safeName"
        val mime = guessMimeType(safeName)
        val collection = resolveMediaCollection(safeFolder, mime)
        val whereSql = "_display_name='${safeName.replace("'", "''")}'"
        val insertCmd = "content insert --user $targetUser --uri ${SecurityValidators.shellQuote(collection)} " +
            "--bind ${SecurityValidators.shellQuote("_display_name:s:$safeName")} " +
            "--bind ${SecurityValidators.shellQuote("relative_path:s:$safeFolder/")} " +
            "--bind ${SecurityValidators.shellQuote("mime_type:s:$mime")}"
        val insRes = ShizukuBridge.exec(insertCmd)
        if (insRes.exitCode != 0) {
            val err = insRes.stderr.ifBlank { insRes.stdout }.trim()
            return false to "Erreur MediaStore insert (user $targetUser, code ${insRes.exitCode}): $err"
        }
        val qCmd = "content query --user $targetUser --uri ${SecurityValidators.shellQuote(collection)} --projection _id " +
            "--where ${SecurityValidators.shellQuote(whereSql)} --sort '_id DESC'"
        val qRes = ShizukuBridge.exec(qCmd)
        val rowId = Regex("_id=(\\d+)").find(qRes.stdout)?.groupValues?.getOrNull(1)
        if (rowId.isNullOrBlank()) {
            return false to "Entrée MediaStore introuvable après insert (user $targetUser): ${qRes.stdout.ifBlank { qRes.stderr }.trim()}"
        }
        val rowUri = "$collection/$rowId"
        val wRes = ShizukuBridge.exec(
            "content write --user $targetUser --uri ${SecurityValidators.shellQuote(rowUri)} < ${SecurityValidators.shellQuote(tmp.absolutePath)}"
        )
        if (wRes.exitCode != 0) {
            ShizukuBridge.exec("content delete --user $targetUser --uri ${SecurityValidators.shellQuote(rowUri)}")
            val err = wRes.stderr.ifBlank { wRes.stdout }.trim()
            return false to "Erreur content write (user $targetUser, code ${wRes.exitCode}): $err"
        }
        return true to "$dest ($rowUri)"
    }

    private fun resolvePushDest(folder: String): Pair<String?, String> {
        val isolated = AppConfig.isIsolationEnabled(context)
        val uid = AppConfig.getSandboxUserId(context)
        return if (isolated && uid > 0) {
            "/storage/emulated/$uid/$folder" to uid.toString()
        } else {
            null to "Isolation sandbox inactive (sandboxUserId=$uid). Accès refusé hors profil isolé."
        }
    }

    private fun formatCommandSuccess(res: CommandResult, successMessage: String): JsonArray {
        val text = if (res.stdout.isNotBlank()) "$successMessage\n${res.stdout.trim()}" else successMessage
        return textResult(text)
    }

    private fun formatCommandError(res: CommandResult): String {
        return "Erreur (code ${res.exitCode}): ${res.stderr.ifBlank { res.stdout }.trim()}"
    }

    private fun toolDef(name: String, description: String, inputSchema: JsonObject, readOnly: Boolean = false): JsonObject =
        buildJsonObject {
            put("name", name)
            put("description", description)
            put("inputSchema", inputSchema)
            if (readOnly) {
                putJsonObject("annotations") {
                    put("readOnlyHint", true)
                    put("destructiveHint", false)
                }
            }
        }

    private fun textResult(text: String): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("type", "text")
            put("text", text)
        })
    }

    private fun toolError(id: JsonElement?, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        putJsonObject("result") {
            put("isError", true)
            put("content", textResult(message))
        }
    }

    private fun rpcError(id: JsonElement?, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }

    companion object {
        private const val ACTIVE_PACKAGE_IDLE_TIMEOUT_MS = 20_000L
        private const val AUTO_STOP_IDLE_TIMEOUT_MS = 2 * 60 * 1000L

        private val lastPackageByDisplay = java.util.concurrent.ConcurrentHashMap<Int, String>()
        private val activeByDisplay = java.util.concurrent.ConcurrentHashMap<Int, String>()
        private val expiryTasksByDisplay =
            java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.ScheduledFuture<*>>()
        private val autoStopTasksByPackage =
            java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ScheduledFuture<*>>()
        private val activityScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "McpActivityExpiry").apply { isDaemon = true }
        }
        private val _activePackages = MutableStateFlow<Set<String>>(emptySet())
        val activePackages: StateFlow<Set<String>> = _activePackages.asStateFlow()

        fun isPackageManagedByMcp(packageName: String): Boolean {
            val task = autoStopTasksByPackage[packageName]
            return (task != null && !task.isDone && !task.isCancelled) ||
                _activePackages.value.contains(packageName)
        }

        private fun publishActivePackages() {
            _activePackages.value = activeByDisplay.values.toSet()
        }

        private fun scheduleDisplayExpiry(displayId: Int) {
            expiryTasksByDisplay.remove(displayId)?.cancel(false)
            val task = activityScheduler.schedule(
                {
                    expiryTasksByDisplay.remove(displayId)
                    if (activeByDisplay.remove(displayId) != null) {
                        publishActivePackages()
                    }
                },
                ACTIVE_PACKAGE_IDLE_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
            expiryTasksByDisplay[displayId] = task
        }

        private fun schedulePackageAutoStop(packageName: String) {
            autoStopTasksByPackage.remove(packageName)?.cancel(false)
            val task = activityScheduler.schedule(
                {
                    autoStopTasksByPackage.remove(packageName)
                    markPackageStopped(packageName)
                    if (ShizukuBridge.isShellBound()) {
                        try {
                            val res = kotlinx.coroutines.runBlocking {
                                ShizukuBridge.stopApp(packageName)
                            }
                            if (res.exitCode == 0) {
                                AppLogs.log("Auto-fermeture après 2 min d'inactivité MCP : $packageName")
                            }
                        } catch (_: Throwable) {
                        }
                    }
                },
                AUTO_STOP_IDLE_TIMEOUT_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS
            )
            autoStopTasksByPackage[packageName] = task
        }

        fun markDisplayActivePackage(displayId: Int, packageName: String) {
            lastPackageByDisplay[displayId] = packageName
            activeByDisplay[displayId] = packageName
            scheduleDisplayExpiry(displayId)
            schedulePackageAutoStop(packageName)
            publishActivePackages()
        }

        fun touchDisplayActivity(displayId: Int) {
            val pkg = lastPackageByDisplay[displayId] ?: return
            val changed = activeByDisplay.put(displayId, pkg) != pkg
            scheduleDisplayExpiry(displayId)
            schedulePackageAutoStop(pkg)
            if (changed) {
                publishActivePackages()
            }
        }

        fun clearDisplayActivePackage(displayId: Int) {
            expiryTasksByDisplay.remove(displayId)?.cancel(false)
            lastPackageByDisplay.remove(displayId)
            if (activeByDisplay.remove(displayId) != null) {
                publishActivePackages()
            }
        }

        fun markPackageStopped(packageName: String) {
            autoStopTasksByPackage.remove(packageName)?.cancel(false)
            val lastIt = lastPackageByDisplay.entries.iterator()
            while (lastIt.hasNext()) {
                val entry = lastIt.next()
                if (entry.value == packageName) {
                    expiryTasksByDisplay.remove(entry.key)?.cancel(false)
                    lastIt.remove()
                }
            }
            var changed = false
            val it = activeByDisplay.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value == packageName) {
                    expiryTasksByDisplay.remove(entry.key)?.cancel(false)
                    it.remove()
                    changed = true
                }
            }
            if (changed) {
                publishActivePackages()
            }
        }

        fun clearActiveIndicators() {
            expiryTasksByDisplay.values.forEach { it.cancel(false) }
            expiryTasksByDisplay.clear()
            if (activeByDisplay.isNotEmpty() || _activePackages.value.isNotEmpty()) {
                activeByDisplay.clear()
                _activePackages.value = emptySet()
            }
        }

        fun clearAllActivePackages() {
            autoStopTasksByPackage.values.forEach { it.cancel(false) }
            autoStopTasksByPackage.clear()
            lastPackageByDisplay.clear()
            clearActiveIndicators()
        }
    }
}
