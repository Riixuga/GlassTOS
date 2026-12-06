package com.miko.glasslayer.transsion.domain.model

enum class LevelUnit {
    PERCENT,
    MILLIS,

    /** Tenths of a dp (`47` is 4.7 dp). Levels are stored as whole numbers, so this keeps one decimal of precision. */
    DECI_DP
}
