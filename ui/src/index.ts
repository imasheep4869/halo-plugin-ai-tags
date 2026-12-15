import { markRaw } from "vue";
import axios from "axios";
import { VDropdownItem, Toast } from "@halo-dev/components";
import { definePlugin } from "@halo-dev/ui-shared";
import BackfillPanel from "./BackfillPanel.vue";
import ImporterPanel from "./importer/ImporterPanel.vue";

const API_BASE = "/apis/console.api.aitags.halo.run/v1alpha1";

export default definePlugin({
  extensionPoints: {
    // 插件详情页：批量补齐面板选项卡
    "plugin:self:tabs:create": () => [
      {
        id: "aitags-backfill",
        label: "AI 补齐",
        component: markRaw(BackfillPanel),
        permissions: [],
      },
      {
        id: "aitags-importer",
        label: "Markdown 导入",
        component: markRaw(ImporterPanel),
        permissions: [],
      },
    ],
    // 文章列表每行操作菜单：单篇补齐封面与简介、标签
    "post:list-item:operation:create": () => [
      {
        priority: 22,
        component: markRaw(VDropdownItem),
        label: "AI 补齐封面/简介",
        permissions: [],
        action: async (post) => {
          const name = post.post.metadata.name;
          const title = post.post.spec.title || name;
          try {
            const { data } = await axios.post(`${API_BASE}/backfill/${name}`);
            if (!data.dispatched) {
              Toast.warning(`《${title}》已有封面和简介`);
              return;
            }
            Toast.success(`已派发《${title}》的封面与简介补齐任务`);
          } catch (e) {
            Toast.error("补齐失败，请稍后重试");
          }
        },
      },
      {
        priority: 21,
        component: markRaw(VDropdownItem),
        label: "AI 补齐标签",
        permissions: [],
        action: async (post) => {
          const name = post.post.metadata.name;
          const title = post.post.spec.title || name;
          try {
            const { data } = await axios.post(`${API_BASE}/backfill/tags/${name}`);
            if (data.status === "failed") {
              Toast.error(`《${title}》标签补齐失败：${data.message || "模型不可用"}`);
            } else if (data.status === "skipped") {
              Toast.warning(`《${title}》${data.message}`);
            } else {
              const tags = (data.tags || []).join("、");
              Toast.success(`《${title}》标签：${tags || "已补齐"}`);
            }
          } catch (e) {
            Toast.error("标签补齐失败，请稍后重试");
          }
        },
      },
    ],
  },
});
