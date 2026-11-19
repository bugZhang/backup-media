# 内容去重与存量迁移

## 行为和数据结构

去重以文件的完整字节内容为准，改名或更换来源目录不影响识别。重新压缩、转码或修改 EXIF 会改变内容，不视为同一文件。大小以字节记录，macOS 和 Windows 对相同文件的结果一致。

| 数据 | 新版本用途 |
|---|---|
| `media` | 继续保存每个来源及原目标路径、状态，增加可空的 `content_id` |
| `media_content` | 每种内容一条记录，保存唯一的 `content_sha256`、`file_size`、有效备份路径 |
| `source_dir_md5` | 保留现有路径识别用途，不是文件内容哈希 |
| `media.source_file_size` / `source_last_modified` | 成功校验过的源文件字节数、修改时间（毫秒），用于日常增量判断 |

内容表只登记已完成、已校验的备份。多个来源记录可关联同一内容记录。存量回填保留每条 `media.target_file_path`，不移动、覆盖或删除历史文件；发现相同内容也不会自动清理多余副本。

同一数据库代表一个逻辑备份库，内容去重覆盖该库中已登记且可读取的备份，不限定为当前配置的目标目录。向第二块磁盘建立独立、完整的备份时，应使用独立数据库，避免复用第一块磁盘上的副本。

新备份采用流式 SHA-256，内存不随文件大小增长。新文件通常先计算哈希、再校验复制内容，源文件读取两遍。日常 `sync` 对已成功关联、源大小和修改时间未变、内容索引目标存在且大小正确的文件，只检查属性，不读取内容，也不重新解析日期。无缓存或属性变化时才计算完整哈希；若仍关联同一内容，则只更新缓存，保留历史目标路径和状态。回填不初始化源缓存，因为当前源文件可能已经不同；旧记录首次 `sync` 仍需完整读取源文件及候选备份以建立可信缓存。

属性缓存不能发现大小和时间戳都未变的源内容修改，也不能发现大小未变的备份损坏。需要完整核验时运行只读 `verify`；它会读取全部内容索引指向的备份（含已不被来源引用的旧内容）及所有已关联成功记录的来源。历史重复副本若不是内容索引的保留路径，不包含在这项校验中。`sync --backup.media.force-hash=true` 可绕过缓存重新识别来源并修复可从来源恢复的备份。全量读取的耗时取决于总字节量，应按实际库大小安排频率。

媒体处理串行执行以限制 I/O 并避免线程重复复制。同一数据库的命令通过 MySQL 命名锁互斥，旧版本及直接修改数据库的程序不受该锁保护，必须自行停止。临时文件按普通新建文件方式创建，权限遵从系统 umask、目录 ACL，不强制设置为 `0600` 或 `0644`。

持锁连接每 30 秒检查一次锁归属，并把该连接的空闲超时设为 120 秒。失锁或心跳失败会中断任务；正在进行的文件 I/O 可能需要完成后才能退出，任务不会把这次运行报告为成功。发生断连时停止其他任务并核对日志后重跑，不要把命名锁视为网络故障期间的文件系统事务。中断备份时会等待已提交的工作线程退出，再释放任务锁。

同名不同内容的目标采用包含完整哈希的确定性后缀。若复制已完成但数据库登记失败，下次运行会校验并复用该目标，避免随机命名造成重复复制；异常退出遗留的隐藏 `.backup-*.part` 不会被当作有效备份，可在确认没有任务运行后单独核对清理。

源文件读取前后会检查大小、修改时间和文件标识，但这不等于文件系统快照。迁移期间应停止照片同步、编辑和其他会修改备份目录的程序。

## 1. 准备

