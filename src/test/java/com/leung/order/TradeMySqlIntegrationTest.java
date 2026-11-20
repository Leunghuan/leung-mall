package com.leung.order;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
@EnabledIfEnvironmentVariable(named="STAGE4_TRADE_MYSQL",matches="true")
class TradeMySqlIntegrationTest extends AbstractTradeFlowTest {
    @Override boolean nativeMySql(){return true;}
}
