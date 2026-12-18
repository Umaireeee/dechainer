package io.github.warleysr.dechainer.models

import java.util.UUID

data class FocusProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val colorHex: Long,
    val iconName: String,
    val whitelistedPackages: Set<String> = emptySet(),
    val defaultWorkMinutes: Int = 25,
    val defaultBreakMinutes: Int = 5,
    val breakWhitelistedPackages: Set<String> = emptySet(),
    val blockEarlyCancel: Boolean = true
)
