package app.stepwise.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class Section(val label: String, val icon: ImageVector) {
    TODAY("Today", Icons.Filled.Home),
    STATISTICS("Statistics", Icons.Filled.Info),
    CALENDAR("Calendar", Icons.Filled.DateRange),
    REMINDERS("Reminders", Icons.Filled.Notifications),
    SETTINGS("Settings", Icons.Filled.Settings),
}

@Composable
fun MainApp(app: AppViewModel = hiltViewModel()) {
    val settings by app.settings.collectAsStateWithLifecycle()
    val system by app.system.collectAsStateWithLifecycle()
    var section by rememberSaveable { mutableStateOf(Section.TODAY) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { app.onPermissionResult() }
    val requestAll = {
        val list = buildList {
            add(Manifest.permission.ACTIVITY_RECOGNITION)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissions.launch(list.toTypedArray())
    }
    val requestNotifications = {
        if (Build.VERSION.SDK_INT >= 33) permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
    }

    StepwiseTheme(settings.themeMode) {
        // A navigation rail on wide screens (tablets, landscape), a bottom bar on phones.
        val wide = LocalConfiguration.current.screenWidthDp >= 600
        val content: @Composable () -> Unit = {
            when (section) {
                Section.TODAY -> TodayScreen(app, onOpenStats = { section = Section.STATISTICS }, onRequestPermission = { requestAll() })
                Section.STATISTICS -> StatsScreen()
                Section.CALENDAR -> CalendarScreen(miles = settings.distanceUnit == "MI")
                Section.REMINDERS -> RemindersScreen(system.notificationsAllowed, onRequestNotifications = { requestNotifications() })
                Section.SETTINGS -> SettingsScreen()
            }
        }
        if (wide) {
            Row(Modifier.fillMaxSize()) {
                NavigationRail {
                    Section.entries.forEach {
                        NavigationRailItem(selected = section == it, onClick = { section = it }, icon = { Icon(it.icon, null) }, label = { Text(it.label) })
                    }
                }
                Box(Modifier.weight(1f).fillMaxSize()) { content() }
            }
        } else {
            Scaffold(bottomBar = {
                NavigationBar {
                    Section.entries.forEach {
                        NavigationBarItem(selected = section == it, onClick = { section = it }, icon = { Icon(it.icon, null) }, label = { Text(it.label, maxLines = 1) })
                    }
                }
            }) { padding -> Box(Modifier.padding(padding).fillMaxSize()) { content() } }
        }
    }
}
