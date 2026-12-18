package me.kavishdevar.librepods.presentation.overlays

import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.vector.ImageVector
import me.kavishdevar.librepods.presentation.icons.CommonIcons
import me.kavishdevar.librepods.presentation.icons.common.airpods.AirPods
import me.kavishdevar.librepods.presentation.icons.common.airpods.AirPods3
import me.kavishdevar.librepods.presentation.icons.common.airpods.AirPods4
import me.kavishdevar.librepods.presentation.icons.common.airpods.AirPodsMax
import me.kavishdevar.librepods.presentation.icons.common.airpods.AirPodsPro1
import me.kavishdevar.librepods.presentation.icons.common.airpods.AirPodsPro3
import me.kavishdevar.librepods.core.R as coreR

/**
 * Returns the flat Material-friendly vector illustration matching [primaryImageRes].
 */
fun flatAirPodsIcon(@DrawableRes primaryImageRes: Int): ImageVector = when (primaryImageRes) {
    coreR.drawable.img_airpods_1_buds,
    coreR.drawable.img_airpods_2_buds -> CommonIcons.AirPods

    coreR.drawable.img_airpods_3_buds -> CommonIcons.AirPods3

    coreR.drawable.img_airpods_4_buds,
    coreR.drawable.img_airpods_4_anc_buds,
    coreR.drawable.img_airpods_5_buds,
    coreR.drawable.img_airpods_5_wireless_buds -> CommonIcons.AirPods4

    coreR.drawable.img_airpods_pro_1_buds,
    coreR.drawable.img_airpods_pro_2_buds -> CommonIcons.AirPodsPro1

    coreR.drawable.img_airpods_pro_3_buds -> CommonIcons.AirPodsPro3

    coreR.drawable.img_airpods_max_1_dark_grey,
    coreR.drawable.img_airpods_max_2_black -> CommonIcons.AirPodsMax

    else -> CommonIcons.AirPodsPro3
}
