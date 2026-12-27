package com.supernova.agent

/** Snapshot the sharing scope before consent. Pairing alone never enables phone screenshots. */
internal class ScreenRoute(screen: TargetScreen, api: Int, porterConnected: Boolean) {
    val virtual = screen == TargetScreen.VIRTUAL
    val needsPorterStart = virtual && !porterConnected
    val image = virtual || (api >= 34 && porterConnected)

    // A replacement connection cannot expand the original grant or inherit phone access.
    // Virtual tasks validate their required Porter connection separately.
    fun approvedImages(samePorter: Boolean) = virtual || (image && samePorter)
}
