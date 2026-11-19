CREATE TABLE `media_content` (
    `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `content_sha256` CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `file_size` BIGINT NOT NULL,
    `target_file_path` VARCHAR(255) NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `unique_content_sha256` (`content_sha256`),
    KEY `idx_content_file_size` (`file_size`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

ALTER TABLE `media`
    ADD COLUMN `content_id` BIGINT UNSIGNED NULL,
    ADD KEY `idx_media_content_id` (`content_id`);
