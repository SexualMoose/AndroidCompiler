package com.androidcompiler.toolchain

import com.androidcompiler.toolchain.pipeline.BuildRequest
import com.androidcompiler.toolchain.pipeline.BuildSizing
import com.androidcompiler.toolchain.pipeline.ProjectScan
import com.androidcompiler.toolchain.registry.AndroidPlatforms
import com.androidcompiler.toolchain.termux.DebExtractor
import com.androidcompiler.toolchain.termux.TermuxIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TermuxIndexTest {
    private val index = """
        Package: openjdk-17
        Architecture: aarch64
        Version: 17.0.21.1
        Depends: libc++, zlib (>= 1.3), libandroid-shmem | other, alsa-lib
        Filename: pool/main/o/openjdk-17/openjdk-17_17.0.21.1_aarch64.deb
        Size: 96280684
        SHA256: aa11

        Package: libc++
        Version: 30
        Filename: pool/main/libc/libc++/libc++_30_aarch64.deb
        Size: 341000
        SHA256: bb22

        Package: zlib
        Version: 1.4
        Depends: libc++
        Filename: pool/main/z/zlib/zlib_1.4_aarch64.deb
        Size: 63000
        SHA256: cc33

        Package: libandroid-shmem
        Version: 0.7
        Filename: pool/main/liba/libandroid-shmem/x.deb
        Size: 7000
        SHA256: dd44

        Package: alsa-lib
        Version: 1.2
        Depends: missing-package
        Filename: pool/main/a/alsa-lib/x.deb
        Size: 1
        SHA256: ee55
    """.trimIndent()

    private fun parsed() = TermuxIndex.parse(index.lineSequence())

    @Test fun parsesEveryField() {
        val jdk = parsed().getValue("openjdk-17")
        assertEquals("17.0.21.1", jdk.version)
        assertEquals(96280684L, jdk.size)
        assertEquals("aa11", jdk.sha256)
        assertEquals("pool/main/o/openjdk-17/openjdk-17_17.0.21.1_aarch64.deb", jdk.filename)
        assertEquals(listOf("libc++", "zlib", "libandroid-shmem", "alsa-lib"), jdk.depends)
        assertEquals(5, parsed().size)
    }

    @Test fun filterKeepsOnlyWantedPackages() {
        assertEquals(setOf("zlib"), TermuxIndex.parse(index.lineSequence()) { it == "zlib" }.keys)
    }

    @Test fun closureFollowsDependenciesOnceAndSkipsExcluded() {
        val names = TermuxIndex.closure(parsed(), listOf("openjdk-17"), exclude = setOf("alsa-lib")).map { it.name }
        assertEquals(listOf("openjdk-17", "libc++", "zlib", "libandroid-shmem"), names)
    }

    @Test fun closureFailsOnAMissingPackage() {
        assertThrows(IllegalStateException::class.java) { TermuxIndex.closure(parsed(), listOf("openjdk-17")) }
    }

    @Test fun dependsAndVersions() {
        assertEquals(emptyList<String>(), TermuxIndex.parseDepends(null))
        assertEquals(listOf("a", "b", "c"), TermuxIndex.parseDepends("a, b (>= 1.0), c | d"))
        assertEquals(17, TermuxIndex.majorVersion("17.0.21.1"))
        assertEquals(2026, TermuxIndex.majorVersion("1:2026.12.03"))
        assertNull(TermuxIndex.majorVersion("beta"))
    }

    @Test fun everyAndroidAbiMapsToATermuxArchitecture() {
        assertEquals("aarch64", TermuxIndex.archForAbi("arm64-v8a"))
        assertEquals("arm", TermuxIndex.archForAbi("armeabi-v7a"))
        assertEquals("x86_64", TermuxIndex.archForAbi("x86_64"))
        assertEquals("i686", TermuxIndex.archForAbi("x86"))
        assertNull(TermuxIndex.archForAbi("mips"))
    }
}

