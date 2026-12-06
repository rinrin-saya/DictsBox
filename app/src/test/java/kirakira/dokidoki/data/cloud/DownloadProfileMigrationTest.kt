package kirakira.dokidoki.data.cloud

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DownloadProfileMigrationTest {
    @Test fun legacyReleaseIsPreservedAndNeverTurnedIntoARepositoryTree() {
        val original = JSONObject().put("downloadRepository", "owner/repo").put("releaseTag", "my-release")
            .put("downloadRef", "main").put("downloadPath", "scheme").put("fileName", "download.zip")
        val migrated = DownloadProfileMigration.read(original)
        assertEquals("", migrated.url)
        assertEquals("", migrated.fileName)
        assertEquals("my-release", JSONObject(migrated.legacy).getString("releaseTag"))
        assertEquals("scheme", JSONObject(migrated.legacy).getString("downloadPath"))
        assertTrue(DownloadProfileMigration.description(migrated.legacy).contains("my-release"))
    }

    @Test fun mixedLegacySourcesAreNotGuessedOrLost() {
        val original = JSONObject().put("downloadRepository", "owner/repo").put("releaseTag", "latest")
            .put("downloadRef", "feature/sync").put("downloadPath", "lua/a.lua").put("customUrl", "https://example.com/dict.yaml")
        val migrated = DownloadProfileMigration.read(original)
        assertEquals("", migrated.url)
        for (key in original.keys()) assertEquals(original.getString(key), JSONObject(migrated.legacy).getString(key))
        assertEquals(migrated.legacy, DownloadProfileMigration.afterEditing(migrated.legacy, ""))
        assertEquals(migrated.legacy, DownloadProfileMigration.afterEditing(migrated.legacy, "http://example.com/a"))
        assertEquals("", DownloadProfileMigration.afterEditing(migrated.legacy, "https://github.com/owner/repo/releases/tag/latest"))
    }

    @Test fun loneLegacyDirectLinkAndExplicitNameSurviveAnUpgrade() {
        val json = JSONObject().put("customUrl", "https://example.com/dict.yaml").put("fileName", "mine.yaml")
        val migrated = DownloadProfileMigration.read(json)
        assertEquals("https://example.com/dict.yaml", migrated.url)
        assertEquals("mine.yaml", migrated.fileName)
    }

    @Test fun modernUrlAndPendingLegacyAreStableAcrossSettingsSaves() {
        val json = JSONObject().put("downloadUrl", "https://example.com/a").put("fileName", "a.yaml")
            .put("legacyDownload", "{\"releaseTag\":\"v2\"}")
        val loaded = DownloadProfileMigration.read(json)
        assertEquals("https://example.com/a", loaded.url)
        assertEquals("a.yaml", loaded.fileName)
        assertEquals(json.getString("legacyDownload"), loaded.legacy)
        assertEquals("", DownloadProfileMigration.read(JSONObject()).legacy)
    }
}
