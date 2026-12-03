import MarkdownIt from "markdown-it";

// 与主题自带 sync 脚本保持一致的渲染配置
export const md = new MarkdownIt({
  html: true,
  xhtmlOut: true,
  breaks: true,
  linkify: true,
  typographer: true,
});

export function renderMarkdown(raw) {
  if (!raw) return "";
  return md.render(raw);
}