1. 停止所有旧版备份任务、定时任务及可能写入备份目录的程序。
2. 备份数据库，至少包含 `media` 与 Flyway 历史表；保留原程序包和配置。按现有方式保护媒体目录。
3. 确认备份盘已经挂载，数据库中 `target_file_path` 在当前机器能读取。Windows 的盘符路径不能直接在 macOS 使用，反之亦然。优先在原平台、原挂载路径执行回填；本次不提供路径自动转换。
4. 留出完整扫描所有已登记备份文件的时间。耗时主要取决于总字节量与磁盘速度，不是记录条数。回填单路读取文件，每批只限制数据库记录数，不限制单个文件大小。
5. 检查数据库的 Flyway 历史。不要修改已经执行的迁移文件，不要通过关闭 Flyway 或擅自 baseline 来绕过版本错误。

可先执行这些只读 SQL，记录迁移前基线：

```sql
SELECT status, COUNT(*) AS records FROM media GROUP BY status ORDER BY status;
SELECT COUNT(*) AS eligible_records FROM media WHERE status IN (1, 2);
SELECT COUNT(*) AS empty_targets
FROM media WHERE status IN (1, 2) AND (target_file_path IS NULL OR target_file_path = '');
SELECT COUNT(DISTINCT target_file_path) AS registered_target_paths
FROM media WHERE status IN (1, 2);
SHOW TABLES LIKE 'flyway_schema_history';
```

状态 `1` 是复制成功，状态 `2` 是日期解析失败但文件已经复制到未分类目录，两类都参与回填。复制失败、未知等状态不会被当作有效备份。

## 2. 构建与配置

使用 JDK 8 和 Maven。当前项目通过 **Maven profile 在打包时选择环境**，不是在 `java -jar` 时切换。请先按实际数据库和目录配置选择：

| Maven profile | 打包参数 | 配置来源 |
|---|---|---|
| `dev` | `-Pdev`，不指定时默认启用 | `src/main/resources/profiles/dev/` |
| `mac-local` | `-Pmac-local` | `src/main/resources/profiles/mac-local/` |
| `prod` | `-Pprod` | `src/main/resources/profiles/prod/` |

所选目录中的 `application.yml`、`logback-spring.xml` 会复制到 JAR 的类路径根目录，运行时自动加载。profile 名称不会根据操作系统自动选择。默认执行 `mvn package` 带入的是 `dev` 配置。

例如选择 Mac 本地环境，在项目根目录构建：

```sh
mvn clean package -Pmac-local -DskipTests
```

其他环境将 `-Pmac-local` 替换为 `-Pdev` 或 `-Pprod`。切换环境时使用 `clean` 清除上一次打包的资源。以下各模式的 `java -jar` 命令复用这个已选好环境的 JAR，不需要额外指定 Spring profile。

三种参数的作用不同：

| 参数 | 使用阶段 | 当前项目中的作用 |
|---|---|---|
| `-Pmac-local` / `-Pdev` / `-Pprod` | `mvn` 构建时 | 选择打入 JAR 的环境配置 |
| `--spring.profiles.active=...` | `java -jar` 运行时 | Spring 运行时 profile，不能据此切换 Maven 打包目录；当前环境文件不是 `application-{profile}.yml` 的命名方式 |
| `--spring.config.additional-location=...` | `java -jar` 运行时 | 加载外置配置，覆盖包内对应配置项，未提供的项仍沿用包内值 |

产物是 `target/media-0.0.1-SNAPSHOT.jar`。项目现有部分 `@SpringBootTest` 测试会连接配置中的数据库并执行真实备份，不能直接对实际配置运行无筛选的 `mvn test`。开发验证应选择本次新增的隔离测试。

不连接数据库的回归测试：

```sh
mvn -Dtest=FileFingerprintHelperTest,ContentBackfillJobTest,SyncContentDedupTest,BackupTaskLockTest,SyncJobTest,ContentVerifyJobTest,MediaCaptureTimeTest,MediaMetadataDateReaderTest test
```

`ContentPersistenceTest` 仅供独立的临时 MySQL 使用，显式启用后会清空测试库数据。它要求 localhost、数据库名 `backup_media_test`，不能指向实际备份数据库。开发验证命令示例，端口应替换为临时容器映射的端口：

