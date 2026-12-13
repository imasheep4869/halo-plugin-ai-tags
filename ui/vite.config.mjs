import { fileURLToPath } from "node:url";
import path from "node:path";
import { viteConfig } from "@halo-dev/ui-plugin-bundler-kit/vite";

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export default viteConfig({
  manifestPath: path.resolve(__dirname, "../src/main/resources/plugin.yaml"),
  vite: {},
});
