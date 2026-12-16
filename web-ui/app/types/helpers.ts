import type { MessageDto, MessageNodeDto } from "./dto";
import type {
  DocumentPart,
  ImagePart,
  ReasoningPart,
  TextPart,
  ToolPart,
  UIMessagePart,
} from "./parts";

export function getCurrentMessageDto(node: MessageNodeDto): MessageDto {
  return node.messages[node.selectIndex] ?? node.messages[0];
}

export function isTextPart(part: UIMessagePart): part is TextPart {
  return part.type === "text";
}

export function isImagePart(part: UIMessagePart): part is ImagePart {
  return part.type === "image";
}

export function isReasoningPart(part: UIMessagePart): part is ReasoningPart {
  return part.type === "reasoning";
}

export function isToolPart(part: UIMessagePart): part is ToolPart {
  return part.type === "tool";
}

export function isDocumentPart(part: UIMessagePart): part is DocumentPart {
  return part.type === "document";
}