```sh
mvn -Dtest=ContentPersistenceTest -Dbackup.test.mysql=true \
  '-Dbackup.test.jdbc-url=jdbc:mysql://127.0.0.1:32768/backup_media_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC' test
```

使用外置配置，不在命令行放数据库密码。创建独立的 `backup-migration.yml`，填入实际 JDBC 地址和路径，用户名、密码由当前进程环境变量提供。文件权限按本机要求限制，配置不要提交到代码库。

```yaml
spring:
  datasource:
    url: jdbc:mysql://127.0.0.1:3306/backup_media?useSSL=false&serverTimezone=UTC
    username: ${BACKUP_DB_USER}
    password: ${BACKUP_DB_PASSWORD}
  jpa:
    hibernate:
      ddl-auto: none
backup:
  media:
    source-path: '/path/to/source'
    target-path: '/path/to/backup'
    uncategorized-path: '/path/to/uncategorized'
    archive-time-zone: Asia/Shanghai
```

Windows 路径使用 YAML 单引号，如 `'D:\photos'`。JDBC 地址、参数沿用已验证的环境配置，示例不是生产连接配置。以下命令中的配置路径需要替换为自己的绝对路径，程序会把它叠加到包内配置之上；检查它确实覆盖了实际数据库连接，避免误连打包时的环境。

| 参数 | 默认值 | 用途 |
|---|---|---|
| `backup.media.mode` | `sync` | `schema`、`backfill`、`sync`、`verify` |
| `backup.media.force-hash` | `false` | `sync` 绕过源属性缓存，重新计算哈希；可能执行备份修复 |
| `backup.media.archive-time-zone` | `Asia/Shanghai` | UTC 元数据、文件名 Unix 时间戳及显式修改时间回退所用时区 |
| `backup.media.backfill-after-id` | `0` | 只处理主键大于此值且尚未关联内容的记录 |
| `backup.media.backfill-batch-size` | `100` | 每批记录数，范围 `1` 到 `1000` |

## 3. 只更新表结构

**新版本任何模式启动时，Spring Boot 都会先运行 Flyway。** 不要为了查看参数而直接启动新包；没有指定模式时会继续执行正常备份。`schema` 模式只运行应用初始化与表结构迁移，不扫描或复制媒体文件。

macOS / zsh：

```sh
java -jar target/media-0.0.1-SNAPSHOT.jar \
  --backup.media.mode=schema
```

Windows / PowerShell：

```powershell
java -jar .\target\media-0.0.1-SNAPSHOT.jar `
  --backup.media.mode=schema
if ($LASTEXITCODE -ne 0) { throw 'Schema migration failed' }
```

确认退出码为 `0`，然后检查：

```sql
SHOW CREATE TABLE media;
SHOW CREATE TABLE media_content;
SELECT version, description, success
FROM flyway_schema_history ORDER BY installed_rank;
```

应新增 `media.content_id` 及其索引、可空的 `source_file_size` / `source_last_modified`，`media_content` 应具有 SHA-256 唯一索引和文件大小索引。已有记录的新字段保持 `NULL`。MySQL DDL 不保证整组操作可回滚；如果 Flyway 失败，应先检查实际表结构与错误，再恢复或修复，不能盲目重复执行 SQL 或随意 `repair`。

本次新增迁移文件为 `V20261119120000__add_media_content.sql` 和 `V20261119123000__add_source_file_cache.sql`，应在 Flyway 历史表中看到对应成功记录。已执行过内容表迁移的环境只会追加缓存字段迁移，不需删除表或重做内容回填。

## 4. 回填存量内容

macOS / zsh：

```sh
java -jar target/media-0.0.1-SNAPSHOT.jar \
  --backup.media.mode=backfill \
  --backup.media.backfill-batch-size=100
