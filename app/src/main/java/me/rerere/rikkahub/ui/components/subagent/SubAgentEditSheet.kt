package me.rerere.rikkahub.ui.components.subagent

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import coil3.compose.AsyncImage
import me.rerere.ai.provider.ModelType
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.ShieldCheck
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.subagent.SculptFinish
import me.rerere.rikkahub.subagent.SculptForm
import me.rerere.rikkahub.subagent.SubAgentAbility
import me.rerere.rikkahub.subagent.SubAgentDefaults
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentTemplate
import me.rerere.rikkahub.subagent.SubAgentTemplateKind
import me.rerere.rikkahub.subagent.SubAgentTemplates
import me.rerere.rikkahub.subagent.TeammateFaceSource
import me.rerere.rikkahub.subagent.TeammateLook
import me.rerere.rikkahub.subagent.teammateLook
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.components.ai.useCropLauncher
import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import me.rerere.rikkahub.ui.components.room.ModelFamily
import me.rerere.rikkahub.ui.components.room.RingPresence
import me.rerere.rikkahub.ui.components.room.RoomModelMix
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.ui.Switch
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.theme.Kiln
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.theme.contentTitle
import org.koin.compose.koinInject
import java.io.File

private const val START_BLANK = "blank"
private const val START_ASSISTANT = "assistant"
private const val START_SHARED = "shared"

