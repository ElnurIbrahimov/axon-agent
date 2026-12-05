package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Memory SOTA program (v41) - a named thing the user's memories talk about: a person, a
 * place, a project. One row per (scope, normalized name); memories link to it through
 * [MemoryEntityLinkEntity]. The layer is deliberately flat (entities + links, no inter-
 * entity relations yet).
 */
@Entity(
    tableName = "memory_entities",
    indices = [Index(value = ["assistant_id", "normalized_name"], unique = true)],
)
data class MemoryEntityRow(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    @ColumnInfo("assistant_id")
    val assistantId: String,
    @ColumnInfo("name")
    val name: String,
    @ColumnInfo("normalized_name")
    val normalizedName: String,
    /** Free-form kind ("entity" for now; kept for future person/place/project semantics). */
    @ColumnInfo("type")
    val type: String = "entity",
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

/** Memory SOTA program (v41) - one memory <-> entity edge (idempotent by unique pair). */
@Entity(
    tableName = "memory_entity_link",
    indices = [Index(value = ["memory_id", "entity_id"], unique = true)],
)
data class MemoryEntityLinkEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    @ColumnInfo("memory_id")
    val memoryId: Int,
    @ColumnInfo("entity_id")
    val entityId: Long,
)