```

Windows / PowerShell：

```powershell
java -jar .\target\media-0.0.1-SNAPSHOT.jar `
  '--spring.config.additional-location=file:C:/backup-config/backup-migration.yml' `
  --backup.media.mode=backfill `
  --backup.media.backfill-batch-size=100
if ($LASTEXITCODE -ne 0) { throw 'Backfill incomplete; inspect errors and rerun' }
```

回填按 `id` 游标处理未关联且状态为 `1`、`2` 的记录。每条成功后提交数据库，进程中断不影响已经提交的记录。确认路径缺失的文件只记录警告并累计 `missing`，不新增状态、不改原记录、不计入 `failed`，继续处理。其他读取错误、权限问题、内容变化或数据库异常仍计为失败。结束日志提供 `linked`、`missing`、`failed`、`lastId`、`totalPending`；有失败则退出码非 `0`，只有缺失项时可退出 `0`，但这不代表全部文件已成功迁移。

系统返回路径缺失不能证明磁盘已挂载：未挂载也可能表现为缺失。开始前务必自行确认磁盘、共享目录和盘符，不能依据缺失日志自动认定文件已丢失。

**中断或修复错误后，直接重跑同一命令，默认从 `0` 开始。** 已关联记录会跳过，不需要手工保存游标。不要把最后一个 `lastId` 当成成功检查点，否则可能跳过前面失败的记录。`backfill-after-id` 仅供明确知道较小 ID 已处理完成的分段操作使用，最终仍要从 `0` 重跑并检查全部待处理数量。

同一路径对应多条记录可能被重复读取；本次优先校验实际文件，不使用跨记录的长期哈希缓存。缺失记录暂时只保留日志和原始数据库记录，可后续恢复文件再重跑，不需要手工标记完成，也不会阻塞其他正常备份。

## 5. 验收

确认命令退出码为 `0`，并执行：

```sql
-- 理想为 0；若非 0，必须逐项对照完整回填日志确认仅剩 missing。
SELECT COUNT(*) AS pending
FROM media WHERE status IN (1, 2) AND content_id IS NULL;

SELECT id, source_dir_path, target_file_path
FROM media WHERE status IN (1, 2) AND content_id IS NULL ORDER BY id;

-- 应为 0。
SELECT COUNT(*) AS broken_links
FROM media m LEFT JOIN media_content c ON c.id = m.content_id
WHERE m.content_id IS NOT NULL AND c.id IS NULL;

-- 应为 0。
SELECT COUNT(*) AS invalid_content
FROM media_content
WHERE content_sha256 NOT REGEXP '^[0-9a-f]{64}$' OR file_size < 0 OR target_file_path = '';

SELECT COUNT(*) AS unique_contents FROM media_content;
SELECT COUNT(*) AS linked_sources FROM media WHERE content_id IS NOT NULL;

-- 查看指向其他保留副本的历史路径；仅作为核对清单，不执行删除。
SELECT m.id, m.target_file_path AS historical_path,
       c.target_file_path AS indexed_path, c.content_sha256, c.file_size
FROM media m JOIN media_content c ON c.id = m.content_id
WHERE m.target_file_path <> c.target_file_path
ORDER BY m.id;
```

抽样选择内容表路径，在文件系统核对字节数及 SHA-256，并与数据库比较。macOS 使用 `stat -f %z '/path/to/file'` 和 `shasum -a 256 '/path/to/file'`；PowerShell 使用 `(Get-Item -LiteralPath 'D:\photos\file.jpg').Length` 和 `Get-FileHash -LiteralPath 'D:\photos\file.jpg' -Algorithm SHA256`，哈希比较时忽略字母大小写。

SQL 只能核对数据库关系，不能证明磁盘文件仍然存在或未被修改。回填只覆盖数据库登记的目标文件，磁盘上未登记的文件不参与此次全量回填；需要另行核对，程序不会扫描整盘并自动认领或清理它们。对于回填前就存在的文件损坏，本次哈希只反映扫描时实际内容，无法还原原始内容。