/**
 * Add a teammate to [owner]'s team, or edit one ([initial]). At the top its sculpture turns
 * above its name, live as he types. Start from a template (Researcher, Writer, Critic, Coder,
 * Sceptic), one of his own assistants (linked: it runs as that assistant), or a shared sub-agent;
 * then its form, glaze and finish (or his own image), the line the main agent routes on, its
 * instructions, model, abilities (only tools that run on their own), memory, limits, and whether
 * the main agent may call it unasked.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubAgentEditSheet(
    owner: Assistant,
    initial: SubAgentProfile?,
    settings: Settings,
    onDismiss: () -> Unit,
    onSave: (SubAgentProfile) -> Unit,
) {
    val adding = initial == null
    var draft by remember { mutableStateOf(initial ?: blankTeammate()) }
    // The look the controls select: the one the hero shows (his pick, an old template's, or the name's).
    val faceName = draft.name.ifBlank { "?" }
    val look = remember(faceName, draft.look, draft.avatar) { teammateLook(faceName, draft.look, draft.avatar) }
    // Any pick drops a legacy emoji: it only ever chose the look.
    fun setLook(next: TeammateLook) {
        draft = draft.copy(look = next, avatar = null)
    }
    // The picture he uploaded here (or the teammate's own when editing): the only one a start point keeps.
    var uploaded by remember { mutableStateOf(initial?.image) }
    var startedFrom by remember { mutableStateOf<String?>(if (adding) START_BLANK else null) }
    var assistantMenu by remember { mutableStateOf(false) }
    var sharedMenu by remember { mutableStateOf(false) }
    var conflictNote by remember { mutableStateOf(false) }
    var otherFamilyNote by remember { mutableStateOf(false) }
    val presetTools = remember { SubAgentAbility.entries.flatMap { it.tools }.toSet() }
    val customChoices = remember { SubAgentTemplates.customChoices().filter { it !in presetTools } }
    var customOpen by remember { mutableStateOf(initial?.tools.orEmpty().any { it in customChoices }) }
    val haptics = rememberAppHaptics()
    val filesManager: FilesManager = koinInject()

    val defaultName = stringResource(R.string.assistant_page_default_assistant)
    val ownerName = owner.name.ifBlank { defaultName }
    val others = remember(settings.assistants, owner.id) { settings.assistants.filter { it.id != owner.id } }
    val linked = draft.linkedAssistantId?.let { id -> settings.assistants.firstOrNull { it.id == id } }
    val linkedName = linked?.name?.ifBlank { defaultName }
    val rosterNames = remember(owner.subAgents, draft.id) { owner.subAgents.filter { it.id != draft.id }.map { it.name } }
    val nameCheck = remember(draft.name, draft.id, draft.linkedAssistantId, owner.subAgents, settings.assistants) {
        SubAgentRosterOps.checkName(
            name = draft.name,
            selfId = draft.id,
            roster = owner.subAgents,
            // A linked teammate is named after its assistant on purpose: that is no clash.
            assistantNames = settings.assistants.filter { it.id != draft.linkedAssistantId }.map { it.name },
        )
    }
    val mainModel = settings.findModelById(owner.chatModelId ?: settings.chatModelId)
    val mainFamily = mainModel?.let { ModelFamily.of(it.modelId, it.displayName)?.key }
    val familyOptions = remember(settings.providers) { RoomModelMix.options(settings.providers).map { it.modelId to it.family } }

    // A start point replaces the draft, but an image he uploaded stays his face.
    fun startBlank() {
        draft = blankTeammate().copy(id = draft.id, image = SubAgentRosterOps.startImage(null, uploaded))
        startedFrom = START_BLANK
        otherFamilyNote = false
        conflictNote = false
        customOpen = false
    }

    fun startFrom(template: SubAgentTemplate) {
        val model = if (template.otherModelFamily) SubAgentTemplates.otherFamilyModel(mainFamily, familyOptions) else null
        draft = SubAgentTemplates.profile(template, rosterNames, model)
            .copy(id = draft.id, image = SubAgentRosterOps.startImage(null, uploaded))
        startedFrom = template.kind.name
        otherFamilyNote = model != null
        conflictNote = false
        customOpen = false
    }

    // The teammate gets its own copy of the assistant's photo: a shared file dies with the
    // assistant's next avatar, its deletion or a Files clean-up. A failed copy brings no picture
    // (its sculpture shows); a web address is no file of ours and is kept as it is.
    fun ownCopy(url: String): String? = when (url.toUri().scheme) {
        "file", "content" -> runCatching { filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()?.toString() }.getOrNull()
        else -> url
    }

    fun startFromAssistant(assistant: Assistant) {
        draft = SubAgentProfile(
            id = draft.id,
            name = SubAgentTemplates.uniqueName(assistant.name.ifBlank { defaultName }, rosterNames),
            description = assistant.roomRole.trim().take(SubAgentTemplates.DESCRIPTION_MAX),
            linkedAssistantId = assistant.id,
            avatar = (assistant.avatar as? Avatar.Emoji)?.content,
            image = SubAgentRosterOps.startImage((assistant.avatar as? Avatar.Image)?.url?.let(::ownCopy), uploaded),
            accent = assistant.accent,
            // A linked assistant keeps its own memory: it is the same assistant.
            memory = SubAgentTemplates.MEMORY_OWN,
        )
        startedFrom = START_ASSISTANT
        otherFamilyNote = false
        conflictNote = false
        customOpen = false
    }

    fun startFromShared(shared: SubAgentProfile) {
        draft = shared.copy(
            id = draft.id,
            name = SubAgentTemplates.uniqueName(shared.name, rosterNames),
            description = shared.description.take(SubAgentTemplates.DESCRIPTION_MAX),
            image = SubAgentRosterOps.startImage(shared.image, uploaded),
            enabled = true,
        )
        startedFrom = START_SHARED
        otherFamilyNote = false
        conflictNote = false
        customOpen = draft.tools.orEmpty().any { it in customChoices }
    }

    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // The hero: its sculpture turning above its name, which he types in place.
            val ink = teammateInk(draft)
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                TeammateFace(
                    name = faceName,
                    avatar = draft.avatar,
                    ink = ink,
                    size = 132.dp,
                    look = draft.look,
                    image = draft.image,
                    visible = true,
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    text = if (adding) {
                        stringResource(R.string.subagent_roster_sheet_add_title, ownerName)
                    } else {
                        stringResource(R.string.subagent_roster_team_of, ownerName)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val titleStyle = MaterialTheme.typography.contentTitle.copy(
                    fontSize = 30.sp,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                val nameLabel = stringResource(R.string.subagent_roster_field_name)
                BasicTextField(
                    value = draft.name,
                    onValueChange = { draft = draft.copy(name = it.take(SubAgentRosterOps.NAME_MAX)) },
                    singleLine = true,
                    textStyle = titleStyle,
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("teammate_name")
                        .semantics { contentDescription = nameLabel },
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.Center) {
                            if (draft.name.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.subagent_roster_new_name),
                                    style = titleStyle.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
                                )
                            }
                            inner()
                        }
                    },
                )
                // Name: unique on this team, no "@"; a clash with an assistant only warns.
                val blocking = when (nameCheck.problem) {
                    SubAgentRosterOps.NameProblem.AT_SIGN -> stringResource(R.string.subagent_roster_name_at)
                    SubAgentRosterOps.NameProblem.TAKEN -> stringResource(R.string.subagent_roster_name_taken, ownerName)
                    // An empty name only keeps Save off; it is not shouted at before he types.
                    SubAgentRosterOps.NameProblem.EMPTY, null -> null
                }
                if (blocking != null) {
                    Text(
                        text = blocking,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (nameCheck.clashesWith != null) {
                    NoteRow(
                        icon = HugeIcons.Alert02,
                        text = stringResource(R.string.subagent_roster_name_clash, nameCheck.clashesWith),
                        warning = true,
                    )
                }
            }

            if (adding) {
                SheetSection(stringResource(R.string.subagent_roster_start_from)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppFilterChip(
                            selected = startedFrom == START_BLANK,
                            onClick = {
                                haptics.tick()
                                startBlank()
                            },
                            label = { Text(stringResource(R.string.subagent_roster_template_blank)) },
                        )
                        SubAgentTemplates.all.forEach { template ->
                            AppFilterChip(
                                selected = startedFrom == template.kind.name,
                                onClick = {
                                    haptics.tick()
                                    startFrom(template)
                                },
                                label = { Text(templateLabel(template.kind)) },
                                leadingIcon = {
                                    SculptureDisc(
                                        name = templateLabel(template.kind),
                                        sculpture = TeammateFaceSource.Sculpture(
                                            SculptForm.fromWire(template.look.form),
                                            SculptFinish.fromWire(template.look.finish),
                                            0,
                                        ),
                                        kiln = Kiln.fromWire(template.accent) ?: Kiln.SLATE,
                                        presence = RingPresence.IDLE,
                                        size = 20.dp,
                                    )
                                },
                            )
                        }
                        Box {
                            AppFilterChip(
                                selected = startedFrom == START_ASSISTANT,
                                onClick = { assistantMenu = true },
                                enabled = others.isNotEmpty(),
                                label = { Text(stringResource(R.string.subagent_roster_start_assistant)) },
                                trailingIcon = { Icon(HugeIcons.ArrowDown01, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            )
                            AppDropdownMenu(expanded = assistantMenu, onDismissRequest = { assistantMenu = false }) {
                                others.forEach { assistant ->
                                    AppMenuItem(
                                        text = { Text(assistant.name.ifBlank { defaultName }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        onClick = {
                                            assistantMenu = false
                                            haptics.tick()
                                            startFromAssistant(assistant)
                                        },
                                    )
                                }
                            }
                        }
                        Box {
                            AppFilterChip(
                                selected = startedFrom == START_SHARED,
                                onClick = { sharedMenu = true },
                                enabled = settings.subAgents.isNotEmpty(),
                                label = { Text(stringResource(R.string.subagent_roster_start_shared)) },
                                trailingIcon = { Icon(HugeIcons.ArrowDown01, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            )
                            AppDropdownMenu(expanded = sharedMenu, onDismissRequest = { sharedMenu = false }) {
                                settings.subAgents.forEach { shared ->
                                    AppMenuItem(
                                        text = {
                                            Column {
                                                Text(shared.name.ifBlank { defaultName }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                if (shared.description.isNotBlank()) {
                                                    Text(
                                                        text = shared.description,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        },
                                        onClick = {
                                            sharedMenu = false
                                            haptics.tick()
                                            startFromShared(shared)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            SheetSection(
                title = stringResource(R.string.subagent_roster_field_form),
                action = {
                    AppQuietButton(
                        onClick = {
                            haptics.tick()
                            setLook(look.copy(variant = look.variant + 1))
                        },
                    ) {
                        Text(stringResource(R.string.subagent_roster_another_one))
                    }
                },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    SculptForm.entries.forEach { form ->
                        val on = SculptForm.fromWire(look.form) == form && draft.image == null
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (on) MaterialTheme.appSurfaces.accentContainer else MaterialTheme.appSurfaces.raised)
                                .then(if (on) Modifier.border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp)) else Modifier)
                                .semantics { selected = on }
                                .clickable {
                                    haptics.tick()
                                    draft = draft.copy(image = null)
                                    uploaded = null
                                    setLook(look.copy(form = form.wire))
                                }
                                .padding(vertical = 8.dp),
                        ) {
                            SculptureDisc(
                                name = faceName,
                                sculpture = TeammateFaceSource.Sculpture(form, SculptFinish.fromWire(look.finish), look.variant),
                                kiln = ink.kiln,
                                presence = RingPresence.IDLE,
                                size = 54.dp,
                            )
                            Text(formLabel(form), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            SheetSection(stringResource(R.string.subagent_roster_field_glaze)) {
                GlazeRow(
                    selected = ink.kiln,
                    onPick = { kiln ->
                        haptics.tick()
                        draft = draft.copy(accent = kiln.wire)
                    },
                )
            }

            SheetSection(stringResource(R.string.subagent_roster_field_finish)) {
                Segmented(
                    options = SculptFinish.entries.map { finishLabel(it) },
                    selected = SculptFinish.fromWire(look.finish).ordinal,
                    onPick = { i ->
                        haptics.tick()
                        setLook(look.copy(finish = SculptFinish.entries[i].wire))
                    },
                )
            }

            OwnImageRow(
                image = draft.image,
                onPicked = { uri ->
                    uploaded = uri
                    draft = draft.copy(image = uri)
                },
                onRemove = {
                    uploaded = null
                    draft = draft.copy(image = null)
                },
            )

            AppTextField(
                value = draft.description,
                onValueChange = { draft = draft.copy(description = it.replace('\n', ' ').take(SubAgentTemplates.DESCRIPTION_MAX)) },
                labelText = stringResource(R.string.subagent_roster_field_good_at),
                placeholder = { Text(stringResource(R.string.subagent_roster_good_at_placeholder)) },
                supportingText = {
                    Text(
                        stringResource(
                            R.string.subagent_roster_good_at_hint,
                            "${draft.description.length}/${SubAgentTemplates.DESCRIPTION_MAX}",
                        ),
                    )
                },
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )

            if (linked != null) {
                NoteRow(icon = HugeIcons.Link01, text = stringResource(R.string.subagent_roster_linked_instructions, linkedName.orEmpty()))
            } else {
                AppTextField(
                    value = draft.systemPrompt,
                    onValueChange = { draft = draft.copy(systemPrompt = it) },
                    labelText = stringResource(R.string.subagent_roster_field_instructions),
                    placeholder = { Text(stringResource(R.string.subagent_roster_instructions_placeholder)) },
                    minLines = 4,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            SheetSection(stringResource(R.string.subagent_roster_field_model)) {
                Surface(color = MaterialTheme.appSurfaces.raised, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        ModelSelector(
                            modelId = draft.modelId,
                            providers = settings.providers,
                            type = ModelType.CHAT,
                            allowClear = true,
                            onSelect = { model ->
                                // The selector's clear sends a blank Model(): back to the main agent's model.
                                draft = draft.copy(modelId = model.id.takeIf { model.modelId.isNotBlank() })
                                otherFamilyNote = false
                            },
                        )
                        if (draft.modelId == null) {
                            Text(
                                text = stringResource(R.string.subagent_roster_model_same, linkedName ?: ownerName),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (otherFamilyNote) {
                            NoteRow(icon = HugeIcons.InformationCircle, text = stringResource(R.string.subagent_roster_model_other_family))
                        }
                    }
                }
            }

            SheetSection(stringResource(R.string.subagent_roster_field_abilities)) {
                val picked = SubAgentTemplates.abilitiesOf(draft.tools)
                SubAgentAbility.entries.chunked(2).forEach { pair ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                    ) {
                        pair.forEach { ability ->
                            val on = ability in picked
                            AbilityTile(
                                title = abilityLabel(ability),
                                hint = abilityHint(ability),
                                on = on,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                onClick = {
                                    haptics.tick()
                                    conflictNote = !on && SubAgentTemplates.abilityDrops(draft, ability)
                                    draft = SubAgentTemplates.withAbility(draft, ability, !on)
                                },
                            )
                        }
                    }
                }
                if (customChoices.isNotEmpty()) {
                    AppFilterChip(
                        selected = customOpen,
                        onClick = { customOpen = !customOpen },
                        label = { Text(stringResource(R.string.subagent_roster_ability_custom)) },
                        trailingIcon = { Icon(HugeIcons.ArrowDown01, contentDescription = null, modifier = Modifier.size(14.dp)) },
                    )
                }
                if (customOpen) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        customChoices.forEach { tool ->
                            val on = tool in draft.tools.orEmpty()
                            AppFilterChip(
                                selected = on,
                                onClick = {
                                    haptics.tick()
                                    conflictNote = !on && tool in me.rerere.rikkahub.subagent.SubAgentToolScopes.PRIVATE_READS && draft.readsWeb
                                    draft = SubAgentTemplates.withTool(draft, tool, !on)
                                },
                                label = { Text(humanToolName(tool)) },
                            )
                        }
                    }
                }
                when {
                    draft.tools == null -> Text(
                        text = stringResource(R.string.subagent_roster_abilities_default),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    draft.tools.orEmpty().isEmpty() -> Text(
                        text = stringResource(R.string.subagent_roster_abilities_none),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (draft.readsWeb) {
                    NoteRow(icon = HugeIcons.Alert02, text = stringResource(R.string.subagent_roster_read_pages_warning), warning = true)
                }
                if (conflictNote) {
                    NoteRow(icon = HugeIcons.InformationCircle, text = stringResource(R.string.subagent_roster_private_web_conflict))
                }
                NoteRow(icon = HugeIcons.ShieldCheck, text = stringResource(R.string.subagent_roster_abilities_unattended))
            }

            SheetSection(stringResource(R.string.subagent_roster_field_memory)) {
                val memories = listOf(SubAgentTemplates.MEMORY_NONE, SubAgentTemplates.MEMORY_SHARED, SubAgentTemplates.MEMORY_OWN)
                Segmented(
                    options = listOf(
                        stringResource(R.string.subagent_roster_memory_none),
                        stringResource(R.string.subagent_roster_memory_shared, ownerName),
                        stringResource(R.string.subagent_roster_memory_own),
                    ),
                    // Its own memory reads as picked only with a linked assistant, as save keeps it.
                    selected = memories.indexOf(draft.memory).takeIf { it != 2 || linked != null } ?: -1,
                    onPick = { i -> draft = draft.copy(memory = memories[i]) },
                    enabled = { i -> i != 2 || linked != null },
                )
                if (linked == null) {
                    Text(
                        text = stringResource(R.string.subagent_roster_memory_own_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SheetSection(stringResource(R.string.subagent_roster_field_limits)) {
                Surface(color = MaterialTheme.appSurfaces.raised, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp)) {
                        val steps = draft.maxTrips ?: SubAgentDefaults.DEFAULT_MAX_TRIPS
                        StepperRow(
                            label = stringResource(R.string.subagent_roster_limit_steps),
                            choices = (SubAgentTemplates.STEP_CHOICES + steps).distinct().sorted(),
                            selected = steps,
                            text = { it.toString() },
                            onPick = { draft = draft.copy(maxTrips = it) },
                        )
                        val minutes = ((draft.timeoutSeconds ?: SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS) + 59) / 60
                        StepperRow(
                            label = stringResource(R.string.subagent_roster_limit_minutes),
                            choices = (SubAgentTemplates.MINUTE_CHOICES + minutes).distinct().sorted(),
                            selected = minutes,
                            text = { it.toString() },
                            onPick = { draft = draft.copy(timeoutSeconds = it * 60) },
                        )
                        val noCap = stringResource(R.string.subagent_roster_limit_no_cap)
                        val tokenChoices = (SubAgentTemplates.TOKEN_CHOICES + draft.maxTokensPerRun).distinct()
                            .sortedWith(nullsFirst(naturalOrder<Int>()))
                        StepperRow(
                            label = stringResource(R.string.subagent_roster_limit_tokens),
                            choices = tokenChoices,
                            selected = draft.maxTokensPerRun,
                            text = { value -> value?.let { SubAgentRosterOps.compactTokens(it.toLong()) } ?: noCap },
                            onPick = { draft = draft.copy(maxTokensPerRun = it) },
                        )
                    }
                }
                Text(
                    text = limitsLine(draft),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SheetSection(stringResource(R.string.subagent_roster_field_delegation)) {
                RadioCard(
                    title = stringResource(R.string.subagent_roster_delegation_auto),
                    hint = stringResource(R.string.subagent_roster_delegation_auto_hint),
                    on = draft.autoDelegate,
                    onClick = { draft = draft.copy(autoDelegate = true) },
                )
                RadioCard(
                    title = stringResource(R.string.subagent_roster_delegation_mention),
                    hint = stringResource(R.string.subagent_roster_delegation_mention_hint),
                    on = !draft.autoDelegate,
                    onClick = { draft = draft.copy(autoDelegate = false) },
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.subagent_roster_field_enabled),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = draft.enabled, onCheckedChange = { draft = draft.copy(enabled = it) })
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppPrimaryButton(
                    onClick = {
                        haptics.confirm()
                        onSave(SubAgentRosterOps.sanitize(draft))
                    },
                    enabled = nameCheck.ok,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        when {
                            !adding -> stringResource(R.string.subagent_roster_save)
                            draft.name.isNotBlank() -> stringResource(R.string.subagent_roster_add_named, draft.name.trim())
                            else -> stringResource(R.string.subagent_roster_add_action)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                AppQuietButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        }
    }
}

/** A new blank teammate: web search on, everything else at its default. */
private fun blankTeammate(): SubAgentProfile = SubAgentProfile(
    tools = SubAgentTemplates.toolsOf(setOf(SubAgentAbility.WEB_SEARCH)),
    memory = SubAgentTemplates.MEMORY_NONE,
)

