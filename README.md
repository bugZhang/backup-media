# backup-media

按媒体创建时间整理并备份照片、视频，使用文件内容 SHA-256 避免相同内容重复备份。

- [内容去重与存量迁移操作文档](docs/content-dedup-migration.md)
- 正常备份显式使用 `--backup.media.mode=sync`；JAR 命令与 IntelliJ IDEA 运行配置见操作文档第 6 节，单次任务结束后程序自动退出。
- 环境在 Maven 打包时选择，例如 `mvn clean package -Pmac-local -DskipTests`；也支持 `-Pdev`、`-Pprod`，未指定时默认 `dev`。`java -jar` 自动加载包内配置，不能仅靠 `--spring.profiles.active` 切换上述环境。
- 迁移前先停止旧任务并备份数据库。新版本启动会由 Flyway 更新表结构，存量文件回填需单独运行 `backfill` 模式。
- `schema` 只更新表结构，`backfill` 建立存量内容索引，`sync` 增量备份，`verify` 完整校验；默认模式为 `sync`。
- 已确认路径缺失的历史记录只打印警告，保留原记录，不阻塞其他备份；存在但未回填的目标仍需先回填。
- 拍摄日期优先读取 EXIF、XMP 和 QuickTime 元数据；UTC 时间使用 `backup.media.archive-time-zone`，默认 `Asia/Shanghai`。旧备份不会自动重新分类。
