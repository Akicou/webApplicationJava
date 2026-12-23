// Builds the documentation site from ../README.md (single source) -> docs/_site/index.html (+ CSS, fonts).
// Run: cd docs && npm ci && npm run build
import { readFileSync, writeFileSync, mkdirSync, copyFileSync, rmSync } from "node:fs";
import { execSync } from "node:child_process";
import { Marked } from "marked";
import hljs from "highlight.js/lib/core";
import java from "highlight.js/lib/languages/java";
import javascript from "highlight.js/lib/languages/javascript";
import xml from "highlight.js/lib/languages/xml";
import bash from "highlight.js/lib/languages/bash";
import json from "highlight.js/lib/languages/json";
import sql from "highlight.js/lib/languages/sql";

for (const [name, lang] of Object.entries({ java, javascript, xml, bash, json, sql })) hljs.registerLanguage(name, lang);
hljs.registerAliases(["html", "jinja"], { languageName: "xml" });
hljs.registerAliases(["js"], { languageName: "javascript" });
hljs.registerAliases(["sh", "shell", "powershell"], { languageName: "bash" });

const OUT = "_site";
const REPO = "https://github.com/Akicou/webApplicationJava";

const slug = (text) => text.toLowerCase().replace(/<[^>]+>/g, "").replace(/&[a-z]+;/g, "").replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "");
const escapeHtml = (s) => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
const toc = [];
const used = new Set();

const marked = new Marked({
  gfm: true,
  renderer: {
    heading({ tokens, depth }) {
      const html = this.parser.parseInline(tokens);
      let id = slug(html);
      while (used.has(id)) id += "-x";
      used.add(id);
      if (depth === 2 || depth === 3) toc.push({ depth, id, text: html.replace(/<[^>]+>/g, "") });
      if (depth === 1) return `<h1>${html}</h1>\n`;
      return `<h${depth} id="${id}"><a class="anchor" href="#${id}" aria-hidden="true">#</a>${html}</h${depth}>\n`;
    },
    code({ text, lang }) {
      const language = (lang || "").trim().split(/\s+/)[0];
      const body = language && hljs.getLanguage(language) ? hljs.highlight(text, { language }).value : escapeHtml(text);
      return `<div class="code"><pre><code>${body}</code></pre></div>\n`;
    },
  },
});

// README without its title and intro (the hero replaces them); repo-relative links point to GitHub
let md = readFileSync("../README.md", "utf8");
md = md.slice(md.indexOf("\n## "));
md = md.replace(/\]\((?!https?:|#)([^)]+)\)/g, (_, path) => `](${REPO}/blob/main/${path})`);
const hero = readFileSync("hero.md", "utf8");
const content = marked.parse(hero + "\n" + md).replaceAll("<table>", '<div class="table"><table>').replaceAll("</table>", "</table></div>");

// sidebar: h2 = chapter, h3 = section (shown under the current chapter)
let nav = "";
let open = false;
for (const item of toc) {
  if (item.depth === 2) {
    if (open) nav += "</ul></li>";
    nav += `<li class="chapter"><a href="#${item.id}">${item.text}</a><ul>`;
    open = true;
  } else nav += `<li><a href="#${item.id}">${item.text}</a></li>`;
}
if (open) nav += "</ul></li>";

const page = readFileSync("template.html", "utf8")
  .replaceAll("{{repo}}", REPO)
  .replaceAll("{{nav}}", nav)
  .replace("{{content}}", content)
  .replace("{{updated}}", lastChanged());

function lastChanged() { // date of the last commit touching the README, else today
  try { return execSync("git log -1 --format=%cs -- ../README.md", { encoding: "utf8" }).trim() || today(); } catch { return today(); }
}
function today() { return new Date().toISOString().slice(0, 10); }

rmSync(OUT, { recursive: true, force: true });
mkdirSync(`${OUT}/fonts`, { recursive: true });
writeFileSync(`${OUT}/index.html`, page);
copyFileSync("style.css", `${OUT}/style.css`);
const fonts = [
  ["inter", "inter-latin-400-normal"], ["inter", "inter-latin-500-normal"], ["inter", "inter-latin-600-normal"],
  ["source-serif-4", "source-serif-4-latin-400-normal"], ["source-serif-4", "source-serif-4-latin-500-normal"],
  ["source-serif-4", "source-serif-4-latin-400-italic"], ["jetbrains-mono", "jetbrains-mono-latin-400-normal"],
];
for (const [pkg, file] of fonts) copyFileSync(`node_modules/@fontsource/${pkg}/files/${file}.woff2`, `${OUT}/fonts/${file}.woff2`);
writeFileSync(`${OUT}/.nojekyll`, "");
console.log(`Built ${OUT}/index.html: ${toc.length} sections, ${Math.round(page.length / 1024)} KB`);
