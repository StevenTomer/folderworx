package org.folderworx.link

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** What Android wants to be asked for differs a lot between its versions. */
object LinkPermissions {
    private fun Context.has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** To connect at all. */
    fun bluetooth(c: Context) = Build.VERSION.SDK_INT < 31 || c.has(Manifest.permission.BLUETOOTH_CONNECT)

    /** To look for new devices. Up to Android 11 that counts as asking for the location. */
    fun search(c: Context) = if (Build.VERSION.SDK_INT >= 31) c.has(Manifest.permission.BLUETOOTH_SCAN) else c.has(Manifest.permission.ACCESS_FINE_LOCATION)

    /** Up to Android 12 this counts as asking for the location, too. */
    fun wifiDirect(c: Context) = if (Build.VERSION.SDK_INT >= 33) c.has(Manifest.permission.NEARBY_WIFI_DEVICES) else c.has(Manifest.permission.ACCESS_FINE_LOCATION)

    fun needed(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_CONNECT); add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_ADVERTISE) }
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        else { add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION) }
        if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }.toTypedArray()

    fun missing(c: Context) = needed().any { !c.has(it) }
    val asksForLocation get() = Build.VERSION.SDK_INT < 33
}
