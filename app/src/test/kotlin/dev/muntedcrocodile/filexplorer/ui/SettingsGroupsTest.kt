// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsGroupsTest {
    private val start = groupsOpenAtStart

    @After fun reset() {
        AppState.settingsTarget = null
        AppState.page = Page.EXPLORE
    }

    @Test fun groupsStandInTheAgreedOrderAndOnlyViewIsOpenAtTheStart() {
        assertEquals(listOf("View", "Editor", "Terminal", "Copy and move", "Cache", "Remote", "About", "Storage access"),
            SettingsGroup.entries.map { it.title })
        assertEquals(setOf(SettingsGroup.VIEW), start)
    }

    @Test fun openGroupsAreSavedByNameAndUnknownOnesLeftOut() {
        val anything = object : SaverScope { override fun canBeSaved(value: Any) = true }
        for (open in listOf(emptySet(), start, setOf(SettingsGroup.ACCESS, SettingsGroup.EDITOR), SettingsGroup.entries.toSet())) {
            val saved = with(openGroupsSaver) { anything.save(open) }!!
            assertEquals(open, openGroupsSaver.restore(saved))
        }
        assertEquals(setOf(SettingsGroup.CACHE), openGroupsSaver.restore(arrayListOf("CACHE", "GONE")))
    }

    @Test fun aLinkOpensItsGroupAndClosesOnlyView() {
        assertEquals(setOf(SettingsGroup.ACCESS), openedByLink(start, SettingsGroup.ACCESS))
        assertEquals(setOf(SettingsGroup.CACHE, SettingsGroup.EDITOR), openedByLink(start + SettingsGroup.CACHE, SettingsGroup.EDITOR))
        assertEquals(start, openedByLink(start, SettingsGroup.VIEW))
    }

    @Test fun aLinkShowsSettingsAndAFolderOpenedThereShowsExplore() {
        AppState.openSettings(SettingsGroup.ACCESS)
        assertEquals(Page.SETTINGS, AppState.page)
        assertEquals(SettingsGroup.ACCESS, AppState.settingsTarget)
        AppState.leaveSettings()
        assertEquals(Page.EXPLORE, AppState.page)
        // A server opened from Connections over another page leaves that page alone.
        AppState.page = Page.TERMINAL
        AppState.leaveSettings()
        assertEquals(Page.TERMINAL, AppState.page)
    }

    @Test fun headingsAreFoundBelowTheOpenGroups() {
        assertEquals(1, headingIndex(SettingsGroup.VIEW, start))
        assertEquals(3, headingIndex(SettingsGroup.EDITOR, start))
        assertEquals(2, headingIndex(SettingsGroup.EDITOR, emptySet()))
        // The same list as the page builds: title, then each heading with its content.
        for (open in listOf(emptySet(), start, setOf(SettingsGroup.EDITOR, SettingsGroup.ACCESS), SettingsGroup.entries.toSet())) {
            val rows = listOf<Any>("title") + SettingsGroup.entries.flatMap { if (it in open) listOf(it, "content") else listOf(it) }
            assertEquals(rows.size, settingsItems(open))
            for (group in SettingsGroup.entries) assertEquals(rows.indexOf(group), headingIndex(group, open))
        }
    }

    @Test fun anOpenedGroupScrollsOnlyAsFarAsItNeeds() {
        assertEquals(0, scrollToShow(headingTop = 100, contentBottom = 400, viewport = 500))
        assertEquals(50, scrollToShow(headingTop = 100, contentBottom = 550, viewport = 500))
        // The heading stays on screen, however long the content is.
        assertEquals(100, scrollToShow(headingTop = 100, contentBottom = 5000, viewport = 500))
        assertEquals(480, scrollToShow(headingTop = 480, contentBottom = null, viewport = 500))
        assertEquals(0, scrollToShow(headingTop = -10, contentBottom = 5000, viewport = 500))
    }

    @Test fun headingsAreNotPinnedOnALowScreen() {
        assertTrue(pinHeadings(550.dp, 1f))
        assertTrue(pinHeadings(550.dp, 2f))
        assertTrue(pinHeadings(250.dp, 1f))
        assertFalse(pinHeadings(250.dp, 2f)) // On its side, with large text.
        assertFalse(pinHeadings(60.dp, 1f)) // Above a keyboard.
    }

    @Test fun theClosedStorageAccessSaysWhatIsGranted() {
        assertEquals("All-files access granted · 1 document folder", accessSummary(true, 1))
        assertEquals("All-files access not granted · 0 document folders", accessSummary(false, 0))
        assertEquals("All-files access granted", accessSummary(true, null))
    }
}
