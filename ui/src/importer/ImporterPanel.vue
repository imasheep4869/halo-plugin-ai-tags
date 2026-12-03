<script setup>
import { ref, computed, onMounted } from "vue";
import axios from "axios";
import { VButton, VTag, VAlert, VEmpty, VLoading, Toast } from "@halo-dev/components";
import { renderMarkdown } from "./markdown";

const API_BASE = "/apis/console.api.aitags.halo.run/v1alpha1";

const source = ref("local"); // local | dir | remote
const items = ref([]);
const checked = ref({});
const scanning = ref(false);
const importing = ref(false);
const report = ref(null);
const scannedIgnored = ref(0);

const publish = ref(true);
const updateExisting = ref(false);
const autoCategorize = ref(true);
const defaultCategory = ref("");
const existingCategories = ref([]);

const dirPath = ref("");
const remoteType = ref("url");
const remoteUrl = ref("");

const fileInput = ref(null);

const sourceTabs = [
  { key: "local", label: "本地电脑文件" },
  { key: "dir", label: "服务器目录" },
  { key: "remote", label: "远程链接" },
];

const remoteTypes = [
  { value: "url", label: "单篇 Markdown 链接" },
  { value: "rss", label: "RSS / Atom 订阅" },
  { value: "git", label: "GitHub 仓库目录" },
  { value: "webdav", label: "WebDAV（待支持）" },
];

function itemKey(item, i) {
  return item.origin || item.slug || item.title || String(i);
}

function setItems(list) {
  items.value = list || [];
  const c = {};
  items.value.forEach((it, i) => {
    c[itemKey(it, i)] = !it.error;
  });
  checked.value = c;
}

const MD_RE = /\.(md|markdown)$/i;

// 标题关键词大类规则（标题 + 目录结合归类；仅用于勾选分组，不写入文章分类）
const KEYWORD_GROUPS = [
  { name: "剧本创作", words: ["剧本", "大纲", "角色", "文案", "分幕", "章节", "第一章", "第二章", "第三章", "第四章", "第五章", "背景", "第一集", "第二集", "第一版", "蘑菇森林", "惬意小屋", "台词", "独白", "视频制作", "提示词"] },
  { name: "求职面试", words: ["面试", "简历", "自我介绍", "就业", "一面", "二面", "复盘", "考核", "招聘", "岗位", "课表", "实习"] },
  { name: "安全技术", words: ["漏洞", "安全", "渗透", "反序列化", "中间件", "webshell", "提权", "免杀", "木马", "病毒", "攻防", "靶场", "src", "ctf", "漏洞报告"] },
  { name: "工具命令", words: ["nmap", "sqlmap", "fscan", "gcc", "vi编辑器", "miniconda", "linux", "http", "springboot", "python", "安装", "服务", "命令", "gui", "scan", "curl", "mysql", "django"] },
];

const DRAFT_RE = /^(未命名|无题|无标题|未\d*|draft|untitled)\s*\d*$/i;

function rootDir(origin) {
  if (!origin) return "";
  const idx = origin.indexOf("/");
  return idx > 0 ? origin.slice(0, idx) : "";
}

function normalizeText(t) {
  return (t || "").trim().toLowerCase().replace(/[\s_\-—–（）()【】\[\]：:，,。.、·]+/g, "");
}

function resolveGroup(item) {
  const title = (item.title || "").trim();
  const dir = rootDir(item.origin);
  const norm = normalizeText(title + " " + dir);
  if (!title || DRAFT_RE.test(title)) {
    return { key: "draft", name: "未命名 / 草稿" };
  }
  for (const g of KEYWORD_GROUPS) {
    if (g.words.some((w) => norm.includes(normalizeText(w)))) {
      return { key: "kw:" + g.name, name: g.name };
    }
  }
  if (dir) {
    return { key: "dir:" + dir, name: dir };
  }
  if (normalizeText(title)) {
    return { key: "title:" + normalizeText(title).slice(0, 12), name: title };
  }
  return { key: "other", name: "其他" };
}

