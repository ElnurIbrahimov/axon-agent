// Verifies the web-ui markdown pipeline is XSS-safe (deep-10 07-F1) and that the
// component keeps using the sanitized pipeline.
//
// Run from web-ui/:  node scripts/verify-markdown-safety.mjs   (or: pnpm run verify:markdown)
// Exits non-zero on any regression. Keep the plugin list below in sync with
// app/components/markdown/markdown.tsx.
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import { unified } from "unified";
import remarkParse from "remark-parse";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";
import remarkRehype from "remark-rehype";
import rehypeRaw from "rehype-raw";
import rehypeSanitize, { defaultSchema } from "rehype-sanitize";
import rehypeKatex from "rehype-katex";
import { harden as rehypeHarden } from "rehype-harden";

const here = dirname(fileURLToPath(import.meta.url));

// 1) The component must keep referencing all three stages — if someone drops the
// sanitize/harden entries again, raw HTML silently becomes live (the exact bug this
// script exists to prevent).
const component = readFileSync(join(here, "../app/components/markdown/markdown.tsx"), "utf8");
for (const needle of ["rehypeRaw", "rehypeSanitize", "rehypeHarden"]) {
  if (!component.includes(needle)) {
    console.error(`FAIL: markdown.tsx no longer references ${needle}`);
    process.exit(1);
  }
}

// 2) Run the pipeline against known injection vectors + real content and check the tree.
const schema = {
  ...defaultSchema,
  protocols: { ...defaultSchema.protocols, href: [...(defaultSchema.protocols?.href ?? []), "tel"] },
  attributes: {
    ...defaultSchema.attributes,
    code: [...(defaultSchema.attributes?.code ?? []), "metastring"],
    span: [...(defaultSchema.attributes?.span ?? []), ["className", "math", "math-inline", "math-display"]],
    div: [...(defaultSchema.attributes?.div ?? []), ["className", "math", "math-inline", "math-display"]],
  },
};
const katexTrust = (context) => /^(https?:|mailto:)/i.test(context.url ?? "");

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

const processor = unified()
  .use(remarkParse)
  .use(remarkGfm)
  .use(remarkMath)
  .use(remarkRehype, { allowDangerousHtml: true })
  .use(rehypeRaw)
  .use(rehypeSanitize, schema)
  .use(rehypeKatex, { trust: katexTrust, strict: false })
  .use(rehypeHarden, {
    allowedLinkPrefixes: ["*"],
    allowedImagePrefixes: ["*"],
    allowedProtocols: ["http", "https"],
    allowDataImages: true,
  });

const tree = await processor.run(processor.parse(input));

const counts = { script: 0, iframe: 0, onerrorAttr: 0, jsHref: 0, katex: 0, table: 0, codeLang: 0, blankLink: 0 };
const walk = (node) => {
  if (!node || typeof node !== "object") return;
  if (node.type === "element") {
    if (node.tagName === "script") counts.script++;
    if (node.tagName === "iframe") counts.iframe++;
    if (node.tagName === "img" && node.properties && (node.properties.onError || node.properties.onerror)) counts.onerrorAttr++;
    if (node.tagName === "a" && typeof node.properties?.href === "string" && /^javascript:/i.test(node.properties.href)) counts.jsHref++;
    const cls = node.properties?.className;
    const clsArr = Array.isArray(cls) ? cls.map(String) : typeof cls === "string" ? [cls] : [];
    if (clsArr.includes("katex")) counts.katex++;
    if (node.tagName === "table") counts.table++;
    if (node.tagName === "code" && clsArr.some((c) => c.startsWith("language-"))) counts.codeLang++;
    if (node.tagName === "a" && node.properties?.target === "_blank") counts.blankLink++;
  }
  if (Array.isArray(node.children)) node.children.forEach(walk);
};
walk(tree);

const failures = [];
if (counts.script !== 0) failures.push(`<script> survived: ${counts.script}`);
if (counts.iframe !== 0) failures.push(`<iframe> survived: ${counts.iframe}`);
if (counts.onerrorAttr !== 0) failures.push("onerror attribute survived");
if (counts.jsHref !== 0) failures.push("javascript: href survived");
if (counts.katex < 2) failures.push(`katex did not render (count=${counts.katex})`);
if (counts.table < 1) failures.push("table lost");
if (counts.codeLang < 1) failures.push("code language class lost");

if (failures.length) {
  console.error("FAIL:");
  for (const f of failures) console.error(" - " + f);
  process.exit(1);
}
console.log("markdown pipeline OK:", JSON.stringify(counts));
