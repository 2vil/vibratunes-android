package com.simohypers.limusic.ui.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import com.simohypers.limusic.extension.greyScale
import com.simohypers.limusic.ui.icon.LimusicIcons
import com.simohypers.limusic.ui.navigation.destination.home.SettingsDestination
import com.simohypers.limusic.ui.navigation.destination.home.AppLogDestination
import com.simohypers.limusic.ui.navigation.destination.home.WhatsNewDestination
import com.simohypers.limusic.ui.navigation.destination.home.CreditDestination
import com.simohypers.limusic.ui.navigation.destination.home.LyricsSourcesDestination
import com.simohypers.limusic.ui.navigation.destination.home.NavigationSettingsDestination
import com.simohypers.limusic.ui.navigation.destination.home.LastfmSettingsDestination
import com.simohypers.limusic.ui.navigation.destination.home.DiscordSettingsDestination
import com.simohypers.limusic.ui.navigation.destination.home.DevicesSettingsDestination
import com.simohypers.limusic.ui.navigation.destination.home.SettingsSectionDestination
import com.simohypers.limusic.ui.theme.typo
import kotlin.reflect.KClass
import limusic.composeapp.generated.resources.Res
import limusic.composeapp.generated.resources.mono
import limusic.composeapp.generated.resources.settings
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** Position of [destination] in [tabs], or -1 when it is not one of them. */
fun limusicTabIndex(
    destination: NavDestination,
    tabs: List<BottomNavScreen>,
): Int = tabs.indexOfFirst { destination.hasRoute(it.destination::class) }

/**
 * Opens a tab the way tapping it does. A tab opened with a plain navigate (an app link) sits on
 * Home's stack, and the next Home tap then saves and restores it straight back.
 */
fun NavController.navigateToTab(destination: Any) =
    navigate(destination) {
        popUpTo(graph.startDestinationId) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }

/**
 * The bottom tabs as an M3 Expressive floating toolbar (Material3's [HorizontalFloatingToolbar]):
 * a pill-shaped strip floating above the bottom edge with the app's shadow, its tabs as icon
 * buttons (filled tonal pill on the tab you are in) instead of the old 80dp labelled bottom
 * navigation bar.
 *
 * The lit tab is the one on the back stack, so it stays lit on album or artist pages opened from
 * it; tapping it on its root calls [onReselect] (scroll to top or refresh), tapping it elsewhere
 * goes back to that tab's root.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LimusicFloatingToolbar(
    navController: NavController,
    tabs: List<BottomNavScreen>,
    modifier: Modifier = Modifier,
    onReselect: (KClass<*>) -> Unit = {},
) {
    val (currentTab, onTabClick) = rememberTabClicks(navController, tabs, onReselect)
    val labels = tabs.map { stringResource(it.title) }
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        HorizontalFloatingToolbar(
            expanded = true,
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
        ) {
            tabs.forEachIndexed { index, tab ->
                if (index == currentTab) {
                    FilledTonalIconButton(onClick = { onTabClick(index) }) {
                        Icon(tab.icon, contentDescription = labels[index])
                    }
                } else {
                    IconButton(onClick = { onTabClick(index) }) {
                        Icon(tab.icon, contentDescription = labels[index])
                    }
                }
            }
        }
    }
}

/** Destinations that belong to the Settings tab's stack. */
private fun NavDestination.isInSettingsStack(): Boolean =
    hasRoute(SettingsDestination::class) ||
        hasRoute(SettingsSectionDestination::class) ||
        hasRoute(DevicesSettingsDestination::class) ||
        hasRoute(DiscordSettingsDestination::class) ||
        hasRoute(LastfmSettingsDestination::class) ||
        hasRoute(NavigationSettingsDestination::class) ||
        hasRoute(LyricsSourcesDestination::class) ||
        hasRoute(CreditDestination::class) ||
        hasRoute(WhatsNewDestination::class) ||
        hasRoute(AppLogDestination::class)

/**
 * The lit tab in [tabs] (-1 for none) and what tapping the tab at an index does. The tab you are in
 * is the last tab on the back stack, so it stays lit on the album or artist pages opened from it.
 * Tapping it there goes back to the tab's root; tapping it on the root calls [onReselect].
 */
@Composable
private fun rememberTabClicks(
    navController: NavController,
    tabs: List<BottomNavScreen>,
    onReselect: (KClass<*>) -> Unit,
): Pair<Int, (Int) -> Unit> {
    val backStack by navController.currentBackStack.collectAsState()
    val tabEntry = backStack.indexOfLast { limusicTabIndex(it.destination, tabs) >= 0 }
    var stackTab = backStack.getOrNull(tabEntry)?.destination?.let { limusicTabIndex(it, tabs) } ?: -1
    // Settings is a tab like the others: its whole stack (sections, devices, credits...) lights
    // it, and tapping it there pops back to the settings root.
    val settingsIndex = tabs.indexOfFirst { it is BottomNavScreen.Settings }
    if (stackTab == -1 && settingsIndex >= 0 && backStack.any { it.destination.isInSettingsStack() }) {
        stackTab = settingsIndex
    }
    val currentTab = stackTab
    val onTabRoot = backStack.lastOrNull()?.destination?.let { limusicTabIndex(it, tabs) } == currentTab
    return currentTab to { index ->
        val tab = tabs[index]
        if (index == currentTab && onTabRoot) {
            onReselect(tab.destination::class)
        } else if (index == stackTab) {
            // Restoring this tab's saved stack would bring the same page back, so pop to its root.
            navController.popBackStack(tab.destination, inclusive = false)
        } else {
            navController.navigateToTab(tab.destination)
        }
    }
}

/**
 * The bottom tabs stood on their side, for wide windows (a phone in landscape): the same [tabs] in
 * the same order, lit and tapped the same way as [LimusicFloatingToolbar].
 */
@Composable
fun LimusicNavigationRail(
    navController: NavController,
    tabs: List<BottomNavScreen>,
    onReselect: (KClass<*>) -> Unit = {},
) {
    val (currentTab, onTabClick) = rememberTabClicks(navController, tabs, onReselect)
    NavigationRail {
        Spacer(Modifier.height(16.dp))
        Box(
            Modifier
                .padding(horizontal = 16.dp)
                .size(48.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(Res.drawable.mono),
                contentDescription = null,
                modifier = Modifier.height(32.dp).clip(CircleShape),
            )
        }
        Spacer(Modifier.weight(1f))
        tabs.forEachIndexed { index, tab ->
            val selected = index == currentTab
            NavigationRailItem(
                selected = selected,
                onClick = { onTabClick(index) },
                icon = { Icon(tab.icon, contentDescription = null) },
                label = {
                    Text(
                        stringResource(tab.title),
                        style = if (selected) typo().bodySmall else typo().bodySmall.greyScale(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
        Spacer(Modifier.height(32.dp))
    }
}

/**
 * The top bar Home and Library share: the title on the left, the tab's own [actions] on the right. Draws below the status bar and nothing behind itself, so the screen decides the ground.
 */
@Composable
fun LimusicTabTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .statusBarsPadding()
                // 72dp, not M3's 64dp: same air under the status bar as Home's top bar.
                .height(72.dp)
                .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = typo().titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(text = subtitle, style = typo().bodySmall, maxLines = 1)
            }
        }
        actions()
    }
}