async function readLocalFiles(fileArr) {
  const files = [];
  let ignored = 0;
  for (const f of fileArr) {
    if (!MD_RE.test(f.name)) {
      ignored++;
      continue;
    }
    try {
      const content = await f.text();
      files.push({ name: f.name, path: f.webkitRelativePath || f.name, content });
    } catch (err) {
      files.push({ name: f.name, path: f.webkitRelativePath || f.name, content: "", error: "文件读取失败" });
    }
  }
  if (!files.length) {
    scannedIgnored.value = 0;
    Toast.error("所选文件夹内未找到 Markdown（.md）笔记");
    return;
  }
  scanning.value = true;
  report.value = null;
  try {
    const { data } = await axios.post(`${API_BASE}/importer/preview-local`, { files });
    setItems(data.items);
    scannedIgnored.value = ignored;
    if (ignored > 0) Toast.warning(`已忽略 ${ignored} 个非 Markdown 文件`);
  } catch (e) {
    Toast.error("本地文件解析失败");
  } finally {
    scanning.value = false;
  }
}

function onPickFiles() {
  const el = fileInput.value || document.querySelector(".importer-file-input");
  if (el) {
    el.click();
  }
}

function onFilesChange(e) {
  // 先把 File 提取为普通数组，避免随后清空 input 释放活的 FileList 导致后续文件读不到
  const input = e.target;
  const fl = input && input.files ? input.files : null;
  const list = [];
  if (fl) {
    for (let k = 0; k < fl.length; k++) {
      list.push(fl[k]);
    }
  }
  if (list.length) readLocalFiles(list);
  input.value = "";
}

async function scanDir() {
  if (!dirPath.value.trim()) {
    Toast.error("请填写服务器目录路径");
    return;
  }
  scanning.value = true;
  report.value = null;
  try {
    const { data } = await axios.post(`${API_BASE}/importer/scan-dir`, { dir: dirPath.value.trim() });
    scannedIgnored.value = 0;
    setItems(data.items);
  } catch (e) {
    Toast.error("目录扫描失败");
  } finally {
    scanning.value = false;
  }
}

async function scanRemote() {
  if (!remoteUrl.value.trim()) {
    Toast.error("请填写远程链接");
    return;
  }
  scanning.value = true;
  report.value = null;
  try {
    const { data } = await axios.post(`${API_BASE}/importer/scan-remote`, {
      type: remoteType.value,
      url: remoteUrl.value.trim(),
    });
    setItems(data.items);
    scannedIgnored.value = 0;
  } catch (e) {
    Toast.error("远程扫描失败");
  } finally {
    scanning.value = false;
  }
}

const checkedItems = computed(() =>
  items.value.filter((it, i) => checked.value[itemKey(it, i)])
);

const allChecked = computed(
  () => items.value.length > 0 && checkedItems.value.length === items.value.length
);

function toggleAll(e) {
  const v = e.target.checked;
  items.value.forEach((it, i) => {
    checked.value[itemKey(it, i)] = v;
  });
}

// 分组视图：标题关键词 + 目录结合，仅用于勾选分组
const collapsed = ref({});

const groups = computed(() => {
  const map = new Map();
  items.value.forEach((it, i) => {
    const g = resolveGroup(it);
    let group = map.get(g.key);
    if (!group) {
      group = { key: g.key, name: g.name, entries: [] };
      map.set(g.key, group);
    }
    group.entries.push({ item: it, index: i, key: itemKey(it, i) });
  });
  return [...map.values()].sort((a, b) => b.entries.length - a.entries.length);
});

function groupEntries(g) {
  return g.entries.filter((en) => !en.item.error);
}

function groupCheckedCount(g) {
  return g.entries.filter((en) => checked.value[en.key]).length;
}

