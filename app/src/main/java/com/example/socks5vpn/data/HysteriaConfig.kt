package com.example.socks5vpn.data

data class HysteriaConfig(
    val server: String = "",
    val auth: String = "",
    val socks5Listen: String = "127.0.0.1:1088",
    val httpListen: String = "127.0.0.1:8118",
    val sni: String = "",
    val insecure: Boolean = true
)