@Composable
internal fun templateLabel(kind: SubAgentTemplateKind): String = when (kind) {
    SubAgentTemplateKind.RESEARCHER -> stringResource(R.string.subagent_roster_template_researcher)
    SubAgentTemplateKind.WRITER -> stringResource(R.string.subagent_roster_template_writer)
    SubAgentTemplateKind.CRITIC -> stringResource(R.string.subagent_roster_template_critic)
    SubAgentTemplateKind.CODER -> stringResource(R.string.subagent_roster_template_coder)
    SubAgentTemplateKind.SCEPTIC -> stringResource(R.string.subagent_roster_template_sceptic)
}

@Composable
internal fun abilityLabel(ability: SubAgentAbility): String = when (ability) {
    SubAgentAbility.WEB_SEARCH -> stringResource(R.string.subagent_roster_ability_web_search)
    SubAgentAbility.READ_PAGES -> stringResource(R.string.subagent_roster_ability_read_pages)
    SubAgentAbility.RESEARCH_DIGEST -> stringResource(R.string.subagent_roster_ability_digest)
    SubAgentAbility.WORKSPACE_READ -> stringResource(R.string.subagent_roster_ability_workspace)
}

@Composable
private fun abilityHint(ability: SubAgentAbility): String = when (ability) {
    SubAgentAbility.WEB_SEARCH -> stringResource(R.string.subagent_roster_ability_web_search_hint)
    SubAgentAbility.READ_PAGES -> stringResource(R.string.subagent_roster_ability_read_pages_hint)
    SubAgentAbility.RESEARCH_DIGEST -> stringResource(R.string.subagent_roster_ability_digest_hint)
    SubAgentAbility.WORKSPACE_READ -> stringResource(R.string.subagent_roster_ability_workspace_hint)
}

