package com.miguelrochefort.eardrum

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * Aggressive OEM battery managers (Xiaomi, Huawei, OnePlus, ...) kill long-running
 * foreground services regardless of the platform rules. Everything an app can do
 * about that is (a) get the user to exempt the app from battery optimization and
 * (b) send the user to the vendor's own "autostart / protected apps" screen.
 * The per-vendor list and links come from https://dontkillmyapp.com/
 */
object DkmaHelper {

    data class State(
        val manufacturer: String,
        val vendor: VendorInfo?,
        val batteryOptimizationIgnored: Boolean,
        val autostartAvailable: Boolean,
        val dkmaUrl: String,
    ) {
        val needsAttention: Boolean get() = !batteryOptimizationIgnored || vendor?.scripted == true
    }

    data class VendorInfo(
        /** dontkillmyapp.com path, e.g. https://dontkillmyapp.com/xiaomi */
        val key: String,
        /** True when a vendor battery script exists and cannot be worked around from code. */
        val scripted: Boolean,
        /** Candidate components that open the vendor's autostart / protected-apps screen. */
        val autostartComponents: List<String>,
    )

    private val VENDORS = listOf(
        VendorInfo("xiaomi", true, listOf(
            "com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity",
            "com.miui.powerkeeper/com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
        )),
        VendorInfo("huawei", true, listOf(
            "com.huawei.systemmanager/com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager/com.huawei.systemmanager.optimize.process.ProtectActivity",
        )),
        VendorInfo("oneplus", true, listOf(
            "com.oneplus.security/com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            "com.android.settings/com.android.settings.Settings\$HighPowerApplicationsActivity",
        )),
        VendorInfo("samsung", false, listOf(
            "com.samsung.android.lool/com.samsung.android.sm.ui.battery.BatteryActivity",
            "com.samsung.android.sm/com.samsung.android.sm.ui.battery.BatteryActivity",
        )),
        VendorInfo("oppo", true, listOf(
            "com.coloros.safecenter/com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter/com.coloros.safecenter.startupapp.StartupAppListActivity",
            "com.oppo.safe/com.oppo.safe.permission.startup.StartupAppListActivity",
        )),
        VendorInfo("vivo", true, listOf(
            "com.vivo.permissionmanager/com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure/com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
        )),
        VendorInfo("meizu", true, listOf(
            "com.meizu.safe/com.meizu.safe.security.SHOW_APPSEC",
        )),
        VendorInfo("asus", true, listOf(
            "com.asus.mobilemanager/com.asus.mobilemanager.powersaver.PowerSaverSettings",
            "com.asus.mobilemanager/com.asus.mobilemanager.MainActivity",
        )),
        VendorInfo("realme", true, listOf(
            "com.coloros.safecenter/com.coloros.safecenter.permission.startup.StartupAppListActivity",
        )),
        VendorInfo("nokia", false, emptyList()),
        VendorInfo("lenovo", false, emptyList()),
        VendorInfo("motorola", false, emptyList()),
        VendorInfo("sony", false, emptyList()),
        VendorInfo("tecno", false, emptyList()),
        VendorInfo("wiko", false, emptyList()),
        VendorInfo("ulefone", false, emptyList()),
        VendorInfo("blackview", false, emptyList()),
        VendorInfo("unihertz", false, emptyList()),
    )

    /** dontkillmyapp.com slugs for manufacturers whose slug is not just the lowercase name. */
    private val SLUG_OVERRIDES = mapOf(
        "hmd global" to "hmd-global",
        "huawei" to "huawei",
        "infinix" to "infinix",
        "google" to "google",
    )

    /**
     * Pure mapping so it can be unit tested: manufacturer string -> vendor info.
     * Uses `any` matching because manufacturers report strings like "HUAWEI",
     * "HMD Global", "ONEPLUS A6013" or "SAMSUNG".
     */
    fun vendorFor(manufacturer: String, brand: String = ""): VendorInfo? {
        val haystack = "$manufacturer $brand".lowercase()
        return VENDORS.firstOrNull { haystack.contains(it.key) }
    }

    fun slugFor(manufacturer: String, brand: String = ""): String {
        val haystack = "$manufacturer $brand".lowercase()
        SLUG_OVERRIDES.forEach { (needle, slug) -> if (haystack.contains(needle)) return slug }
        return vendorFor(manufacturer, brand)?.key ?: "general"
    }

    fun state(context: Context): State {
        val vendor = vendorFor(Build.MANUFACTURER, Build.BRAND)
        val autostart = vendor?.autostartComponents?.any { resolve(context, it) != null } == true
        return State(
            manufacturer = Build.MANUFACTURER,
            vendor = vendor,
            batteryOptimizationIgnored = isIgnoringBatteryOptimizations(context),
            autostartAvailable = autostart || resolveSystemSettings(context),
            dkmaUrl = "https://dontkillmyapp.com/${slugFor(Build.MANUFACTURER, Build.BRAND)}",
        )
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return power.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Opens the system dialog that requests the battery-optimization exemption.
     * Requires REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in the manifest; on Android 12+
     * the OEM may answer this with a generic "battery usage" screen, which is fine.
     */
    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context): Boolean {
        return try {
            context.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "No battery-optimization dialog on this device", e)
            openDkma(context)
        }
    }

    /** Opens the vendor's autostart / protected-apps screen when one exists. */
    fun openAutostartSettings(context: Context): Boolean {
        val vendor = vendorFor(Build.MANUFACTURER, Build.BRAND) ?: return openDkma(context)
        for (component in vendor.autostartComponents) {
            val intent = resolve(context, component) ?: continue
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to open $component", e)
            }
        }
        return openDkma(context)
    }

    fun openDkma(context: Context): Boolean {
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://dontkillmyapp.com/${slugFor(Build.MANUFACTURER, Build.BRAND)}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun resolve(context: Context, component: String): Intent? {
        val (pkg, cls) = component.split("/").let { it[0] to it.getOrElse(1) { "" } }
        val full = if (cls.startsWith(".")) "$pkg$cls" else cls
        val intent = Intent().setComponent(ComponentName(pkg, full))
        return if (context.packageManager.resolveActivity(intent, 0) != null) intent else null
    }

    private fun resolveSystemSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        return context.packageManager.resolveActivity(intent, 0) != null
    }

    private const val TAG = "DkmaHelper"
}
