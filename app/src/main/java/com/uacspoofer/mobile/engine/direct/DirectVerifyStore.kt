package com.uacspoofer.mobile.engine.direct

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Result of the DNS + HTTPS check that Direct itself runs after connecting; null until it has run. */
data class DirectVerify(val passed: Boolean, val httpsMs: Long?)

object DirectVerifyStore {
    private val mutable = MutableStateFlow<DirectVerify?>(null)
    val check = mutable.asStateFlow()

    fun clear() {
        mutable.value = null
    }

    fun record(passed: Boolean, detail: String) {
        val ms = Regex("=\\d{3}/\\d+B/(\\d+)ms").find(detail)?.groupValues?.get(1)?.toLongOrNull()
        mutable.value = DirectVerify(passed, ms)
    }
}
