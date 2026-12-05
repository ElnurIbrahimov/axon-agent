package me.rerere.rikkahub.data.repository

import androidx.paging.PagingSource
import me.rerere.rikkahub.data.db.dao.GenMediaDAO
import me.rerere.rikkahub.data.db.entity.GenMediaEntity

class GenMediaRepository(private val dao: GenMediaDAO) {
    fun getAllMedia(): PagingSource<Int, GenMediaEntity> = dao.getAll()

    suspend fun getAllMediaList(): List<GenMediaEntity> = dao.getAllMedia()

    suspend fun insertMedia(media: GenMediaEntity) = dao.insert(media)

    /** See GenMediaDAO.existsByPath. */
    suspend fun mediaExistsByPath(path: String): Boolean = dao.existsByPath(path)

    suspend fun deleteMedia(id: Int) = dao.delete(id)
}
