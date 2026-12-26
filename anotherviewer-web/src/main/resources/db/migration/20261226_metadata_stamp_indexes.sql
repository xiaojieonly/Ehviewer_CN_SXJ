-- P2-7：元数据巡检戳列索引（download_info / history_info）。
--
-- 背景：spring.jpa.hibernate.ddl-auto=update 不会给既有表补建索引，所以应用侧
-- 由启动初始化器 MetadataStampIndexInitializer 在每次启动时自动执行下面同样的
-- SQL（CREATE INDEX IF NOT EXISTS 幂等，重复执行无副作用）。新装库（ddl-auto
-- 建表路径）的索引由实体 @Table(indexes=...) 在建表时带上。
--
-- 本文件仅供「不重启服务、立即对生产库生效」时手动应用，内容与
-- MetadataStampIndexInitializer.CREATE_INDEX_SQL 保持同步：
--
--   sqlite3 <data-dir>/anotherviewer.db < 本文件路径
--
-- 说明：生产库为 WAL 模式，CREATE INDEX 需要写锁，busy_timeout=30000 下与在线
-- 服务共存安全；8k 量级行建索引耗时毫秒级。
--
-- 列名依据：GalleryInfoBase.metadataCheckedAt / commentsCheckedAt 未显式指定
-- @Column(name)，经 Spring Boot 默认 CamelCaseToSnakeCase 命名策略映射为
-- metadata_checked_at / comments_checked_at（与既有索引 last_modified、
-- fetched_at 等蛇形列名同一惯例）。

CREATE INDEX IF NOT EXISTS idx_download_metadata_checked ON download_info(metadata_checked_at);
CREATE INDEX IF NOT EXISTS idx_download_comments_checked ON download_info(comments_checked_at);
CREATE INDEX IF NOT EXISTS idx_history_metadata_checked ON history_info(metadata_checked_at);
CREATE INDEX IF NOT EXISTS idx_history_comments_checked ON history_info(comments_checked_at);
