package com.miguelrochefort.eardrum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vendor entries are only usable if they are well-formed and map to the right vendor. */
class VendorComponentsTest {

    @Test
    fun everyComponentIsPackageSlashClassOrAction() {
        val known = listOf(
            "xiaomi", "letv", "honor", "huawei", "oneplus", "samsung", "oppo", "vivo", "meizu", "asus", "realme"
        )
        assertEquals(emptyList<String>(), known.filterNot { DkmaHelper.vendorFor(it) != null })
        val all = known.flatMap { DkmaHelper.vendorFor(it)!!.autostartComponents }
        assertTrue(all.isNotEmpty())
        all.forEach { c ->
            assertTrue(c, c.startsWith("action:") || (c.contains("/") && c.split("/")[0].contains(".")))
        }
    }

    @Test
    fun honorAndHuaweiAreDistinctVendors() {
        assertEquals("honor", DkmaHelper.vendorFor("HONOR")?.key)
        assertEquals("huawei", DkmaHelper.vendorFor("HUAWEI")?.key)
    }
}
