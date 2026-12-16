package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.CreateFolderRequest
import me.rerere.rikkahub.web.dto.RenameFolderRequest
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.WEB_API_BODY_LIMIT_BYTES
import me.rerere.rikkahub.web.receiveBoundedJson

fun Route.folderRoutes(
    chatService: ChatService,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
) {
    route("/folders") {
        // GET /api/folders?assistantId= - List folders of the browser's assistant (absent = the phone's)
        get {
            val settings = settingsStore.settingsFlowRaw.first()
            val assistantId = webAssistantScope(settings, call.request.queryParameters["assistantId"])
            val folders = folderRepo.getFoldersOfAssistant(assistantId).first()
            call.respond(folders.map { it.toDto() })
        }

        // POST /api/folders - Create a folder under the browser's assistant (absent = the phone's)
        post {
            val request = call.receiveBoundedJson<CreateFolderRequest>(WEB_API_BODY_LIMIT_BYTES)
            val name = request.name.trim()
            if (name.isEmpty()) {
                throw BadRequestException("Folder name must not be blank")
            }

            val settings = settingsStore.settingsFlowRaw.first()
            val folder = folderRepo.createFolder(webAssistantScope(settings, request.assistantId), name)
            call.respond(HttpStatusCode.Created, folder.toDto())
        }

        // POST /api/folders/{id}/rename - Rename a folder
        post("/{id}/rename") {
            val uuid = call.parameters["id"].toUuid("folder id")
            val request = call.receiveBoundedJson<RenameFolderRequest>(WEB_API_BODY_LIMIT_BYTES)
            val name = request.name.trim()
            if (name.isEmpty()) {
                throw BadRequestException("Folder name must not be blank")
            }

            folderRepo.getFolderById(uuid) ?: throw NotFoundException("Folder not found")
            folderRepo.renameFolder(uuid, name)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // DELETE /api/folders/{id} - Delete a folder (conversations are kept, just unfiled)
        delete("/{id}") {
            val uuid = call.parameters["id"].toUuid("folder id")
            folderRepo.getFolderById(uuid) ?: throw NotFoundException("Folder not found")

            // Refuse to delete while a conversation inside is still generating
            if (chatService.hasGeneratingConversationInFolder(uuid)) {
                throw ConflictException("Folder has a generating conversation")
            }

            chatService.deleteFolder(uuid)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
