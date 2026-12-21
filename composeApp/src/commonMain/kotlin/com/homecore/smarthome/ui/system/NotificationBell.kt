package com.homecore.smarthome.ui.system

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.homecore.smarthome.presentation.AppTab
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.LocalAppContainer
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p4
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide

/** The bell: shows how many persistent notifications are open and jumps to their list. */
@Composable
fun NotificationBell(vm: SmartHomeViewModel, modifier: Modifier = Modifier) {
    val c = LocalAppContainer.current ?: return
    val t = LocalStrings.current.p4
    val hub by c.hub.collectAsState()
    val entities by hub.entities.collectAsState()
    val count = remember(entities) { entities.keys.count { it.startsWith("persistent_notification.") } }
    Box(
        modifier.padding(end = 4.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = t["notifications"]) {
            SystemNav.requested.value = SystemSection.NOTIFICATIONS
            vm.selectTab(AppTab.SYSTEM)
        }.padding(8.dp),
    ) {
        Icon(Lucide.Bell, t["notifications"], tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        if (count > 0) Box(Modifier.align(Alignment.TopEnd).size(14.dp).clip(CircleShape).background(HomeColors.Coral), contentAlignment = Alignment.Center) {
            Text(if (count > 9) "9+" else count.toString(), fontSize = 8.sp, fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color.White)
        }
    }
}
