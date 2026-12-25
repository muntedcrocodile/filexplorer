// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import java.io.File
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicencesTest {
    private val assets = File("src/main/assets")
    private val licences = parseLicences(assets.resolve("notices/index.json").readText())

    @Test fun everyAboutRowHasADistinctLabelAndText() {
        assertEquals(licences.size, licences.map { it.name }.distinct().size)
        licences.forEach {
            assertTrue(it.name.isNotBlank() && it.summary.isNotBlank())
            assertTrue(it.files.isNotEmpty() && it.files.all(String::isNotBlank))
        }
    }

    @Test fun theAppsOwnLicenceComesFirst() {
        assertEquals("FileXplorer", licences.first().name)
        assertEquals(File("../LICENSE").readText(), assets.resolve(licences.first().files.single()).readText())
    }

    @Test fun everyBundledNoticeIsReachableFromAbout() {
        val referenced = licences.flatMap { it.files }.toSet()
        for (directory in listOf(assets.resolve("notices"), File("../terminal/src/main/assets/terminal-notices"))) {
            val files = requireNotNull(directory.listFiles())
            for (file in files.filter { it.name != "index.json" }) {
                assertTrue("No About entry for $file", "${directory.name}/${file.name}" in referenced)
            }
        }
        for (file in listOf("zsh-LICENCE.txt", "ncurses-COPYING.txt", "SOURCES.txt")) {
            assertTrue("filexplorer-shell/notices/$file" in referenced)
        }
    }

    @Test fun commonsCompressShowsItsOwnNoticeAlongsideTheLicence() {
        val row = licences.single { "org.apache.commons:commons-compress" in it.modules }
        assertTrue("terminal-notices/Apache-2.0.txt" in row.files)
        assertTrue(row.files.any { it.startsWith("notices/") && assets.resolve(it).readText().contains("Apache Commons Compress") })
    }

    @Test fun okHttpIncludesTheMatchingPublicSuffixListSource() {
        val row = licences.single { "com.squareup.okhttp3:okhttp-android" in it.modules }
        val notice = assets.resolve(row.files.single { it.endsWith("PublicSuffixList-MPL-2.0.txt") }).readText()
        assertTrue(notice.contains("https://raw.githubusercontent.com/square/okhttp/be5151ac3b63d3db405b9dbb62632c36cc6a657e/"))
        assertTrue(notice.contains("/publicsuffix/public_suffix_list.dat"))
    }

    @Test fun soraShowsCopyrightAndSourceBeforeTheLicence() {
        val row = licences.single { "io.github.Rosemoe.sora-editor:editor" in it.modules }
        val attribution = assets.resolve(row.files.first()).readText()
        assertTrue(attribution.contains("Copyright (C) 2020-2024  Rosemoe"))
        assertTrue(attribution.contains("https://github.com/Rosemoe/sora-editor/tree/b1777d0d465b42515739ffe529b4ec1634ac2175"))
        assertTrue("notices/sora-editor-LGPL-2.1.txt" in row.files)
    }

    @Test(expected = JSONException::class)
    fun malformedEntriesAreNotSilentlySkipped() {
        parseLicences("""[{"name":"Incomplete","summary":"MIT","modules":[]}]""")
    }
}
