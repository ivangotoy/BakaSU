package org.bakasu.bakasu.ui.util

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LauncherDeepLinkFilterTest {
    private val ns = "http://schemas.android.com/apk/res/android"

    private fun ksuViewHosts(activity: Element, category: String = "android.intent.category.DEFAULT"): Set<String> {
        val hosts = mutableSetOf<String>()
        val filters = activity.getElementsByTagName("intent-filter")
        for (i in 0 until filters.length) {
            val filter = filters.item(i) as Element
            val actions = filter.getElementsByTagName("action")
            val categories = filter.getElementsByTagName("category")
            val isView = (0 until actions.length).any {
                (actions.item(it) as Element).getAttributeNS(ns, "name") == "android.intent.action.VIEW"
            }
            val hasCategory = (0 until categories.length).any {
                (categories.item(it) as Element).getAttributeNS(ns, "name") == category
            }
            if (!isView || !hasCategory) continue
            val data = filter.getElementsByTagName("data")
            for (j in 0 until data.length) {
                val d = data.item(j) as Element
                if (d.getAttributeNS(ns, "scheme") == "ksu") hosts += d.getAttributeNS(ns, "host")
            }
        }
        return hosts
    }

    private fun launcherEntries(module: String): Pair<Element, Element> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(File("../$module/src/main/AndroidManifest.xml"))
        val byName = listOf("activity", "activity-alias").flatMap { tag ->
            val entries = doc.getElementsByTagName(tag)
            (0 until entries.length).map { entries.item(it) as Element }
        }.associateBy { it.getAttributeNS(ns, "name") }
        return byName.getValue("org.bakasu.bakasu.ui.MainActivity") to byName.getValue("org.bakasu.bakasu.ui.MainActivityAlias")
    }

    // module shortcuts and copied links name no activity: both launcher entries must accept the same ksu:// links
    private fun assertBothAcceptModuleShortcutLinks(module: String) {
        val (main, alias) = launcherEntries(module)
        assertTrue(ksuViewHosts(main).containsAll(setOf("action", "webui")))
        assertEquals(ksuViewHosts(main), ksuViewHosts(alias))
    }

    @Test
    fun bothLauncherActivitiesAcceptModuleShortcutLinks() = assertBothAcceptModuleShortcutLinks("mobile")

    @Test
    fun bothWatchLauncherEntriesAcceptModuleShortcutLinks() = assertBothAcceptModuleShortcutLinks("wear")

    // a web page must not be able to start a module
    @Test
    fun moduleShortcutLinksAreClosedToBrowsers() {
        for (module in listOf("mobile", "wear")) {
            for (entry in launcherEntries(module).toList()) {
                assertEquals(emptySet<String>(), ksuViewHosts(entry, "android.intent.category.BROWSABLE"))
            }
        }
    }
}
