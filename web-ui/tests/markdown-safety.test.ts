// @vitest-environment node
// Verifies the web-ui markdown pipeline is XSS-safe (deep-10 07-F1) and that the component keeps
// using the sanitized pipeline. Keep the plugin list below in sync with
// app/components/markdown/markdown.tsx. (Was scripts/verify-markdown-safety.mjs.)
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

import { harden as rehypeHarden } from "rehype-harden";
import rehypeKatex, { type Options as KatexOptions } from "rehype-katex";
import rehypeRaw from "rehype-raw";
import rehypeSanitize, { defaultSchema, type Options as SanitizeSchema } from "rehype-sanitize";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";
import remarkParse from "remark-parse";
import remarkRehype from "remark-rehype";
import { unified } from "unified";
import { describe, expect, test } from "vitest";

const COMPONENT = fileURLToPath(
  new URL("../app/components/markdown/markdown.tsx", import.meta.url),
);

interface HastNode {
  type?: string;
  tagName?: string;
  properties?: Record<string, unknown>;
  children?: HastNode[];
}

const schema: SanitizeSchema = {
  ...defaultSchema,
  protocols: {
    ...defaultSchema.protocols,
    href: [...(defaultSchema.protocols?.href ?? []), "tel"],
  },
  attributes: {
    ...defaultSchema.attributes,
    code: [...(defaultSchema.attributes?.code ?? []), "metastring"],
    span: [
      ...(defaultSchema.attributes?.span ?? []),
      ["className", "math", "math-inline", "math-display"],
    ],
    div: [
      ...(defaultSchema.attributes?.div ?? []),
      ["className", "math", "math-inline", "math-display"],
    ],
  },
};
const katexOptions: KatexOptions = {
  trust: (context) => /^(https?:|mailto:)/i.test("url" in context ? (context.url ?? "") : ""),
  strict: false,
};

const input = [
  "# Heading",
  "",
  "<script>alert(1)</script>",
  "",
  '<iframe srcdoc="<script>alert(2)</script>"></iframe>',
  "",
  '<img src="x" onerror="alert(3)">',
  "",
  "Inline math: $E = mc^2$ end.",
  "",
  "$$\\int_0^1 x\\,dx$$",
  "",
  "[js](javascript:alert(4)) and [ok](https://example.com)",
  "",
  "```js",
  "const x = 1;",
  "```",
  "",
  "| a | b |",
  "| - | - |",
  "| 1 | 2 |",
].join("\n");

async function render(markdown: string) {
  const processor = unified()
    .use(remarkParse)
    .use(remarkGfm)
    .use(remarkMath)
    .use(remarkRehype, { allowDangerousHtml: true })
    .use(rehypeRaw)
    .use(rehypeSanitize, schema)
    .use(rehypeKatex, katexOptions)
    .use(rehypeHarden, {
      allowedLinkPrefixes: ["*"],
      allowedImagePrefixes: ["*"],
      allowedProtocols: ["http", "https"],
      allowDataImages: true,
    });
  return (await processor.run(processor.parse(markdown))) as HastNode;
}

function count(tree: HastNode) {
  const counts = {
    script: 0,
    iframe: 0,
    onerrorAttr: 0,
    jsHref: 0,
    katex: 0,
    table: 0,
    codeLang: 0,
  };
  const walk = (node: HastNode) => {
    if (node.type === "element") {
      const props = node.properties ?? {};
      if (node.tagName === "script") counts.script++;
      if (node.tagName === "iframe") counts.iframe++;
      if (node.tagName === "img" && (props.onError || props.onerror)) counts.onerrorAttr++;
      if (
        node.tagName === "a" &&
        typeof props.href === "string" &&
        /^javascript:/i.test(props.href)
      ) {
        counts.jsHref++;
      }
      const cls = props.className;
      const classes = Array.isArray(cls) ? cls.map(String) : typeof cls === "string" ? [cls] : [];
      if (classes.includes("katex")) counts.katex++;
      if (node.tagName === "table") counts.table++;
      if (node.tagName === "code" && classes.some((c) => c.startsWith("language-")))
        counts.codeLang++;
    }
    node.children?.forEach(walk);
  };
  walk(tree);
  return counts;
}

describe("markdown safety", () => {
  test("the component keeps all three sanitizing stages", () => {
    // If someone drops the sanitize/harden entries again, raw HTML silently becomes live.
    const component = readFileSync(COMPONENT, "utf8");
    for (const needle of ["rehypeRaw", "rehypeSanitize", "rehypeHarden"]) {
      expect(component, `markdown.tsx no longer references ${needle}`).toContain(needle);
    }
  });

  test("injection vectors are stripped and real content survives", async () => {
    const counts = count(await render(input));
    expect(counts.script).toBe(0);
    expect(counts.iframe).toBe(0);
    expect(counts.onerrorAttr).toBe(0);
    expect(counts.jsHref).toBe(0);
    expect(counts.katex).toBeGreaterThanOrEqual(2);
    expect(counts.table).toBeGreaterThanOrEqual(1);
    expect(counts.codeLang).toBeGreaterThanOrEqual(1);
  });
});
