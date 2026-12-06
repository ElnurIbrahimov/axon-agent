package me.rerere.rikkahub.di

import me.rerere.rikkahub.ui.pages.artifact.ArtifactVM
import me.rerere.rikkahub.ui.pages.assistant.AssistantVM
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantDetailVM
import me.rerere.rikkahub.ui.pages.backup.BackupVM
import me.rerere.rikkahub.ui.pages.backup.browser.BackupBrowserVM
import me.rerere.rikkahub.ui.pages.chat.ChatDrawerVM
import me.rerere.rikkahub.ui.pages.chat.ChatVM
import me.rerere.rikkahub.ui.pages.debug.DebugVM
import me.rerere.rikkahub.ui.pages.developer.DeveloperVM
import me.rerere.rikkahub.ui.pages.favorite.FavoriteVM
import me.rerere.rikkahub.ui.pages.search.SearchVM
import me.rerere.rikkahub.ui.pages.stats.StatsVM
import me.rerere.rikkahub.ui.pages.imggen.ImgGenVM
import me.rerere.rikkahub.ui.pages.extensions.PromptVM
import me.rerere.rikkahub.ui.pages.extensions.QuickMessagesVM
import me.rerere.rikkahub.ui.pages.extensions.skills.SkillDetailVM
import me.rerere.rikkahub.ui.pages.extensions.skills.SkillsVM
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceDetailVM
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceVM
import me.rerere.rikkahub.ui.pages.setting.SettingVM
import me.rerere.rikkahub.ui.pages.setting.mcp.McpTelemetryVM
import me.rerere.rikkahub.ui.pages.setting.browser.SettingBrowserViewModel
import me.rerere.rikkahub.ui.pages.setting.termux.SettingTermuxViewModel
import me.rerere.rikkahub.ui.pages.setting.sshhosts.SshHostsVM
import me.rerere.rikkahub.ui.pages.setting.httpkeys.HttpKeysVM
import me.rerere.rikkahub.ui.pages.setting.email.EmailAccountVM
import me.rerere.rikkahub.ui.pages.setting.locallm.SettingLocalLlmViewModel
import me.rerere.rikkahub.ui.pages.share.handler.ShareHandlerVM
import me.rerere.rikkahub.ui.pages.timeline.RecapVM
import me.rerere.rikkahub.ui.pages.translator.TranslatorVM
import me.rerere.rikkahub.ui.pages.commitments.CommitmentsVM
import me.rerere.rikkahub.ui.pages.today.TodayVM
import me.rerere.rikkahub.ui.pages.memoryreview.MemoryReviewVM
import me.rerere.rikkahub.ui.pages.knows.KnowsYouVM
import me.rerere.rikkahub.ui.pages.ideas.IdeasVM
import me.rerere.rikkahub.ui.pages.setting.BackgroundHealthVM
import me.rerere.rikkahub.ui.pages.journal.JournalVM
import me.rerere.rikkahub.ui.pages.entities.EntitiesVM
import me.rerere.rikkahub.ui.pages.setting.doctor.DoctorViewModel
import me.rerere.rikkahub.ui.pages.timeline.TimelineVM
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.PinnedApprovalsVM
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.ScheduledJobsViewModel
import me.rerere.rikkahub.ui.pages.runs.RunsViewModel
import me.rerere.rikkahub.workflow.ui.WorkflowsViewModel
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

val viewModelModule = module {
    viewModel<ChatVM> { params ->
        ChatVM(
            id = params.get(),
            context = get(),
            settingsStore = get(),
            conversationRepo = get(),
            chatService = get(),
            updateChecker = get(),
            filesManager = get(),
            favoriteRepository = get(),
            memoryRepository = get(),
            draftStore = get(),
            roomSeen = get(),
            savedStateHandle = get(),
        )
    }
    viewModelOf(::ChatDrawerVM)
    viewModelOf(::SettingVM)
    viewModelOf(::McpTelemetryVM)
    viewModelOf(::DebugVM)
    viewModelOf(::DeveloperVM)
    viewModelOf(::AssistantVM)
    viewModel<AssistantDetailVM> {
        AssistantDetailVM(
            id = it.get(),
            settingsStore = get(),
            memoryRepository = get(),
            chatService = get(),
            filesManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            conversationRepository = get(),
            phoneLogDao = get(),
        )
    }
    viewModelOf(::TranslatorVM)
    viewModel<ShareHandlerVM> {
        ShareHandlerVM(
            text = it.get(),
            settingsStore = get(),
        )
    }
    viewModelOf(::BackupVM)
    viewModel<BackupBrowserVM> {
        BackupBrowserVM(
            path = it[0],
            salvage = it[1],
            setAsideFolder = it[2],
            browser = get(),
        )
    }
    viewModelOf(::ImgGenVM)
    viewModelOf(::PromptVM)
    viewModelOf(::QuickMessagesVM)
    viewModel<SkillsVM> {
        SkillsVM(
            context = get(),
            skillManager = get(),
            urlImporter = get(),
            settingsStore = get(),
            remoteCatalogFetcher = get(),
            forgeEngine = get(),
            appScope = get(),
        )
    }
    viewModelOf(::SkillDetailVM)
    viewModelOf(::WorkspaceVM)
    viewModel<WorkspaceDetailVM> {
        WorkspaceDetailVM(
            id = it.get(),
            repository = get(),
            terminalSessionManager = get(),
        )
    }
    viewModelOf(::FavoriteVM)
    viewModelOf(::ArtifactVM)
    viewModelOf(::SearchVM)
    viewModelOf(::StatsVM)
    viewModelOf(::WorkflowsViewModel)
    viewModelOf(::ScheduledJobsViewModel)
    viewModelOf(::PinnedApprovalsVM)
    viewModelOf(::DoctorViewModel)
    viewModelOf(::TimelineVM)
    viewModelOf(::RecapVM)
    viewModelOf(::CommitmentsVM)
    viewModelOf(::TodayVM)
    viewModelOf(::MemoryReviewVM)
    // Named, so the dispatcher keeps its default (viewModelOf would ask Koin for one).
    viewModel<KnowsYouVM> {
        KnowsYouVM(
            forecastDao = get(),
            phoneLogDao = get(),
            messageNodeDao = get(),
            beliefDao = get(),
            memories = get(),
            selfModel = get(),
        )
    }
    // The public constructor; the internal one takes a test source.
    viewModel<IdeasVM> { IdeasVM(ideaMemory = get(), ideaRevival = get()) }
    viewModelOf(::BackgroundHealthVM)
    viewModelOf(::JournalVM)
    viewModelOf(::EntitiesVM)
    viewModelOf(::SettingBrowserViewModel)
    viewModelOf(::SettingTermuxViewModel)
    viewModelOf(::SshHostsVM)
    viewModelOf(::HttpKeysVM)
    viewModelOf(::EmailAccountVM)
    viewModelOf(::RunsViewModel)

    // Phase 22A: parameterised by LocalRuntime — one VM instance per provider tile.
    viewModel<SettingLocalLlmViewModel> { params ->
        SettingLocalLlmViewModel(
            runtime = params.get(),
            context = get(),
            prefs = get(),
            httpClient = get(),
            settingsStore = get(),
            hfApi = get(),
        )
    }
}
