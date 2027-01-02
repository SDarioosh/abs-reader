package com.absreader.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.absreader.feature.detail.BookDetailScreen
import com.absreader.feature.downloads.DownloadsScreen
import com.absreader.feature.library.FilteredBooksScreen
import com.absreader.feature.library.LibraryScreen
import com.absreader.feature.login.LoginScreen
import com.absreader.feature.player.NowPlayingBar
import com.absreader.feature.player.PlayerScreen
import com.absreader.feature.settings.SettingsScreen
import com.absreader.feature.stats.StatsScreen
import com.absreader.reader.ReaderActivity
import kotlinx.serialization.Serializable

/** Sign-in. With [accountId], signs that existing account in again instead of adding one. */
@Serializable data class LoginRoute(val accountId: String? = null)
@Serializable data object HomeRoute
@Serializable data class BookRoute(val itemId: String)
@Serializable data class PlayerRoute(val itemId: String)
@Serializable data class ShelfRoute(val statusId: Int)
@Serializable data class FilteredRoute(val kind: String, val id: String, val title: String, val libraryId: String? = null)

@Composable
fun AppNavHost(
    startSignedIn: Boolean,
    nav: NavHostController = rememberNavController(),
    /** An audiobook to open in the player (from the widget); [onPlayerRequestHandled] once it's open. */
    playerRequest: String? = null,
    onPlayerRequestHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    androidx.compose.runtime.LaunchedEffect(playerRequest) {
        if (playerRequest == null) return@LaunchedEffect
        if (startSignedIn) nav.navigate(PlayerRoute(playerRequest)) { launchSingleTop = true }
        onPlayerRequestHandled()
    }
    NavHost(nav, startDestination = if (startSignedIn) HomeRoute else LoginRoute()) {
        composable<LoginRoute> { entry ->
            val reauthId = entry.toRoute<LoginRoute>().accountId
            LoginScreen(
                onSignedIn = {
                    // Signing in again returns to where the user was; a new sign-in starts at home.
                    if (reauthId != null && nav.previousBackStackEntry != null) {
                        nav.popBackStack()
                    } else {
                        nav.navigate(HomeRoute) { popUpTo<LoginRoute> { inclusive = true } }
                    }
                },
                onBack = if (nav.previousBackStackEntry != null) ({ nav.popBackStack() }) else null,
                reauthAccountId = reauthId,
            )
        }
        composable<HomeRoute> {
            HomeScreen(
                openBook = { nav.navigate(BookRoute(it)) },
                openFiltered = { kind, id, title, libraryId -> nav.navigate(FilteredRoute(kind, id, title, libraryId)) },
                readBook = { context.startActivity(ReaderActivity.intent(context, it)) },
                addAccount = { nav.navigate(LoginRoute()) },
                signInAgain = { nav.navigate(LoginRoute(it)) },
                openShelf = { nav.navigate(ShelfRoute(it)) },
                openPlayer = { nav.navigate(PlayerRoute(it)) { launchSingleTop = true } },
                onSignedOut = {
                    nav.navigate(LoginRoute()) { popUpTo(HomeRoute) { inclusive = true } }
                },
            )
        }
        composable<BookRoute> { entry ->
            BookDetailScreen(
                itemId = entry.toRoute<BookRoute>().itemId,
                onBack = { nav.popBackStack() },
                onRead = { context.startActivity(ReaderActivity.intent(context, it)) },
                openFiltered = { kind, id, title, libraryId -> nav.navigate(FilteredRoute(kind, id, title, libraryId)) },
                onListen = { nav.navigate(PlayerRoute(it)) },
            )
        }
        composable<PlayerRoute> { entry ->
            PlayerScreen(itemId = entry.toRoute<PlayerRoute>().itemId, onBack = { nav.popBackStack() })
        }
        composable<ShelfRoute> { entry ->
            com.absreader.feature.stats.ShelfScreen(
                statusId = entry.toRoute<ShelfRoute>().statusId,
                onBack = { nav.popBackStack() },
                openBook = { nav.navigate(BookRoute(it)) },
            )
        }
        composable<FilteredRoute> { entry ->
            val route = entry.toRoute<FilteredRoute>()
            FilteredBooksScreen(
                kind = route.kind,
                id = route.id,
                title = route.title,
                libraryId = route.libraryId,
                onBack = { nav.popBackStack() },
                openBook = { nav.navigate(BookRoute(it)) },
            )
        }
    }
}

private enum class Tab(val label: String, val icon: ImageVector) {
    Library("Library", Icons.AutoMirrored.Outlined.LibraryBooks),
    Downloads("Downloads", Icons.Outlined.DownloadForOffline),
    Stats("Stats", Icons.Outlined.Insights),
    Settings("Settings", Icons.Outlined.Settings),
}

@Composable
private fun HomeScreen(
    openBook: (String) -> Unit,
    openFiltered: (kind: String, id: String, title: String, libraryId: String?) -> Unit,
    readBook: (String) -> Unit,
    addAccount: () -> Unit,
    signInAgain: (accountId: String) -> Unit,
    openShelf: (Int) -> Unit,
    openPlayer: (String) -> Unit,
    onSignedOut: () -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    // Tabs go down the side where there's width to spare, or too little height for a bar below.
    val window = LocalConfiguration.current
    val rail = window.screenWidthDp >= 600 || window.screenHeightDp < 480
    Row(Modifier.background(MaterialTheme.colorScheme.background)) {
        if (rail) {
            NavigationRail {
                Tab.entries.forEachIndexed { index, t ->
                    NavigationRailItem(
                        selected = tab == index,
                        onClick = { tab = index },
                        icon = { Icon(t.icon, contentDescription = null) },
                        label = { Text(t.label) },
                    )
                }
            }
        }
        Scaffold(
            // The rail already keeps clear of the system bars and camera on its side.
            modifier = Modifier
                .weight(1f)
                .consumeWindowInsets(if (rail) NavigationRailDefaults.windowInsets.only(WindowInsetsSides.Start) else WindowInsets(0)),
            bottomBar = {
                Column {
                    // The audiobook that's loaded, on every tab; a tap opens the player.
                    NowPlayingBar(onOpen = openPlayer)
                    // Above the tabs, so it shows on every tab until the account signs in again.
                    SignInExpiredBanner(onSignInAgain = signInAgain)
                    if (rail) {
                        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                    } else {
                        NavigationBar {
                            Tab.entries.forEachIndexed { index, t ->
                                NavigationBarItem(
                                    selected = tab == index,
                                    onClick = { tab = index },
                                    icon = { Icon(t.icon, contentDescription = null) },
                                    label = { Text(t.label) },
                                )
                            }
                        }
                    }
                }
            },
        ) { padding ->
            val bottom = PaddingValues(bottom = padding.calculateBottomPadding())
            // Consumed, so the screens' own Scaffolds don't leave room for the gesture bar a second time.
            val modifier = Modifier.padding(bottom).consumeWindowInsets(bottom)
            when (Tab.entries[tab]) {
                Tab.Library -> LibraryScreen(openBook, openFiltered, readBook, modifier, onSignInAgain = signInAgain, openPlayer = openPlayer)
                Tab.Downloads -> DownloadsScreen(openBook, readBook, modifier, openPlayer = openPlayer)
                Tab.Stats -> StatsScreen(openBook, openShelf, modifier)
                Tab.Settings -> SettingsScreen(addAccount, onSignedOut, modifier, signInAgain = signInAgain)
            }
        }
    }
}
