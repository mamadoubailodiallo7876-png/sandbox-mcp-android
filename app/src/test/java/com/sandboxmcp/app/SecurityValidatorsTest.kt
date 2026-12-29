package com.sandboxmcp.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SecurityValidatorsTest {

    @Test
    fun sanitizeFilename_rejectsInjectionAndTraversal() {
        val invalid = listOf(
            "",
            "   ",
            "$(id).txt",
            "`id`.mp3",
            "a\";rm -rf /;\".txt",
            "foo;bar.txt",
            "foo|bar.txt",
            "../secret.txt",
            "dir/file.txt",
            "dir\\file.txt",
            ".nomedia",
            ".hidden",
            "-rf",
            "bad\nname.txt",
            "bad\u0000name.txt",
            "a".repeat(129) + ".txt",
            "foo:bar.txt"
        )
        for (name in invalid) {
            assertNull("Expected rejected filename: '$name'", SecurityValidators.sanitizeFilename(name))
        }
    }

    @Test
    fun sanitizeFilename_acceptsSafeFilenames() {
        assertEquals("photo_2026-12-29.jpg", SecurityValidators.sanitizeFilename("  photo_2026-12-29.jpg  "))
        assertEquals("note vocale 1.mp3", SecurityValidators.sanitizeFilename("note vocale 1.mp3"))
        assertEquals("résumé.pdf", SecurityValidators.sanitizeFilename("résumé.pdf"))
        assertEquals("_temp.bin", SecurityValidators.sanitizeFilename("_temp.bin"))
    }

    @Test
    fun shellQuote_escapesSingleQuotesSafely() {
        assertEquals("'hello'", SecurityValidators.shellQuote("hello"))
        assertEquals("'a'\\''b'", SecurityValidators.shellQuote("a'b"))
        assertEquals("'\$(id)`uname`'", SecurityValidators.shellQuote("\$(id)`uname`"))
    }

    @Test
    fun validateMediaStoreUri_enforcesStrictAllowlist() {
        assertTrue(SecurityValidators.validateMediaStoreUri("content://media/external/downloads/123"))
        assertTrue(SecurityValidators.validateMediaStoreUri("content://media/external/images/media/42"))
        assertTrue(SecurityValidators.validateMediaStoreUri("content://media/external/video/media/99"))
        assertTrue(SecurityValidators.validateMediaStoreUri("content://media/external/audio/media/7"))
        assertTrue(SecurityValidators.validateMediaStoreUri("content://media/external/file/500"))

        val invalid = listOf(
            "content://media/external/downloads",
            "content://media/external/downloads/abc",
            "content://media/external/downloads/123?foo=bar",
            "content://media/external/downloads/123;id",
            "content://media/external/../internal/images/media/1",
            "content://com.whatsapp.provider.media/item/1",
            "file:///sdcard/Download/a.txt"
        )
        for (uri in invalid) {
            assertFalse("Expected invalid URI: $uri", SecurityValidators.validateMediaStoreUri(uri))
        }
    }

    @Test
    fun validateAppMediaPath_andCanonicalCheck() {
        val pinned = setOf("com.whatsapp", "org.telegram.messenger")
        val valid = "/storage/emulated/10/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/IMG-1.jpg"
        assertEquals("com.whatsapp" to valid, SecurityValidators.validateAppMediaPath(valid, 10, pinned))

        val invalidPaths = listOf(
            "/storage/emulated/10/Android/media/com.other/file.jpg",
            "/storage/emulated/0/Android/media/com.whatsapp/file.jpg",
            "/storage/emulated/10/Android/media/com.whatsapp/.nomedia",
            "/storage/emulated/10/Android/media/com.whatsapp/.hidden/file.jpg",
            "/storage/emulated/10/Android/media/com.whatsapp/../com.other/file.jpg",
            "/storage/emulated/10/Android/media/com.whatsapp/",
            "/storage/emulated/10/Android/media/com.whatsapp",
            "/storage/emulated/10/Android/media/com.whatsapp/\$(id).jpg",
            "/storage/emulated/10/Android/media/com.whatsapp/a;b.jpg",
            "/storage/emulated/10/Android/media/com.whatsapp/a\nb.jpg"
        )
        for (p in invalidPaths) {
            assertNull("Expected rejected path: $p", SecurityValidators.validateAppMediaPath(p, 10, pinned))
        }
        assertNull(SecurityValidators.validateAppMediaPath(valid, 0, pinned))

        assertTrue(
            SecurityValidators.isCanonicalPathUnderPackage(
                "/storage/emulated/10/Android/media/com.whatsapp/Images/a.jpg",
                10,
                "com.whatsapp"
            )
        )
        assertTrue(
            SecurityValidators.isCanonicalPathUnderPackage(
                "/data/media/10/Android/media/com.whatsapp/Images/a.jpg",
                10,
                "com.whatsapp"
            )
        )
        assertFalse(
            SecurityValidators.isCanonicalPathUnderPackage(
                "/storage/emulated/0/Android/media/com.whatsapp/Images/a.jpg",
                10,
                "com.whatsapp"
            )
        )
        assertFalse(
            SecurityValidators.isCanonicalPathUnderPackage(
                "/etc/passwd",
                10,
                "com.whatsapp"
            )
        )
        assertFalse(
            SecurityValidators.isCanonicalPathUnderPackage(
                "/storage/emulated/10/Android/media/com.whatsapp/.nomedia",
                10,
                "com.whatsapp"
            )
        )
    }

    @Test
    fun validateHttpsExternalUri_andRelayBaseUrl() {
        assertTrue(SecurityValidators.validateHttpsExternalUri("https://example.com/file.mp3").isSuccess)
        assertTrue(SecurityValidators.validateHttpsExternalUri("https://8.8.8.8/test").isSuccess)

        val rejected = listOf(
            "",
            "http://example.com/file.mp3",
            "ftp://example.com/file.mp3",
            "https://user:pass@example.com/file.mp3",
            "https://localhost/a",
            "https://sub.localhost/a",
            "https://printer.local/a",
            "https://api.internal/a",
            "https://router.home.arpa/a",
            "https://metadata.google.internal/computeMetadata/v1/",
            "https://0.0.0.0/a",
            "https://127.0.0.1/a",
            "https://10.0.0.5/a",
            "https://172.16.0.1/a",
            "https://192.168.1.1/a",
            "https://169.254.169.254/latest/meta-data/",
            "https://100.64.0.1/a",
            "https://[::1]/a",
            "https://[fc00::1]/a",
            "https://[fe80::1]/a",
            "https://[::ffff:127.0.0.1]/a"
        )
        for (url in rejected) {
            assertTrue("Expected rejected URL: $url", SecurityValidators.validateHttpsExternalUri(url).isFailure)
        }

        assertEquals("", SecurityValidators.validateRelayBaseUrl("   ").getOrNull())
        assertEquals(
            "https://relay.example.com",
            SecurityValidators.validateRelayBaseUrl("https://relay.example.com/").getOrNull()
        )
        assertTrue(SecurityValidators.validateRelayBaseUrl("https://relay.example.com?token=abc").isFailure)
        assertTrue(SecurityValidators.validateRelayBaseUrl("https://relay.example.com#frag").isFailure)
        assertTrue(SecurityValidators.validateRelayBaseUrl("http://relay.example.com").isFailure)
    }

    @Test
    fun isPublicIpAddress_blocksPrivateAndSpecialRanges() {
        val nonPublic = listOf(
            "0.0.0.0",
            "10.1.2.3",
            "100.64.0.1",
            "100.127.255.254",
            "127.0.0.1",
            "169.254.169.254",
            "172.16.0.1",
            "172.31.255.254",
            "192.0.0.1",
            "192.0.2.1",
            "192.168.0.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "240.0.0.1",
            "::",
            "::1",
            "fc00::1",
            "fd12:3456:789a::1",
            "fe80::1",
            "ff02::1",
            "2001:db8::1",
            "::ffff:127.0.0.1",
            "::ffff:10.0.0.1",
            "64:ff9b::127.0.0.1",
            "64:ff9b::169.254.169.254"
        )
        for (ip in nonPublic) {
            assertFalse(
                "Expected non-public IP: $ip",
                SecurityValidators.isPublicIpAddress(InetAddress.getByName(ip))
            )
        }

        val publicIps = listOf(
            "1.1.1.1",
            "8.8.8.8",
            "93.184.216.34",
            "100.128.0.1",
            "172.32.0.1",
            "2606:4700:4700::1111"
        )
        for (ip in publicIps) {
            assertTrue(
                "Expected public IP: $ip",
                SecurityValidators.isPublicIpAddress(InetAddress.getByName(ip))
            )
        }
    }

    @Test
    fun constantTimeEquals_keyInput_andSha256Parser() {
        assertTrue(SecurityValidators.constantTimeEquals("Bearer abc123", "Bearer abc123"))
        assertFalse(SecurityValidators.constantTimeEquals("Bearer abc123", "Bearer abc124"))
        assertFalse(SecurityValidators.constantTimeEquals("Bearer abc", "Bearer abc123"))

        assertEquals("3", SecurityValidators.validateKeyInput("home"))
        assertEquals("66", SecurityValidators.validateKeyInput("ENTER"))
        assertEquals("67", SecurityValidators.validateKeyInput("backspace"))
        assertEquals("279", SecurityValidators.validateKeyInput("279"))
        assertEquals("KEYCODE_SEARCH", SecurityValidators.validateKeyInput("keycode_search"))
        assertNull(SecurityValidators.validateKeyInput("513"))
        assertNull(SecurityValidators.validateKeyInput("-1"))
        assertNull(SecurityValidators.validateKeyInput("4; id"))
        assertNull(SecurityValidators.validateKeyInput("KEYCODE_BAD;ID"))

        val validHex = "a".repeat(64)
        assertEquals(validHex, SecurityValidators.parseSha256Checksum("${validHex.uppercase()}  app-release.apk\n"))
        assertEquals(validHex, SecurityValidators.parseSha256Checksum("  $validHex  "))
        assertNull(SecurityValidators.parseSha256Checksum("invalid-checksum"))
        assertNull(SecurityValidators.parseSha256Checksum("a".repeat(63) + "  app-release.apk"))
    }
}
