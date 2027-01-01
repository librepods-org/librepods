package me.kavishdevar.librepods.services

// A matching network is additional evidence, never enough to suppress an alert on its own.
internal fun withinZone(meters: Float, savedError: Int, error: Int, savedWifi: Int, wifi: Int) =
    meters.isFinite() && meters >= 0 && savedError in 1..50 && error in 1..50 &&
        meters + savedError + error <= 150 && (savedWifi < 0 || savedWifi == wifi)