## 6. 正常启动与恢复备份

可读取的待回填记录处理完成、缺失记录核对日志、抽样检查通过后，使用已选环境的 JAR 或下述 IDEA 配置启动 `--backup.media.mode=sync`。保留实际来源、目标及排除项；如果包内配置已经正确，不必提供外置配置。

启动会逐项检查状态为 `1`、`2` 且 `content_id IS NULL` 的记录：目标缺失只警告并继续；目标存在却未回填仍拒绝启动，避免存量索引不完整时重复复制。无法读取属性或路径无效仍报错，不按缺失处理。后续文件恢复到历史路径后，应先重跑回填再启动备份。

先在独立测试目录和数据库验证：同一照片换名再备份应新增来源记录但复用内容记录，不新增物理副本；同名但不同内容应保留两份；目标文件缺失时应重新建立有效备份。新流程发现目标备份不可用时不会仅凭数据库成功状态跳过。

不要同时运行旧版和新版。保留此次数据库备份与回填日志，历史重复文件的清理是后续独立操作，本次迁移不释放这部分磁盘空间。

### 6.1 使用 JAR 启动

先按第 2 节选择环境并打包，例如 `mvn clean package -Pmac-local -DskipTests`。在项目根目录执行正常备份：

macOS / zsh：

```sh
java -jar target/media-0.0.1-SNAPSHOT.jar --backup.media.mode=sync
```

Windows / PowerShell：

```powershell
java -jar .\target\media-0.0.1-SNAPSHOT.jar --backup.media.mode=sync
if ($LASTEXITCODE -ne 0) { throw 'Backup failed; inspect logs before retrying' }
```

需要使用第 2 节外置配置时，例如 macOS：

```sh
java -jar target/media-0.0.1-SNAPSHOT.jar \
  --spring.config.additional-location=file:/absolute/path/backup-migration.yml \
  --backup.media.mode=sync
```

Windows 对应参数示例为 `--spring.config.additional-location=file:C:/backup-config/backup-migration.yml`。外置文件只覆盖其提供的配置项，未提供的项仍沿用包内值；如配置文件路径有空格，将整个参数用引号括起来。

`sync` 是默认模式，但建议显式写出。启动时先执行 Flyway，本次备份完成后程序自动退出，不会常驻或自动定时运行。先确认数据库连接、备份盘挂载、源目录和目标目录，再执行命令。

### 6.2 在 IntelliJ IDEA 中启动

推荐使用 `Application` 运行配置，社区版也可使用。先把包含 `pom.xml` 的 `backup-media` 目录作为 Maven 项目导入。

1. 确认项目的 `Project SDK` 和 `Settings > Build Tools > Maven > Runner` 中的 `JRE` 使用 JDK 8。打开 Maven 工具窗口，在 `Profiles` 中选择目标环境，例如 `mac-local`；不要同时显式选中多个环境。然后执行 `Reload All Maven Projects`，同步 Maven 配置。
2. 打开 `Run > Edit Configurations`，新增 `Application` 配置，例如命名为 `BackupMedia - mac-local - sync`。
3. 按下表填写运行参数。
4. 在 `Before launch` 中添加 `Run Maven Goal`，选择本项目的 `pom.xml`，填写 `clean compile -Pmac-local`，不带 `mvn` 前缀。删除默认 `Build` 任务，由该 Maven 任务统一编译并复制所选环境资源。
5. 确认模块生产输出目录为 Maven 的 `target/classes`。如果此前手工改成了 IDEA 的其他输出目录，应在 `Project Structure > Modules > Paths` 对齐为 `target/classes`，避免启动旧资源。环境切换时同时修改 Maven profile 和启动前的 `-P...` 参数。
6. 配置核对完成后点击 `Run` 或 `Debug`；两者都会执行真实备份和启动时的 Flyway 迁移。

