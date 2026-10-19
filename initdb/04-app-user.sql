-- 应用连接用的账号。
--
-- 必须指定 mysql_native_password：驱动是 mysql-connector-java 5.1.47，
-- 它不认 MySQL 8 默认的 caching_sha2_password，用默认插件建账号会报
-- "Unable to load authentication plugin 'caching_sha2_password'"。
--
-- 配套：compose 里 mysql 启动参数要带 --mysql-native-password=ON
-- （MySQL 8.4 默认禁用了这个插件）。

CREATE USER IF NOT EXISTS 'leung'@'%' IDENTIFIED WITH mysql_native_password BY '123';
GRANT ALL PRIVILEGES ON leung.* TO 'leung'@'%';
FLUSH PRIVILEGES;
