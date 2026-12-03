<script setup>
import { ref, computed, onMounted, onUnmounted } from "vue";
import axios from "axios";
import { VButton, VTag, VAlert, Toast } from "@halo-dev/components";

const API_BASE = "/apis/console.api.aitags.halo.run/v1alpha1";

const stats = ref({
  total: 0,
  missingCoverCount: 0,
  missingSummaryCount: 0,
  missingCategoryCount: 0,
  missingTagCount: 0,
});
const loading = ref(false);
const running = ref(false);
const describing = ref(false);
const progressData = ref({ running: false, total: 0, details: [] });
const categoryMap = ref({});

let pollTimer = null;

const visibleDetails = computed(() => progressData.value?.details || []);

function countPart(part, status) {
  return visibleDetails.value.filter(
    (d) => d[part] && d[part].status === status
  ).length;
}

function pendingCount(part) {
  return countPart(part, "pending") + countPart(part, "processing");
}

const PART_TEXT = {
  cover: { filled: "已补齐", skipped: "已有", failed: "失败", pending: "待处理", processing: "处理中" },
  summary: { filled: "已补齐", skipped: "已有", failed: "失败", pending: "待处理", processing: "处理中" },
  category: { assigned: "已归类", skipped: "已有", failed: "失败", pending: "待处理", processing: "处理中" },
  tag: { tagged: "已补", skipped: "已有", failed: "失败", pending: "待处理", processing: "处理中" },
};

function partType(status) {
  if (status === "filled" || status === "assigned" || status === "tagged") return "success";
  if (status === "failed") return "danger";
  if (status === "processing") return "warning";
  return "default";
}

function partText(part, status) {
  return (PART_TEXT[part] && PART_TEXT[part][status]) || status;
}

function failMsg(d) {
  const parts = [];
  if (d.cover.status === "failed" && d.cover.message) parts.push("封面：" + d.cover.message);
  if (d.summary.status === "failed" && d.summary.message) parts.push("简介：" + d.summary.message);
  if (d.category.status === "failed" && d.category.message) parts.push("分类：" + d.category.message);
  if (d.tag.status === "failed" && d.tag.message) parts.push("标签：" + d.tag.message);
  return parts.join("；");
}

async function loadStats() {
  loading.value = true;
  try {
    const { data } = await axios.get(`${API_BASE}/stats`);
    stats.value = data;
  } catch (e) {
    Toast.error("统计数据加载失败，请刷新页面重试");
  } finally {
    loading.value = false;
  }
}

async function loadCategoryMap() {
  try {
    const { data } = await axios.get(`${API_BASE}/importer/categories`);
    const map = {};
    (data.categories || []).forEach((c) => {
      map[c.name] = c.displayName;
    });
    categoryMap.value = map;
  } catch (e) {
    categoryMap.value = {};
  }
}

function stopPoll() {
  if (pollTimer) {
    clearInterval(pollTimer);
    pollTimer = null;
  }
}

function totalFail() {
  return countPart("cover", "failed") + countPart("summary", "failed")
    + countPart("category", "failed") + countPart("tag", "failed");
}

async function backfillAll() {
  if (running.value) return;
  running.value = true;
  progressData.value = { running: true, total: 0, details: [] };
  try {
    const { data } = await axios.post(`${API_BASE}/backfill/all/async`);
    if (data.started === false) {
      running.value = false;
      Toast.warning("已有补齐任务在运行，请稍候");
      return;
    }
    pollProgress();
    pollTimer = setInterval(pollProgress, 800);
  } catch (e) {
    running.value = false;
    Toast.error("批量补齐失败，请稍后重试");
  }
}

async function describeCategories() {
  if (describing.value) return;
  describing.value = true;
  try {
    const { data } = await axios.post(`${API_BASE}/categories/describe`);
    const filled = data.filled || 0;
    const skipped = data.skipped || 0;
    const failed = data.failed || 0;
    if (failed === 0) {
      Toast.success(`分类描述已更新：新生成 ${filled} 个，已有保留 ${skipped} 个`);
    } else {
      Toast.warning(`分类描述结束：生成 ${filled}，保留 ${skipped}，失败 ${failed}`);
    }
  } catch (e) {
    Toast.error("分类描述生成失败，请稍后重试");
  } finally {
    describing.value = false;
  }
}

async function pollProgress() {
  try {
    const { data } = await axios.get(`${API_BASE}/backfill/progress`);
    progressData.value = data;
    if (!data.running) {
      stopPoll();
      running.value = false;
      const fail = totalFail();
      if (fail === 0) {
        Toast.success("AI 补齐完成");
      } else {
        Toast.error(`补齐结束，失败 ${fail} 项，详见明细`);
      }
      loadStats();
    }
  } catch (e) {
    // 单次轮询失败保留当前状态，下一轮重试
  }
}

function categoryName(ref) {
  return categoryMap.value[ref] || ref || "默认分类";
}

onMounted(async () => {
  loadStats();
  loadCategoryMap();
  try {
    const { data } = await axios.get(`${API_BASE}/backfill/progress`);
    if (data.running) {
      running.value = true;
      progressData.value = data;
      pollTimer = setInterval(pollProgress, 800);
    }
  } catch (e) {
    // 忽略
  }
});

onUnmounted(stopPoll);
</script>