| IDEA 字段 | 填写内容 |
|---|---|
| `Main class` | `jerry.backup.media.BackupMediaApplication` |
| `Use classpath of module` | 本项目 Maven 模块，通常为 `media`，以 IDEA 实际导入名称为准 |
| `JRE` / `SDK` | JDK 8 |
| `Working directory` | 本项目 `pom.xml` 所在目录；单独打开本项目时可填 `$PROJECT_DIR$` |
| `Program arguments` | `--backup.media.mode=sync` |
| `VM options` | 无需设置 Spring profile，其他选项可保持默认 |
| `Environment variables` | 外置配置使用 `${BACKUP_DB_USER}`、`${BACKUP_DB_PASSWORD}` 时，在这里提供对应变量；不要将凭据提交到共享运行配置 |

如果界面没有显示上述字段或 `Before launch`，可通过 `Modify options` 展开；不同 IDEA 版本的菜单文字可能略有区别。

需要外置配置时，在 `Program arguments` 中填入两个参数，例如 macOS：

```text
--backup.media.mode=sync --spring.config.additional-location=file:/absolute/path/backup-migration.yml
```

Windows 示例：

```text
--backup.media.mode=sync --spring.config.additional-location=file:C:/backup-config/backup-migration.yml
```

程序参数填入 `Program arguments`，不要放进 `VM options`。不用填写 `Active profiles=mac-local` 或 `--spring.profiles.active=mac-local` 来选择环境；本项目通过 Maven profile 处理资源。日志显示未激活 Spring profile 或使用 `default`，不代表选错了 Maven 环境。

启动前可检查 Maven 编译生成的 `target/classes/application.yml`，确认其数据库和路径来自所选环境；如有外置配置，还需核对覆盖后的值。启动前任务只执行到 `compile`，不会运行测试或生成 JAR；需要 JAR 时仍按第 2 节执行 `package`。

首次迁移时可以复制一份运行配置，分别把 `Program arguments` 中的模式改为 `schema`、`backfill` 或 `verify`；其余主类、环境及外置配置保持一致。已有历史数据时先执行 `schema`、`backfill` 并验收，再使用 `sync` 配置。程序完成后自动退出，定期备份需要另行配置操作系统调度任务。

## 7. 完整校验与强制重算

使用同样的外置配置，macOS / zsh：

```sh
java -jar target/media-0.0.1-SNAPSHOT.jar \
  --backup.media.mode=verify
```

Windows / PowerShell：

```powershell
java -jar .\target\media-0.0.1-SNAPSHOT.jar `
  '--spring.config.additional-location=file:C:/backup-config/backup-migration.yml' `
  --backup.media.mode=verify
```

`verify` 不修改媒体或业务记录，不更新源缓存；应用初始化仍会执行 Flyway。它不替代回填，只检查已有内容索引和已关联成功来源。缺失文件只记录 `missing`，因此退出 `0` 也要检查汇总；哈希不匹配、断链或其他读取错误计入 `failed` 并非 `0` 退出。校验期间应停止其他媒体写入。

校验按主键游标每批读取 100 条记录。备份阶段不保留全量指纹；来源阶段只批量查询当前批次去重后的内容 ID，每批最多保留 100 条指纹，不跨批次缓存。内存中的索引数据不随整个备份库规模增长，代价是每批来源增加一次批量内容查询，不会逐文件单独查询索引。

发现来源内容变化或备份损坏后，可在确认配置及来源有效后使用 `--backup.media.mode=sync --backup.media.force-hash=true`。该命令会执行实际备份或修复；无法读取的文件仍报错，不会自动删除损坏副本。

## 8. 拍摄日期识别

新文件按以下顺序选择第一个合法日期，日志记录使用的元数据字段或回退来源。日期仍只用于原有年月目录，不修改媒体内容。

