package com.therealaleph.mhrv

/**
 * JNI bindings of mhrv-rs (MIT, https://github.com/therealaleph/MasterHttpRelayVPN-RUST),
 * the core of the Script engine. The package and names must match the Rust side.
 * libmhrv_rs.so is built by .github/workflows/build.yml.
 */
object Native {
    init {
        System.loadLibrary("mhrv_rs")
    }

    external fun setDataDir(path: String)
    external fun startProxy(configJson: String): Long
    external fun stopProxy(handle: Long): Boolean
    external fun exportCa(destPath: String): Boolean
    external fun version(): String
    external fun drainLogs(): String
    external fun testSni(googleIp: String, sni: String): String
    external fun statsJson(handle: Long): String
}