class DebExtractorTest {
    @Test fun pathsOutsideThePrefixAreRefused() {
        assertEquals("lib/libz.so", DebExtractor.relativePath("./data/data/com.termux/files/usr/lib/libz.so"))
        assertEquals("", DebExtractor.relativePath("./data/data/com.termux/files/usr/"))
        assertNull(DebExtractor.relativePath("./data/data/com.termux/files/home/x"))
        assertNull(DebExtractor.relativePath("./etc/passwd"))
        assertNull(DebExtractor.relativePath("./data/data/com.termux/files/usr/lib/../../../x"))
    }

    @Test fun linksIntoTermuxPointIntoOurFolder() {
        val prefix = File("/data/user/0/app/files/toolchain/jdk17")
        assertEquals(
            prefix.absolutePath + "/etc/tls/cacerts",
            DebExtractor.mapLinkTarget("/data/data/com.termux/files/usr/etc/tls/cacerts", prefix)
        )
        assertEquals("libz.so.1", DebExtractor.mapLinkTarget("libz.so.1", prefix))
        assertEquals("/system/bin/sh", DebExtractor.mapLinkTarget("/system/bin/sh", prefix))
    }
}

class BuildRequestTest {
    @Test fun ordinaryTasksAreAccepted() {
        listOf("assembleDebug", ":app:assembleRelease", "bundleRelease", "lib-core:assemble_x").forEach {
            assertTrue(it, BuildRequest.isValidTask(it))
        }
        assertNull(BuildRequest().problem())
    }

    @Test fun anythingGradleWouldReadAsAnOptionIsRefused() {
        listOf("--init-script", "-Dfoo=bar", "-x", "assemble debug", "a;b", "\$(id)", "", ":", "app:", "a/b", "9lives").forEach {
            assertFalse(it, BuildRequest.isValidTask(it))
        }
        assertNotNull(BuildRequest(tasks = listOf("assembleDebug", "--offline")).problem())
        assertNotNull(BuildRequest(tasks = emptyList()).problem())
        assertNotNull(BuildRequest(tasks = List(9) { "assembleDebug" }).problem())
        assertNotNull(BuildRequest(jdk = 11).problem())
    }

    @Test fun projectKeysCannotLeaveTheWorkFolder() {
        assertTrue(BuildRequest.isValidKey("fleet-guardian_1.2"))
        listOf("..", ".", "a/b", "../x", "", "a b", ".hidden").forEach { assertFalse(it, BuildRequest.isValidKey(it)) }
        assertNotNull(BuildRequest(projectKey = "../x").problem())
        assertTrue(BuildRequest.isValidKey(BuildRequest.keyFor("My App (v2).zip")))
        assertTrue(BuildRequest.isValidKey(BuildRequest.keyFor("../../etc")))
        assertTrue(BuildRequest.keyFor("///").startsWith("project-"))
        assertEquals("plain-name_1.2", BuildRequest.keyFor("plain-name_1.2"))
        // Letters outside A-Z are replaced, and two such names stay apart.
        listOf("Prüfung", "Проект", "プロジェクト").forEach { assertTrue(it, BuildRequest.isValidKey(BuildRequest.keyFor(it))) }
        assertFalse(BuildRequest.keyFor("Проект") == BuildRequest.keyFor("Проекты"))
        assertTrue(BuildRequest.isValidKey(BuildRequest.keyFor("x".repeat(200) + " y")))
    }
}

class BuildSizingTest {
    @Test fun aLargePhoneGetsABigHeapAndSeveralWorkers() {
        val plan = BuildSizing.plan(totalRamMb = 11_500, cores = 8, is64Bit = true)
        assertEquals(5120, plan.heapMb)
        assertEquals(6, plan.workers)
        assertFalse(plan.serialGc)
        assertNull(plan.codeCacheMb)
    }

    @Test fun aSmallPhoneStaysWithinItsMemory() {
        val plan = BuildSizing.plan(totalRamMb = 2_800, cores = 4, is64Bit = true)
        assertEquals(1216, plan.heapMb)
        assertEquals(1, plan.workers)
        assertTrue(plan.serialGc)
    }

