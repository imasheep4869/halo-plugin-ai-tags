import MarkdownIt from "markdown-it";

// 关闭内嵌原始 HTML 解析：笔记中的 HTML 标签按纯文本转义显示，避免不可信标签直达前台；
// 服务端落库前仍会再做一次白名单清洗（纵深防御）。
export const md = new MarkdownIt({
  html: false,
  xhtmlOut: true,
  breaks: true,
  linkify: true,
  typographer: true,
});

export function renderMarkdown(raw) {
  if (!raw) return "";
  return md.render(raw);
}