function groupAllChecked(g) {
  const ok = groupEntries(g);
  return ok.length > 0 && ok.every((en) => checked.value[en.key]);
}

function toggleGroup(g, e) {
  const v = e.target.checked;
  groupEntries(g).forEach((en) => {
    checked.value[en.key] = v;
  });
}

function toggleCollapse(key) {
  collapsed.value[key] = !collapsed.value[key];
}

async function loadCategories() {
  try {
    const { data } = await axios.get(`${API_BASE}/importer/categories`);
    existingCategories.value = data.categories || [];
  } catch (e) {
    existingCategories.value = [];
  }
}

onMounted(loadCategories);

async function doImport() {
  if (!checkedItems.value.length) {
    Toast.error("请先勾选要导入的笔记");
    return;
  }
  importing.value = true;
  report.value = null;
  const payload = checkedItems.value.map((it) => ({
    title: it.title,
    slug: it.slug,
    raw: it.raw,
    content: renderMarkdown(it.raw),
    cover: it.cover,
    excerpt: it.excerpt,
    categories: it.categories,
    tags: it.tags,
    publish: publish.value,
    origin: it.origin,
    source: it.source,
  }));
  try {
    const { data } = await axios.post(`${API_BASE}/importer/import`, {
      items: payload,
      publish: publish.value,
      updateExisting: updateExisting.value,
      autoCategorize: autoCategorize.value,
      defaultCategory: defaultCategory.value.trim(),
    });
    report.value = data;
    if (data.failed === 0) {
      Toast.success(`导入完成：新建 ${data.created}，更新 ${data.updated}`);
    } else {
      Toast.error(`导入结束：新建 ${data.created}，更新 ${data.updated}，失败 ${data.failed}`);
    }
  } catch (e) {
    Toast.error("导入失败，请稍后重试");
  } finally {
    importing.value = false;
  }
}

const statusText = {
  created: "新建",
  updated: "更新",
  skipped: "跳过",
  failed: "失败",
};
</script>

