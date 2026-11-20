package com.leung.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.mapper.BusinessAuditMapper;
import com.leung.mapper.PaymentRecordMapper;
import com.leung.mapper.RefundRecordMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.UUID;

/** H2只替换不支持的MySQLDDL修饰符；原版DDL及生成列唯一约束还会在真实MySQL再次验收。 */
final class FinancialLedgerDatabase {
    final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    final JdbcTemplate jdbc = new JdbcTemplate(source);
    final PaymentRecordMapper payments;
    final RefundRecordMapper refunds;
    final BusinessAuditMapper audits;
    final TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(source));

    FinancialLedgerDatabase() throws Exception {
        applyH2Schema(jdbc);
        MybatisConfiguration cfg = new MybatisConfiguration(); cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(PaymentRecordMapper.class); cfg.addMapper(RefundRecordMapper.class); cfg.addMapper(BusinessAuditMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(source); factory.setConfiguration(cfg);
        SqlSessionTemplate template = new SqlSessionTemplate(factory.getObject());
        payments = template.getMapper(PaymentRecordMapper.class); refunds = template.getMapper(RefundRecordMapper.class);
        audits = template.getMapper(BusinessAuditMapper.class);
    }

    static void applyH2Schema(JdbcTemplate jdbc) throws Exception {
        String ddl = new String(Files.readAllBytes(Paths.get("initdb/10-finance-ledger.sql")), StandardCharsets.UTF_8)
                .replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(") STORED", ")")
                .replace("GENERATED ALWAYS AS", "AS")
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        // 去掉行注释后按分号执行；注释里不含需要保留的SQL。
        ddl = ddl.replaceAll("(?m)^\\s*--.*$", "");
        for (String statement : ddl.split(";")) if (!statement.trim().isEmpty()) jdbc.execute(statement);
    }
}
