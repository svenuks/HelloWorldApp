package com.example.socks5vpn.data

data class HysteriaProfile(
    val id: String = "",
    var name: String = "",
    var server: String = "",
    var auth: String = "",
    var sni: String = "",
    var insecure: Boolean = true
)
