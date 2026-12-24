package com.supernova.agent

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.w3c.dom.Element

class AgentShortcutTest {
    @Test fun declaredShortcutsOpenTheExpectedScreens() {
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/xml/shortcuts.xml"))
        val shortcuts = xml.getElementsByTagName("shortcut")
        val routes = (0 until shortcuts.length).map { index ->
            val shortcut = shortcuts.item(index) as Element
            val intent = shortcut.getElementsByTagName("intent").item(0) as Element
            assertEquals(AgentShortcutActivity::class.java.name, intent.getAttribute("android:targetClass"))
            shortcut.getAttribute("android:shortcutId") to shortcutTarget(intent.getAttribute("android:action"))
        }
        assertEquals(listOf(
            "notification_history" to NotificationTimelineActivity::class.java,
            "new_chat" to AgentActivity::class.java,
            "run_settings" to RunSettingsActivity::class.java
        ), routes)
    }

    @Test fun missingAndUnknownActionsDoNotLaunchAnything() {
        assertNull(shortcutTarget(null))
        assertNull(shortcutTarget("android.intent.action.VIEW"))
    }
}