@Composable
private fun formLabel(form: SculptForm): String = when (form) {
    SculptForm.SPARK -> stringResource(R.string.subagent_roster_form_spark)
    SculptForm.PEBBLE -> stringResource(R.string.subagent_roster_form_pebble)
    SculptForm.RING -> stringResource(R.string.subagent_roster_form_ring)
    SculptForm.STONE -> stringResource(R.string.subagent_roster_form_stone)
}

@Composable
private fun finishLabel(finish: SculptFinish): String = when (finish) {
    SculptFinish.SATIN -> stringResource(R.string.subagent_roster_finish_satin)
    SculptFinish.SPECKLED -> stringResource(R.string.subagent_roster_finish_speckled)
    SculptFinish.GOLD -> stringResource(R.string.subagent_roster_finish_gold)
}

/** A labelled block of the sheet: a small capitalised title, an optional action at its end. */
@Composable
private fun SheetSection(title: String, action: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = title.uppercase(locale),
                style = MaterialTheme.typography.labelMedium,
                letterSpacing = 0.6.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            action?.invoke()
        }
        content()
    }
}

/** One quiet line with an icon: a note, or a warning in the warning colour. */
@Composable
internal fun NoteRow(icon: ImageVector, text: String, warning: Boolean = false) {
    val tint = if (warning) MaterialTheme.appSurfaces.warning else MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, contentDescription = null, modifier = Modifier.padding(top = 2.dp).size(14.dp), tint = tint)
        Text(text = text, style = MaterialTheme.typography.bodySmall, color = tint)
    }
}

