package com.neutrino.drive.core

import com.neutrino.drive.core.api.NeutrinoApi
import com.neutrino.drive.core.drive.Downloader
import com.neutrino.drive.core.drive.FilePendingKeyStore
import com.neutrino.drive.core.drive.ImportMetadata
import com.neutrino.drive.core.drive.KeyShareFailure
import com.neutrino.drive.core.drive.SharePartialException
import com.neutrino.drive.core.drive.ShareRole
import com.neutrino.drive.core.drive.SharingService
import com.neutrino.drive.core.drive.UploadSource
import com.neutrino.drive.core.drive.Uploader
import com.neutrino.shared.core.FakeServer
import com.neutrino.shared.core.crypto.B64
import com.neutrino.shared.core.crypto.FileCrypto
import com.neutrino.shared.core.crypto.SealedThumbnail
import com.neutrino.shared.core.crypto.SecretStream
import com.neutrino.shared.core.crypto.Sodium
import com.neutrino.shared.core.keys.DeviceKeyCheck
import com.neutrino.shared.core.keys.InMemoryKeyringStore
import com.neutrino.shared.core.keys.KeyException
import com.neutrino.shared.core.keys.KeyManager
import com.neutrino.shared.core.keys.Keyring
import com.neutrino.shared.core.keys.KeyringException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

/**
 * Drive's protocol against [FakeServer]: real HTTP, real crypto, real multipart. Sign-in and key
 * provisioning are tested in neutrino_shared_android.
 */
class EndToEndTest {

    private lateinit var fake: FakeServer
    private lateinit var tmp: File

    @Before
    fun setUp() {
        fake = FakeServer()
        tmp = Files.createTempDirectory("nd-test").toFile()
    }

    @After
    fun tearDown() {
        fake.shutdown()
        tmp.deleteRecursively()
    }

    private class Client(val fake: FakeServer, tmp: File) {
        val api = fake.client { http, auth -> NeutrinoApi(http, auth) }
        val keys = InMemoryKeyringStore()
        val check = DeviceKeyCheck(api, keys)
        val manager = KeyManager(api, keys, check)
        val pending = FilePendingKeyStore(File(tmp, "pending.json"))
        val uploader = Uploader(api, keys, check, pending, File(tmp, "up"))
        val downloader = Downloader(api, keys)
    }

    private fun signedIn(): Client = Client(fake, tmp).also { runBlocking { it.api.auth.login(fake.email, fake.password) } }

    @Test
    fun uploadThenDownloadRoundTripsAndSendsThePartsInTheServersOrder() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        val content = ByteArray(200_000) { (it * 13).toByte() }
        val created = Instant.parse("2025-06-01T10:15:30Z")
        val result = c.uploader.upload(
            UploadSource("Plan — v2.pdf", "application/pdf") { content.inputStream() },
            folderId = null,
            thumbnailBase64 = "AAAA",
            importMetadata = ImportMetadata(created, created, "photo-sync:42"),
        )
        assertEquals(
            listOf("encrypted_metadata", "thumbnail_b64", "encrypted_file_key", "key_version",
                "created_at", "updated_at", "import_source", "file"),
            fake.lastUploadParts,
        )
        val stored = fake.files[result.id]!!
        assertEquals("application/pdf", stored.mimeType)
        assertEquals("Plan — v2.pdf", stored.name)
        assertEquals("2025-06-01T10:15:30Z", stored.createdAt)
        // The server holds ciphertext, not the file.
        assertFalse(String(stored.blob, Charsets.ISO_8859_1).contains(String(content.copyOf(64), Charsets.ISO_8859_1)))
        // The key came in the body; no separate PUT was needed.
        assertFalse(fake.requestLog.any { it.startsWith("PUT /api/v1/drive/files/${result.id}/key") })
        assertTrue(c.pending.all().isEmpty())

        val out = File(tmp, "out.pdf")
        c.downloader.download(result.id, out)
        assertArrayEquals(content, out.readBytes())

