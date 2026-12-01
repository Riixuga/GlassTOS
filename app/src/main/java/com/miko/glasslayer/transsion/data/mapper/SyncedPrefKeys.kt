package com.miko.glasslayer.transsion.data.mapper

import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.domain.model.GlassLevel
import com.miko.glasslayer.transsion.domain.model.GlassSurface
import com.miko.glasslayer.transsion.domain.model.GlassToggle
import com.miko.glasslayer.transsion.domain.model.StyleParam

object SyncedPrefKeys {

    val all: Set<String> by lazy {
        buildSet {
            GlassToggle.entries.forEach { add(GlassPrefMapper.key(it)) }
            GlassLevel.entries.forEach { add(GlassPrefMapper.key(it)) }
            add(PrefKeys.PERFORMANCE_MODE)
            add(PrefKeys.BATTERY_SAVER_ACTION)
            add(PrefKeys.THERMAL_ACTION)
            add(PrefKeys.BATTERY_SAVER_BACKGROUND)
            StyleParam.entries.forEach { param ->
                add(GlassPrefMapper.key(param))
                GlassSurface.entries.forEach { add(GlassPrefMapper.key(it, param)) }
            }
        }
    }
}