/** The eight glazes as small ceramic balls in one row; the picked one is ringed. */
@Composable
private fun GlazeRow(selected: Kiln, onPick: (Kiln) -> Unit) {
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        Kiln.entries.forEachIndexed { index, kiln ->
            val on = kiln == selected
            val label = stringResource(R.string.subagent_roster_colour, index + 1)
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .then(if (on) Modifier.border(1.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape).padding(3.dp) else Modifier)
                    .clip(CircleShape)
                    .drawWithCache {
                        // The highlight sits up and left of centre at any density.
                        val glaze = Brush.radialGradient(
                            colors = listOf(lerp(kiln.dark, Color.White, 0.35f), kiln.dark, lerp(kiln.dark, kiln.light, 0.6f)),
                            center = Offset(size.width * 0.3f, size.height * 0.27f),
                            radius = size.minDimension / 2f,
                        )
                        onDrawBehind { drawRect(glaze) }
                    }
                    .semantics {
                        contentDescription = label
                        this.selected = on
                    }
                    .clickable { onPick(kiln) },
            )
        }
    }
}

/** A calm segmented control: one rounded track, the picked segment raised. */
@Composable
private fun Segmented(options: List<String>, selected: Int, onPick: (Int) -> Unit, enabled: (Int) -> Boolean = { true }) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.appSurfaces.raised)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEachIndexed { i, text ->
            val on = i == selected
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (on) MaterialTheme.appSurfaces.card else Color.Transparent)
                    .semantics { this.selected = on }
                    .clickable(enabled = enabled(i)) { onPick(i) }
                    .padding(horizontal = 6.dp, vertical = 10.dp),
            ) {
                // A long label ("Share Marianne's") wraps to a second line instead of being cut.
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                    color = when {
                        !enabled(i) -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        on -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** "Use your own image instead": pick, crop square, keep a local copy (as assistant avatars do). */
@Composable
private fun OwnImageRow(image: String?, onPicked: (String) -> Unit, onRemove: () -> Unit) {
    val filesManager: FilesManager = koinInject()
    val context = LocalContext.current
    var preCrop by remember { mutableStateOf<File?>(null) }
    val (_, launchCrop) = useCropLauncher(
        onCroppedImageReady = { cropped ->
            filesManager.createChatFilesByContents(listOf(cropped)).firstOrNull()?.let { onPicked(it.toString()) }
        },
        onCleanup = {
            preCrop?.delete()
            preCrop = null
        },
        aspectRatio = 1f to 1f,
        freeStyleCropEnabled = false,
    )
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        val temp = File(context.appTempFolder, "teammate_pick_${System.currentTimeMillis()}.jpg")
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { input -> temp.outputStream().use { input.copyTo(it) } }
                ?: error("no stream for $uri")
            preCrop?.delete()
            preCrop = temp
            launchCrop(temp.toUri())
        }.onFailure {
            temp.delete()
            launchCrop(uri)
        }
    }
    val shape = RoundedCornerShape(16.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .clickable { picker.launch("image/*") }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        if (image != null) {
            AsyncImage(
                model = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape),
            )
        } else {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.appSurfaces.raised),
            ) {
                Icon(HugeIcons.Add01, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
        Text(
            text = stringResource(R.string.subagent_roster_own_image),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (image != null) {
            AppQuietButton(onClick = onRemove) { Text(stringResource(R.string.subagent_roster_own_image_remove)) }
        }
    }
}

/** A tap tile: title, one quiet line, a filled dot when on. */
@Composable
private fun AbilityTile(title: String, hint: String, on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .background(if (on) MaterialTheme.appSurfaces.accentContainer else MaterialTheme.appSurfaces.raised)
            .then(if (on) Modifier.border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f), shape) else Modifier)
            .semantics { selected = on }
            .clickable(onClick = onClick)
            .padding(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(
            Modifier
                .size(18.dp)
                .clip(CircleShape)
                .then(
                    if (on) {
                        Modifier.background(MaterialTheme.colorScheme.primary)
                    } else {
                        Modifier.border(1.5.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    },
                ),
        )
    }
}

