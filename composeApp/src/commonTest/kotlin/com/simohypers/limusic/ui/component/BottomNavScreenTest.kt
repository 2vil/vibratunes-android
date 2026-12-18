package com.simohypers.limusic.ui.component

import com.simohypers.limusic.ui.component.BottomNavScreen.Albums
import com.simohypers.limusic.ui.component.BottomNavScreen.Home
import com.simohypers.limusic.ui.component.BottomNavScreen.Library
import com.simohypers.limusic.ui.component.BottomNavScreen.LikedSongs
import com.simohypers.limusic.ui.component.BottomNavScreen.Podcasts
import com.simohypers.limusic.ui.component.BottomNavScreen.Search
import com.simohypers.limusic.ui.component.BottomNavScreen.Settings
import com.simohypers.limusic.ui.component.BottomNavScreen.Songs
import kotlin.test.Test
import kotlin.test.assertEquals

class BottomNavScreenTest {
    @Test
    fun nothingSavedIsTheDefaultBar() {
        assertEquals(listOf(Home, Search, Library, Settings), BottomNavScreen.parseTabs(""))
    }

    @Test
    fun savedOrderRoundTrips() {
        val tabs = listOf(Library, Home, LikedSongs)
        assertEquals(tabs, BottomNavScreen.parseTabs(BottomNavScreen.serializeTabs(tabs)))
    }

    @Test
    fun settingsCanBeRemovedOnceSaved() {
        // A versioned list is taken as-is: Settings is removable like any other tab.
        val tabs = listOf(Home, Search, Library)
        assertEquals(tabs, BottomNavScreen.parseTabs(BottomNavScreen.serializeTabs(tabs)))
    }

    @Test
    fun oldListsGetSettingsAddedOnce() {
        // Unversioned lists predate the Settings tab, so they could not have removed it.
        assertEquals(listOf(Home, Search, Library, Settings), BottomNavScreen.parseTabs("home,search,library"))
        assertEquals(
            listOf(Home, Search, Library, Albums, Settings),
            BottomNavScreen.parseTabs("search,library,albums,songs,podcasts"),
        )
    }

    @Test
    fun homeIsAlwaysThereAndTheBarStopsAtFive() {
        // Unknown keys (a tab a later build dropped) and repeats are skipped, Home comes back first.
        assertEquals(listOf(Home, Albums, Songs, Settings), BottomNavScreen.parseTabs("albums,bogus,albums,songs"))
        val full = BottomNavScreen.parseTabs("home,search,library,albums,songs,podcasts")
        assertEquals(BottomNavScreen.MAX_TABS, full.size)
        assertEquals(false, Podcasts in full)
    }
}
