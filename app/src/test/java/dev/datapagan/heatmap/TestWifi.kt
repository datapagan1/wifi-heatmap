package dev.datapagan.heatmap

import android.Manifest
import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import dev.datapagan.heatmap.network.Diagnostics
import dev.datapagan.heatmap.network.knownSsid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowWifiInfo

@Suppress("DEPRECATION")
internal fun installUnidentifiedTestWifi(app: Application) {
    shadowOf(app)
        .denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
    val cm = app.getSystemService(ConnectivityManager::class.java)
    val netInfo =
        ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI,
            0,
            true,
            NetworkInfo.State.CONNECTED,
        )
    val shadowCm = shadowOf(cm)
    shadowCm.setActiveNetworkInfo(netInfo)
    val caps = ShadowNetworkCapabilities.newInstance()
    shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    val network = requireNotNull(cm.activeNetwork)
    shadowCm.setNetworkCapabilities(network, caps)
    // No default gateway: the default optional ping returns without network traffic.
    shadowCm.setLinkProperties(network, LinkProperties())
    val wifi = app.getSystemService(WifiManager::class.java)
    val info = ShadowWifiInfo.newInstance()
    shadowOf(info).setRssi(-60)
    shadowOf(info).setFrequency(5180)
    shadowOf(wifi).setConnectionInfo(info)
    assertNull(knownSsid(info.ssid))
    val fixture = Diagnostics(app).read(Pt(0f, 0f))
    assertEquals(-60, fixture.sample.rssi)
    assertNull(fixture.ssid)
}
