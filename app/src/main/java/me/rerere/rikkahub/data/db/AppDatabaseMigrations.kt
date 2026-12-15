package me.rerere.rikkahub.data.db

import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
import me.rerere.rikkahub.data.db.migrations.Migration_6_7
import me.rerere.rikkahub.data.db.migrations.Migration_8_9
import me.rerere.rikkahub.data.db.migrations.Migration_11_12
import me.rerere.rikkahub.data.db.migrations.Migration_13_14
import me.rerere.rikkahub.data.db.migrations.Migration_14_15
import me.rerere.rikkahub.data.db.migrations.Migration_15_16
import me.rerere.rikkahub.data.db.migrations.Migration_16_17
import me.rerere.rikkahub.data.db.migrations.Migration_20_21
import me.rerere.rikkahub.data.db.migrations.Migration_21_22
import me.rerere.rikkahub.data.db.migrations.Migration_22_23
import me.rerere.rikkahub.data.db.migrations.Migration_23_24
import me.rerere.rikkahub.data.db.migrations.Migration_30_31
import me.rerere.rikkahub.data.db.migrations.Migration_42_43
import me.rerere.rikkahub.data.db.migrations.Migration_43_44
import me.rerere.rikkahub.data.db.migrations.Migration_44_45
import me.rerere.rikkahub.data.db.migrations.Migration_45_46
import me.rerere.rikkahub.data.db.migrations.Migration_46_47
import me.rerere.rikkahub.data.db.migrations.Migration_47_48
import me.rerere.rikkahub.data.db.migrations.Migration_48_49
import me.rerere.rikkahub.data.db.migrations.Migration_51_52
import me.rerere.rikkahub.data.db.migrations.Migration_52_53
import me.rerere.rikkahub.data.db.migrations.Migration_54_55
import me.rerere.rikkahub.data.db.migrations.Migration_65_66

/**
 * The single source of truth for the migration chain.
 *
 * AppDatabaseFactory (production) and MigrationChainTest (instrumented) used to list the
 * manual migrations independently; a new migration could be added to one and not the other,
 * so the chain test could "pass" against an incomplete chain. Both now read these lists,
 * and [LATEST_SCHEMA_VERSION] must match AppDatabase's `version`.
 */
internal val MANUAL_MIGRATIONS: List<Migration> = listOf(
    Migration_6_7,
    Migration_11_12,
    Migration_13_14,
    Migration_14_15,
    Migration_15_16,
    Migration_23_24,
    Migration_30_31,
    Migration_42_43,
    Migration_43_44,
    Migration_45_46,
    Migration_46_47,
    Migration_47_48,
    Migration_48_49,
    Migration_51_52,
    Migration_52_53,
    Migration_54_55,
    Migration_44_45,
    Migration_65_66,
)

/** Instances of every `AutoMigration(spec = ...)` declared on AppDatabase. */
internal val AUTO_MIGRATION_SPECS: List<AutoMigrationSpec> = listOf(
    Migration_8_9(),
    Migration_16_17(),
    Migration_20_21(),
    Migration_21_22(),
    Migration_22_23(),
)

/** Must equal AppDatabase's `version`; pinned against the annotation by MigrationChainTest. */
internal const val LATEST_SCHEMA_VERSION = 66
