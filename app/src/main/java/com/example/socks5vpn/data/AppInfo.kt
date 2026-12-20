package com.example.socks5vpn.data

import android.graphics.drawable.Drawable

data class AppInfo(
    val packageName: String,
    val name: String,
    val icon: Drawable?,
    var isSelected: Boolean = false
)
