import type { z } from "zod";

import type * as S from "./schemas";

// The server's bodies, as the schemas in schemas.ts describe them (WT2 checks those against the
// fixtures the Kotlin side writes).
// @see app/src/main/java/me/rerere/rikkahub/web/dto/WebDto.kt, WebCrewDto.kt

export type ConversationListDto = z.infer<typeof S.ConversationListDtoSchema>;

/** Folder (conversation grouping within an assistant). */
export type FolderDto = z.infer<typeof S.FolderDtoSchema>;

/** Folder list change event (pushed on the shared `/api/events` stream). */
export type FolderListEventDto = z.infer<typeof S.FolderListEventDtoSchema>;

/** One page of a paged list (`pagedResultSchema(item)`). */
export type PagedResult<T> = Omit<z.infer<ReturnType<typeof S.pagedResultSchema>>, "items"> & { items: T[] };

export type UploadedFileDto = z.infer<typeof S.UploadedFileDtoSchema>;

export type UploadFilesResponseDto = z.infer<typeof S.UploadFilesResponseDtoSchema>;

export type ConversationListInvalidateEventDto = z.infer<typeof S.ConversationListInvalidateEventDtoSchema>;

/** The crew chats (listed across assistants) changed. */
export type CrewListInvalidateEventDto = z.infer<typeof S.CrewListInvalidateEventDtoSchema>;

/** One message as the web companion reads it. */
export type MessageDto = z.infer<typeof S.MessageDtoSchema>;

/** A price in USD; `estimated` when worked out from list prices rather than reported. */
export type CostDto = z.infer<typeof S.CostDtoSchema>;

/**
 * The second Allow button of an approval card: "chat" (Allow in this chat), "task" (a shell
 * tool: for this task) or "host" (`host` for this task).
 */
export type GrantOfferDto = z.infer<typeof S.GrantOfferDtoSchema>;

export type MessageNodeDto = z.infer<typeof S.MessageNodeDtoSchema>;

export type QueuedMessageDto = z.infer<typeof S.QueuedMessageDtoSchema>;

/** Messages waiting to be sent after the running reply. */
export type MessageQueueDto = z.infer<typeof S.MessageQueueDtoSchema>;

/** One crew member: a name and a face. */
export type CrewMemberDto = z.infer<typeof S.CrewMemberDtoSchema>;

/** A name the `@` palette offers. */
export type CrewMentionDto = z.infer<typeof S.CrewMentionDtoSchema>;

export type CrewTaskItemDto = z.infer<typeof S.CrewTaskItemDtoSchema>;

/** The crew task the card shows. */
export type CrewTaskDto = z.infer<typeof S.CrewTaskDtoSchema>;

/** A crew chat, or a 1:1 chat with a lead whose crew can work. */
export type CrewDto = z.infer<typeof S.CrewDtoSchema>;

export type ConversationDto = z.infer<typeof S.ConversationDtoSchema>;

export type ConversationSnapshotEventDto = z.infer<typeof S.ConversationSnapshotEventDtoSchema>;

export type ConversationNodeUpdateEventDto = z.infer<typeof S.ConversationNodeUpdateEventDtoSchema>;

export type ConversationErrorEventDto = z.infer<typeof S.ConversationErrorEventDtoSchema>;

export type MessageSearchResultDto = z.infer<typeof S.MessageSearchResultDtoSchema>;