    @Test fun thirtyTwoBitIsCappedByAddressSpace() {
        val plan = BuildSizing.plan(totalRamMb = 8_000, cores = 8, is64Bit = false)
        assertEquals(1024, plan.heapMb)
        assertTrue(plan.workers <= 2)
        assertTrue(plan.serialGc)
        assertEquals(128, plan.codeCacheMb)
    }

    @Test fun neverBelowTheMinimumOrBelowOneWorker() {
        val plan = BuildSizing.plan(totalRamMb = 900, cores = 1, is64Bit = true)
        assertEquals(768, plan.heapMb)
        assertEquals(1, plan.workers)
    }
}

class ProjectScanTest {
    private fun scan(vararg texts: String) = ProjectScan.scanTexts(texts.asSequence())

    @Test fun kotlinScriptForms() {
        val result = scan(
            """plugins { id("com.android.application") version "8.7.3" apply false }""",
            """android { compileSdk = 35
               buildToolsVersion = "34.0.0" }
               kotlin { jvmToolchain(21) }"""
        )
        assertEquals(setOf("35"), result.compileSdks)
        assertEquals("34.0.0", result.buildToolsVersion)
        assertEquals(setOf(21), result.javaToolchains)
        assertEquals("8.7.3", result.agpVersion)
    }

    @Test fun groovyForms() {
        val result = scan(
            "classpath 'com.android.tools.build:gradle:7.4.2'",
            "android {\n  compileSdkVersion 33\n  buildToolsVersion '33.0.1'\n}",
            "java { toolchain { languageVersion = JavaLanguageVersion.of(17) } }"
        )
        assertEquals(setOf("33"), result.compileSdks)
        assertEquals("33.0.1", result.buildToolsVersion)
        assertEquals(setOf(17), result.javaToolchains)
        assertEquals("7.4.2", result.agpVersion)
    }

    @Test fun versionCatalogAndMinorApiLevel() {
        val result = scan(
            "[versions]\nagp = \"9.4.1\"\nkotlin = \"2.3.0\"",
            "android { compileSdk { version = release(36) { minorApiLevel = 1 } } }",
            "android { compileSdk = 34 }"
        )
        assertEquals("9.4.1", result.agpVersion)
        assertEquals(setOf("36.1", "34"), result.compileSdks)
    }

    @Test fun nothingFoundIsEmptyNotACrash() {
        val result = scan("// no android here", "")
        assertTrue(result.compileSdks.isEmpty())
        assertNull(result.agpVersion)
        assertNull(result.buildToolsVersion)
    }
}

class AndroidPlatformsTest {
    @Test fun everyLevelFromAndroid9IsListedWithAChecksum() {
        (28..36).forEach { assertNotNull("platform $it", AndroidPlatforms.find(it.toString())) }
        AndroidPlatforms.keys().forEach { key ->
            val platform = AndroidPlatforms.find(key)!!
            assertEquals("SHA-1 of $key", 40, platform.sha1.length)
            assertTrue("size of $key", platform.size > 10_000_000)
            assertTrue(platform.zip.endsWith(".zip"))
        }
    }

    @Test fun lookupForms() {
        assertEquals("36.1", AndroidPlatforms.find("android-36.1")?.key)
        assertEquals("37.0", AndroidPlatforms.find("37")?.key)
        assertNull(AndroidPlatforms.find("27"))
        assertTrue(35 in AndroidPlatforms.intLevels())
    }

    @Test fun buildToolsFollowThePluginVersion() {
        assertEquals("36.0.0", AndroidPlatforms.defaultBuildTools("9.4.1"))
        assertEquals("35.0.0", AndroidPlatforms.defaultBuildTools(null))
        assertTrue(AndroidPlatforms.defaultBuildTools("8.7.3") in AndroidPlatforms.buildToolsVersions)
        assertTrue(AndroidPlatforms.defaultBuildTools("7.4.2") in AndroidPlatforms.buildToolsVersions)
    }
}
