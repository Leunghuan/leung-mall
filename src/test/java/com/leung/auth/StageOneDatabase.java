package com.leung.auth;

import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.leung.mapper.*;
import org.mybatis.spring.SqlSessionTemplate;
import java.sql.Connection;
import java.util.UUID;

final class StageOneDatabase implements AutoCloseable {
    final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    final JdbcTemplate jdbc = new JdbcTemplate(source);

    final RbacMapper rbacMapper;
    final UserMapper userMapper;
    final ShopMapper shopMapper;
    final AuthAuditMapper auditMapper;
    final UploadedImageMapper imageMapper;

    RbacRepository repository() {
        return new RbacRepository(rbacMapper, shopMapper);
    }

    StageOneDatabase() throws Exception {
        jdbc.execute("CREATE TABLE tb_user (id BIGINT AUTO_INCREMENT PRIMARY KEY, phone VARCHAR(11) UNIQUE, "
                + "password VARCHAR(128) DEFAULT '', nick_name VARCHAR(32), icon VARCHAR(255) DEFAULT '', "
                + "create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE tb_shop (id BIGINT PRIMARY KEY, name VARCHAR(255))");
        jdbc.update("INSERT INTO tb_user (id, phone, nick_name) VALUES "
                + "(1, '13800000001', 'user'), (2, '13800000002', 'merchant'), (3, '13800000003', 'admin')");
        jdbc.update("INSERT INTO tb_shop VALUES (1, 'A'), (2, 'B')");
        migrate();
        jdbc.update("INSERT INTO tb_user_role VALUES (2, 'MERCHANT'), (3, 'ADMIN')");
        jdbc.update("INSERT INTO tb_user_shop VALUES (2, 1)");
        // 业务调用使用真实的 MyBatis-Plus Mapper，JdbcTemplate 只准备数据和断言结果。
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(RbacMapper.class);
        configuration.addMapper(UserMapper.class);
        configuration.addMapper(ShopMapper.class);
        configuration.addMapper(AuthAuditMapper.class);
        configuration.addMapper(UploadedImageMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        rbacMapper = template.getMapper(RbacMapper.class);
        userMapper = template.getMapper(UserMapper.class);
        shopMapper = template.getMapper(ShopMapper.class);
        auditMapper = template.getMapper(AuthAuditMapper.class);
        imageMapper = template.getMapper(UploadedImageMapper.class);
    }

    void migrate() throws Exception {
        try (Connection connection = source.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("initdb/06-rbac.sql"));
        }
    }

    @Override
    public void close() throws Exception {
        // JdbcTemplate 会在执行后检查 SQL 警告，但 SHUTDOWN 会立即关闭 H2 连接。
        try (Connection connection = source.getConnection(); java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }
}