| 优先级 | 来源 | 说明 |
|---|---|---|
| 1 | EXIF `DateTimeOriginal` | 原始拍摄时间；无时区时保留原始本地日期，不按 UTC 补偏移 |
| 2 | QuickTime `com.apple.quicktime.creationdate` | 支持 MOV 的显式拍摄日期及偏移 |
| 3 | XMP `exif:DateTimeOriginal`、`photoshop:DateCreated` | 原始拍摄日期候选 |
| 4 | EXIF `DateTimeDigitized`、XMP 数字化日期／`xmp:CreateDate` | 较低可信的数字化、文档创建日期 |
| 5 | MP4／QuickTime 容器创建时间，其次轨道创建时间 | 按 UTC 时间处理，不能保证等同于真实拍摄时间；忽略零时间哨兵，不使用修改时间 |
| 6 | 文件名日历日期，其次完整 Unix 时间戳 | 严格校验日期与数字边界，不能恢复已删除的拍摄信息 |
| 7 | `PAS_ATR_` 前缀文件的修改时间 | 保留原有显式规则，低可信；普通文件不会自动使用文件系统时间 |

EXIF 原始本地日期保持不变，合法偏移用于校验日期是否来自未来；偏移异常时记录警告，仍保留合法本地日期。ISO 格式的非零偏移时间保留其本地日期；仅有 UTC 信息（`Z` 或零偏移）的 ISO 日期、容器时间、Unix 时间戳使用 `archive-time-zone`。时区默认北京时间，可配置 `UTC` 或其他 IANA 时区；不根据文件所在机器或目录猜测拍摄地。

元数据读取或解析失败会记录警告，继续尝试文件名和显式回退；无效候选不会阻止后续合法候选。文件名支持 `YYYY-MM-DD`、`YYYY_MM_DD`，以及紧凑的 8 位 `YYYYMMDD`、12 位 `YYYYMMDDHHmm`、14 位 `YYYYMMDDHHmmss`、17 位 `YYYYMMDDHHmmssSSS`。严格校验月、日、闰年，以及相应的时、分、秒、毫秒；接受 2000 年起、不晚于归档时区当天的文件名日期，不从其他长度的连续数字中截取日期。

Unix 时间戳必须是去除已知前缀后开头的完整 10 位秒值或 13 位毫秒值，且不早于 `2010-01-01T00:00:00Z`、不晚于当前时刻；下限按 UTC 绝对时刻比较，输出日期仍按 `archive-time-zone` 转换。不从长编号中截取，不将较小的补零流水号当作 1970 年时间戳；保留 `_edit_` 文件名的时间戳排除规则。这些下限只用于文件名回退，不限制合法元数据中的旧照片日期；`PAS_ATR_` 修改时间回退仍保留此前 1900 年起的范围。

识别规则变化不需要新增数据库迁移。已有成功关联的内容继续保留原目标路径和状态，普通 `sync` 与 `force-hash` 均不会为了重算日期而移动旧备份。若需校正历史归档，应另行核对并制定迁移清单；本次不自动重新分类。

## 回滚

- 仅执行过表结构迁移：停止新程序，保留新增表、列和索引，可恢复旧包；本次变更不删除旧字段。不要在故障处理中直接执行删表或删列。
- 已完成部分或全部回填：原来源记录、状态、目标路径和历史文件均保留；停止新程序后可恢复旧包，内容索引暂时不再使用。
- 已运行新版备份：多个来源可能已经共用物理副本，恢复旧包会重新采用原有去重方式，可能再次产生重复文件。数据库备份只能恢复数据库，不能撤销已经完成的文件复制，不要直接用迁移前数据库覆盖而忽略新增文件和来源记录。
- 回滚期间若旧程序或人工修改了文件、路径或来源记录，再次切换到新版前需要重新核对已有内容索引。普通回填会跳过已关联记录，不能用简单重跑代替这项核对。

本次交付提供代码和操作步骤，没有连接实际数据库执行迁移，也没有改动真实媒体文件。
