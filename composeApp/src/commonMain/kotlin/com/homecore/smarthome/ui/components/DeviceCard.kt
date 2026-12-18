package com.homecore.smarthome.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.ui.strings.LocalStrings

@Composable
fun DeviceCard(
    device: SmartDevice,
    arabic: Boolean,
    selected: Boolean,
    pending: Boolean,
    onClick: () -> Unit,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val accent = device.accent()
    val active = device.isOn || !device.isControllable
    val iconBg by animateColorAsState(if (active) accent.copy(alpha = 0.25f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
    val iconTint by animateColorAsState(if (active) accent else MaterialTheme.colorScheme.onSurfaceVariant)
    val scale by animateFloatAsState(if (selected) 1.02f else 1f)

    GlassPanel(
        modifier = modifier.scale(scale).clip(RoundedCornerShape(24.dp)).clickable(onClick = onClick).heightIn(min = 148.dp),
        tint = if (device.isOn && device.isControllable) accent else null,
        strong = selected,
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(42.dp).clip(CircleShape).background(iconBg), contentAlignment = Alignment.Center) {
                    Icon(device.type.icon(), null, tint = iconTint)
                }
                Spacer(Modifier.weight(1f))
                when {
                    pending -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = accent)
                    device.isControllable -> Switch(checked = device.isOn, onCheckedChange = { onToggle() }, enabled = device.isOnline)
                    else -> Box(Modifier.size(8.dp).clip(CircleShape).background(if (device.isOnline) Color(0xFF5BE3A8) else Color.Gray))
                }
            }
            Text(
                device.displayName(arabic), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (!device.isOnline) s.offline else device.statusLine(s),
                style = MaterialTheme.typography.bodySmall,
                color = if (active) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            device.brightness?.takeIf { device.isOn }?.let { b ->
                Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))) {
                    Box(Modifier.fillMaxWidth(b / 100f).height(4.dp).clip(CircleShape).background(accent))
                }
            }
            Text(
                (device.areaName ?: if (arabic) device.room.labelAr else device.room.labelEn) + " · " + device.protocol.name,
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}
