package com.homecore.smarthome.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.homecore.smarthome.HomeCoreApplication
import com.homecore.smarthome.media.AndroidAppContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

private const val CHANNEL_ID = "camera_discovery"
private const val CHANNEL_NAME = "Camera discovery"
private const val NOTIFICATION_ID = 7201

private class AndroidSystemNotifier : SystemNotifier {
    private val ctx: Context get() = AndroidAppContext.context

    private fun granted(): Boolean =
        Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // checked in granted()
    override fun notify(title: String, body: String) {
        runCatching {
            if (!granted()) return
            val c = ctx
            if (Build.VERSION.SDK_INT >= 26) {
                c.getSystemService(NotificationManager::class.java)
                    .createNotificationChannel(NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT))
            }
            val open = c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
                PendingIntent.getActivity(c, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            val n = NotificationCompat.Builder(c, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            NotificationManagerCompat.from(c).notify(NOTIFICATION_ID, n)
        }
    }

    override fun requestPermission() {
        if (granted()) return
        (ctx as? HomeCoreApplication)?.notificationPermissionRequester?.invoke()
    }
}

actual fun createSystemNotifier(): SystemNotifier = AndroidSystemNotifier()

actual fun networkChanges(): Flow<String?> = callbackFlow {
    trySend(localIpv4())
    val cm = runCatching { AndroidAppContext.context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { trySend(localIpv4()) }
        override fun onLost(network: Network) { trySend(localIpv4()) }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) { trySend(localIpv4()) }
    }
    // Like LanNetworkBinder: camera hotspots have no internet, so do not require it.
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()
    val registered = cm != null && runCatching { cm.registerNetworkCallback(request, callback) }.isSuccess
    awaitClose { if (registered) runCatching { cm?.unregisterNetworkCallback(callback) } }
}