<template>
  <div class="importer-panel">
    <p class="importer-desc">
      从本地电脑、服务器目录或远程链接扫描 Markdown 笔记，勾选后批量导入为文章；
      分类、标签不存在时自动创建。导入前可先存为草稿，确认无误再发布。
    </p>

    <div class="importer-tabs">
      <button
        v-for="tab in sourceTabs"
        :key="tab.key"
        type="button"
        class="importer-tab"
        :class="{ active: source === tab.key }"
        @click="source = tab.key"
      >
        {{ tab.label }}
      </button>
    </div>

    <!-- 本地电脑文件 -->
    <div v-if="source === 'local'" class="importer-action">
      <input
        ref="fileInput"
        type="file"
        multiple
        webkitdirectory
        directory
        mozdirectory
        class="importer-file-input"
        @change="onFilesChange"
      />
      <VButton :loading="scanning" @click="onPickFiles">选择 Markdown 文件夹</VButton>
      <span class="importer-hint">选择整个文件夹，自动递归扫描其中的 .md 笔记，仅在浏览器读取后提交解析。</span>
    </div>

    <!-- 服务器目录 -->
    <div v-else-if="source === 'dir'" class="importer-action">
      <input
        v-model="dirPath"
        type="text"
        class="importer-input"
        placeholder="服务器上的笔记目录绝对路径，如 /opt/notes/obsidian-vault"
      />
      <VButton :loading="scanning" @click="scanDir">扫描目录</VButton>
    </div>

    <!-- 远程链接 -->
    <div v-else class="importer-action importer-action-remote">
      <select v-model="remoteType" class="importer-select">
        <option v-for="t in remoteTypes" :key="t.value" :value="t.value">{{ t.label }}</option>
      </select>
      <input
        v-model="remoteUrl"
        type="text"
        class="importer-input"
        placeholder="链接地址：.md 直链 / 订阅源 / 仓库地址"
      />
      <VButton :loading="scanning" @click="scanRemote">扫描远程</VButton>
    </div>

    <div v-if="scanning" class="importer-loading">
      <VLoading /> 正在扫描…
    </div>

    <!-- 清单 -->
    <div v-if="items.length" class="importer-list">
      <div class="importer-list-head">
        <label class="importer-check-all">
          <input type="checkbox" :checked="allChecked" @change="toggleAll" />
          全选（{{ checkedItems.length }} / {{ items.length }}）
        </label>
        <span v-if="scannedIgnored > 0" class="importer-list-meta">已忽略 {{ scannedIgnored }} 个非 Markdown 文件</span>
      </div>

      <div v-for="g in groups" :key="g.key" class="importer-group">
        <div class="importer-group-head">
          <button
            type="button"
            class="importer-group-collapse"
            :aria-label="collapsed[g.key] ? '展开' : '折叠'"
            @click="toggleCollapse(g.key)"
          >
            {{ collapsed[g.key] ? "▸" : "▾" }}
          </button>
          <label class="importer-check-all importer-group-label">
            <input
              type="checkbox"
              :checked="groupAllChecked(g)"
              :disabled="!groupEntries(g).length"
              @change="toggleGroup(g, $event)"
            />
            {{ g.name }}
          </label>
          <span class="importer-group-count">{{ groupCheckedCount(g) }} / {{ g.entries.length }}</span>
        </div>

        <div v-show="!collapsed[g.key]" class="importer-group-body">
          <div v-for="en in g.entries" :key="en.key" class="importer-item" :class="{ error: en.item.error }">
            <input
              type="checkbox"
              class="importer-item-check"
              :checked="!!checked[en.key]"
              :disabled="!!en.item.error"
              @change="(e) => (checked[en.key] = e.target.checked)"
            />
            <div class="importer-item-main">
              <div class="importer-item-title">
                {{ en.item.title || "（无标题）" }}
                <VTag v-if="en.item.cover" size="small">有封面</VTag>
              </div>
              <div class="importer-item-meta">
                <span v-if="en.item.categories && en.item.categories.length">分类：{{ en.item.categories.join("、") }}</span>
                <span v-if="en.item.tags && en.item.tags.length">标签：{{ en.item.tags.join("、") }}</span>
                <span class="importer-item-origin">{{ en.item.origin }}</span>
              </div>
              <div v-if="en.item.excerpt" class="importer-item-excerpt">{{ en.item.excerpt }}</div>
              <div v-if="en.item.error" class="importer-item-error">{{ en.item.error }}</div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <VEmpty v-else-if="!scanning" description="尚未扫描到笔记，选择上方来源开始" />

    <!-- 导入选项 -->
    <div v-if="items.length" class="importer-options">
      <label class="importer-option">
        <input v-model="publish" type="checkbox" />
        导入后直接发布
      </label>
      <label class="importer-option">
        <input v-model="updateExisting" type="checkbox" />
        已存在同链接别名时覆盖更新
      </label>
      <label class="importer-option">
        <input v-model="autoCategorize" type="checkbox" />
        按标题/目录自动归入现有分类
      </label>
      <input
        v-model="defaultCategory"
        type="text"
        list="category-list"
        class="importer-input importer-option-input"
        placeholder="默认分类（可选，未匹配归类的归入此分类）"
      />
      <datalist id="category-list">
        <option v-for="c in existingCategories" :key="c.name" :value="c.displayName" />
      </datalist>
    </div>

    <div v-if="items.length" class="importer-footer">
      <VButton :loading="importing" :disabled="!checkedItems.length" @click="doImport">
        导入勾选的 {{ checkedItems.length }} 篇
      </VButton>
    </div>

    <!-- 报告 -->
    <div v-if="report" class="importer-report">
      <VAlert type="info">
        共 {{ report.total }} 篇：新建 {{ report.created }}，更新 {{ report.updated }}，
        跳过 {{ report.skipped }}，失败 {{ report.failed }}
      </VAlert>
      <ul v-if="report.details && report.details.length" class="importer-report-list">
        <li v-for="(d, i) in report.details" :key="i">
          <span class="importer-report-status" :class="d.status">{{ statusText[d.status] || d.status }}</span>
          <span>{{ d.title }}</span>
          <span v-if="d.message" class="importer-report-msg">{{ d.message }}</span>
        </li>
      </ul>
    </div>
  </div>
