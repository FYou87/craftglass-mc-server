package com.craftglass.mcserver.model

enum class GlassStyle {
    HYBRID,
    LIQUID,
    CLEAR,
    FROSTED,
}

enum class BackdropStyle {
    AURORA,
    GRID,
}

data class AppSettings(
    val darkTheme: Boolean = true,
    val glassStyle: GlassStyle = GlassStyle.HYBRID,
    val backdropStyle: BackdropStyle = BackdropStyle.AURORA,
    val useChinaMirror: Boolean = true,
    val defaultMinRamMb: Int = 512,
    val defaultMaxRamMb: Int = 1536,
    val autoAcceptEula: Boolean = true,
    val customMirrorUrl: String = "",
    val autoCheckUpdates: Boolean = true,
)
