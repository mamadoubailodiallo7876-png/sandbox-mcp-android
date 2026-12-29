package com.sandboxmcp.app

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure-JVM security validators shared across MCP handlers, relay configuration,
 * updater verification, and unit tests.
 */
object SecurityValidators {

    private val FILENAME_REGEX = Regex("""^[\p{L}\p{N}_][\p{L}\p{N}._ -]{0,127}$""")
    private val MEDIASTORE_URI_REGEX =
        Regex("""^content://media/external/(?:(?:images|video|audio)/media|downloads|file)/\d+$""")
    private val PACKAGE_NAME_REGEX = Regex("""^[a-zA-Z0-9._]+$""")
    private val SHELL_META_REGEX = Regex("""['";|&$`<>(){}*?]""")
    private val CONTROL_CHAR_REGEX = Regex("""[\u0000-\u001F\u007F]""")
    private val KEYCODE_NAME_REGEX = Regex("""^KEYCODE_[A-Z0-9_]{1,40}$""")
    private val SHA256_LINE_REGEX = Regex("""^([a-fA-F0-9]{64})(?:$|\s)""")
    private val IPV4_LITERAL_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

    private val BLOCKED_HOSTNAMES = setOf(
        "localhost",
        "ip6-localhost",
        "ip6-loopback",
        "metadata.google.internal",
        "0.0.0.0"
    )

