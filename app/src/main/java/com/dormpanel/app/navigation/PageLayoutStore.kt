package com.dormpanel.app.navigation

import android.content.Context
import androidx.core.util.AtomicFile
import java.io.File
import java.io.IOException

internal class PageLayoutStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "horizontal-page-layout"))

    fun read(): HorizontalPageLayout = try {
        HorizontalPageLayout.decode(file.readFully().toString(Charsets.UTF_8))
    } catch (_: IOException) {
        HorizontalPageLayout()
    }

    fun save(layout: HorizontalPageLayout): Boolean {
        val stream = try { file.startWrite() } catch (_: IOException) { return false }
        try {
            stream.write(layout.encode().toByteArray(Charsets.UTF_8))
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (_: IOException) {
            file.failWrite(stream)
            return false
        }
        // AtomicFile reports rename failures through logging. Verify the committed contents.
        return try {
            file.readFully().contentEquals(layout.encode().toByteArray(Charsets.UTF_8))
        } catch (_: IOException) {
            false
        }
    }
}
