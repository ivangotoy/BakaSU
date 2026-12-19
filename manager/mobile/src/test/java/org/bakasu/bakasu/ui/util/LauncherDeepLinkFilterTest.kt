package org.bakasu.bakasu.ui.util

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LauncherDeepLinkFilterTest {
    private val ns = "http://schemas.android.com/apk/res/android"

    private fun ksuViewHosts(activity: Element): Set<String> {
        val hosts = mutableSetOf<String>()
        val filters = activity.getElementsByTagName("intent-filter")
        for (i in 0 until filters.length) {
            val filter = filters.item(i) as Element
            val actions = filter.getElementsByTagName("action")
            val categories = filter.getElementsByTagName("category")
            val isView = (0 until actions.length).any {
                (actions.item(it) as Element).getAttributeNS(ns, "name") == "android.intent.action.VIEW"
            }
            val isDefault = (0 until categories.length).any {
                (categories.item(it) as Element).getAttributeNS(ns, "name") == "android.intent.category.DEFAULT"
            }
            if (!isView || !isDefault) continue
            val data = filter.getElementsByTagName("data")
            for (j in 0 until data.length) {
                val d = data.item(j) as Element
                if (d.getAttributeNS(ns, "scheme") == "ksu") hosts += d.getAttributeNS(ns, "host")
            }
        }
        return hosts
    }

    // module shortcuts name no activity: both launcher entries must accept the same ksu:// links
    @Test
    fun bothLauncherActivitiesAcceptModuleShortcutLinks() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val activities = doc.getElementsByTagName("activity")
        val byName = (0 until activities.length).map { activities.item(it) as Element }
            .associateBy { it.getAttributeNS(ns, "name") }
        val main = ksuViewHosts(byName.getValue("org.bakasu.bakasu.ui.MainActivity"))
        val alias = ksuViewHosts(byName.getValue("org.bakasu.bakasu.ui.MainActivityAlias"))
        assertTrue(main.containsAll(setOf("action", "webui")))
        assertEquals(main, alias)
    }
}