<template>
  <div class="aitags-panel">
    <p class="aitags-desc">
      一键为已发布文章补齐封面、简介、分类与标签；已有封面、手写简介和已有分类、标签不会被覆盖。
    </p>

    <div class="aitags-stats">
      <div class="aitags-stat">
        <span class="aitags-stat-num">{{ stats.total }}</span>
        <span class="aitags-stat-label">已发布文章</span>
      </div>
      <div class="aitags-stat">
        <span class="aitags-stat-num">{{ stats.missingCoverCount }}</span>
        <span class="aitags-stat-label">缺封面</span>
      </div>
      <div class="aitags-stat">
        <span class="aitags-stat-num">{{ stats.missingSummaryCount }}</span>
        <span class="aitags-stat-label">缺简介</span>
      </div>
      <div class="aitags-stat">
        <span class="aitags-stat-num">{{ stats.missingCategoryCount }}</span>
        <span class="aitags-stat-label">缺分类</span>
      </div>
      <div class="aitags-stat">
        <span class="aitags-stat-num">{{ stats.missingTagCount }}</span>
        <span class="aitags-stat-label">缺标签</span>
      </div>
    </div>

    <div class="aitags-actions">
      <VButton :loading="running" :disabled="running" @click="backfillAll">
        {{ running ? "正在补齐…" : "一键 AI 补齐" }}
      </VButton>
      <VButton :loading="describing" :disabled="describing || running" @click="describeCategories">
        {{ describing ? "正在生成分类描述…" : "AI 补全分类描述" }}
      </VButton>
    </div>
    <p v-if="running" class="aitags-running">正在逐篇生成封面、简介并校准分类、提炼标签，请稍候…</p>

    <div class="aitags-report">
      <VAlert v-if="visibleDetails.length" type="info" :description="`共 ${visibleDetails.length} 篇待处理：封面 ${countPart('cover','filled')} 补齐 / ${countPart('cover','failed')} 失败 / ${pendingCount('cover')} 进行中；简介 ${countPart('summary','filled')} 补齐 / ${countPart('summary','failed')} 失败 / ${pendingCount('summary')} 进行中；分类 ${countPart('category','assigned')} 已归类 / ${countPart('category','failed')} 失败 / ${pendingCount('category')} 进行中；标签 ${countPart('tag','tagged')} 已补 / ${countPart('tag','failed')} 失败 / ${pendingCount('tag')} 进行中`" />
      <template v-if="visibleDetails.length">
        <div class="aitags-table-head">
          <span>文章</span>
          <span>封面</span>
          <span>简介</span>
          <span>分类</span>
          <span>标签</span>
        </div>
        <ul class="aitags-report-list">
          <li v-for="(d, i) in visibleDetails" :key="i" class="aitags-row-all">
            <span class="aitags-title-wrap">
              <span class="aitags-report-title">{{ d.title }}</span>
              <span v-if="failMsg(d)" class="aitags-report-msg">{{ failMsg(d) }}</span>
            </span>
            <VTag class="aitags-tag" :type="partType(d.cover.status)">
              {{ partText("cover", d.cover.status) }}
            </VTag>
            <VTag class="aitags-tag" :type="partType(d.summary.status)">
              {{ partText("summary", d.summary.status) }}
            </VTag>
            <VTag class="aitags-tag" :type="partType(d.category.status)">
              {{ partText("category", d.category.status) }}
              <span v-if="d.category.category" class="aitags-tag-sub">{{ categoryName(d.category.category) }}</span>
            </VTag>
            <VTag class="aitags-tag" :type="partType(d.tag.status)">
              {{ partText("tag", d.tag.status) }}
              <span v-if="d.tag.tags && d.tag.tags.length" class="aitags-tag-sub">{{ d.tag.tags.length }} 个</span>
            </VTag>
          </li>
        </ul>
      </template>
      <p v-if="!running && !visibleDetails.length" class="aitags-empty">全部已补齐，没有待处理的文章</p>
    </div>
  </div>
</template>

<style scoped>
.aitags-panel {
  max-width: 720px;
  padding: 16px;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 16px;
}

.aitags-desc {
  margin: 0;
  max-width: 620px;
  line-height: 1.7;
  font-size: 14px;
  opacity: 0.75;
}

.aitags-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
}

.aitags-running {
  margin: 0;
  font-size: 13px;
  opacity: 0.75;
  animation: aitags-pulse 1.2s ease-in-out infinite;
}

@keyframes aitags-pulse {
  0%, 100% { opacity: 0.55; }
  50% { opacity: 1; }
}

.aitags-stats {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 12px;
  width: 100%;
  max-width: 720px;
}

.aitags-stat {
  width: 100%;
  padding: 12px 16px;
  border: 1px solid var(--h-border-color, #e5e7eb);
  border-radius: 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  box-sizing: border-box;
}

.aitags-stat-num {
  font-size: 22px;
  font-weight: 600;
  line-height: 1.2;
}

.aitags-stat-label {
  font-size: 13px;
  opacity: 0.6;
}

.aitags-report {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.aitags-table-head {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 88px 88px 104px 104px;
  gap: 10px;
  font-size: 12px;
  opacity: 0.6;
  padding: 0 2px;
}

.aitags-report-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-height: 360px;
  overflow-y: auto;
}

.aitags-row-all {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 88px 88px 104px 104px;
  align-items: center;
  gap: 10px;
  font-size: 13px;
}

.aitags-title-wrap {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.aitags-report-title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}

.aitags-tag {
  width: 100%;
  justify-content: center;
  box-sizing: border-box;
  line-height: 1.25;
}

.aitags-tag-sub {
  font-size: 11px;
  opacity: 0.6;
}

.aitags-report-msg {
  opacity: 0.55;
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.aitags-empty {
  margin: 0;
  font-size: 13px;
  opacity: 0.6;
}
</style>