</template>

<style scoped>
.importer-panel {
  max-width: 820px;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.importer-desc {
  margin: 0;
  line-height: 1.7;
  font-size: 14px;
  opacity: 0.75;
}

.importer-tabs {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.importer-tab {
  border: 1px solid var(--h-border-color, #e5e7eb);
  background: transparent;
  border-radius: 10px;
  padding: 7px 14px;
  font-size: 14px;
  cursor: pointer;
  color: inherit;
}

.importer-tab.active {
  background: var(--h-primary-color, #6969f1);
  border-color: var(--h-primary-color, #6969f1);
  color: #fff;
}

.importer-action {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.importer-action-remote {
  gap: 8px;
}

.importer-hint {
  font-size: 13px;
  opacity: 0.6;
}

.importer-file-input {
  display: none;
}

.importer-input,
.importer-select {
  padding: 8px 12px;
  border: 1px solid var(--h-border-color, #e5e7eb);
  border-radius: 10px;
  font-size: 14px;
  background: transparent;
  color: inherit;
}

.importer-input {
  flex: 1;
  min-width: 220px;
}

.importer-loading {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  opacity: 0.7;
}

.importer-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.importer-list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
  opacity: 0.7;
}

.importer-list-meta {
  font-size: 12px;
  opacity: 0.8;
}

.importer-group {
  display: flex;
  flex-direction: column;
  gap: 8px;
  border: 1px solid var(--h-border-color, #e5e7eb);
  border-radius: 12px;
  padding: 10px 12px;
}

.importer-group-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.importer-group-collapse {
  border: none;
  background: transparent;
  cursor: pointer;
  font-size: 13px;
  width: 20px;
  padding: 2px 0;
  color: inherit;
  opacity: 0.7;
}

.importer-group-label {
  font-weight: 600;
  font-size: 14px;
  flex: 1;
}

.importer-group-count {
  font-size: 12px;
  opacity: 0.6;
}

.importer-group-body {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-left: 12px;
}

.importer-check-all,
.importer-option {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  cursor: pointer;
}

.importer-item {
  display: flex;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--h-border-color, #e5e7eb);
  border-radius: 12px;
  align-items: flex-start;
}

.importer-item.error {
  border-color: rgba(220, 38, 38, 0.4);
}

.importer-item-check {
  margin-top: 4px;
}

.importer-item-main {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.importer-item-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-weight: 600;
  font-size: 15px;
}

.importer-item-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  font-size: 13px;
  opacity: 0.7;
}

.importer-item-origin {
  opacity: 0.6;
  word-break: break-all;
}

.importer-item-excerpt {
  font-size: 13px;
  opacity: 0.65;
  line-height: 1.6;
}

.importer-item-error {
  font-size: 13px;
  color: #dc2626;
}

.importer-options {
  display: flex;
  align-items: center;
  gap: 18px;
  flex-wrap: wrap;
}

.importer-option-input {
  min-width: 240px;
}

.importer-footer {
  display: flex;
  justify-content: flex-end;
}

.importer-report {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.importer-report-list {
  margin: 0;
  padding-left: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 13px;
}

.importer-report-list li {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}

.importer-report-status {
  font-weight: 600;
}

.importer-report-status.failed {
  color: #dc2626;
}

.importer-report-status.created {
  color: #16a34a;
}

.importer-report-status.updated {
  color: #2563eb;
}

.importer-report-msg {
  opacity: 0.6;
}
</style>
