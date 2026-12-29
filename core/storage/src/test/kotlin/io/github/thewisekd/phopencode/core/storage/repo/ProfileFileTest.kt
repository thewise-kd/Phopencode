package io.github.thewisekd.phopencode.core.storage.repo

import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import io.github.thewisekd.phopencode.core.model.SecretRef
import io.github.thewisekd.phopencode.core.model.ServerProfile
import io.github.thewisekd.phopencode.core.model.ServerProfileId
import io.github.thewisekd.phopencode.core.model.SshAuth
import io.github.thewisekd.phopencode.core.storage_api.SecretValue
import io.github.thewisekd.phopencode.core.testing.storage.FakeSecretStore
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the profile file holds on disk, and how it reads back what it did not write itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class ProfileFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val stores by lazy { TestStores(folder.root) }

    @After
    fun close() {
        stores.close()
    }

    private val passwordProfile = ServerProfile(
        id = ServerProfileId("a"),
        name = "Home",
        host = "server.invalid",
        port = 2222,
        username = "user",
        auth = SshAuth.Password(SecretRef("ref-password")),
        opencodeCredential = SecretRef("ref-opencode"),
        lastUsedAt = Instant.fromEpochSeconds(1_700_000_000),
    )

    private val keyProfile = ServerProfile(
        id = ServerProfileId("b"),
        name = "Work",
        host = "other.invalid",
        username = "user",
        auth = SshAuth.PrivateKey(SecretRef("ref-key"), SecretRef("ref-passphrase")),
    )

    @Test
    fun `saved profiles survive reopening the file`() = runTest {
        val first = stores.profiles()
        DataStoreProfileRepository(first.store).apply {
            save(passwordProfile)
            save(keyProfile)
        }

        val second = stores.reopen(first) { stores.profiles(it) }

        assertEquals(listOf(passwordProfile, keyProfile), DataStoreProfileRepository(second.store).list())
    }

    @Test
    fun `cancellation before a save leaves the file unchanged`() = runTest {
        val repository = DataStoreProfileRepository(stores.profiles().store)
        launch {
            cancel()
            repository.save(passwordProfile)
        }.join()

        assertEquals(emptyList(), repository.list())
    }

    @Test
    fun `cancellation during a rotation waits for the new reference to commit`() {
        val rotated = passwordProfile.copy(opencodeCredential = SecretRef("ref-new"))
        checkCancelledWrite(listOf(rotated)) {
            assertEquals(rotated, update(passwordProfile.id) { rotated })
        }
    }

    @Test
    fun `cancellation during a conditional deletion waits for the removal to commit`() {
        checkCancelledWrite(emptyList()) {
            assertTrue(deleteIfUnchanged(passwordProfile))
        }
    }

    private fun checkCancelledWrite(
        expected: List<ServerProfile>,
        mutate: suspend DataStoreProfileRepository.() -> Unit,
    ) = runTest {
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val serializer = object : Serializer<List<ServerProfile>> by ProfileFileSerializer {
            override suspend fun writeTo(t: List<ServerProfile>, output: OutputStream) {
                if (t == expected) {
                    writing.complete(Unit)
                    release.await()
                }
                ProfileFileSerializer.writeTo(t, output)
            }
        }
        val file = stores.newFile(TestStores.PROFILES)
        val store = DataStoreFactory.create(serializer = serializer, scope = stores.scope()) { file }
        val repository = DataStoreProfileRepository(store)
        repository.save(passwordProfile)
        var returned = false
        val caller = launch {
            repository.mutate()
            returned = true
        }
        val stoppedWaiting = try {
            writing.await()
            caller.cancel()
            testScheduler.runCurrent()
            // A cleanup read can still see the old references while the writer owns the temp file.
            assertEquals(listOf(passwordProfile), repository.list())
            caller.isCompleted
        } finally {
            release.complete(Unit)
        }
        caller.join()
        // Queue behind the pending write to check its outcome even if the caller abandoned it.
        assertEquals(expected, store.updateData { it })
        assertFalse(stoppedWaiting, "caller stopped waiting before the write settled")
        assertTrue(returned)
    }

    @Test
    fun `the profile file holds references, never the password they point at`() = runTest {
        // Assembled at runtime: the repository is public, and the secret scan reads tests too.
        val typed = listOf("correct", "horse", "battery").joinToString("-")
        val secrets = FakeSecretStore()
        SecretValue.ofText(typed).use { secrets.put(SecretRef("ref-password"), it) }
        val opened = stores.profiles()
        DataStoreProfileRepository(opened.store).apply {
            save(passwordProfile)
            save(keyProfile)
        }

        val text = opened.file.readText()

        assertFalse(typed in text, "the password is in the profile file")
        assertTrue("ref-password" in text, "the reference is missing")
        val profiles = Json.parseToJsonElement(text).jsonObject.getValue("profiles").jsonArray
        assertEquals(2, profiles.size)
        profiles.forEach { entry ->
            val profile = entry.jsonObject
            assertEquals(PROFILE_KEYS, profile.keys - OPTIONAL_PROFILE_KEYS, "profile keys")
            assertTrue(profile.keys.all { it in PROFILE_KEYS + OPTIONAL_PROFILE_KEYS }, "unexpected profile keys")
            assertTrue(profile.getValue("auth").jsonObject.keys.all { it in AUTH_KEYS }, "unexpected auth keys")
        }
    }

    @Test
    fun `an entry that cannot be read is left out, and the others are kept`() = runTest {
        val opened = stores.profiles()
        DataStoreProfileRepository(opened.store).save(keyProfile)
        val reopened = stores.reopen(opened) { file ->
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            val broken = JsonObject(mapOf("id" to Json.parseToJsonElement("\"c\"")))
            val entries = JsonArray(root.getValue("profiles").jsonArray + broken)
            file.writeText(JsonObject(root + ("profiles" to entries)).toString())
            stores.profiles(file)
        }

        assertEquals(listOf(keyProfile), DataStoreProfileRepository(reopened.store).list())
    }

    @Test
    fun `keys a later version added are ignored`() = runTest {
        val file = stores.newFile(TestStores.PROFILES)
        file.writeText(
            """
            {"version":9,"future":true,"profiles":[{"id":"b","name":"Work","host":"other.invalid",
            "username":"user","auth":{"type":"password","secretRef":"ref-x","future":1},"future":"x"}]}
            """.trimIndent(),
        )

        val profiles = DataStoreProfileRepository(stores.profiles(file).store).list()

        assertEquals(listOf("b"), profiles.map { it.id.value })
        assertEquals(SshAuth.Password(SecretRef("ref-x")), profiles.single().auth)
    }

    @Test
    fun `a profile written before the opencode port existed loads with no port`() = runTest {
        val file = stores.newFile(TestStores.PROFILES)
        file.writeText(
            """
            {"version":1,"profiles":[{"id":"b","name":"Work","host":"other.invalid","port":22,
            "username":"user","auth":{"type":"password","secretRef":"ref-x"},"opencodeCredential":"ref-o",
            "lastUsedAt":null}]}
            """.trimIndent(),
        )

        val profile = DataStoreProfileRepository(stores.profiles(file).store).list().single()

        assertEquals(null, profile.opencodePort)
        assertEquals(SecretRef("ref-o"), profile.opencodeCredential)
        assertEquals(SshAuth.Password(SecretRef("ref-x")), profile.auth)
    }

    @Test
    fun `the opencode port survives reopening the file, and so does its absence`() = runTest {
        val withPort = passwordProfile.copy(opencodePort = 4096)
        val first = stores.profiles()
        DataStoreProfileRepository(first.store).apply {
            save(withPort)
            save(keyProfile)
        }

        val second = stores.reopen(first) { stores.profiles(it) }

        val read = DataStoreProfileRepository(second.store).list()
        assertEquals(listOf(withPort, keyProfile), read)
        assertEquals(listOf(4096, null), read.map { it.opencodePort })
    }

    @Test
    fun `a profile written before port knocking loads with knocking disabled`() = runTest {
        val file = stores.newFile(TestStores.PROFILES)
        file.writeText(
            """
            {"version":1,"profiles":[{"id":"b","name":"Work","host":"other.invalid","port":22,
            "username":"user","auth":{"type":"privateKey","keyRef":"ref-key","passphraseRef":"ref-passphrase"},
            "opencodeCredential":null,"lastUsedAt":null,"opencodePort":4096}]}
            """.trimIndent(),
        )

        val profile = DataStoreProfileRepository(stores.profiles(file).store).list().single()

        assertEquals(keyProfile.copy(opencodePort = 4096, portKnock = null), profile)
    }

    @Test
    fun `enabling port knocking saves only its secret reference and survives reopening`() = runTest {
        val first = stores.profiles()
        val repository = DataStoreProfileRepository(first.store)
        fun savedProfile() = Json.parseToJsonElement(first.file.readText()).jsonObject
            .getValue("profiles").jsonArray.single().jsonObject

        repository.save(keyProfile)
        val before = savedProfile()
        val ref = SecretRef("ref-knock")
        val enabled = keyProfile.copy(portKnock = ref)
        repository.save(enabled)

        assertEquals(JsonObject(before + ("portKnock" to JsonPrimitive(ref.id))), savedProfile())
        val second = stores.reopen(first) { stores.profiles(it) }
        assertEquals(listOf(enabled), DataStoreProfileRepository(second.store).list())
    }

    @Test
    fun `a file that is not a profile file reads as empty and can be written again`() = runTest {
        val file = stores.newFile(TestStores.PROFILES)
        file.writeText("not json at all {")
        val repository = DataStoreProfileRepository(stores.profiles(file).store)

        assertEquals(emptyList(), repository.list())
        repository.save(keyProfile)
        assertEquals(listOf(keyProfile), repository.list())
    }

    private companion object {
        val PROFILE_KEYS = setOf("id", "name", "host", "port", "username", "auth")
        val OPTIONAL_PROFILE_KEYS = setOf("opencodeCredential", "lastUsedAt", "opencodePort", "portKnock")
        val AUTH_KEYS = setOf("type", "secretRef", "keyRef", "passphraseRef")
    }
}