        // And the metadata is what the web would read.
        val dek = FileCrypto.openSealedDek(fake.keyRefs[result.id]!![fake.userId]!!.first, c.manager.keyring()!!.active!!.secretKey)!!
        assertEquals(FileCrypto.Metadata("Plan — v2.pdf", "application/pdf"), FileCrypto.decryptMetadata(stored.encryptedMetadata, dek))
        // The cover is sealed with the same key (neutrino#383).
        assertArrayEquals(ByteArray(3), SealedThumbnail.open(B64.decode(stored.thumbnail!!)!!, dek))
    }

    /**
     * After an upload into a folder, the DEK reaches everyone the folder's `key-recipients` names —
     * here a personal access token's agent (neutrino#361) — as the same key the owner holds.
     */
    @Test
    fun anUploadIntoAFolderIsSealedToItsKeyRecipients() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        val agent = Sodium.boxKeyPair()
        fake.folders["reports"] = "Reports" to null
        fake.keyRecipients["reports"] = listOf(Triple("pat:t1", "agent", B64.encode(agent.publicKey)))

        val result = c.uploader.upload(UploadSource("r.txt", "text/plain") { "report".byteInputStream() }, "reports")

        val mine = FileCrypto.openSealedDek(fake.keyRefs[result.id]!![fake.userId]!!.first, c.manager.keyring()!!.active!!.secretKey)!!
        val theirs = FileCrypto.openSealedDek(fake.keyRefs[result.id]!!["pat:t1"]!!.first, agent.secretKey)!!
        assertArrayEquals(mine, theirs)
    }

    @Test
    fun uploadsAreNeb1WithOrWithoutAKnownLength() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        val content = ByteArray(3 * 1024 * 1024 + 7) { (it * 17).toByte() }
        for (length in listOf(content.size.toLong(), null)) {
            val result = c.uploader.upload(UploadSource("v.mov", "video/quicktime", length) { content.inputStream() }, null)
            val blob = fake.files[result.id]!!.blob
            assertArrayEquals("NEB1".toByteArray(), blob.copyOf(4))
            // A video is written seekable (alg 0x02, neutrino#352): 16 tag bytes per chunk, not 17.
            assertEquals(2, blob[5].toInt())
            assertEquals(44L + content.size + 16 * 4, blob.size.toLong())
            val out = File(tmp, "v-$length.mov")
            c.downloader.download(result.id, out)
            assertArrayEquals(content, out.readBytes())
        }
    }

    @Test
    fun aDocumentUploadStaysSequentialNeb1() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        val content = ByteArray(5000) { (it * 3).toByte() }
        val result = c.uploader.upload(UploadSource("a.pdf", "application/pdf", content.size.toLong()) { content.inputStream() }, null)
        val blob = fake.files[result.id]!!.blob
        assertEquals(1, blob[5].toInt())
        assertEquals(44L + content.size + 17, blob.size.toLong())
    }

    @Test
    fun aSourceShorterThanItsStatedLengthIsRefused() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        try {
            c.uploader.upload(UploadSource("a.bin", "application/octet-stream", 100) { ByteArray(99).inputStream() }, null)
            fail()
        } catch (_: java.io.IOException) {
        }
        assertTrue(fake.files.isEmpty())
    }

    @Test
    fun aNeb1BodyDownloads() = runBlocking {
        // Another client wrote the file as NEB1 (neutrino#318): the downloader must open it too.
        val c = signedIn()
        c.manager.provision()
        val result = c.uploader.upload(UploadSource("clip.mov", "video/quicktime") { "x".byteInputStream() }, null)
        val dek = FileCrypto.openSealedDek(fake.keyRefs[result.id]!![fake.userId]!!.first, c.manager.keyring()!!.active!!.secretKey)!!
        val content = ByteArray(3 * 4096 + 5) { (it * 31).toByte() }
        fake.files[result.id] = fake.files[result.id]!!.copy(blob = SecretStream.encryptNeb1(content, dek, 4096))

        val out = File(tmp, "clip.mov")
        c.downloader.download(result.id, out)
        assertArrayEquals(content, out.readBytes())

        // A damaged chunk fails the download and leaves nothing behind.
        val damaged = SecretStream.encryptNeb1(content, dek, 4096).also { it[100] = (it[100].toInt() xor 1).toByte() }
        fake.files[result.id] = fake.files[result.id]!!.copy(blob = damaged)
        val bad = File(tmp, "bad.mov")
        try {
            c.downloader.download(result.id, bad); fail()
        } catch (_: Downloader.DownloadException.DecryptionFailed) {
        }
        assertFalse(bad.exists())
    }

    @Test
    fun anOlderServerGetsTheKeyByPut() = runBlocking {
        fake.acceptsKeyInBody = false
        val c = signedIn()
        c.manager.provision()
        val result = c.uploader.upload(UploadSource("a.txt", "text/plain") { "hi".byteInputStream() }, null)
        assertTrue(fake.requestLog.any { it == "PUT /api/v1/drive/files/${result.id}/key" })
        val out = File(tmp, "a.txt")
        c.downloader.download(result.id, out)
        assertEquals("hi", out.readText())
    }

    @Test
    fun aStaleKeyIsRefusedBeforeAnythingIsSealed() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        // Another device replaces the account key.
        fake.publishedKeys[fake.userId]!! += FakeServer.Published(B64.encode(Sodium.boxKeyPair().publicKey), 2)
        c.check.forget()
        try {
            c.uploader.upload(UploadSource("a.txt", "text/plain") { "x".byteInputStream() }, null); fail()
        } catch (_: KeyException.StaleEncryptionKey) {
        }
        assertTrue(fake.files.isEmpty())
    }

    @Test
    fun noKeyMeansNoUpload() = runBlocking {
        val c = signedIn()
        try {
            c.uploader.upload(UploadSource("a.txt", "text/plain") { "x".byteInputStream() }, null); fail()
        } catch (_: KeyException.NoEncryptionKey) {
        }
    }

    @Test
    fun aFileSealedToARetiredVersionNeedsThatVersion() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        val id = c.uploader.upload(UploadSource("old.txt", "text/plain") { "old".byteInputStream() }, null).id

        // Rotate: v1 retired, v2 active. A device holding only v2 cannot open the v1 file ...
        val v1 = c.manager.keyring()!!.active!!
        val v2 = Sodium.boxKeyPair()
        fake.publishedKeys[fake.userId]!! += FakeServer.Published(B64.encode(v2.publicKey), 2)
        val phone = signedIn()
        phone.keys.store(Keyring.fromKeyPair(fake.userId, v2.secretKey, 2))
        try {
            phone.downloader.download(id, File(tmp, "x")); fail()
        } catch (e: KeyringException.MissingVersion) {
            assertEquals(1, e.version)
        }

        // ... until it pulls the key file, where v1 is sealed to v2.
        fake.keyFile = """{"userId":"${fake.userId}","keys":[{"keyVersion":1,"encryptedKey":"${B64.encode(Sodium.boxSeal(v1.secretKey, v2.publicKey))}","publicKey":"${B64.encode(v1.publicKey)}"}],"createdAt":"c","updatedAt":"u"}"""
        val outcome = phone.manager.pullKeyFile()
        assertEquals(1, outcome.recovered)
        assertFalse(outcome.activeIsStale)
        phone.downloader.download(id, File(tmp, "old.txt"))
        assertEquals("old", File(tmp, "old.txt").readText())
        assertEquals(2, phone.manager.keyring()!!.active!!.version)
    }

    @Test
    fun sharingGrantsBeforeItSharesTheKeyAndReportsPartialSuccess() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        val id = c.uploader.upload(UploadSource("s.txt", "text/plain") { "secret".byteInputStream() }, null).id
        val sharing = SharingService(c.api, c.keys)

        // Recipient has no key yet: permission granted, key share reported as partial.
        fake.users["user-0002"] = "b@example.com"
        try {
            sharing.addPerson("b@example.com", ShareRole.VIEWER, false, id); fail()
        } catch (e: SharePartialException) {
            assertEquals(KeyShareFailure.RECIPIENT_HAS_NO_KEY, e.reason)
        }
        assertTrue(fake.permissions.any { it.second == "user-0002" })

        // Once they publish one, the DEK is re-sealed to it, under their version.
        val theirs = Sodium.boxKeyPair()
        fake.publishedKeys["user-0002"] = mutableListOf(FakeServer.Published(B64.encode(theirs.publicKey), 1))
        sharing.addPerson("b@example.com", ShareRole.EDITOR, false, id)
        val (sealed, version) = fake.keyRefs[id]!!["user-0002"]!!
        assertEquals(1, version)
        val dek = FileCrypto.openSealedDek(sealed, theirs.secretKey)
        assertNotNull(dek)
        assertEquals("secret", FileCrypto.decryptFile(fake.files[id]!!.blob, dek!!).decodeToString())

        val grant = fake.requestLog.indexOfLast { it.endsWith("/permissions") }
        val share = fake.requestLog.indexOfLast { it.endsWith("/key/share") }
        assertTrue(grant < share)
    }

    @Test
    fun anInterruptedUploadIsFinishedNotDuplicated() = runBlocking {
        val c = signedIn()
        c.manager.provision()
        fake.acceptsKeyInBody = false
        val first = c.uploader.upload(UploadSource("p.jpg", "image/jpeg") { "pixels".byteInputStream() }, null, uploadId = "photo-sync:7")
        // Simulate a crash between the blob POST and the key PUT: drop the key ref, leave a record.
        val (sealed, version) = fake.keyRefs[first.id]!![fake.userId]!!
        fake.keyRefs.remove(first.id)
        c.pending.put(com.neutrino.drive.core.drive.PendingKey("photo-sync:7", sealed, version, "p.jpg", first.id, System.currentTimeMillis()))

        val again = c.uploader.upload(UploadSource("p.jpg", "image/jpeg") { "pixels".byteInputStream() }, null, uploadId = "photo-sync:7")
        assertEquals(first.id, again.id)
        assertEquals(1, fake.files.size)
        assertNotNull(fake.keyRefs[first.id])
        assertNull(c.pending.get("photo-sync:7"))
    }
}
