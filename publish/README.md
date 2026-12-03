# 发布到 OpenIDEA 插件市场

`registry/` 下是提交到 [l0ng-ai/openidea-plugins](https://github.com/l0ng-ai/openidea-plugins) 的两个文件，PR 时按原路径放入该仓库：

- `publishers/nccstudio.toml`：发布者（第一次才需要），公钥对应本地 `.keys/nccstudio-market.key`（不要提交私钥）。
- `plugins/nccstudio.yonbuilder-premium.toml`：插件；发新版本时追加一个 `[[versions]]`。

新版本流程：`./build.sh pack .keys/nccstudio-market.key` → 把 `dist/*.oiplugin` 上传到本仓库的 GitHub Release（tag 为 `<版本>`，如 `0.8.0`，不带 v） → `shasum -a 256` → 在插件文件里追加版本并提 PR。
