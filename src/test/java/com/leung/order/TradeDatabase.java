package com.leung.order;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.leung.auth.AccessService;
import com.leung.config.RefundProperties;
import com.leung.config.OrderOutboxProperties;
import com.leung.mapper.*;
import com.leung.service.*;
import com.leung.task.RefundTask;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.*;
import javax.sql.DataSource;
import static org.mockito.Mockito.*;

/** 同一组业务验收分别运行H2和真实MySQL；原生库只允许本轮随机隔离库。 */
final class TradeDatabase implements AutoCloseable {
    static final long BASE=700000000000039000L;
    final StageTwoDatabase h2;
    final JdbcTemplate jdbc;
    final VoucherOrderMapper orders;
    final PaymentRecordMapper payments;
    final RefundRecordMapper refunds;
    final BusinessAuditMapper audits;
    final OrderOutboxMapper outbox;
    final SeckillVoucherMapper stocks;
    final MockPaymentService payment;
    final RefundService refund;
    final MerchantRedeemService redeem;
    final MockRefundChannel channel=spy(new MockRefundChannel());
    final RefundProperties props=new RefundProperties();
    final RefundTask task;
    final AnnotationConfigApplicationContext context=new AnnotationConfigApplicationContext();
    TradeDatabase(boolean nativeMySql) throws Exception {
        DataSource source;
        if(nativeMySql) {
            h2=null;
            String url=System.getenv("STAGE6_MYSQL_URL");
            if(url==null || !url.matches("jdbc:mysql://192\\.168\\.30\\.100:3306/leung_stock_step6_test_[0-9a-f]{12}\\?.*"))
                throw new IllegalArgumentException("只允许隔离MySQL库");
            source=new DriverManagerDataSource(url,System.getenv("STAGE6_MYSQL_USER"),System.getenv("STAGE6_MYSQL_PASSWORD")) {
                @Override public Connection getConnection() throws SQLException {
                    Connection c=super.getConnection();try(Statement s=c.createStatement()){s.execute("SET time_zone='+08:00'");}return c;
                }
            };
        } else { h2=new StageTwoDatabase();source=h2.source;FinancialLedgerDatabase.applyH2Schema(new JdbcTemplate(source)); }
        jdbc=new JdbcTemplate(source);
        MybatisConfiguration cfg=new MybatisConfiguration();cfg.setMapUnderscoreToCamelCase(true);
        for(Class<?> mapper:new Class<?>[]{VoucherOrderMapper.class,PaymentRecordMapper.class,RefundRecordMapper.class,
                BusinessAuditMapper.class,OrderOutboxMapper.class,SeckillVoucherMapper.class}) cfg.addMapper(mapper);
        MybatisSqlSessionFactoryBean factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(source);factory.setConfiguration(cfg);
        SqlSessionTemplate t=new SqlSessionTemplate(factory.getObject());
        orders=t.getMapper(VoucherOrderMapper.class);payments=t.getMapper(PaymentRecordMapper.class);refunds=t.getMapper(RefundRecordMapper.class);
        audits=mock(BusinessAuditMapper.class,org.mockito.AdditionalAnswers.delegatesTo(t.getMapper(BusinessAuditMapper.class)));
        outbox=mock(OrderOutboxMapper.class,org.mockito.AdditionalAnswers.delegatesTo(t.getMapper(OrderOutboxMapper.class)));
        stocks=t.getMapper(SeckillVoucherMapper.class);
        DataSourceTransactionManager manager=new DataSourceTransactionManager(source);TransactionTemplate tx=new TransactionTemplate(manager);
        payment=new MockPaymentService(orders,payments,audits,new MockPaymentChannel(),tx);
        refund=new RefundService(orders,payments,refunds,audits,outbox,stocks,props,tx);task=new RefundTask(refund,channel,props);
        AccessService access=mock(AccessService.class);when(access.userId()).thenReturn(900L);
        context.register(StageTwoDatabase.TxConfig.class);context.registerBean(DataSourceTransactionManager.class,()->manager);
        context.registerBean(VoucherOrderMapper.class,()->orders);context.registerBean(PaymentRecordMapper.class,()->payments);
        context.registerBean(BusinessAuditMapper.class,()->audits);context.registerBean(AccessService.class,()->access);
        context.registerBean(SeckillVoucherMapper.class,()->stocks);context.registerBean(OrderOutboxMapper.class,()->outbox);
        context.registerBean(OrderOutboxProperties.class);context.registerBean(OrderOutboxService.class);context.registerBean(OrderCloseService.class);
        context.registerBean(MerchantRedeemService.class);context.refresh();redeem=context.getBean(MerchantRedeemService.class);
    }
    void paid(long id) {
        jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) VALUES(?,9,TIMESTAMPADD(HOUR,-1,CURRENT_TIMESTAMP),TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP))",id);
        jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,snapshot_version,pay_amount,voucher_value,shop_id,shop_name,voucher_title,"
                +"use_begin_time,use_end_time,create_time,expire_at,update_time) VALUES(?,?,?,1,1,3000000000,3000001000,1,'核销退款店','测试券',"
                +"TIMESTAMPADD(HOUR,-1,CURRENT_TIMESTAMP),TIMESTAMPADD(DAY,30,CURRENT_TIMESTAMP),CURRENT_TIMESTAMP,TIMESTAMPADD(MINUTE,15,CURRENT_TIMESTAMP),CURRENT_TIMESTAMP)",id,id,id);
        payment.pay(id,MockPaymentTest.request(id,"pay-"+id));
    }
    int stock(long id){return stocks.selectById(id).getStock();}
    int count(String table,long id){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE order_id=?",Integer.class,id);}
    void due(){jdbc.update("UPDATE tb_refund_record SET next_retry_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE order_id BETWEEN ? AND ?",BASE,BASE+100);}
    @Override public void close() throws Exception {
        context.close();
        if(h2!=null) h2.close();
        else {
            for(String table:new String[]{"tb_refund_record","tb_payment_record","tb_business_audit","tb_order_outbox"})
                jdbc.update("DELETE FROM "+table+" WHERE order_id BETWEEN ? AND ?",BASE,BASE+100);
            jdbc.update("DELETE FROM tb_voucher_order WHERE id BETWEEN ? AND ?",BASE,BASE+100);
            jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id BETWEEN ? AND ?",BASE,BASE+100);
        }
    }
}
