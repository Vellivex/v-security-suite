package com.vellivex.messenger

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessengerVaultInteropTest {
    // Generated and decrypted with encryptMessage/decryptMessage from apps/vault/crypto.js.
    // Deliberately public, fictional fixture with Unicode in both inputs.
    private val plain = "🗝️ Fictional vault test\nΚαλημέρα · café"
    private val phrase = "public 🧪 test sentence ÄΩ"
    private val browserPackage = """{"format":"VVAULT","version":1,"kdf":"PBKDF2-SHA256","iterations":600000,"cipher":"AES-256-GCM","salt":"th/BWqqJYkxi6YObO4qALQ==","iv":"eZMHHFNS19luGrSU","ciphertext":"ldcz/1T73T28x617Ci6tl7wxiSscC+i8Vco5VaLnRXfyTKoFkDGHY52X0Hi6q9Gc0mkv7LyAz0oy3lVSgzsuHW3cttmIcw=="}"""

    @Test fun androidDecryptsWebPackageAndRoutesCiphertextToRelay() {
        assertEquals(plain, MessengerVVault.decrypt(browserPackage, phrase))
        assertTrue(MessengerVVault.isChatPackage(browserPackage))
        assertEquals("VVault package", messengerTransferName(browserPackage))
    }

    @Test fun relayRejectsDuplicateFieldsIncludingAnEscapedName() {
        val duplicates = listOf(
            browserPackage.replaceFirst("{", """{"iterations":600000,"""),
            browserPackage.replaceFirst("{", """{"\u0066ormat":"VVAULT","""),
        )
        for (duplicate in duplicates) {
            assertThrows(Exception::class.java) { MessengerVVault.validate(duplicate) }
            assertFalse(MessengerVVault.isChatPackage(duplicate))
        }
    }

    @Test fun onlyBoundedValidEncryptedPackagesCrossTheFilePicker() {
        val packet = browserPackage.padEnd(5_000, ' ')
        assertTrue(MessengerVVault.isChatPackage(packet))
        assertEquals(packet, readVaultTransfer(packet.byteInputStream()))
        for (tool in listOf(HardenedTool.Vault, HardenedTool.Relay)) {
            val request = ToolFileRequest("@fixture:example.test", tool, packet.encodeToByteArray())
            assertEquals(packet, requireNotNull(request.export).decodeToString())
            for (input in listOf(plain.encodeToByteArray(), phrase.encodeToByteArray(),
                browserPackage.padEnd(MessengerVVault.MAX_INPUT + 1).encodeToByteArray(),
                browserPackage.encodeToByteArray() + byteArrayOf(0xff.toByte()))) {
                assertThrows(Exception::class.java) { ToolFileRequest("@fixture:example.test", tool, input) }
                assertThrows(Exception::class.java) { readVaultTransfer(input.inputStream()) }
            }
        }
    }

    @Test fun filesLargerThanChatStayAvailableForFileTransfer() {
        val packet = browserPackage.padEnd(MessengerCipherRelay.LIMIT)
        assertTrue(MessengerVVault.isChatPackage(packet))
        assertFalse(MessengerVVault.isChatPackage("$packet "))
        assertEquals("$packet ", readVaultTransfer("$packet ".byteInputStream()))
    }

    @Test fun authenticatedDecryptRejectsWrongPassphraseAndModifiedCiphertext() {
        assertThrows(Exception::class.java) { MessengerVVault.decrypt(browserPackage, "another public passphrase") }
        val modified = browserPackage.replace("ldcz/1T", "mdcz/1T")
        assertNotEquals(browserPackage, modified)
        assertTrue(MessengerVVault.isChatPackage(modified))
        assertThrows(Exception::class.java) { MessengerVVault.decrypt(modified, phrase) }
    }

    @Test fun encryptingTwiceUsesFreshSaltAndIvAndRecoversExactText() {
        val a = MessengerVVault.encrypt(plain, phrase)
        val b = MessengerVVault.encrypt(plain, phrase)
        val first = org.json.JSONObject(a)
        val second = org.json.JSONObject(b)
        for (field in listOf("salt", "iv", "ciphertext")) assertNotEquals(first.getString(field), second.getString(field))
        assertEquals(plain, MessengerVVault.decrypt(a, phrase))
        assertEquals(plain, MessengerVVault.decrypt(b, phrase))
    }
}