    private val BLOCKED_HOST_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".internal",
        ".home.arpa"
    )

    private val KEY_ALIASES = mapOf(
        "home" to "3",
        "back" to "4",
        "enter" to "66",
        "tab" to "61",
        "del" to "67",
        "backspace" to "67",
        "menu" to "82",
        "recents" to "187",
        "app_switch" to "187",
        "power" to "26",
        "volume_up" to "24",
        "volume_down" to "25"
    )

    /**
     * Quotes a value safely for POSIX single-quoted shell arguments.
     */
    fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    /**
     * Validates a bare destination filename against traversal, hidden files,
     * leading hyphens, control chars, and shell metacharacters.
     */
    fun sanitizeFilename(rawName: String): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || trimmed.length > 128) return null
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) return null
        if (trimmed.startsWith('.') || trimmed.startsWith('-')) return null
        if (CONTROL_CHAR_REGEX.containsMatchIn(trimmed)) return null
        if (!FILENAME_REGEX.matches(trimmed)) return null
        return trimmed
    }

    /**
     * Strict allowlist for MediaStore item URIs passed to pull_file_chunk.
     */
    fun validateMediaStoreUri(uri: String): Boolean {
        return MEDIASTORE_URI_REGEX.matches(uri)
    }

    /**
     * Validates a path under /storage/emulated/<sandboxUserId>/Android/media/<pinnedPkg>/...
     * Rejects hidden segments (including .nomedia), traversal, control chars, and shell meta.
     * Returns (packageName, path) when valid, or null otherwise.
     */
    fun validateAppMediaPath(
        path: String,
        sandboxUserId: Int,
        pinnedPackages: Set<String>
    ): Pair<String, String>? {
        if (sandboxUserId <= 0) return null
        val basePrefix = "/storage/emulated/$sandboxUserId/Android/media/"
        if (!path.startsWith(basePrefix) || path.endsWith('/')) return null
        if (path.contains("..") || path.contains('\\')) return null
        if (CONTROL_CHAR_REGEX.containsMatchIn(path)) return null
        if (SHELL_META_REGEX.containsMatchIn(path)) return null

        val rel = path.removePrefix(basePrefix)
        if (rel.isEmpty()) return null
        val segments = rel.split('/')
        if (segments.size < 2) return null
        if (segments.any { it.isEmpty() || it.startsWith('.') }) return null

        val pkg = segments[0]
        if (!PACKAGE_NAME_REGEX.matches(pkg) || pkg !in pinnedPackages) return null

        return pkg to path
    }

    /**
     * Checks that a resolved canonical path remains strictly inside the pinned package's
     * media directory for the sandbox user (blocking symlink escapes).
     */
    fun isCanonicalPathUnderPackage(
        canonicalPath: String,
        sandboxUserId: Int,
        pkg: String
    ): Boolean {
        if (sandboxUserId <= 0 || canonicalPath.isBlank()) return false
        if (!PACKAGE_NAME_REGEX.matches(pkg) || pkg.contains("..") || pkg.startsWith('.')) return false
        if (canonicalPath.contains("..") || canonicalPath.contains('\\')) return false
        if (CONTROL_CHAR_REGEX.containsMatchIn(canonicalPath)) return false

        val emulatedPrefix = "/storage/emulated/$sandboxUserId/Android/media/$pkg/"
        val dataMediaPrefix = "/data/media/$sandboxUserId/Android/media/$pkg/"
        val rel = when {
            canonicalPath.startsWith(emulatedPrefix) -> canonicalPath.removePrefix(emulatedPrefix)
            canonicalPath.startsWith(dataMediaPrefix) -> canonicalPath.removePrefix(dataMediaPrefix)
            else -> return false
        }
        if (rel.isEmpty() || rel.endsWith('/')) return false
        val segments = rel.split('/')
        return segments.isNotEmpty() && segments.none { it.isEmpty() || it.startsWith('.') }
    }

    /**
     * Validates an external HTTPS URL, rejecting cleartext HTTP, embedded credentials,
     * invalid ports, local/internal hostnames, and non-public IP literals.
     */
    fun validateHttpsExternalUri(rawUrl: String): Result<URI> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("URL vide"))
        }
        if (CONTROL_CHAR_REGEX.containsMatchIn(trimmed)) {
            return Result.failure(IllegalArgumentException("URL contenant des caractères de contrôle"))
        }
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("URL invalide: ${e.message}"))
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https") {
            return Result.failure(IllegalArgumentException("Seul le protocole HTTPS est autorisé"))
        }
        if (uri.rawUserInfo != null) {
            return Result.failure(IllegalArgumentException("Identifiants intégrés interdits dans l'URL"))
        }
        val rawHost = uri.host?.trim().orEmpty()
        if (rawHost.isEmpty()) {
            return Result.failure(IllegalArgumentException("Hôte manquant dans l'URL"))
        }
        val port = uri.port
        if (port != -1 && port !in 1..65535) {
            return Result.failure(IllegalArgumentException("Port invalide dans l'URL"))
        }

        val normalizedHost = rawHost.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
        if (normalizedHost in BLOCKED_HOSTNAMES ||
            BLOCKED_HOST_SUFFIXES.any { normalizedHost.endsWith(it) }
        ) {
            return Result.failure(IllegalArgumentException("Hôte local ou interne interdit: $normalizedHost"))
        }

        // Reject non-public IP literals without triggering DNS resolution.
        if (isIpLiteral(normalizedHost)) {
            val addr = try {
                InetAddress.getByName(normalizedHost)
            } catch (_: Exception) {
                return Result.failure(IllegalArgumentException("Adresse IP invalide: $normalizedHost"))
            }
            if (!isPublicIpAddress(addr)) {
                return Result.failure(IllegalArgumentException("Adresse IP non publique interdite: $normalizedHost"))
            }
        }

        return Result.success(uri)
    }

    /**
     * Validates the configured relay base URL. Empty string disables relay mode.
     */
    fun validateRelayBaseUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.success("")
        }
        val uri = validateHttpsExternalUri(trimmed).getOrElse { return Result.failure(it) }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            return Result.failure(IllegalArgumentException("L'URL du relais ne doit pas contenir de paramètres ni de fragment"))
        }
        return Result.success(trimmed.trimEnd('/'))
    }

    /**
     * Returns true only if the IP address is publicly routable on the global Internet.
     */
    fun isPublicIpAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }

        return when (addr) {
            is Inet4Address -> isPublicIpv4Bytes(addr.address)
            is Inet6Address -> isPublicIpv6Bytes(addr.address)
            else -> false
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        return IPV4_LITERAL_REGEX.matches(host) || host.contains(':')
    }

    private fun isPublicIpv4Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF

        return when {
            b0 == 0 -> false // 0.0.0.0/8
            b0 == 10 -> false // 10.0.0.0/8
            b0 == 100 && b1 in 64..127 -> false // 100.64.0.0/10 (CGNAT)
            b0 == 127 -> false // 127.0.0.0/8
            b0 == 169 && b1 == 254 -> false // 169.254.0.0/16 (link-local / cloud metadata)
            b0 == 172 && b1 in 16..31 -> false // 172.16.0.0/12
            b0 == 192 && b1 == 0 && b2 == 0 -> false // 192.0.0.0/24
            b0 == 192 && b1 == 0 && b2 == 2 -> false // 192.0.2.0/24 (TEST-NET-1)
            b0 == 192 && b1 == 168 -> false // 192.168.0.0/16
            b0 == 198 && b1 in 18..19 -> false // 198.18.0.0/15 (benchmark)
            b0 == 198 && b1 == 51 && b2 == 100 -> false // 198.51.100.0/24 (TEST-NET-2)
            b0 == 203 && b1 == 0 && b2 == 113 -> false // 203.0.113.0/24 (TEST-NET-3)
            b0 >= 224 -> false // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved
            else -> true
        }
    }

    private fun isPublicIpv6Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val u0 = bytes[0].toInt() and 0xFF
        val u1 = bytes[1].toInt() and 0xFF
        val u2 = bytes[2].toInt() and 0xFF
        val u3 = bytes[3].toInt() and 0xFF

        val allZeroPrefix10 = (0 until 10).all { bytes[it].toInt() == 0 }
        val allZeroPrefix12 = (0 until 12).all { bytes[it].toInt() == 0 }
        val allZeroPrefix15 = (0 until 15).all { bytes[it].toInt() == 0 }

        // :: (unspecified) and ::1 (loopback)
        if (allZeroPrefix15 && (bytes[15].toInt() == 0 || bytes[15].toInt() == 1)) return false

        // fc00::/7 (Unique Local Address)
        if ((u0 and 0xFE) == 0xFC) return false

        // fe80::/10 (Link-Local)
        if (u0 == 0xFE && (u1 and 0xC0) == 0x80) return false

        // ff00::/8 (Multicast)
        if (u0 == 0xFF) return false

        // 2001:db8::/32 (Documentation)
        if (u0 == 0x20 && u1 == 0x01 && u2 == 0x0D && u3 == 0xB8) return false

        // ::ffff:0:0/96 (IPv4-mapped IPv6)
        if (allZeroPrefix10 && (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF) {
            return isPublicIpv4Bytes(bytes.copyOfRange(12, 16))
        }

        // ::/96 (IPv4-compatible IPv6 deprecated)
        if (allZeroPrefix12) {
            return isPublicIpv4Bytes(bytes.copyOfRange(12, 16))
        }

        // 64:ff9b::/96 (NAT64 well-known prefix)
        val isNat64 = u0 == 0x00 && u1 == 0x64 && u2 == 0xFF && u3 == 0x9B &&
            (4 until 12).all { bytes[it].toInt() == 0 }
        if (isNat64) {
            return isPublicIpv4Bytes(bytes.copyOfRange(12, 16))
        }

        return true
    }

    /**
     * Constant-time string comparison using MessageDigest.isEqual.
     */
    fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }

    /**
     * Validates and normalizes key inputs passed to `input keyevent`.
     */
    fun validateKeyInput(key: String): String? {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return null

        val alias = KEY_ALIASES[trimmed.lowercase()]
        if (alias != null) return alias

        val numeric = trimmed.toIntOrNull()
        if (numeric != null && numeric in 0..512) {
            return numeric.toString()
        }

        val upper = trimmed.uppercase()
        if (KEYCODE_NAME_REGEX.matches(upper)) {
            return upper
        }

        return null
    }

    /**
     * Extracts a lowercase 64-char SHA-256 hex digest from a sha256sum file or bare digest.
     */
    fun parseSha256Checksum(content: String): String? {
        val firstLine = content.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return null
        val match = SHA256_LINE_REGEX.find(firstLine) ?: return null
        return match.groupValues[1].lowercase()
    }
}
