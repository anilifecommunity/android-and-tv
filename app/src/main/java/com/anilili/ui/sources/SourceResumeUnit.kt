package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaItem
import com.anilili.data.extensions.SourceMediaUnit

/** Resume only the exact saved source/unit, never a title, ordinal or another edition. */
internal fun sourceResumeUnit(units: List<SourceMediaUnit>, item: SourceMediaItem, unitId: String): SourceMediaUnit? =
    units.singleOrNull { it.media.target == item.ref.target && it.unitId == unitId &&
        it.profileId == item.profileId && it.configurationSha256 == item.configurationSha256 }?.takeIf { it.unavailable == null }
