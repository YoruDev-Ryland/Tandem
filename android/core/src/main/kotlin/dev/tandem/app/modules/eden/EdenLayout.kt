package dev.tandem.app.modules.eden

/** Where Eden keeps its folders on this platform. */
sealed interface EdenLayout {
    /** [internalRoot] replaces /storage/emulated/0 (for tests). */
    data class Android(val internalRoot: String = "/storage/emulated/0") : EdenLayout

    /** [home] = $HOME; [dataHome]/[configHome] = XDG dirs; [override] = Settings › Change folder (a data root). */
    data class Linux(val home: String, val dataHome: String, val configHome: String, val override: String? = null) : EdenLayout
}
