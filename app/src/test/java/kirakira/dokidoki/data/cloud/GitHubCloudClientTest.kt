package kirakira.dokidoki.data.cloud

import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Pure contract/hash/validation tests only: no network and no runtime calls into Android org.json. */
class GitHubCloudClientTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun gitBlobHashIncludesGitHeaderAndExactByteLength() {
        val file = temporary.newFile()
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", CloudChecks.gitBlobSha(file))
        file.writeText("hello\n")
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", CloudChecks.gitBlobSha(file))
        val first = CloudChecks.fingerprint(file)
        file.writeText("HELLO\n")
        val second = CloudChecks.fingerprint(file)
        assertEquals(first.size, second.size)
        assertFalse(first.blob == second.blob)
        assertFalse(first.sha256 == second.sha256)
    }

    @Test fun acceptsRepositoryNamesAndEncodesRefsWithoutQueryInjection() {
        assertEquals("likelucia/dict", CloudChecks.repository("LikeLucia/dict"))
        assertEquals("feature/cloud-sync", CloudChecks.ref("feature/cloud-sync"))
        assertEquals("feature%2Fcloud-sync", CloudChecks.segment("feature/cloud-sync"))
        assertEquals("lua/%E6%B5%8B%E8%AF%95.lua", CloudChecks.path("lua/测试.lua"))
        for (value in listOf("owner", "owner/repo/more", "https://github.com/owner/repo", "../repo", "owner/..", "-owner/repo", "owner/repo?token=x")) {
            assertThrows(value, IllegalArgumentException::class.java) { CloudChecks.repository(value) }
        }
        for (value in listOf("", "@", "-main", "main..bad", "a//b", "a/.b", "main.lock", "a\\b", "a?b", "a# b", "a@{b", "a\nb")) {
            assertThrows(value, IllegalArgumentException::class.java) { CloudChecks.ref(value) }
        }
    }

    @Test fun authorizationCanOnlyRemainOnTheExactHttpsApiHost() {
        val api = URL("https://api.github.com/repos/a/b")
        assertTrue(CloudChecks.isApi(api))
        assertTrue(CloudChecks.retainAuthorization(api, URL("https://api.github.com:443/repos/a/b")))
        for (value in listOf(
            "https://objects.githubusercontent.com/a?signature=private", "https://api.github.com.evil.example/a",
            "http://api.github.com/a", "https://api.github.com:444/a", "https://user@api.github.com/a",
        )) assertFalse(value, CloudChecks.retainAuthorization(api, URL(value)))
        assertFalse(CloudChecks.retainAuthorization(URL("https://example.com/a"), api))
    }

    @Test fun customUrlsRequireHttpsAndNoEmbeddedCredentials() {
        assertEquals("example.com", CloudChecks.httpsUrl("https://example.com/a?signature=secret").host)
        for (value in listOf("http://example.com/a", "file:///tmp/a", "https://user:token@example.com/a", "https://example.com:80/a", "https://example.com/a#fragment", "https://example.com/a\nb")) {
            assertThrows(value, IllegalArgumentException::class.java) { CloudChecks.httpsUrl(value) }
        }
    }

    @Test fun commitIdentityDefaultsAndNormalizationKeepTheBotAddressValid() {
        val bot = CommitIdentity()
        assertEquals("github-actions[bot]", bot.name)
        assertEquals("41898282+github-actions[bot]@users.noreply.github.com", bot.email)
        assertEquals(bot, bot.normalized())
        assertEquals(bot, CommitIdentity("  ", " ").normalized())
        assertEquals(CommitIdentity("Fixture Author", "fixture@example.com"),
            CommitIdentity("  Fixture Author  ", " fixture@example.com ").normalized())
    }

    @Test fun commitIdentityRejectsPartialOrMalformedMetadataWithoutEchoingIt() {
        for (identity in listOf(
            CommitIdentity("", "fixture@example.com"), CommitIdentity("Fixture", ""),
            CommitIdentity("bad\nname", "fixture@example.com"), CommitIdentity("bad\u0000name", "fixture@example.com"),
            CommitIdentity("bad\u202Ename", "fixture@example.com"), CommitIdentity("bad<name", "fixture@example.com"),
            CommitIdentity("a".repeat(257), "fixture@example.com"), CommitIdentity("Fixture", "@example.com"),
            CommitIdentity("Fixture", "bad@@example.com"), CommitIdentity("Fixture", "bad@localhost"),
            CommitIdentity("Fixture", "bad@example..com"), CommitIdentity("Fixture", "bad name@example.com"),
            CommitIdentity("Fixture", "bad@example.com\n"), CommitIdentity("\n", "\t"),
            CommitIdentity("Fixture", "a".repeat(250) + "@example.com"),
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) { identity.normalized() }
            assertTrue(failure.message.orEmpty().contains("提交身份"))
            assertFalse(failure.message.orEmpty().contains("fixture@example.com"))
        }
    }

    @Test fun sharedModelsKeepUiContractAndChangeDetection() {
        assertEquals("scheme", GitHubLocation("owner/repo").directory)
        assertEquals("", GitHubLocation("owner/repo").branch)
        val empty = UploadPreview("main", null, emptyList(), emptyList(), 2, listOf("remote.yaml"), emptyList())
        assertFalse(empty.hasChanges)
        assertTrue(empty.copy(added = listOf("a.yaml")).hasChanges)
        assertTrue(empty.copy(changed = listOf("a.yaml")).hasChanges)
    }
}
