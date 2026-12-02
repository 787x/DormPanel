package com.dormpanel.app.today

import org.junit.Assert.assertEquals
import org.junit.Test

class TodoSourceRequestsTest {
    @Test fun supersededPickerClosesAndItsQueuedSelectionAndDismissCannotAffectReplacement() {
        val requests = TodoSourceRequests()
        val editor = Any()
        val events = mutableListOf<String>()
        val old = requests.start(editor) { true }
        requests.present(old) { { events += "closed old" } }
        val latest = requests.start(editor) { true }
        requests.present(latest) { { events += "closed latest" } }
        requests.select(old) { events += "picked old" }
        requests.dismissed(old)
        requests.select(latest) { events += "picked latest" }
        requests.select(latest) { events += "picked twice" }
        assertEquals(listOf("closed old", "picked latest"), events)
    }

    @Test fun selectionRechecksEditorStateAndOwnerScopedCleanupLeavesNewEditorAlone() {
        val requests = TodoSourceRequests()
        val oldOwner = Any()
        val newOwner = Any()
        var eligible = true
        val events = mutableListOf<String>()
        val old = requests.start(oldOwner) { eligible }
        requests.present(old) { { events += "closed old" } }
        eligible = false
        requests.select(old) { events += "picked after editor closed" }
        val latest = requests.start(newOwner) { true }
        requests.cancel(oldOwner)
        requests.present(latest) { { events += "closed latest" } }
        requests.select(latest) { events += "picked latest" }
        assertEquals(listOf("closed old", "picked latest"), events)
    }
}
