package kirakira.dokidoki.data.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class SnapshotRulesTest {
    @Test fun preservesSchemeLuaOpenccAndPortableUserDictionaries() {
        for (path in listOf(
            "default.custom.yaml", "scheme/wanxiang.schema.yaml", "dicts/用户词库.dict.yaml",
            "lua/filter/main.lua", "opencc/t2s.json", "opencc/用户词库.txt", "userdb/my.userdb.txt", "words.tsv",
        )) assertTrue(path, SnapshotRules.accepts(path))
    }

    @Test fun excludesLiveStateDeploymentAndRepositoryAutomation() {
        for (path in listOf(
            ".git/config", ".github/workflows/release.yml", "scheme/build/a.yaml", "build/a.table.bin",
            "sync/device/a", "logs/rime.log", "cache/a", ".cache/a", "installation.yaml", "nested/installation.yaml",
            "user.yaml", "luna.userdb/CURRENT", "USER.USERDB/LOG", "luna.userdb.kct", "luna.userdb.rdb",
            "luna.table.bin", "luna.prism.bin", "luna.reverse.bin", "rime.log", "rime.log.1", "a.lock", "a.tmp",
        )) assertFalse(path, SnapshotRules.accepts(path))
    }

    @Test fun uploadBlacklistMatchesRootRelativePathsAndKeepsRegexSemantics() {
        val rules = UploadBlacklist.compile("# 注释\n  # 带空格的注释\n(?i)\\.gram$\r\n \r\n^private/\n^dicts/用户\\.dict\\.yaml$\nsecret")
        for (path in listOf("wanxiang.gram", "dicts/WANXIANG.GRAM", "private/file.yaml", "dicts/用户.dict.yaml", "my-secret.yaml")) {
            assertTrue(path, rules.excludes(path))
        }
        assertTrue(rules.excludes("private", directory = true))
        assertFalse(rules.excludes("private"))
        for (path in listOf("wanxiang.gram.yaml", "nested/private/file.yaml", "dicts/用户2.dict.yaml", "default.custom.yaml", "my.userdb.txt")) {
            assertFalse(path, rules.excludes(path))
        }
        assertFalse(UploadBlacklist.compile("GRAM$").excludes("wanxiang.gram"))
        assertTrue(UploadBlacklist.compile("^wanxiang\\.gram$").excludes("wanxiang.gram"))
        assertFalse(UploadBlacklist.compile("^wanxiang\\.gram$").excludes("dicts/wanxiang.gram"))
        assertFalse(UploadBlacklist.compile("word ").excludes("word.yaml"))
        assertTrue(UploadBlacklist.compile("word ").excludes("word .yaml"))
        assertFalse(UploadBlacklist.compile(" \n\r\n ").excludes("any.yaml"))
        assertFalse(UploadBlacklist.compile("# ^private/").excludes("private/file.yaml"))
        assertTrue(UploadBlacklist.compile("\\#literal").excludes("#literal"))
        assertFalse(UploadBlacklist.EMPTY.excludes("any.yaml"))
    }

    @Test fun invalidOrOversizedUploadBlacklistFailsClosedWithTheOriginalLineNumber() {
        val error = assertThrows(IllegalArgumentException::class.java) { UploadBlacklist.compile("\n\\.gram$\n[") }
        assertTrue(error.message.orEmpty().contains("第 3 行"))
        assertThrows(IllegalArgumentException::class.java) { UploadBlacklist.compile("a".repeat(1025)) }
        assertThrows(IllegalArgumentException::class.java) { UploadBlacklist.compile("a\n".repeat(101)) }
        assertThrows(IllegalArgumentException::class.java) { UploadBlacklist.compile("a".repeat(16_385)) }
        // Upload exclusions must not change the default rules shared with download/installation.
        assertTrue(SnapshotRules.accepts("wanxiang.gram"))
        assertFalse(SnapshotRules.accepts(".github/workflows/upload.yml"))
        assertTrue(SnapshotRules.accepts("my.userdb.txt"))
    }

    @Test fun neverAcceptsEscapingOrAmbiguousPaths() {
        for (path in listOf("", "/tmp/a", "../a", "scheme/../../a", "a\\b", "C:/a", "a//b", "a/./b", "a/", "a\u0000b")) {
            assertFalse(path, SnapshotRules.accepts(path))
        }
    }
}
