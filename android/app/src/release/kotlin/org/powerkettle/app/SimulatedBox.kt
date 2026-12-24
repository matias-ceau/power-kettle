package org.powerkettle.app

import android.content.Context
import android.os.Handler
import androidx.compose.runtime.Composable

/** Release builds have no simulated box. */
@Suppress("UNUSED_PARAMETER")
object SimulatedBox {
    const val AVAILABLE = false

    fun transport(context: Context, handler: Handler): BoxTransport? = null

    @Composable
    fun Controls() {
    }
}
