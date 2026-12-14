package com.slotify.app.playback

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File

/** One-line stage log for VLC RUST attach diagnosis. */
object VlcAttachTrace {
    fun log(stage: String, detail: String) {
        val line = "TRACE $stage: $detail"
        println(line)
        runCatching {
            File("/tmp/slotify_app_trace.log").appendText(line + "\n")
        }
    }

    private interface VlcCoreProbe : Library {
        fun module_find(name: String?): Pointer?
    }

    /** True if libvlccore's module bank has [name] after factory init. */
    fun moduleInBank(name: String): Boolean {
        return runCatching {
            val core = Native.load("vlccore", VlcCoreProbe::class.java)
            val m = core.module_find(name)
            log("stage3b_bank", "module_find($name)=${m != null} ptr=$m")
            m != null
        }.getOrElse {
            log("stage3b_bank", "probe failed: ${it.message}")
            false
        }
    }
}