/** A limit: its name, then − value +, stepping through [choices]. */
@Composable
private fun <T> StepperRow(label: String, choices: List<T>, selected: T, text: (T) -> String, onPick: (T) -> Unit) {
    val i = choices.indexOf(selected).coerceAtLeast(0)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        StepButton(symbol = "−", label = stringResource(R.string.subagent_roster_limit_less), enabled = i > 0) { onPick(choices[i - 1]) }
        Text(text(choices[i]), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, modifier = Modifier.width(72.dp))
        StepButton(symbol = "+", label = stringResource(R.string.subagent_roster_limit_more), enabled = i < choices.lastIndex) {
            onPick(choices[i + 1])
        }
    }
}

@Composable
private fun StepButton(symbol: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(MaterialTheme.appSurfaces.raised)
            .semantics { contentDescription = label }
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(symbol, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
    }
}

/** One of two delegation choices: a radio dot, its title and one quiet line. */
@Composable
private fun RadioCard(title: String, hint: String, on: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (on) MaterialTheme.appSurfaces.accentContainer else MaterialTheme.appSurfaces.raised)
            .then(if (on) Modifier.border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f), shape) else Modifier)
            .semantics { selected = on }
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
    ) {
        Box(
            Modifier
                .padding(top = 2.dp)
                .size(18.dp)
                .clip(CircleShape)
                .border(
                    if (on) 5.dp else 1.5.dp,
                    if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    CircleShape,
                ),
        )
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
