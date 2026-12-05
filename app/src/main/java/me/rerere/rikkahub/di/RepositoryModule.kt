package me.rerere.rikkahub.di

import android.content.Context
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.ai.memory.EmbeddingGateway
import me.rerere.rikkahub.data.ai.memory.MemoryEmbeddingService
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceDownloadFolder
import me.rerere.workspace.WorkspaceManager
import me.rerere.rikkahub.data.ai.memory.MessageEmbeddingService
import org.koin.dsl.module
import java.io.File

/**
 * C3: his Download folder, and where a workspace's read-only copies of it go: noBackupFilesDir,
 * so copies of his files never land in the app's backups.
 */
@Suppress("DEPRECATION") // A path a proot command can read; MediaStore gives only content URIs.
internal fun workspaceDownloadPaths(context: Context): Pair<File, File> =
    android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS) to
        File(context.noBackupFilesDir, "workspace-download")

val repositoryModule = module {
    single {
        ConversationRepository(get(), get(), get(), get(), get(), get(), get(), get())
    }

    single {
        MessageEmbeddingService(get(), get(), get(), get())
    }

    single {
        FolderRepository(get(), get(), get())
    }

    single<EmbeddingGateway> {
        MemoryEmbeddingService(get(), get(), get())
    }

    single {
        // Chat extraction and deletes reach the repository's own IdeaMemory without going through
        // its Koin single, so the idea watcher is bound here too (see DataSourceModule).
        MemoryRepository(get(), get(), get()).also { repo ->
            repo.ideas?.bindWatcher(get<me.rerere.rikkahub.data.ai.memory.ideas.IdeaWatcher>())
        }
    }

    single {
        GenMediaRepository(get())
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get())
    }

    single {
        ArtifactRepository(get())
    }

    single {
        val context: Context = get()
        WorkspaceManager(
            baseDir = File(context.filesDir, "workspaces"),
            shellRunner = ProotShellRunner(
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            ),
            // 同一份挂载表既用于 PRoot 的 -b 参数, 也用于文件工具的路径解析, 避免两处漂移
            // Wave 3: nothing of his app data is bound read-write; /tool_outputs is a copy too.
            bindMounts = emptyList(),
            // C3: his Download folder at /download where he turns it on, as read-only copies.
            downloadFolder = workspaceDownloadPaths(context).let { (source, copies) -> WorkspaceDownloadFolder(source, copies) },
            // Wave 1, B6: the skill store and the attachments are his app data: a fresh read-only
            // copy per command (writes discarded), /upload with only the calling chat's attachments.
            skillsFolder = WorkspaceDownloadFolder(
                File(context.filesDir, FileFolders.SKILLS).apply { mkdirs() },
                File(context.noBackupFilesDir, "workspace-skills"),
            ),
            uploadFolder = WorkspaceDownloadFolder(
                File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() },
                File(context.noBackupFilesDir, "workspace-upload"),
            ),
            toolOutputsFolder = WorkspaceDownloadFolder(
                File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                File(context.noBackupFilesDir, "workspace-tool-outputs"),
            ),
        )
    }

    single {
        RootfsInstaller(get())
    }

    single {
        WorkspaceRepository(get(), get(), get(), get())
    }

    single {
        FilesManager(get(), get(), get())
    }

    single {
        SkillManager(get(), get())
    }
}
