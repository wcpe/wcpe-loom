- **发布点**：`wcpe-v1.17.26`
- **补丁**：本版新增 7 个
- **完整对比**：https://github.com/wcpe/wcpe-loom/compare/wcpe-v1.17.25...wcpe-v1.17.26

## 新增补丁

### 新增功能

- **forge**: 复用补丁链产物并单独修复客户端资源包（`forge-reuse-patched-chain`）

### 缺陷修复

- **forge**: pre-patch 身份键改为路径无关的内容指纹（`forge-prepatch-path-independent-key`）
- **mods**: 重映射源码前重检共享缓存（`mod-sources-recheck-before-remap`）
- **mods**: 隔离不同重映射配置的缓存产物（`mod-cache-remap-context`）

### 重构

- **zip**: 流式复制归档条目并保留压缩方式（`zip-stream-stored-entries`）
- **ide**: 合并依赖源码查询并分阶段记录同步耗时（`ide-reuse-source-resolution`）
- **forge**: 统一诊断开关命名并清理环境相关示例（`neutral-loom-diagnostics`）
